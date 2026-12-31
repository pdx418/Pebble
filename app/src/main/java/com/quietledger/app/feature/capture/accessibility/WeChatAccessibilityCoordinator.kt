package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.feature.capture.IngestFailures
import com.quietledger.app.feature.capture.WalletNotificationGuard
import com.quietledger.app.feature.capture.WeChatOutgoing
import com.quietledger.app.feature.capture.WeChatCmbMatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

import androidx.room.withTransaction
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.feature.capture.BankWalletMatcher
import com.quietledger.app.core.database.entity.*
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.ledger.AaRules
import com.quietledger.app.core.engine.ledger.AccountRefundRules
import com.quietledger.app.core.engine.ledger.RefundRules
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.*
import com.quietledger.app.core.engine.wechat.*
import com.quietledger.app.core.model.*
import com.quietledger.app.feature.capture.AccountRefundLedger
import com.quietledger.app.feature.capture.SingleSourceLedger
import com.quietledger.app.feature.capture.UnifiedLedgerWriter
import com.quietledger.app.feature.ledger.ledger.LedgerReconciler

/** 一条无障碍采集结果；`reason` 只在没落库或被幂等吞掉时说明原因，绝不用于伪造成功。 */
data class WeChatA11yResult(
    val txId: Long = 0L, val created: Boolean = false, val refundedOriginId: Long? = null,
    val preselectedAa: List<Long> = emptyList(), val reason: String = ""
)

/**
 * SPEC §3.3 第 2/3 层的持久化接线：三页直录 + 账单页增量兜底。三层互不重复的判据是
 * 「同方向 + 同金额 + 同交易对象 + 时间窗口」：第 1 层取通知 `postTime`、第 2 层取页面时间，
 * 两者天然差几秒，故不能只靠含时间的 `dedupHash`。
 */
object WeChatAccessibilityCoordinator {
    const val LAYER_MERGE_WINDOW_MS: Long = TimeWindows.MERGE_WINDOW_MS
    const val BILL_MATCH_WINDOW_MS: Long = TimeWindows.TRANSFER_WINDOW_MS
    const val WECHAT_ACCOUNT_KEY: String = "WECHAT_BALANCE"
    const val EVENT_PAGE: String = "WECHAT_A11Y_PAGE"
    const val EVENT_BILL_SCAN: String = "WECHAT_A11Y_BILL"
    /** 账单页原支出行自带「已全額退款」标记：净额已归零，与独立的退款行区分开，便于事后对账。 */
    const val EVENT_BILL_REFUNDED: String = "WECHAT_A11Y_BILL_REFUNDED"
    const val EVENT_EXPIRED_REFUND: String = "WECHAT_EXPIRED_REFUND"
    const val CHECKOUT_TTL_MS: Long = 15_000L
    private const val RECEIPT_KEY_PREFIX = "wx-receipt-"

    @Volatile
    private var pendingCheckout: PendingWeChatCheckout? = null

    // 回聊天、成功页和 Toast 都可能先到。暂存的领取和入账必须在同一个临界区内完成。
    private val captureLock = Mutex()
    private data class Success(
        val kind: PaymentKind, val amount: Long, val title: String, val at: Long,
        val result: WeChatA11yResult, val fromPage: Boolean,
    )
    private var lastSuccess: Success? = null

    fun clearPendingCheckout() {
        pendingCheckout = null
        lastSuccess = null
    }

    internal fun awaitingPayment(at: Long, cents: Long): Boolean = pendingCheckout?.let {
        it.amountCents == cents && at - it.capturedAt in 0..CHECKOUT_TTL_MS
    } == true

    fun currentPendingCheckout(nowMillis: Long): PendingWeChatCheckout? {
        val current = pendingCheckout ?: return null
        if (nowMillis < current.capturedAt) return null
        if (nowMillis - current.capturedAt > CHECKOUT_TTL_MS) {
            pendingCheckout = null
            return null
        }
        return current
    }

    /** 仅在内存暂存 15 秒收银台要素，绝不提前入账。 */
    fun recordPendingCheckout(texts: List<String>, nowMillis: Long): PendingWeChatCheckout? {
        val parsed = WeChatPageParser.parseCheckoutSheet(texts, nowMillis) ?: return null
        val previous = currentPendingCheckout(nowMillis)
        if (previous != null && previous.amountCents == parsed.amountCents &&
            previous.isTransfer == parsed.isTransfer && previous.isRedPacket == parsed.isRedPacket &&
            WeChatOutgoing.compatible(previous.counterparty, parsed.counterparty)) {
            // 密码框、指纹框刷新时可能已经收到扣款通知，因此保留首次打开时间和已有的付款渠道。
            pendingCheckout = parsed.copy(capturedAt = previous.capturedAt,
                counterparty = parsed.counterparty.ifBlank { previous.counterparty },
                method = parsed.method.ifBlank { previous.method })
            return pendingCheckout
        }
        lastSuccess = null
        pendingCheckout = parsed
        if (parsed.isTransfer || parsed.isRedPacket) {
            SyncTrace("wechat_payment").event("checkout", "cents" to parsed.amountCents,
                "packet" to parsed.isRedPacket, "bank" to WeChatPageParser.isBankCardMethod(parsed.method))
        }
        return parsed
    }

    suspend fun handlePage(
        db: AppDatabase,
        texts: List<String>,
        pageAt: Long,
        debounceFrom: Long? = null,
        chatTitleHint: String? = null,
    ): WeChatA11yResult = captureLock.withLock {
        processPage(db, texts, pageAt, debounceFrom, chatTitleHint)
    }

    private suspend fun processPage(
        db: AppDatabase, texts: List<String>, pageAt: Long, debounceFrom: Long?, chatTitleHint: String?,
    ): WeChatA11yResult {
        if (debounceFrom != null && !WeChatPageParser.debounce(debounceFrom, pageAt)) {
            return WeChatA11yResult(reason = "页面仍在切换，未满 ${WeChatPageParser.DEBOUNCE_MS}ms 防抖窗口")
        }
        if (WeChatPageParser.isComposeOrEditPage(texts)) {
            // 分支 3：用户从收银台取消回到发红包/转账编辑页，清除暂存、绝不入账
            clearPendingCheckout()
            return WeChatA11yResult(reason = "退回发红包/转账编辑页，取消收银台暂存")
        }
        if (recordPendingCheckout(texts, pageAt) != null) {
            return WeChatA11yResult(reason = "已暂存微信收银台（15 秒内有效），等待成功信号落闸")
        }

        val activePending = currentPendingCheckout(pageAt)
        val joined = texts.joinToString(" ")
        val detectedPage = WeChatPageParser.pageOf(joined)
        val event = WeChatPageParser.parse(texts, pageAt, activePending, referenceNowMillis = pageAt)
        if (event != null) {
            val checkout = activePending?.takeIf { event.page == WeChatPageKind.PAY_SUCCESS &&
                it.amountCents == event.amountCents }
            if (checkout == null && event.kind == PaymentKind.PAYMENT) {
                // 收银台消失后成功页可能只剩昵称和金额，不能再作为普通消费记一次。
                replay(event, pageAt)?.let { return it }
            }
            if (WeChatOutgoing.isSocial(event.kind)) {
                return completePayment(db, event, checkout, pageAt, "success")
            }
            if (event.kind == PaymentKind.TRANSFER_IN && WeChatPageParser.hasReceiptTime(texts)) {
                // 同一详情反复打开时收款时刻不变。账单补全昵称后也能找到原记录。
                val key = RECEIPT_KEY_PREFIX + DedupHash.txHash(event.occurredAt, event.amountCents, event.title)
                return writePage(db, event, key)
            }
            if (event.page == WeChatPageKind.PAY_SUCCESS) clearPendingCheckout()
            return writePage(db, event)
        }
        if (detectedPage == WeChatPageKind.PAY_SUCCESS && activePending != null &&
            WeChatPageParser.isBankCardMethod(activePending.method)) {
            clearPendingCheckout()
            return WeChatA11yResult(reason = "银行卡付款，跳过微信零钱入账")
        }
        val returned = WeChatPageParser.isReturnedToChatWindow(texts)
        if (returned && lastSuccess?.fromPage == true) lastSuccess = null

        // 分支 2：未停留在成功页（如发红包无成功页或转账秒点「完成」直接回到聊天窗），消费暂存立即落闸
        if (activePending != null &&
            (activePending.isRedPacket || activePending.isTransfer) &&
            returned
        ) {
            if (WeChatPageParser.isBankCardMethod(activePending.method)) {
                clearPendingCheckout()
                return WeChatA11yResult(reason = "收银台使用银行卡付款，跳过微信零钱入账")
            }
            return completeCheckout(db, activePending, pageAt, chatTitleHint, "chat")
        }

        return WeChatA11yResult(reason = "页面要素不完整或银行卡付款由银行卡通道记账")
    }

    /** 顶部成功提示必须和未消费的收银台对应。普通聊天的已发送不能触发转账。 */
    suspend fun handleToast(
        db: AppDatabase,
        toastTexts: List<String>,
        nowMillis: Long,
        chatTitleHint: String? = null,
    ): WeChatA11yResult = captureLock.withLock {
        processToast(db, toastTexts, nowMillis, chatTitleHint)
    }

    private suspend fun processToast(
        db: AppDatabase, toastTexts: List<String>, nowMillis: Long, chatTitleHint: String?,
    ): WeChatA11yResult {
        if (nowMillis <= 0L || toastTexts.isEmpty()) return WeChatA11yResult(reason = "空 Toast 忽略")
        val pending = currentPendingCheckout(nowMillis)
            ?: return WeChatA11yResult(reason = "15 秒内无有效收银台暂存，跳过")
        val normalized = toastTexts.map { WeChatTextNormalizer.toSimplified(it.trim()) }
        val paid = normalized.any { it == "付款成功" || it == "支付成功" || (pending.isTransfer && it == "转账成功") }
        val sent = pending.isRedPacket && normalized.any { it.contains("已传送") || it.contains("已发送") }
        if ((!pending.isRedPacket && !pending.isTransfer) || (!paid && !sent)) {
            return WeChatA11yResult(reason = "未匹配到转账或红包成功提示")
        }
        if (WeChatPageParser.isBankCardMethod(pending.method)) {
            clearPendingCheckout()
            return WeChatA11yResult(reason = "银行卡付款，跳过微信零钱入账")
        }
        return completeCheckout(db, pending, nowMillis, chatTitleHint, "toast")
    }

    private suspend fun completeCheckout(
        db: AppDatabase, pending: PendingWeChatCheckout, at: Long, chatTitle: String?, signal: String,
    ): WeChatA11yResult {
        val friend = chatTitle?.trim().orEmpty()
        val title = pending.counterparty.trim().ifBlank {
            if (pending.isRedPacket) {
                if (friend.isBlank()) "微信红包" else "微信红包-$friend"
            } else friend.ifBlank { "微信转账" }
        }
        val kind = if (pending.isRedPacket) PaymentKind.RED_PACKET_OUT else PaymentKind.TRANSFER_OUT
        val event = WeChatPageEvent(WeChatPageKind.PAY_SUCCESS, kind, pending.amountCents, title, pending.method, at)
        return completePayment(db, event, pending, at, signal)
    }

    private fun replay(event: WeChatPageEvent, now: Long): WeChatA11yResult? {
        val prior = lastSuccess ?: return null
        if (now - prior.at !in 0..LAYER_MERGE_WINDOW_MS || prior.amount != event.amountCents ||
            (event.kind != PaymentKind.PAYMENT && prior.kind != event.kind) ||
            !WeChatOutgoing.sameCheckout(event.kind, prior.title, event.title) ||
            (!prior.fromPage && now - prior.at > CHECKOUT_TTL_MS)) return null
        return prior.result.copy(created = false, reason = "本次付款已处理")
    }

    private suspend fun completePayment(
        db: AppDatabase, event: WeChatPageEvent, checkout: PendingWeChatCheckout?, now: Long, signal: String,
    ): WeChatA11yResult {
        if (checkout == null) replay(event, now)?.let { return it }
        val started = checkout?.capturedAt
        val key = WeChatOutgoing.pageKey(event.kind, event.amountCents, started ?: now)
        val result = writePage(db, event, key, started, signal)
        pendingCheckout = null
        lastSuccess = Success(event.kind, event.amountCents, event.title, now, result, signal == "success")
        return result
    }

    suspend fun handleBillPage(db: AppDatabase, texts: List<String>, pageAt: Long): List<WeChatA11yResult> {
        val parsed = WeChatBillParser.parseNodes(texts, pageAt)
        if (parsed.isEmpty()) return emptyList()
        return handleBillRows(db, parsed, pageAt)
    }

    /**
     * 已结构化的账单行直接落库与权威对账：
     * - 先核对已关联的银行卡支付，其余按微信账户和银行卡扣款凭据判断；
     * - ±2 分钟内 1 对 1 配对并原地升级商户名 + 重分类；
     * - 严格内部时间区间内清理同分钟多余 RAW 重复通知并回滚余额。
     */
    suspend fun handleBillRows(
        db: AppDatabase,
        rows: List<WeChatBillRow>,
        pageAt: Long,
    ): List<WeChatA11yResult> = IngestFailures.batchWithMatches(
        rows, { IngestFailures.Item("微信账单", it.occurredAt, it.amountCents) },
        listOf(WeChatA11yResult(reason = "写入失败，请在我的页面核对")),
        { a, b -> a + b },
    ) { part, ids ->
        val audit = SyncTrace("wechat")
        audit.attempt(part.size) { writeAtomic(db, part, pageAt, ids, audit, rows) }
    }

    private suspend fun writeAtomic(
        db: AppDatabase, rows: List<WeChatBillRow>, pageAt: Long,
        matchedOrInsertedIds: MutableSet<Long>,
        audit: SyncTrace,
        page: List<WeChatBillRow>,
    ): List<WeChatA11yResult> {
        if (rows.isEmpty() || pageAt <= 0L) return emptyList()
        return UnifiedLedgerWriter.withIngestLock(db) {
            // 微信按时间倒序显示。先录原单，再配真实退款，最后才用「已全额退款」补缺。
            val results = arrayOfNulls<WeChatA11yResult>(rows.size)
            val socialMinutes = rows.filter { WeChatOutgoing.isSocial(it.kind) }
                .mapTo(mutableSetOf()) { Triple(it.kind, it.amountCents, it.occurredAt / 60_000L) }
            // 先让退还标记占住已冲销的转账，避免同一分钟新露出的普通行先取走它。
            val order = rows.indices.sortedBy {
                when {
                    rows[it].kind == PaymentKind.REFUND -> 2
                    rows[it].kind == PaymentKind.TRANSFER_OUT && rows[it].refunded -> 0
                    else -> 1
                }
            }
            for (index in order) {
                val row = rows[index]
                val sequence = row.dedupHash.substringAfterLast('#', "0").toIntOrNull() ?: 0
                audit.event("input", "fingerprint" to row.dedupHash.take(20), "sequence" to sequence,
                    "occurredAt" to row.occurredAt,
                    "cents" to row.amountCents, "kind" to row.kind.name, "refunded" to row.refunded)
                val transferReturn = WeChatTransferRules.isUnnamedReturn(row)
                val result = if (transferReturn) {
                    val original = WeChatTransferRules.markedTransferIndex(rows, row)
                    recordTransferReturn(db, row, original?.let { results[it]?.txId })
                } else {
                    recordBill(db, row, matchedOrInsertedIds, audit, socialMinutes, page)
                }
                results[index] = result
                if (row.kind == PaymentKind.REFUND && result.txId > 0L) matchedOrInsertedIds += result.txId
                if (row.kind == PaymentKind.PAYMENT && result.txId > 0) {
                    val tx = db.transactionDao().findById(result.txId)
                    if (tx != null && tx.wechatBillKey == null && tx.accountId == wechatAccount(db)?.id &&
                        tx.type == TxType.EXPENSE && tx.reviewStatus != ReviewStatus.IGNORED) {
                        check(db.transactionDao().linkPayment(tx.id, tx.paymentChannel, wechatKey = row.dedupHash) == 1)
                    }
                }
                audit.event("decision", "fingerprint" to row.dedupHash.take(20), "sequence" to sequence,
                    "created" to result.created,
                    "tx" to result.txId, "refundOf" to result.refundedOriginId,
                    "reason" to when {
                        transferReturn -> result.reason.ifEmpty { "转账退还已关联" }
                        row.kind == PaymentKind.REFUND -> "refund"
                        else -> result.reason
                    })
            }
            val ordered = results.requireNoNulls().toList()
            rows.forEachIndexed { index, row ->
                if (row.refunded && row.kind != PaymentKind.REFUND) {
                    val origin = db.transactionDao().findById(ordered[index].txId) ?: return@forEachIndexed
                    val account = if (origin.wechatBillKey == row.dedupHash) {
                        db.accountDao().findById(origin.accountId)?.takeIf { it.isEnabled }
                    } else wechatAccount(db)
                    if (origin.type == TxType.EXPENSE && account != null && origin.accountId == account.id) {
                        applyRefundedMark(db, account, origin, row)
                    }
                }
            }
            cleanupDuplicateRawNotifications(db, rows.filterNot { it.kind == PaymentKind.REFUND },
                matchedOrInsertedIds, pageAt, audit)
            ordered
        }
    }

    private suspend fun writePage(
        db: AppDatabase, event: WeChatPageEvent, key: String? = null, started: Long? = null, signal: String = "page",
    ): WeChatA11yResult =
        try {
            val audit = SyncTrace("wechat_payment")
            audit.event("input", "page" to event.page.name, "kind" to event.kind.name,
                "occurredAt" to event.occurredAt, "cents" to event.amountCents,
                "signal" to signal, "checkout" to (started != null))
            audit.attempt(1) {
                UnifiedLedgerWriter.withIngestLock(db) { recordPage(db, event, audit, key, started) }
            }.also { audit.event("decision", "tx" to it.txId, "created" to it.created, "refundOf" to it.refundedOriginId) }
        } catch (error: android.database.SQLException) {
            IngestFailures.record(IngestFailures.Item("微信", event.occurredAt, event.amountCents), error)
            WeChatA11yResult(reason = "入账失败，请在我的页面核对")
        }

    private suspend fun recordPage(
        db: AppDatabase, event: WeChatPageEvent, audit: SyncTrace, key: String?, started: Long?,
    ): WeChatA11yResult {
        val account = wechatAccount(db) ?: return WeChatA11yResult(reason = "微信零钱账户未启用，无法直录")
        if (event.page == WeChatPageKind.REFUND) return recordRefund(db, account, event)
        val dao = db.transactionDao()
        val intent = event.toIntent()
        var heldNotice: SyncReviewEntity? = null
        val prior = if (key == null || event.kind == PaymentKind.TRANSFER_IN) {
            if (key != null) {
                dao.findByDedupHash(key)?.let { return WeChatA11yResult(it.id, reason = "本次收款已入账") }
            }
            existing(db, account.id, event.type, event.amountCents, event.title, event.occurredAt,
                LAYER_MERGE_WINDOW_MS, timedReceipt = key != null)
        } else {
            val at = event.occurredAt
            val evidence = WeChatOutgoing.evidence(db, account.id, event.amountCents, at)
            val review = WalletNotificationGuard.candidate(account.id, intent, key)
            val known = dao.findByDedupHash(key)?.id ?: dao.review(key)?.originTxId
            if (known != null) return WeChatA11yResult(known, reason = "本次付款已入账")
            val notices = dao.findByAmountWithin(event.amountCents, at - LAYER_MERGE_WINDOW_MS,
                at + LAYER_MERGE_WINDOW_MS).filter {
                it.accountId == account.id && it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED &&
                    it.refundOfTxId == null && evidence.availableNotice(it) &&
                    (started == null || it.occurredAt >= started) &&
                    evidence.canPair(it, event.kind, event.title, activeCheckout = started != null)
            }
            val notice = notices.singleOrNull()
            if (notice != null) {
                dao.addReview(review.copy(dedupHash = key, originTxId = notice.id, resolved = true))
                audit.event("paired_notice", "tx" to notice.id)
            } else if (started == null || notices.size > 1) {
                // 只有成功提示且无法区分刷新与新支付：保留待核对，绝不直接吞掉或重复扣款。
                if (WalletNotificationGuard.holdIfNeeded(db, review, intent)) {
                    audit.event("held", "signal" to "page")
                    return WeChatA11yResult(reason = "疑似重复，暂未入账")
                }
            } else {
                // 上笔刚结束，下一笔通知可能已被 5 秒规则挂起。仅认领这次收银台期间的唯一通知。
                heldNotice = evidence.links.singleOrNull {
                    !it.resolved && WalletNotificationGuard.owns(it.dedupHash) && !WalletNotificationGuard.isPage(it.dedupHash) &&
                        it.occurredAt >= started && WalletNotificationGuard.kind(it) in listOf(event.kind, PaymentKind.PAYMENT) &&
                        WeChatOutgoing.sameCheckout(WalletNotificationGuard.kind(it) ?: event.kind, event.title, it.merchantRaw)
                }
            }
            notice
        }
        prior
            ?.let { hit ->
                if ("零钱" in intent.payMethod || "零錢" in intent.payMethod) {
                    BankWalletMatcher.rememberWallet(db, hit, intent)
                }
                val incomingTitle = event.title.trim()
                val shouldUpgradeMerchant = incomingTitle.isNotEmpty() &&
                    !(event.kind == PaymentKind.TRANSFER_IN && incomingTitle == "微信转账") &&
                    !WeChatOutgoing.inferredPacketName(incomingTitle) &&
                    !isPlaceholderMerchant(incomingTitle) &&
                    hit.type != TxType.TRANSFER &&
                    hit.reviewStatus != ReviewStatus.USER_CONFIRMED &&
                    hit.merchantRaw != incomingTitle &&
                    (isPlaceholderMerchant(hit.merchantRaw) || hit.enrichmentState == EnrichmentState.RAW)
                if (shouldUpgradeMerchant && event.kind == PaymentKind.PAYMENT) {
                    enrichWalletBill(db, hit, incomingTitle,
                        com.quietledger.app.feature.capture.LedgerCaptureBridge.rulesJson,
                        placeholder = isPlaceholderMerchant(hit.merchantRaw), classify = true, audit = audit,
                        markUpdate = false)
                } else if (shouldUpgradeMerchant) {
                    db.transactionDao().updateMerchantAndEnrichment(
                        id = hit.id,
                        merchantRaw = incomingTitle,
                        merchantNormalized = MerchantNormalizer.normalize(incomingTitle),
                        itemTitle = incomingTitle,
                        orderId = hit.orderId,
                        enrichmentState = EnrichmentState.ENRICHED,
                    )
                    val verdict = com.quietledger.app.feature.capture.LedgerCaptureBridge.classify(
                        db,
                        com.quietledger.app.feature.capture.LedgerCaptureBridge.rulesJson,
                        incomingTitle,
                        event.amountCents,
                        hit.occurredAt,
                    )
                    val finalCat = if (event.kind.isSocialTransfer && verdict.tier == ClassifyTier.UNCLASSIFIED) {
                        event.categoryId
                    } else {
                        verdict.categoryId
                    }
                    val aaBlocking = hit.type == TxType.INCOME && SingleSourceLedger.hasOpenAaPoolMatch(db, hit.amountCents)
                    val finalStatus = if (event.kind.isSocialTransfer &&
                        finalCat == WeChatPageEvent.SOCIAL_TRANSFER &&
                        verdict.reviewStatus == ReviewStatus.PENDING &&
                        !aaBlocking
                    ) {
                        ReviewStatus.AUTO_CONFIRMED
                    } else {
                        verdict.reviewStatus
                    }
                    db.transactionDao().updateClassification(
                        id = hit.id,
                        categoryId = finalCat,
                        tier = verdict.tier,
                        status = finalStatus,
                        isFirstSeen = verdict.isFirstSeen,
                    )
                }
                return WeChatA11yResult(hit.id, reason = "第 1 层或同页已入账，按金额+窗口幂等合并")
            }
        val tx = SingleSourceLedger.recordInTx(db, intent, dedupHashOverride = key)
            ?: return WeChatA11yResult(reason = "指纹已存在或账户不可用")
        heldNotice?.let {
            WalletNotificationGuard.linkInTx(db, it, tx.id, "checkout")
            audit.event("paired_held_notice", "tx" to tx.id)
        }
        val finalTx = if (event.kind.isSocialTransfer && tx.reviewStatus == ReviewStatus.PENDING) {
            val aaHit = tx.type == TxType.INCOME && SingleSourceLedger.hasOpenAaPoolMatch(db, tx.amountCents)
            if (!aaHit) {
                val category = tx.categoryId.ifBlank { WeChatPageEvent.SOCIAL_TRANSFER }
                db.transactionDao().updateClassification(
                    id = tx.id,
                    categoryId = category,
                    tier = tx.classifyTier,
                    status = ReviewStatus.AUTO_CONFIRMED,
                    isFirstSeen = tx.isFirstSeen,
                )
                tx.copy(categoryId = category, reviewStatus = ReviewStatus.AUTO_CONFIRMED)
            } else {
                tx
            }
        } else {
            tx
        }
        return finish(db, finalTx, EVENT_PAGE)
    }
    private suspend fun recordBill(
        db: AppDatabase,
        row: WeChatBillRow,
        matchedOrInsertedIds: MutableSet<Long>,
        audit: SyncTrace,
        socialMinutes: Set<Triple<PaymentKind, Long, Long>>,
        page: List<WeChatBillRow>,
    ): WeChatA11yResult {
        val account = wechatAccount(db) ?: return WeChatA11yResult(reason = "微信零钱账户未启用，无法补录")
        if (row.kind == PaymentKind.REFUND) {
            return applyRefund(db, account, row.amountCents, row.title, row.occurredAt, row.dedupHash)
        }
        if (row.kind == PaymentKind.PAYMENT) {
            db.transactionDao().findByWechatBill(row.dedupHash)?.let {
                matchedOrInsertedIds += it.id
                return WeChatA11yResult(it.id, reason = "微信账单已核对")
            }
            if (WeChatCmbMatcher.recheckDeletedBill(db, account.id, row)) {
                val prior = db.transactionDao().review(WalletNotificationGuard.reviewHash(row.kind, row.dedupHash))
                return WeChatA11yResult(reason = when {
                    prior?.originTxId == 0L -> "微信付款已忽略"
                    row.refunded -> "微信付款已退款"
                    else -> "微信付款待核对"
                })
            }
        }
        val normalized = MerchantNormalizer.normalize(row.title)
        val evidence = if (row.kind.type == TxType.EXPENSE) {
            WeChatOutgoing.evidence(db, account.id, row.amountCents, row.occurredAt, BILL_MATCH_WINDOW_MS)
        } else null
        val minute = row.occurredAt / 60_000L
        val nearby = db.transactionDao().findByAmountWithin(
            row.amountCents,
            row.occurredAt - BILL_MATCH_WINDOW_MS,
            row.occurredAt + BILL_MATCH_WINDOW_MS,
        ).filter {
            // 同屏已有属于另一分钟的流水，不能拿它补当前分钟的第 2 笔，再按指纹复用一次。
            val otherMinute = it.occurredAt / 60_000L
            val reserved = otherMinute != minute && Triple(row.kind, row.amountCents, otherMinute) in socialMinutes
            // 已在另一屏按微信账单时间入库的转账，不能借给相邻分钟。通知和收银台仍用原配对窗口。
            val otherBill = row.kind == PaymentKind.TRANSFER_OUT && otherMinute != minute &&
                it.occurredAt % 60_000L == 0L && it.dedupHash.substringBefore('#') ==
                    DedupHash.txHash(it.occurredAt, row.amountCents, row.title)
            !reserved && !otherBill && it.id !in matchedOrInsertedIds && it.wechatBillKey == null &&
                it.refundOfTxId == null && it.reviewStatus != ReviewStatus.IGNORED &&
                (it.type == TxType.TRANSFER || evidence?.canPairBill(it, row.kind, row.title, minute) != false) &&
                matchesDirectionalWalletTx(it, account.id, row.kind.type)
        }
        // 相邻两分钟的同额支付可能只隔几秒，优先占用本分钟的同类付款。
        val candidates = if (WeChatOutgoing.isSocial(row.kind)) {
            nearby.filter { it.occurredAt / 60_000L == minute && evidence?.recordedKind(it) == row.kind }
                .ifEmpty { nearby }
        } else nearby

        if (audit.enabled) audit.event("candidates", "account" to account.id, "windowMs" to BILL_MATCH_WINDOW_MS,
            "ids" to candidates.joinToString(",") { it.id.toString() }, "alreadyUsed" to matchedOrInsertedIds.size)
        // 1. 优先匹配商户名相同者 → 幂等跳过
        val exactMatches = candidates
            .filter { it.merchantNormalized == normalized || it.merchantRaw == row.title }
            .sortedWith(
                compareBy<TransactionEntity>(
                    { if (it.type == row.kind.type) 0 else 1 },
                    { if (row.kind == PaymentKind.TRANSFER_OUT && it.dedupHash == row.dedupHash) 0 else 1 },
                    { kotlin.math.abs(it.occurredAt - row.occurredAt) },
                    { it.id },
                ),
            )
        // 同人同分同额的两笔转账，滚动后可能只剩带退还标记的那一行，屏内序号会变化。
        val sameState = if (row.kind == PaymentKind.TRANSFER_OUT && exactMatches.size > 1) {
            exactMatches.firstOrNull { tx ->
                if (tx.type != TxType.EXPENSE || tx.occurredAt / 60_000L != minute) return@firstOrNull false
                val paidBack = tx.effectiveAmountCents == 0L ||
                    db.transactionDao().findRefundsOf(tx.id).sumOf { it.amountCents } >= tx.amountCents
                paidBack == row.refunded
            }
        } else null
        (sameState ?: exactMatches.firstOrNull())?.let { exact ->
            matchedOrInsertedIds += exact.id
            return WeChatA11yResult(exact.id, reason = "第 1/2 层已覆盖，无需补录")
        }

        if (row.kind == PaymentKind.PAYMENT) {
            val competing = page.filter { other ->
                other !== row && other.kind == row.kind && other.amountCents == row.amountCents &&
                    other.occurredAt / 60_000L == minute
            }
            val uniqueShop = competing.none { WeChatCmbMatcher.sameShop(row.title, it.title) }
            WeChatCmbMatcher.incomingBill(db, account.id, row, uniqueShop, competing.isEmpty())?.let { id ->
                if (id > 0) matchedOrInsertedIds += id
                val reason = when {
                    id > 0 -> "银行卡微信支付已关联"
                    db.transactionDao().review(WalletNotificationGuard.reviewHash(row.kind, row.dedupHash))?.resolved == true ->
                        "微信付款已忽略"
                    else -> "微信付款待核对"
                }
                return WeChatA11yResult(id, reason = reason)
            }
        }

        // 2. ±2 分钟 1 对 1 权威配对并原地升级商户名（绝不新建第二笔、绝不重复扣余额）
        val pairCandidate = candidates.minWithOrNull(
            compareBy<TransactionEntity>(
                { if (WeChatOutgoing.isSocial(row.kind) && !WeChatOutgoing.compatible(it.merchantRaw, row.title)) 1 else 0 },
                {
                    if (it.enrichmentState == EnrichmentState.RAW ||
                        isPlaceholderMerchant(it.merchantRaw) ||
                        isPlaceholderMerchant(it.merchantNormalized)
                    ) {
                        0
                    } else {
                        1
                    }
                },
                { if (it.type == row.kind.type) 0 else 1 },
                { kotlin.math.abs(it.occurredAt - row.occurredAt) },
                { it.id },
            ),
        )
        if (pairCandidate != null) {
            matchedOrInsertedIds += pairCandidate.id
            val preserveConvertedTransfer = pairCandidate.type == TxType.TRANSFER &&
                (pairCandidate.reviewStatus == ReviewStatus.USER_CONFIRMED || !isPlaceholderMerchant(pairCandidate.merchantRaw))
            if (!preserveConvertedTransfer) {
                if (row.kind == PaymentKind.RED_PACKET_OUT && !WeChatOutgoing.compatible(pairCandidate.merchantRaw, row.title)) {
                    audit.event("packet_title_verified", "tx" to pairCandidate.id)
                }
                enrichWalletBill(db, pairCandidate, row.title,
                    com.quietledger.app.feature.capture.LedgerCaptureBridge.rulesJson,
                    placeholder = isPlaceholderMerchant(pairCandidate.merchantRaw), classify = true, audit = audit)
            }
            return WeChatA11yResult(pairCandidate.id, created = false, reason = "权威对账：原地升级商户名")
        }

        val known = db.transactionDao().findByDedupHash(row.dedupHash)
        // 先看到一笔已退还转账，翻页后同名同额的另一笔可能排在它前面。只使用这一屏
        // 确实存在且尚未入账的同组序号，不能凭空增加一笔，也不能两行复用一个原单。
        val spare = if (known != null && known.id in matchedOrInsertedIds && row.kind == PaymentKind.TRANSFER_OUT) {
            page.firstOrNull {
                it.kind == row.kind && it.title == row.title && it.amountCents == row.amountCents &&
                    it.occurredAt == row.occurredAt && it.dedupHash != row.dedupHash &&
                    db.transactionDao().findByDedupHash(it.dedupHash) == null
            }
        } else null
        if (known != null && spare == null) {
            matchedOrInsertedIds += known.id
            audit.event("known", "tx" to known.id)
            return WeChatA11yResult(known.id)
        }
        val tx = SingleSourceLedger.recordInTx(db, row.toIntent(), dedupHashOverride = spare?.dedupHash ?: row.dedupHash)
            ?: return WeChatA11yResult(reason = "指纹已存在或账户不可用")
        matchedOrInsertedIds += tx.id
        // 只有出现独立的新流水，才解除同分钟、同类型、同对象的唯一待核对项。
        // 原单重扫不会走到这里，不能把已有的一行当作两笔的证据。
        if (WeChatOutgoing.isSocial(row.kind)) {
            evidence?.links?.singleOrNull {
                !it.resolved && WalletNotificationGuard.owns(it.dedupHash) &&
                    it.occurredAt / 60_000L == row.occurredAt / 60_000L &&
                    WalletNotificationGuard.kind(it) == row.kind &&
                    WeChatOutgoing.compatible(it.merchantRaw, row.title)
            }?.let {
                WalletNotificationGuard.linkInTx(db, it, tx.id, "bill")
                audit.event("paired_review", "tx" to tx.id)
            }
        }
        db.transactionDao().markSync(tx.id, "NEW")
        if (row.refunded && tx.type == TxType.EXPENSE) {
            trace(db, EVENT_BILL_REFUNDED, tx.amountCents, tx.id, tx.occurredAt)
            return WeChatA11yResult(tx.id, created = true, reason = "页面标注已全额退款")
        }
        return finish(db, tx, EVENT_BILL_SCAN)
    }

    private suspend fun cleanupDuplicateRawNotifications(
        db: AppDatabase,
        rows: List<WeChatBillRow>,
        matchedOrInsertedIds: Set<Long>,
        nowMillis: Long, audit: SyncTrace,
    ) {
        if (rows.isEmpty()) return
        val account = wechatAccount(db) ?: return
        val windowStart = rows.minOf { it.occurredAt } - BILL_MATCH_WINDOW_MS
        val windowEnd = rows.maxOf { it.occurredAt } + BILL_MATCH_WINDOW_MS
        val minMinute = rows.minOf { it.occurredAt } / 60_000L
        val maxMinute = rows.maxOf { it.occurredAt } / 60_000L
        val hasStrictInner = maxMinute > minMinute + 1L
        val innerStart = (minMinute + 1L) * 60_000L
        val innerEnd = maxMinute * 60_000L - 1L

        val locals = db.transactionDao().findBetween(windowStart, windowEnd)
        for (tx in locals) {
            if (tx.id in matchedOrInsertedIds || tx.wechatBillKey != null) continue
            if (tx.accountId != account.id) continue
            // 成功页和账单补录均不是可回滚的重复通知；屏幕边缘可能只露出连续两笔中的一笔。
            if (tx.mergedRolesMask and CaptureRole.PAYMENT_PAGE.bit != 0 ||
                tx.categoryId == PaymentIntent.SOCIAL_TRANSFER || WeChatOutgoing.isPage(tx.dedupHash)) continue
            if (tx.enrichmentState != EnrichmentState.RAW) continue
            if (tx.reviewStatus == ReviewStatus.USER_CONFIRMED || tx.reviewStatus == ReviewStatus.IGNORED) continue
            if (tx.aaReceivableId != null || tx.refundOfTxId != null) continue
            if (tx.dedupHash == com.quietledger.app.core.engine.manual.ManualEntry.dedupHashOf(tx.occurredAt, tx.amountCents, tx.itemTitle)) continue

            // 占位词允许跨首尾边界分钟清理；非占位词仍保留严格内部区间保护
            val isPlaceholder = isPlaceholderMerchant(tx.merchantRaw)
            if (!isPlaceholder && (!hasStrictInner || tx.occurredAt !in innerStart..innerEnd)) continue

            val hasMatchedBill = rows.any { row ->
                row.kind.type == tx.type &&
                    row.amountCents == tx.amountCents &&
                    kotlin.math.abs(tx.occurredAt - row.occurredAt) <= BILL_MATCH_WINDOW_MS
            }
            if (!hasMatchedBill) continue

            db.transactionDao().deleteById(tx.id)
            val rollbackDelta = if (tx.balanceApplied && tx.reviewStatus != ReviewStatus.IGNORED) {
                when (tx.type) {
                    TxType.EXPENSE -> tx.amountCents
                    TxType.INCOME -> -tx.amountCents
                    TxType.TRANSFER -> 0L
                }
            } else {
                0L
            }
            audit.event("remove_raw", "tx" to tx.id, "balanceDelta" to rollbackDelta)
            if (rollbackDelta != 0L) {
                db.accountDao().applyBalanceDelta(account.id, rollbackDelta, nowMillis)
            }
        }
    }

    private fun isPlaceholderMerchant(name: String): Boolean {
        val trimmed = name.trim()
        return trimmed.isEmpty() ||
            trimmed in PLACEHOLDER_MERCHANTS ||
            com.quietledger.app.feature.capture.AlipayCmbCrossMerger.isPlaceholderMerchant(trimmed)
    }

    private val PLACEHOLDER_MERCHANTS = setOf(
        "支付", "付款", "微信", "微信支付", "微信支付消费", "零钱", "已支付", "已支出", "向商户付款",
        "付款成功", "支付成功", "消费", "商户",
    )
    private suspend fun recordRefund(db: AppDatabase, account: AccountEntity, event: WeChatPageEvent): WeChatA11yResult =
        applyRefund(db, account, event.amountCents, event.title, event.occurredAt,
            DedupHash.txHash(event.occurredAt, event.amountCents, "${event.title}#过期退还"))

    /** 无收款人的退还行不能拿「转账」当商户搜索整本账。没有唯一原单时保留原单标记兜底。 */
    private suspend fun recordTransferReturn(
        db: AppDatabase, row: WeChatBillRow, originId: Long?,
    ): WeChatA11yResult {
        val origin = originId?.let { db.transactionDao().findById(it) }
            ?: return WeChatA11yResult(reason = "转账退款缺少唯一退还标记")
        val account = wechatAccount(db)
        if (account == null || origin.accountId != account.id || origin.type != TxType.EXPENSE ||
            origin.reviewStatus == ReviewStatus.IGNORED || origin.amountCents != row.amountCents) {
            return WeChatA11yResult(reason = "退还标记与原支出不符")
        }
        // 已有部分退款时只让原单补差额。AA 待确认和跨月退款也占用可退额度。
        val prior = db.transactionDao().findRefundsOf(origin.id)
        if (prior.isNotEmpty()) {
            val known = prior.singleOrNull { it.amountCents == row.amountCents }
            return WeChatA11yResult(known?.id ?: 0L, reason = "原转账已有退款")
        }
        if (origin.aaReceivableId == null && origin.effectiveAmountCents < row.amountCents) {
            return WeChatA11yResult(reason = "原转账仅按剩余可退额处理")
        }
        return applyRefund(db, account, row.amountCents, row.title, row.occurredAt, row.dedupHash, origin.id)
    }

    /**
     * 退款 / 退回入口（退款页、账单页退款行）：统一走 [AccountRefundLedger] 按微信账户配对。
     * 账单页退款行标题形如「京东商城平台商户-退款」，与原支出「京东」不完全相同，按去掉退款字样后的
     * 互相包含配对；招行 / 京东金融已冲销过的同一笔退款在这里被识别为重复，不会冲两次。
     * 没配上的不写待核对记录：账单页每次打开都会重放历史行。
     */
    private suspend fun applyRefund(
        db: AppDatabase, account: AccountEntity, amountCents: Long, title: String, at: Long, hash: String,
        anchorOriginId: Long? = null,
    ): WeChatA11yResult {
        val merchant = AccountRefundRules.stripRefundWords(title)
        val request = AccountRefundLedger.Request(
            accountId = account.id, amountCents = amountCents, occurredAt = at, title = title,
            merchantHint = merchant, dedupHash = hash,
            captureSource = CaptureSource.WECHAT_A11Y, packageName = PackageWhitelist.WECHAT, reportUnmatched = false,
            anchorOriginId = anchorOriginId,
        )
        val cardRefund = if (anchorOriginId == null) {
            val nearby = db.transactionDao().findBetween(at - TimeWindows.refundWindowMs(), at + RefundRules.DIRECTION_TOLERANCE_MS)
            WeChatCmbMatcher.cardRefund(db, nearby, request)
        } else null
        val result = cardRefund ?: AccountRefundLedger.recordInTx(db, request)
        return when (result) {
            is AccountRefundLedger.Result.Linked -> {
                trace(db, EVENT_EXPIRED_REFUND, amountCents, result.refundTxId, at)
                WeChatA11yResult(result.refundTxId, created = true, refundedOriginId = result.originId)
            }
            // AA 互斥：只落 PENDING 退回行、不加零钱，删除时也不回滚余额。
            is AccountRefundLedger.Result.NeedsReview -> WeChatA11yResult(
                result.refundTxId, created = true,
                preselectedAa = listOfNotNull(db.transactionDao().findById(result.originId)?.aaReceivableId),
                reason = AaRules.AA_REFUND_CONFLICT_HINT,
            )
            is AccountRefundLedger.Result.Duplicate ->
                WeChatA11yResult(db.transactionDao().findByDedupHash(hash)?.id ?: 0L, reason = "该笔退回已入库")
            is AccountRefundLedger.Result.Unmatched -> WeChatA11yResult(reason = result.reason)
        }
    }

    /**
     * 账单页原支出行带「已全额退款」：按剩余可退额补一条退款行关联到它（而不是只把净额改 0），
     * 这样零钱余额会加回，之后京东金融 / 退款行再报同一笔时也能识别为重复。已退满则什么都不做。
     */
    private suspend fun applyRefundedMark(
        db: AppDatabase, account: AccountEntity, origin: TransactionEntity, row: WeChatBillRow,
    ) {
        if (origin.reviewStatus == ReviewStatus.IGNORED) return
        val refunded = db.transactionDao().findRefundsOf(origin.id).sumOf { it.amountCents }
        val unrefunded = origin.amountCents - refunded
        val remaining = if (origin.aaReceivableId != null) unrefunded else minOf(origin.effectiveAmountCents, unrefunded)
        if (remaining <= 0L) return
        val title = "${row.title}-退款"
        // 同名同分同额原单也能分别退还。原单指纹在翻页或只显示其中一条时保持不变。
        val markSource = if (row.kind == PaymentKind.TRANSFER_OUT) origin.dedupHash else row.title
        AccountRefundLedger.recordInTx(
            db,
            AccountRefundLedger.Request(
                accountId = account.id, amountCents = remaining, occurredAt = origin.occurredAt, title = title,
                merchantHint = row.title,
                dedupHash = DedupHash.txHash(origin.occurredAt, remaining, "$markSource#账单退款标记"),
                captureSource = CaptureSource.WECHAT_A11Y, packageName = PackageWhitelist.WECHAT,
                reportUnmatched = false, anchorOriginId = origin.id,
            ),
        )
    }

    private suspend fun finish(db: AppDatabase, tx: TransactionEntity, kind: String): WeChatA11yResult {
        trace(db, kind, tx.amountCents, tx.id, tx.occurredAt)
        val window = TimeWindows.refundWindowMs()
        val rows = db.transactionDao().findBetween(tx.occurredAt - window, tx.occurredAt + window)
        val hit = WeChatTransferRules.preselectAa(
            SingleSourceLedger.toDomain(tx), openReceivables(db), rows.associate { it.id to SingleSourceLedger.toDomain(it) })
        return WeChatA11yResult(tx.id, created = true,
            preselectedAa = (hit as? WeChatTransferRules.AaPreselect.Preselected)?.receivableIds.orEmpty())
    }
    private fun openReceivables(db: AppDatabase): List<AaReceivable> {
        val sql = "SELECT id, origin_tx_id, total_paid_cents, self_share_cents, remaining_cents, headcount, note, status, created_at " +
            "FROM aa_receivables WHERE status = ? ORDER BY id ASC"
        return db.openHelper.readableDatabase.query(sql, arrayOf(AaStatus.OPEN.name)).use { c ->
            buildList {
                while (c.moveToNext()) add(
                    AaReceivable(
                        id = c.getLong(0),
                        originTxId = c.getLong(1),
                        totalPaidCents = c.getLong(2),
                        selfShareCents = c.getLong(3),
                        remainingCents = c.getLong(4),
                        headcount = c.getInt(5),
                        note = c.getString(6),
                        status = AaStatus.valueOf(c.getString(7)),
                        createdAt = c.getLong(8),
                    ),
                )
            }
        }
    }
    private suspend fun existing(
        db: AppDatabase,
        accountId: Long,
        type: TxType,
        amountCents: Long,
        title: String,
        at: Long,
        windowMs: Long,
        timedReceipt: Boolean,
    ): TransactionEntity? {
        val normalized = MerchantNormalizer.normalize(title)
        val candidates = db.transactionDao().findByAmountWithin(amountCents, at - windowMs, at + windowMs)
            .filter {
                // 已明确读到不同收款时刻的两笔同额转账不能互相吞掉，通知及分钟级账单仍按原窗口核对。
                !(timedReceipt && it.dedupHash.startsWith(RECEIPT_KEY_PREFIX) && it.occurredAt != at) &&
                    !WeChatOutgoing.isPage(it.dedupHash) &&
                    it.refundOfTxId == null &&
                    it.reviewStatus != ReviewStatus.IGNORED &&
                    matchesDirectionalWalletTx(it, accountId, type)
            }
            .sortedWith(
                compareBy<TransactionEntity>(
                    { if (it.type == type) 0 else 1 },
                    { kotlin.math.abs(it.occurredAt - at) },
                    { it.id },
                ),
            )
        if (timedReceipt && title == "微信转账") {
            // 旧版收款页用带毫秒的采集时间。账单已补全对方名称时，只在同一秒内认回这笔转入。
            candidates.firstOrNull {
                it.type == TxType.INCOME && it.occurredAt / 1_000L == at / 1_000L &&
                    WeChatBillRowParser.kindOf(it.merchantRaw, isCredit = true) == PaymentKind.TRANSFER_IN
            }?.let { return it }
        }
        return candidates.firstOrNull { it.merchantNormalized == normalized || it.merchantRaw == title }
            ?: candidates.firstOrNull { isPlaceholderMerchant(it.merchantRaw) || it.enrichmentState == EnrichmentState.RAW }
    }
    private fun refundIntent(amountCents: Long, title: String, at: Long) = PaymentIntent(
        PayChannel.WECHAT, PaymentKind.REFUND, amountCents, title, "", at, PackageWhitelist.WECHAT, CaptureSource.WECHAT_A11Y)

    private suspend fun wechatAccount(db: AppDatabase): AccountEntity? =
        db.accountDao().findByAccountKey(WECHAT_ACCOUNT_KEY)?.takeIf { it.isEnabled }

    private fun entityOf(domain: Transaction, accountId: Long, hash: String): TransactionEntity = TransactionEntity(
        type = domain.type, amountCents = domain.amountCents, effectiveAmountCents = domain.effectiveAmountCents,
        accountId = accountId, merchantRaw = domain.merchantRaw, merchantNormalized = domain.merchantNormalized,
        itemTitle = domain.itemTitle, categoryId = domain.categoryId, classifyTier = ClassifyTier.UNCLASSIFIED,
        reviewStatus = domain.reviewStatus, enrichmentState = EnrichmentState.RAW, dedupHash = hash,
        occurredAt = domain.occurredAt, createdAt = domain.createdAt)

    /** 脱敏留痕（SPEC §2）：只写来源、金额与事件类型，不写页面原文。 */
    private suspend fun trace(db: AppDatabase, kind: String, amountCents: Long, txId: Long, at: Long) {
        db.rawCaptureEventDao().insert(RawCaptureEventEntity(eventKind = kind, source = CaptureSource.WECHAT_A11Y,
            packageName = PackageWhitelist.WECHAT, parsedAmountCents = amountCents, linkedTransactionId = txId, capturedAt = at,
            rawTextSanitized = "微信无障碍 ${Money.format(amountCents)} 元"))
    }
}
