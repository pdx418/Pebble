package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.feature.capture.IngestFailures
import com.quietledger.app.feature.capture.WeChatCmbMatcher
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.feature.capture.CmbNotificationGuard
import com.quietledger.app.feature.capture.CmbCaptureCoordinator

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.engine.campus.CampusTransferRules
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.cmb.CmbBillPageParser
import com.quietledger.app.core.engine.cmb.CmbBillRow
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.ledger.AccountRefundRules
import com.quietledger.app.core.engine.ledger.RefundRules
import com.quietledger.app.core.engine.ledger.TransferRules
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.model.AccountKeys
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.AccountRefundLedger
import com.quietledger.app.feature.capture.AlipayCmbCrossMerger
import com.quietledger.app.feature.capture.CaptureSignal
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.UnifiedLedgerWriter
import java.time.Instant
import java.time.LocalTime
import kotlin.math.abs

/**
 * 招商银行交易查询落库协调器（兼容旧版明细和核对记录）：
 * 1. 按尾号匹配启用中的招行卡，缺尾号且多卡时仅核对已有记录；
 * 2. 识别跨卡互转（如 `转账-姓名(4602) -150` + 尾号 `4601` 与对称 `+150` + 尾号 `4602`），
 *    仅落 1 笔 `TRANSFER(出账卡 -> 入账卡)`，`from -150` 且 `to +150`，净收支归 0 且不二次扣加余额；
 * 3. 命中 [TransferRules]（朝朝宝购买/赎回、银联转账、网联付款等）判 `TxType.TRANSFER`；
 * 4. 本账户 ±2 分钟权威去重（补全残缺商户名 + `excludeFromBudget` 标记，不重复扣余额）；
 * 5. 支出行执行模块 2 方向 A：若 ±2 分钟内 `ALIPAY_BALANCE` 有同金额 `EXPENSE`，原地迁移至匹配的招行卡；
 * 6. 信息不足的行（`needsManualReview == true`）强制置 `ReviewStatus.PENDING`。
 */
object CmbBillWriter {

    const val EVENT_BILL_SCAN: String = "CMB_A11Y_BILL"
    private const val LEGACY_SCAN = "CMB_OCR_BILL" // 只读旧版事件，避免将历史流水识别成 CSV。
    const val EVENT_QUERY = "CMB_A11Y_QUERY"
    private const val EXTERNAL_TRANSFER_KEY = AccountKeys.EXTERNAL_TRANSFER
    private const val TRANSFER_CATEGORY = "social_transfer"
    private const val MATCH_WINDOW_MS = TimeWindows.TRANSFER_WINDOW_MS
    private val TRANSFER_WITH_PAREN_LAST4 = Regex("^(?:转账|转出|转入).*?(?:[\\(（](\\d{4})[\\)）]|\\s+(\\d{4}))$")

    private fun extractTransferLast4(merchant: String): String? {
        val m = TRANSFER_WITH_PAREN_LAST4.find(merchant.trim()) ?: return null
        return m.groupValues[1].ifEmpty { m.groupValues[2] }.takeIf { it.length == 4 }
    }

    data class Outcome(
        val inserted: Int = 0,
        val merged: Int = 0,
        val skipped: Int = 0,
        val newHashes: Set<String> = emptySet(),
        val failed: Int = 0,
        val updated: Int = 0,
        val conflicts: Int = 0,
    )

    private data class NormalizedInputRow(
        val merchantRaw: String,
        val amountCents: Long,
        val isCredit: Boolean,
        val cardLast4: String?,
        val occurredAt: Long,
        val dedupHash: String,
        val excludeFromBudget: Boolean,
        val needsManualReview: Boolean,
        val eventKind: String,
        val dateUncertain: Boolean = false,
        val bankTime: Long = occurredAt,
        val fromQuery: Boolean = false,
        val channel: Channel = Channel.UNKNOWN,
    )

    suspend fun write(
        db: AppDatabase,
        rows: List<CmbBillPageParser.Row>,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
        nowMillis: Long = System.currentTimeMillis(),
    ): Outcome = writeInternal(
        db = db,
        rows = rows.map {
            NormalizedInputRow(
                merchantRaw = it.merchantRaw,
                amountCents = it.amountCents,
                isCredit = it.isCredit,
                cardLast4 = null,
                occurredAt = it.occurredAt,
                dedupHash = it.dedupHash,
                excludeFromBudget = false,
                needsManualReview = false,
                eventKind = EVENT_BILL_SCAN,
            )
        },
        rulesJson = rulesJson,
        nowMillis = nowMillis,
    )

    suspend fun writeBankRows(
        db: AppDatabase,
        rows: List<CmbBillRow>,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
        nowMillis: Long = System.currentTimeMillis(),
    ): Outcome = writeInternal(
        db = db,
        rows = rows.map {
            NormalizedInputRow(
                merchantRaw = it.merchantRaw,
                amountCents = it.amountCents,
                isCredit = it.isCredit,
                cardLast4 = it.cardLast4,
                occurredAt = it.occurredAt,
                dedupHash = it.dedupHash,
                excludeFromBudget = it.excludeFromBudget,
                needsManualReview = it.needsManualReview,
                eventKind = EVENT_QUERY,
                dateUncertain = it.dateUncertain,
                bankTime = it.bankTime,
                fromQuery = it.fromQuery,
                channel = it.channel,
            )
        },
        rulesJson = rulesJson,
        nowMillis = nowMillis,
    )

    private suspend fun writeInternal(
        db: AppDatabase,
        rows: List<NormalizedInputRow>,
        rulesJson: String,
        nowMillis: Long,
    ): Outcome = IngestFailures.batchWithMatches(
        rows.sortedWith(compareBy({ it.occurredAt }, { it.isCredit })),
        describe = { IngestFailures.Item("招商银行", it.occurredAt, it.amountCents) },
        failed = Outcome(failed = 1),
        combine = { a, b -> Outcome(
            inserted = a.inserted + b.inserted,
            merged = a.merged + b.merged,
            skipped = a.skipped + b.skipped,
            newHashes = a.newHashes + b.newHashes,
            failed = a.failed + b.failed,
            updated = a.updated + b.updated,
            conflicts = a.conflicts + b.conflicts,
        ) },
    ) { part, ids ->
        val audit = SyncTrace("cmb")
        audit.attempt(part.size) { writeAtomic(db, part, rulesJson, nowMillis, ids, rows, audit) }
    }

    private suspend fun writeAtomic(
        db: AppDatabase,
        rows: List<NormalizedInputRow>,
        rulesJson: String,
        nowMillis: Long,
        insertedIds: MutableSet<Long>,
        page: List<NormalizedInputRow>,
        audit: SyncTrace,
    ): Outcome {
        if (rows.isEmpty()) return Outcome()
        val accounts = db.accountDao().getAll().toMutableList()
        val historicalCard = accounts.firstOrNull { it.accountKey == "NEU_CAMPUS" }
        val legacyCard = historicalCard?.takeIf { it.isEnabled }
        val enabledBankCards = accounts.filter(BankCardLookup::isEnabledBankCard)
        val touchedCards = mutableSetOf<Long>()
        val cmbBankCardIds: Set<Long> = BankCardLookup.allCmbIds(accounts)

        var inserted = 0
        var updated = 0
        var conflicts = 0
        var merged = 0
        var skipped = 0
        val newHashes = mutableSetOf<String>()

        UnifiedLedgerWriter.ingestBatch(db, rulesJson) {
            // 先旧后新、同一时刻先支出后入账：退款行要在原支出入库之后才配得上（收支页是倒序展示的）。
            for (row in rows) {
                fun decision(reason: String, id: Long? = null) {
                    audit.event("decision", "fingerprint" to row.dedupHash.take(20), "result" to reason, "tx" to id)
                }
                audit.event("input", "fingerprint" to row.dedupHash.take(20), "channel" to row.eventKind,
                    "occurredAt" to row.occurredAt, "cents" to row.amountCents, "credit" to row.isCredit,
                    "uncertain" to row.dateUncertain, "needsReview" to row.needsManualReview)
                if (row.amountCents <= 0L) {
                    decision("invalid_amount")
                    skipped++
                    continue
                }
                val dao = db.transactionDao()
                val resolved = BankCardLookup.resolveCmb(accounts, row.cardLast4)
                // 去重已经决定不再入账；只在能定位原单时独立补资料，不走 ingest 或余额变更。
                suspend fun finishDuplicate(
                    reason: String, target: TransactionEntity?, near: Boolean = false, previousBankName: String? = null,
                ) {
                    val match = target?.takeIf { row.fromQuery && it.accountId == resolved?.id && insertedIds.add(it.id) }
                    val changed = match != null && enrichQueryMatch(db, match, row, rulesJson, previousBankName)
                    if (match != null && !row.isCredit) {
                        WeChatCmbMatcher.rememberBank(db, match, row.dedupHash, row.channel)
                    }
                    if (changed) updated++
                    // 原单保留通知指纹。另存已核对的银行指纹，确保授权时间跨日补到或暂缺时仍指向它。
                    if (near && match != null && match.mergedRolesMask == CaptureRole.BANK_NOTIFY.bit &&
                        match.aaReceivableId == null && match.refundOfTxId == null &&
                        !match.dedupHash.startsWith("cmbq:") && row.dedupHash.startsWith("cmbq:") &&
                        (changed || row.occurredAt != row.bankTime ||
                            (match.occurredAt == row.bankTime && match.merchantRaw == row.merchantRaw))) {
                        dao.addReview(SyncReviewEntity(row.dedupHash, match.accountId, row.amountCents, row.occurredAt,
                            row.merchantRaw, row.isCredit, row.excludeFromBudget, match.id, resolved = true))
                    }
                    if (near || changed) merged++ else skipped++
                    decision(if (changed) reason + "_enriched" else reason, target?.id)
                }
                val known = dao.findByDedupHash(row.dedupHash)
                    ?: if (row.fromQuery) dao.findByCmbBill(row.dedupHash) else null
                if (known != null) {
                    finishDuplicate("known", known)
                    continue
                }
                val prior = dao.review(row.dedupHash)
                if (prior != null) {
                    // 旧版已合并后删除的流水也可恢复。只重新挂起，用户确认前不动余额。
                    if (row.eventKind == EVENT_QUERY && prior.resolved && prior.originTxId > 0 &&
                        prior.accountId in cmbBankCardIds && !CmbNotificationGuard.isNotice(prior) &&
                        !com.quietledger.app.feature.capture.WalletNotificationGuard.owns(row.dedupHash) &&
                        dao.reopenOrphanedReview(row.dedupHash, prior.accountId) == 1) {
                        decision("reopened_deleted_origin", prior.originTxId)
                        conflicts++
                        newHashes += row.dedupHash
                        continue
                    }
                    val original = if (row.fromQuery && prior.resolved && prior.originTxId > 0 &&
                        prior.accountId == resolved?.id && prior.amountCents == row.amountCents &&
                        prior.isCredit == row.isCredit) dao.findById(prior.originTxId) else null
                    finishDuplicate("existing_review", original, previousBankName = prior.merchantRaw)
                    continue
                }
                val parenLast4 = extractTransferLast4(row.merchantRaw)
                val peers = if (parenLast4 == null) emptyList() else enabledBankCards.filter { it.cardLast4 == parenLast4 }
                val peer = peers.singleOrNull()
                if (peers.size > 1 || (parenLast4 != null && parenLast4 == row.cardLast4)) {
                    decision("ambiguous_peer")
                    skipped++
                    continue
                }
                if (row.fromQuery && resolved == null) {
                    decision("card_disabled")
                    skipped++
                    continue
                }
                val primaryCard = when {
                    resolved != null -> resolved
                    // 未纳管副卡仅可作为明确跨卡互转的外部一端。
                    !row.cardLast4.isNullOrBlank() && peer != null &&
                        enabledBankCards.none { it.cardLast4 == row.cardLast4 } ->
                        resolveOrCreateExternalAccount(db, accounts, nowMillis)
                    else -> null
                }
                if (primaryCard == null || primaryCard.id == peer?.id) {
                    val duplicate = if (row.cardLast4.isNullOrBlank() && cmbBankCardIds.size > 1) {
                        findUnambiguousRescan(db, row, cmbBankCardIds, insertedIds)
                    } else null
                    decision(if (duplicate == null) "unresolved_card" else "rescan", duplicate?.id)
                    if (duplicate != null) {
                        insertedIds += duplicate.id
                        merged++
                    } else {
                        skipped++
                    }
                    continue
                }
                if (primaryCard.id in cmbBankCardIds) touchedCards += primaryCard.id

                // 最先拦截卡内理财形态转换（朝朝宝/招银理财等）：立刻 IGNORED 落库、保留原始 +/- 号与去重指纹、不动余额；
                // ±2 分钟内已存在同账户同金额同方向 IGNORED 理财行则跳过，且新写 IGNORED 占位行不累加 inserted 计数
                if (TransferRules.isMoneyFundMovement(row.merchantRaw)) {
                    val moneyFundType = if (row.isCredit) TxType.INCOME else TxType.EXPENSE
                    val candidateCards = if (row.cardLast4 == null) cmbBankCardIds else setOf(primaryCard.id)
                    val dupMoneyFund = db.transactionDao()
                        .findByAmountWithin(row.amountCents, row.occurredAt - MATCH_WINDOW_MS, row.occurredAt + MATCH_WINDOW_MS)
                        .any {
                            it.id !in insertedIds &&
                                it.accountId in candidateCards &&
                                it.type == moneyFundType &&
                                it.reviewStatus == ReviewStatus.IGNORED &&
                                TransferRules.isMoneyFundMovement(it.merchantRaw)
                        }
                    if (dupMoneyFund) {
                        decision("fund_duplicate")
                        newHashes += row.dedupHash
                        skipped++
                        continue
                    }
                    val sign = if (row.isCredit) "+" else "-"
                    val mfSignal = CaptureSignal(
                        source = CaptureSource.CMB_APP_NOTIF,
                        packageName = PackageWhitelist.CMB,
                        type = moneyFundType,
                        amountCents = row.amountCents,
                        effectiveAmountCents = 0L,
                        accountId = primaryCard.id,
                        targetAccountId = null,
                        merchantRaw = row.merchantRaw,
                        dedupHash = row.dedupHash,
                        occurredAt = row.occurredAt,
                        enrichmentState = EnrichmentState.ENRICHED,
                        fixedCategoryId = TRANSFER_CATEGORY,
                        fixedReviewStatus = ReviewStatus.IGNORED,
                        allowCrossSourceMerge = false,
                        applyBalanceDelta = false,
                        excludeFromBudget = true,
                        traceEventKind = row.eventKind,
                        traceSanitizedText = "招行收支明细 $sign${Money.format(row.amountCents)}元 ${row.merchantRaw}",
                    )
                    decision("fund_ignored")
                    when (val out = ingest(mfSignal)) {
                        is UnifiedLedgerWriter.ItemOutcome.Inserted -> {
                            insertedIds += out.entity.id
                            newHashes += row.dedupHash
                            skipped++
                        }
                        else -> skipped++
                    }
                    continue
                }

                val hasSymmetricPartner = parenLast4 != null && page.any { other ->
                    other !== row &&
                        other.amountCents == row.amountCents &&
                        other.isCredit != row.isCredit &&
                        abs(other.occurredAt - row.occurredAt) <= MATCH_WINDOW_MS &&
                        extractTransferLast4(other.merchantRaw) != null
                }
                val wechat = row.fromQuery && row.channel == Channel.WECHAT && !row.isCredit
                val baseType = when {
                    wechat && WeChatCmbMatcher.isCampusSale(row.merchantRaw) -> TxType.EXPENSE
                    !row.isCredit && legacyCard == null && CampusTransferRules.requiresLegacyAccount(row.merchantRaw) ->
                        TxType.EXPENSE
                    else -> TransferRules.classifyType(row.merchantRaw, row.isCredit)
                }
                val isSelfCardTransfer = parenLast4 != null &&
                    (peer != null || hasSymmetricPartner)
                val explicitRefund = row.isCredit && AccountRefundRules.isExplicitRefund(row.merchantRaw)
                val type = when {
                    explicitRefund -> TxType.INCOME
                    baseType == TxType.TRANSFER || isSelfCardTransfer -> TxType.TRANSFER
                    else -> baseType
                }

                val isOtherWalletRecharge = row.merchantRaw.contains("支付宝充值") ||
                    row.merchantRaw.contains("余额充值") ||
                    row.merchantRaw.contains("零钱充值")
                val campusTargetId = if (
                    !row.isCredit &&
                    type == TxType.TRANSFER &&
                    !isOtherWalletRecharge &&
                    CampusTransferRules.isRechargeMerchant(row.merchantRaw)
                ) {
                    legacyCard?.id
                } else {
                    null
                }

                // 对端未纳管时只记已知卡的资金变化。
                val (fromAccount, toAccount) = when {
                    type == TxType.TRANSFER && campusTargetId == null && parenLast4 != null -> {
                        val peerAccount = peer ?: resolveOrCreateExternalAccount(db, accounts, nowMillis)
                        if (!row.isCredit) {
                            primaryCard to peerAccount
                        } else {
                            peerAccount to primaryCard
                        }
                    }
                    type == TxType.TRANSFER && campusTargetId != null -> {
                        val dst = accounts.firstOrNull { it.id == campusTargetId }
                            ?: resolveOrCreateExternalAccount(db, accounts, nowMillis)
                        primaryCard to dst
                    }
                    type == TxType.TRANSFER -> {
                        val external = resolveOrCreateExternalAccount(db, accounts, nowMillis)
                        if (row.isCredit) external to primaryCard else primaryCard to external
                    }
                    else -> primaryCard to null
                }

                val targetAccountId = toAccount?.id
                audit.event("route", "fingerprint" to row.dedupHash.take(20), "type" to type.name,
                    "from" to fromAccount.id, "to" to targetAccountId, "refund" to explicitRefund,
                    "windowMs" to MATCH_WINDOW_MS, "matchedOnPage" to insertedIds.size)
                // 对称互转防重：若 ±2 分钟内已写入过同额跨卡转账，直接合并跳过，绝不重复扣加余额
                if (type == TxType.TRANSFER && campusTargetId == null && parenLast4 != null) {
                    if (hasExistingSymmetricTransfer(db, fromAccount, toAccount, row)) {
                        decision("symmetric_transfer")
                        merged++
                        continue
                    }
                }

                if (row.fromQuery) {
                    // 新指纹不同于旧明细和系统通知。已挂起退款、已入账退款均不能再加一次余额。
                    val single = page.count { it.cardLast4 == row.cardLast4 && it.amountCents == row.amountCents &&
                        it.isCredit == row.isCredit && it.bankTime / 60_000L == row.bankTime / 60_000L } == 1
                    val minute = row.occurredAt / 60_000L * 60_000L
                    val bankMinute = row.bankTime / 60_000L * 60_000L
                    val old = if (single) dao.bankReviewsAt(primaryCard.id, row.amountCents, row.isCredit,
                        minute, bankMinute + 59_999).filter {
                            !CmbNotificationGuard.isNotice(it) &&
                                !com.quietledger.app.feature.capture.WalletNotificationGuard.owns(it.dedupHash) &&
                                (it.occurredAt / 60_000L == minute / 60_000L ||
                                    it.occurredAt / 60_000L == bankMinute / 60_000L) &&
                                (!it.resolved || it.originTxId == 0L || dao.findById(it.originTxId) != null)
                        } else emptyList()
                    if (old.isNotEmpty()) {
                        val review = old.singleOrNull()
                        val original = when {
                            review == null -> null
                            review.resolved && review.originTxId > 0 -> dao.findById(review.originTxId)
                            // 忽略旧识别只禁止再次入账。独立核实的银行详情仍可补到唯一的原通知。
                            review.originTxId == 0L && type == TxType.EXPENSE ->
                                uniqueLegacyNotification(db, review, row, page, insertedIds)
                            else -> null
                        }
                        // 忽略项保留原来的零关联，避免日后删除原单时重新弹出。
                        if (review != null && !review.resolved && original != null) {
                            dao.resolveReview(review.dedupHash, original.id)
                        }
                        finishDuplicate("existing_bank_review", original, previousBankName = review?.merchantRaw)
                        continue
                    }
                    if (row.isCredit && single && dao.findByAmountWithin(row.amountCents,
                            row.occurredAt - MATCH_WINDOW_MS, row.occurredAt + MATCH_WINDOW_MS).any {
                            it.accountId == primaryCard.id && it.refundOfTxId != null && it.reviewStatus != ReviewStatus.IGNORED
                        }) {
                        decision("linked_refund")
                        merged++
                        continue
                    }
                }
                val effectiveExcludeBudget = row.excludeFromBudget && type == TxType.EXPENSE
                val isExternalTransfer = (!row.isCredit && toAccount?.accountKey == EXTERNAL_TRANSFER_KEY) ||
                    (row.isCredit && fromAccount.accountKey == EXTERNAL_TRANSFER_KEY)
                val sameAccountDup = findSameAccountNearDuplicate(
                    db = db,
                    cmbAccountId = fromAccount.id,
                    primaryCardId = primaryCard.id,
                    cmbBankCardIds = cmbBankCardIds,
                    targetAccountId = targetAccountId,
                    type = type,
                    row = row,
                    insertedIds = insertedIds,
                    isExternalTransfer = isExternalTransfer,
                    historicalCardId = historicalCard?.id,
                )
                // 推测日期恰好撞上已入账的另一笔时，不能自动改名或更新预算。
                if (sameAccountDup != null && !row.dateUncertain) {
                    if (row.fromQuery && type != TxType.TRANSFER && sameAccountDup.type == type) {
                        val unique = page.none { other ->
                            other !== row && other.cardLast4 == row.cardLast4 && other.isCredit == row.isCredit &&
                                other.amountCents == row.amountCents &&
                                abs(other.occurredAt - sameAccountDup.occurredAt) <= MATCH_WINDOW_MS
                        } && dao.findByAmountWithin(row.amountCents, row.occurredAt - MATCH_WINDOW_MS,
                            row.occurredAt + MATCH_WINDOW_MS).none {
                            it.id != sameAccountDup.id && it.accountId == primaryCard.id && it.type == type &&
                                it.reviewStatus != ReviewStatus.IGNORED
                        }
                        if (unique) {
                            finishDuplicate("same_account", sameAccountDup, near = true)
                        } else {
                            insertedIds += sameAccountDup.id
                            decision("ambiguous_same_account", sameAccountDup.id)
                            merged++
                        }
                        continue
                    }
                    decision("same_account", sameAccountDup.id)
                    upgradeSameAccountIfNeeded(
                        db = db,
                        target = sameAccountDup,
                        incomingFromAccountId = fromAccount.id,
                        incomingTargetAccountId = targetAccountId,
                        incomingType = type,
                        row = row,
                        effectiveExcludeBudget = effectiveExcludeBudget,
                        rulesJson = rulesJson,
                    )
                    if (type == TxType.TRANSFER) {
                        conflicts += flagNearbyDebits(db, sameAccountDup, fromAccount.id, insertedIds)
                    }
                    insertedIds += sameAccountDup.id
                    if (markMerchantUpdate(db, sameAccountDup)) updated++
                    merged++
                    continue
                }

                // 招行后到：在通用跨渠道判断之前核对微信原单，一张银行回执只能认领一次。
                if (row.fromQuery && !row.isCredit && (row.channel == Channel.WECHAT || row.channel == Channel.TENPAY) &&
                    (type == TxType.EXPENSE || campusTargetId != null)) {
                    val review = SyncReviewEntity(row.dedupHash, primaryCard.id, row.amountCents, row.occurredAt,
                        row.merchantRaw, false, row.excludeFromBudget, 0L, fundingHint = WeChatCmbMatcher.CARD_REVIEW)
                    val unique = page.none { other ->
                        other !== row && !other.isCredit && (other.channel == Channel.WECHAT || other.channel == Channel.TENPAY) &&
                            other.amountCents == row.amountCents && other.occurredAt / 60_000L == row.occurredAt / 60_000L &&
                            WeChatCmbMatcher.sameShop(row.merchantRaw, other.merchantRaw)
                    }
                    val link = WeChatCmbMatcher.incomingCard(db, review, row.channel, unique, campusTargetId)
                    if (link != null) {
                        if (link > 0L) {
                            insertedIds += link
                            merged++
                            updated++
                            decision("wechat_linked", link)
                        } else {
                            conflicts++
                            decision("wechat_review")
                        }
                        newHashes += row.dedupHash
                        continue
                    }
                }

                // 同一页有第二条同额明细时，若通知已挂起，不再从交易查询创建第三条。
                if (!explicitRefund && insertedIds.isNotEmpty() && db.transactionDao().reviews().any {
                        CmbNotificationGuard.isNotice(it) && it.accountId == primaryCard.id &&
                            it.amountCents == row.amountCents && it.isCredit == row.isCredit &&
                            abs(it.occurredAt - row.occurredAt) < 60_000L &&
                            CmbNotificationGuard.matches(db, it).any { original -> original.id in insertedIds }
                    }) {
                    decision("notification_conflict")
                    conflicts++
                    continue
                }

                // 查重只产生核对建议，不自动合并。两张卡展示的同一次互转只挂一条。
                if (row.eventKind == EVENT_QUERY) {
                    if (type == TxType.TRANSFER && peer != null && db.transactionDao().reviews().any {
                            it.accountId == peer.id && it.isCredit != row.isCredit &&
                                it.amountCents == row.amountCents && it.occurredAt == row.occurredAt &&
                                extractTransferLast4(it.merchantRaw) == primaryCard.cardLast4
                        }) {
                        // 记住对侧的单独指纹。主记录合并或忽略后，下一次扫描也不能再挂出另一侧。
                        db.transactionDao().addReview(SyncReviewEntity(row.dedupHash, primaryCard.id,
                            row.amountCents, row.occurredAt, row.merchantRaw, row.isCredit,
                            row.excludeFromBudget, 0L, resolved = true))
                        newHashes += row.dedupHash
                        decision("held_peer")
                        skipped++
                        continue
                    }
                    val review = SyncReviewEntity(row.dedupHash, primaryCard.id, row.amountCents, row.occurredAt,
                        row.merchantRaw, row.isCredit, row.excludeFromBudget, 0L)
                    val delayed = if (row.fromQuery) delayedNotification(db, primaryCard.id, row, insertedIds) else null
                    val candidates = if (delayed != null) listOf(delayed)
                        else adjacentMatches(db, review, includeSameDay = row.dateUncertain)
                    audit.event("adjacent", "fingerprint" to row.dedupHash.take(20),
                        "candidates" to candidates.joinToString(",") { it.id.toString() })
                    if (candidates.isNotEmpty() || row.dateUncertain) {
                        val original = candidates.singleOrNull()?.id ?: 0L
                        decision("hold_for_review", original)
                        if (db.transactionDao().addReview(review.copy(originTxId = original)) != -1L) conflicts++
                        newHashes += row.dedupHash
                        continue
                    }
                }

                // 通知先到记为 EXPENSE/INCOME、银行流水后到识别为 TRANSFER：原地升级，避免双记和二次扣加余额
                if (type == TxType.TRANSFER) {
                    val upgraded = tryUpgradeNotificationToTransferInTx(
                        db = db,
                        fromAccountId = fromAccount.id,
                        targetAccountId = targetAccountId,
                        row = row,
                        insertedIds = insertedIds,
                        nowMillis = nowMillis,
                    )
                    if (upgraded != null) {
                        decision("transfer_upgrade", upgraded.id)
                        conflicts += flagNearbyDebits(db, upgraded, fromAccount.id, insertedIds)
                        insertedIds += upgraded.id
                        merged++
                        continue
                    }
                }

                if ((row.channel == Channel.UNKNOWN || row.channel == Channel.ALIPAY) &&
                    (type == TxType.EXPENSE || (type == TxType.TRANSFER && campusTargetId != null))) {
                    val migrated = AlipayCmbCrossMerger.tryMergeCmbIncomingInTx(
                        db = db,
                        cmbAccountId = fromAccount.id,
                        amountCents = row.amountCents,
                        occurredAt = row.occurredAt,
                        incomingMerchant = row.merchantRaw,
                        incomingType = type,
                        incomingTargetAccountId = targetAccountId,
                        incomingRoleBit = CaptureRole.BANK_NOTIFY.bit,
                        rulesJson = rulesJson,
                        nowMillis = nowMillis,
                    )
                    if (migrated != null) {
                        decision("cross_source", migrated.id)
                        if (effectiveExcludeBudget && !migrated.excludeFromBudget) {
                            db.transactionDao().updateExcludeFromBudget(migrated.id, true)
                        }
                        insertedIds += migrated.id
                        if (type == TxType.EXPENSE) {
                            applyBudgetDefault(db, migrated)
                            db.transactionDao().markSync(migrated.id, "MERCHANT", "支付宝流水")
                            updated++
                        }
                        merged++
                        continue
                    }
                }

                // 银行交易类型明示退款时不可当普通收入入账。
                // 同卡、之前有金额完全相等且商户名共享核心片段的支出 → 按退款冲销原支出（余额照样加回，只加一次）。
                if (type == TxType.INCOME && (explicitRefund || looksLikeRefundOfEarlierExpense(db, fromAccount.id, row))) {
                    val refund = AccountRefundLedger.recordInTx(
                        db,
                        AccountRefundLedger.Request(
                            accountId = fromAccount.id, amountCents = row.amountCents, occurredAt = row.occurredAt,
                            title = row.merchantRaw, merchantHint = row.merchantRaw, dedupHash = row.dedupHash,
                            captureSource = CaptureSource.CMB_APP_NOTIF, packageName = PackageWhitelist.CMB,
                            reportUnmatched = false,
                            requireBillEvidence = explicitRefund,
                        ),
                    )
                    when (refund) {
                        is AccountRefundLedger.Result.Linked, is AccountRefundLedger.Result.NeedsReview -> {
                            val id = (refund as? AccountRefundLedger.Result.Linked)?.refundTxId
                                ?: (refund as AccountRefundLedger.Result.NeedsReview).refundTxId
                            decision("refund", id)
                            insertedIds += id
                            newHashes += row.dedupHash
                            inserted++
                            continue
                        }
                        // 招行通知 / 京东金融已冲过这笔退款：不再记一笔收入。
                        is AccountRefundLedger.Result.Duplicate -> {
                            decision("refund_duplicate")
                            newHashes += row.dedupHash
                            merged++
                            continue
                        }
                        // 明示退款未配对时保留实际到账，进入收件箱，确认前不计净收入。
                        is AccountRefundLedger.Result.Unmatched -> Unit
                    }
                }

                val sign = if (row.isCredit) "+" else "-"
                val signal = CaptureSignal(
                    source = CaptureSource.CMB_APP_NOTIF,
                    packageName = PackageWhitelist.CMB,
                    type = type,
                    amountCents = row.amountCents,
                    effectiveAmountCents = if (type == TxType.TRANSFER) 0L else row.amountCents,
                    accountId = fromAccount.id,
                    targetAccountId = targetAccountId,
                    merchantRaw = row.merchantRaw,
                    dedupHash = row.dedupHash,
                    occurredAt = row.occurredAt,
                    enrichmentState = EnrichmentState.ENRICHED,
                    fixedCategoryId = if (type == TxType.TRANSFER) TRANSFER_CATEGORY else null,
                    fixedReviewStatus = if (row.needsManualReview || explicitRefund) ReviewStatus.PENDING else null,
                    applyBalanceDelta = true,
                    excludeFromBudget = effectiveExcludeBudget,
                    traceEventKind = row.eventKind,
                    traceSanitizedText = "招行收支明细 $sign${Money.format(row.amountCents)}元 ${row.merchantRaw}",
                )
                audit.event("no_match", "fingerprint" to row.dedupHash.take(20),
                    "adjacentChecked" to (row.eventKind == EVENT_QUERY))
                when (val out = ingest(signal)) {
                    is UnifiedLedgerWriter.ItemOutcome.Inserted -> {
                        decision("insert", out.entity.id)
                        if (row.fromQuery && !row.isCredit) {
                            WeChatCmbMatcher.rememberBank(db, out.entity, row.dedupHash, row.channel)
                        }
                        if (explicitRefund) db.transactionDao().updateExcludeFromStats(out.entity.id, true)
                        db.transactionDao().markSync(out.entity.id, if (row.dateUncertain) "DATE" else "NEW")
                        insertedIds += out.entity.id
                        newHashes += row.dedupHash
                        inserted++
                    }
                    is UnifiedLedgerWriter.ItemOutcome.Merged -> {
                        decision("merged", out.targetId)
                        merged++
                    }
                    else -> {
                        decision("skipped")
                        skipped++
                    }
                }
            }
            touchedCards.forEach { db.accountDao().touchUpdatedAt(it, nowMillis) }
        }
        return Outcome(inserted = inserted, merged = merged, skipped = skipped, newHashes = newHashes,
            updated = updated, conflicts = conflicts)
    }

    // 旧版明细先被挂起、扣款通知数小时后才到。只有银行详情核实了旧行的商户和入账分钟，
    // 且银行、账本两侧都只有这一笔时，才把无归属的旧行关联到原通知；不能按金额就近猜测。
    private suspend fun uniqueLegacyNotification(
        db: AppDatabase, review: SyncReviewEntity, row: NormalizedInputRow,
        page: List<NormalizedInputRow>, used: Set<Long>,
    ): TransactionEntity? {
        if (row.isCredit || row.needsManualReview || row.dateUncertain || row.cardLast4.isNullOrBlank() ||
            review.dedupHash.startsWith("cmbq:") || review.occurredAt / 60_000 != row.bankTime / 60_000 ||
            isClipped(row.merchantRaw) || incompleteMerchant(row.merchantRaw)) return null
        val old = review.merchantRaw.trim()
        if (old != row.merchantRaw && !completesBankName(old, row.merchantRaw)) return null
        val day = LedgerZone.localDateOf(row.bankTime)
        if (page.any { it !== row && it.cardLast4 == row.cardLast4 && it.amountCents == row.amountCents &&
                !it.isCredit && LedgerZone.localDateOf(it.bankTime) == day }) return null
        val start = day.atStartOfDay(LedgerZone.current).toInstant().toEpochMilli()
        val end = day.plusDays(1).atStartOfDay(LedgerZone.current).toInstant().toEpochMilli() - 1
        val dao = db.transactionDao()
        if (dao.bankReviewsAt(review.accountId, row.amountCents, false, start, end).size != 1) return null
        val original = dao.findByAmountWithin(row.amountCents, start, end).singleOrNull {
            it.accountId == review.accountId && it.type != TxType.INCOME && it.reviewStatus != ReviewStatus.IGNORED
        } ?: return null
        // 只点确认或切换预算不会改分类层级。仅允许无分类和时段猜测，手选分类、改名和改时不动。
        if (original.reviewStatus == ReviewStatus.USER_CONFIRMED &&
            original.classifyTier != ClassifyTier.UNCLASSIFIED && original.classifyTier != ClassifyTier.TIER3_HEURISTIC) return null
        if (original.id in used || original.type != TxType.EXPENSE || original.mergedRolesMask != CaptureRole.BANK_NOTIFY.bit ||
            original.enrichmentState != EnrichmentState.RAW || original.dedupHash.startsWith("cmbq:") ||
            original.occurredAt != original.createdAt ||
            original.aaReceivableId != null || original.refundOfTxId != null ||
            !incompleteMerchant(original.merchantRaw) || !incompleteMerchant(original.itemTitle)) return null
        // 跨日只接受带真实授权时间的境外扣款，且授权附近不能已经存在另一笔原单。
        if (abs(original.occurredAt - row.bankTime) > MATCH_WINDOW_MS &&
            (row.occurredAt >= row.bankTime || original.occurredAt < row.bankTime)) return null
        if (dao.findByAmountWithin(row.amountCents, row.occurredAt - MATCH_WINDOW_MS,
                row.occurredAt + MATCH_WINDOW_MS).any { it.id != original.id && it.accountId == review.accountId &&
                it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED }) return null
        return original
    }

    private fun completesBankName(old: String, full: String): Boolean {
        if (!isClipped(old) || isClipped(full)) return false
        val prefix = old.trimEnd('…', '.')
        return prefix.substringAfterLast('，').substringAfterLast(',').trim().length >= 4 && full.startsWith(prefix)
    }

    private fun incompleteMerchant(value: String) = AlipayCmbCrossMerger.isPlaceholderMerchant(value) ||
        value.trim() in setOf("银行卡消费", "银行卡入账", "待分类", "境外线上消费", "境外POS消费")

    // 对已判重的普通收支只写资料。保留原交易 ID、通知指纹、实扣金额和账户，不重放记账操作。
    private suspend fun enrichQueryMatch(
        db: AppDatabase, target: TransactionEntity, row: NormalizedInputRow, rulesJson: String,
        previousBankName: String?,
    ): Boolean {
        if (row.dateUncertain || target.amountCents != row.amountCents || target.reviewStatus == ReviewStatus.IGNORED ||
            target.type != (if (row.isCredit) TxType.INCOME else TxType.EXPENSE) ||
            target.refundOfTxId != null || target.aaReceivableId != null ||
            (row.isCredit && AccountRefundRules.isExplicitRefund(row.merchantRaw)) ||
            extractTransferLast4(row.merchantRaw) != null ||
            TransferRules.isMoneyFundMovement(row.merchantRaw)) return false
        val dao = db.transactionDao()
        val at = queryTime(target, row)
        if (at != target.occurredAt) dao.updateOccurredAt(target.id, at)
        enrichMerchant(db, target, row, rulesJson, at, previousBankName = previousBankName)
        val after = dao.findById(target.id) ?: return false
        if (target == after) return false
        // 手写标题未变时只补后台原文，不能给收件箱制造“原名称 → 同名”的更新提示。
        if (target.itemTitle != after.itemTitle && (target.syncKind.isBlank() || target.syncKind == "MERCHANT")) {
            markMerchantUpdate(db, target, after)
        }
        return true
    }

    private fun queryTime(tx: TransactionEntity, row: NormalizedInputRow): Long {
        val current = tx.occurredAt
        if (current == row.occurredAt) return current
        // 真正的通知时间或仅精确到分钟的银行入账时间可升级。不能用次日扣款覆盖此前的授权时间。
        val originalNotice = tx.mergedRolesMask == CaptureRole.BANK_NOTIFY.bit &&
            current == tx.createdAt && !tx.dedupHash.startsWith("cmbq:")
        // 只点过确认的通知仍可升级。时间已经脱离原始通知，或用户手选过分类时保留用户的记录。
        if (tx.reviewStatus == ReviewStatus.USER_CONFIRMED &&
            (!originalNotice || tx.classifyTier == ClassifyTier.TIER1_MEMORY)) return current
        val postedMinute = current / 60_000 == row.bankTime / 60_000
        val authorized = row.occurredAt < row.bankTime
        if (authorized && (postedMinute || (originalNotice &&
                LedgerZone.localDateOf(current) == LedgerZone.localDateOf(row.bankTime)))) return row.occurredAt
        if (originalNotice && abs(current - row.occurredAt) <= MATCH_WINDOW_MS) return row.occurredAt
        if (postedMinute && current % 60_000 == 0L && row.occurredAt > current) return row.occurredAt
        val midnight = Instant.ofEpochMilli(current).atZone(LedgerZone.current).toLocalTime() == LocalTime.MIDNIGHT
        return if (midnight && LedgerZone.localDateOf(current) == LedgerZone.localDateOf(row.occurredAt))
            row.occurredAt else current
    }

    // 跨日授权和延迟推送可能相差数小时。只挂起核对，不能自动改写已入账时间或再扣一次。
    private suspend fun delayedNotification(
        db: AppDatabase, accountId: Long, row: NormalizedInputRow, used: Set<Long>,
    ): TransactionEntity? {
        val day = LedgerZone.localDateOf(row.bankTime)
        val first = day.atStartOfDay(LedgerZone.current).toInstant().toEpochMilli()
        val end = day.plusDays(1).atStartOfDay(LedgerZone.current).toInstant().toEpochMilli()
        return db.transactionDao().findByAmountWithin(row.amountCents, first, end - 1)
            .filter { tx ->
                tx.id !in used && tx.accountId == accountId && tx.reviewStatus != ReviewStatus.IGNORED &&
                    tx.type == (if (row.isCredit) TxType.INCOME else TxType.EXPENSE) &&
                    ((row.bankTime != row.occurredAt && abs(tx.occurredAt - row.bankTime) <= MATCH_WINDOW_MS) ||
                        (abs(tx.occurredAt - row.occurredAt) > MATCH_WINDOW_MS &&
                            AlipayCmbCrossMerger.isPlaceholderMerchant(tx.merchantRaw) &&
                            tx.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit != 0))
            }.minByOrNull { abs(it.occurredAt - row.bankTime) }
    }

    // 无法定位具体卡时只认同商户、同方向的唯一重扫记录，不迁移账户或更新余额。
    private suspend fun findUnambiguousRescan(
        db: AppDatabase, row: NormalizedInputRow, cardIds: Set<Long>, used: Set<Long>,
    ): TransactionEntity? = db.transactionDao()
        .findByAmountWithin(row.amountCents, row.occurredAt - MATCH_WINDOW_MS, row.occurredAt + MATCH_WINDOW_MS)
        .singleOrNull { tx ->
            tx.id !in used && tx.merchantRaw == row.merchantRaw && tx.reviewStatus != ReviewStatus.IGNORED &&
                tx.refundOfTxId == null && when (tx.type) {
                    TxType.EXPENSE -> !row.isCredit && tx.accountId in cardIds
                    TxType.INCOME -> row.isCredit && tx.accountId in cardIds
                    TxType.TRANSFER -> if (row.isCredit) tx.targetAccountId in cardIds else tx.accountId in cardIds
                }
        }

    /** 退款佐证：同账户、30 天内、发生在这笔入账之前、金额完全相等、商户名共享 ≥4 字核心片段的未忽略支出。 */
    private suspend fun looksLikeRefundOfEarlierExpense(db: AppDatabase, accountId: Long, row: NormalizedInputRow): Boolean =
        db.transactionDao().findByAmountWithin(
            row.amountCents,
            row.occurredAt - TimeWindows.refundWindowMs(),
            row.occurredAt + RefundRules.DIRECTION_TOLERANCE_MS,
        ).any {
            it.accountId == accountId && it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED &&
                (AccountRefundRules.sharesMerchantCore(it.merchantRaw, row.merchantRaw) ||
                    AccountRefundRules.sharesMerchantCore(it.itemTitle, row.merchantRaw))
        }

    private suspend fun hasExistingSymmetricTransfer(
        db: AppDatabase,
        fromAccount: AccountEntity,
        toAccount: AccountEntity?,
        row: NormalizedInputRow,
    ): Boolean {
        val candidates = db.transactionDao()
            .findByAmountWithin(row.amountCents, row.occurredAt - MATCH_WINDOW_MS, row.occurredAt + MATCH_WINDOW_MS)
            .filter { it.type == TxType.TRANSFER && it.refundOfTxId == null && it.reviewStatus != ReviewStatus.IGNORED }
        if (candidates.isEmpty()) return false
        return candidates.any { tx ->
            (tx.accountId == fromAccount.id && tx.targetAccountId == toAccount?.id) ||
                (row.isCredit && fromAccount.accountKey != EXTERNAL_TRANSFER_KEY && tx.accountId == fromAccount.id) ||
                (!row.isCredit && toAccount != null && toAccount.accountKey != EXTERNAL_TRANSFER_KEY && tx.targetAccountId == toAccount.id)
        }
    }

    private suspend fun resolveOrCreateExternalAccount(
        db: AppDatabase,
        accounts: MutableList<AccountEntity>,
        nowMillis: Long,
    ): AccountEntity {
        accounts.firstOrNull { it.accountKey == EXTERNAL_TRANSFER_KEY }?.let { return it }
        db.accountDao().findByAccountKey(EXTERNAL_TRANSFER_KEY)?.let {
            accounts += it
            return it
        }
        val entity = AccountEntity(
            name = "外部转入/转出",
            type = AccountType.BANK_CARD,
            kind = AccountKind.LIABILITY,
            accountKey = EXTERNAL_TRANSFER_KEY,
            bankName = "外部账户",
            balanceCents = null,
            isIncludedInNetWorth = false,
            isEnabled = false,
            updatedAt = nowMillis,
        )
        val id = db.accountDao().upsertAccount(entity)
        return entity.copy(id = id).also { accounts += it }
    }

    // 旧版已扣过余额的空商户通知只能提示核对，不能当作“暂未入账”的新候选再插入一次。
    private suspend fun flagNearbyDebits(
        db: AppDatabase, transfer: TransactionEntity, card: Long, used: Set<Long>,
    ): Int {
        if (transfer.type != TxType.TRANSFER || transfer.accountId != card) return 0
        val at = transfer.occurredAt
        val window = CmbNotificationGuard.WINDOW_MS
        val dao = db.transactionDao()
        val others = dao.findByAmountWithin(transfer.amountCents, at - window, at + window).filter {
            it.id !in used && it.accountId == card && it.type == TxType.EXPENSE &&
                it.reviewStatus == ReviewStatus.PENDING && it.syncKind.isEmpty() &&
                it.merchantRaw.isBlank() && it.enrichmentState == EnrichmentState.RAW &&
                it.mergedRolesMask == CaptureRole.BANK_NOTIFY.bit && it.aaReceivableId == null
        }
        for (other in others) dao.markSync(other.id, "NEAR_TRANSFER", transfer.itemTitle.ifBlank { "转账" })
        return others.size
    }

    private suspend fun tryUpgradeNotificationToTransferInTx(
        db: AppDatabase,
        fromAccountId: Long,
        targetAccountId: Long?,
        row: NormalizedInputRow,
        insertedIds: Set<Long>,
        nowMillis: Long,
    ): TransactionEntity? {
        val existingAccountId = if (!row.isCredit) fromAccountId else (targetAccountId ?: return null)
        val existingType = if (!row.isCredit) TxType.EXPENSE else TxType.INCOME
        val candidates = db.transactionDao()
            .findByAmountWithin(row.amountCents, row.occurredAt - MATCH_WINDOW_MS, row.occurredAt + MATCH_WINDOW_MS)
            .filter {
                it.id !in insertedIds &&
                    it.accountId == existingAccountId &&
                    it.type == existingType &&
                    it.refundOfTxId == null &&
                    it.reviewStatus != ReviewStatus.IGNORED &&
                    it.reviewStatus != ReviewStatus.USER_CONFIRMED
            }
        val existing = candidates.minWithOrNull(
            compareBy<TransactionEntity>(
                { if (AlipayCmbCrossMerger.isPlaceholderMerchant(it.merchantRaw)) 0 else 1 },
                { if (it.enrichmentState == EnrichmentState.RAW) 0 else 1 },
                { abs(it.occurredAt - row.occurredAt) },
                { it.id },
            ),
        ) ?: return null

        val cleanIncoming = row.merchantRaw.trim()
        val bestMerchant = when {
            !AlipayCmbCrossMerger.isPlaceholderMerchant(cleanIncoming) -> cleanIncoming
            !AlipayCmbCrossMerger.isPlaceholderMerchant(existing.merchantRaw) -> existing.merchantRaw.trim()
            else -> cleanIncoming.ifBlank { existing.merchantRaw }
        }
        val bestNorm = MerchantNormalizer.normalize(bestMerchant)
        val bestTitle = bestMerchant.ifBlank { existing.itemTitle }
        val mergedRoles = existing.mergedRolesMask or CaptureRole.BANK_NOTIFY.bit
        val newStatus = when {
            existing.reviewStatus == ReviewStatus.USER_CONFIRMED -> ReviewStatus.USER_CONFIRMED
            row.needsManualReview -> ReviewStatus.PENDING
            else -> existing.reviewStatus
        }

        db.transactionDao().updateCrossSourceMerge(
            id = existing.id,
            type = TxType.TRANSFER,
            effectiveAmountCents = 0L,
            accountId = fromAccountId,
            targetAccountId = targetAccountId,
            merchantRaw = bestMerchant,
            merchantNormalized = bestNorm,
            itemTitle = bestTitle,
            orderId = existing.orderId,
            enrichmentState = EnrichmentState.ENRICHED,
            mergedRolesMask = mergedRoles,
        )
        db.transactionDao().updateClassification(
            id = existing.id,
            categoryId = TRANSFER_CATEGORY,
            tier = existing.classifyTier,
            status = newStatus,
            isFirstSeen = existing.isFirstSeen,
        )
        if (existing.excludeFromBudget) {
            db.transactionDao().updateExcludeFromBudget(existing.id, false)
        }

        if (existing.balanceApplied) {
            if (!row.isCredit) {
                if (targetAccountId != null) {
                    db.accountDao().applyBalanceDelta(targetAccountId, row.amountCents, nowMillis)
                }
            } else {
                db.accountDao().applyBalanceDelta(fromAccountId, -row.amountCents, nowMillis)
            }
        }
        return db.transactionDao().findById(existing.id)
    }

    // 旧充值即使停用了账户也不能重扣。其他钱包的转账仅凭同卡、同额、同时间不能抵掉学校消费。
    private fun matchesSchoolTransfer(existing: TransactionEntity, merchant: String, historicalCardId: Long?): Boolean {
        if (historicalCardId != null && existing.targetAccountId == historicalCardId) return true
        val previous = MerchantNormalizer.normalize(existing.merchantRaw)
        return previous.isNotBlank() && previous == MerchantNormalizer.normalize(merchant)
    }

    private suspend fun findSameAccountNearDuplicate(
        db: AppDatabase,
        cmbAccountId: Long,
        primaryCardId: Long,
        cmbBankCardIds: Set<Long>,
        targetAccountId: Long?,
        type: TxType,
        row: NormalizedInputRow,
        insertedIds: Set<Long>,
        isExternalTransfer: Boolean,
        historicalCardId: Long?,
    ): TransactionEntity? {
        val schoolExpense = type == TxType.EXPENSE && CampusTransferRules.requiresLegacyAccount(row.merchantRaw)
        val nearWindowHit = db.transactionDao()
            .findByAmountWithin(row.amountCents, row.occurredAt - MATCH_WINDOW_MS, row.occurredAt + MATCH_WINDOW_MS)
            .filter {
                if (schoolExpense && it.type == TxType.TRANSFER &&
                    !matchesSchoolTransfer(it, row.merchantRaw, historicalCardId)) return@filter false
                val accountAndTypeMatch = when (type) {
                    TxType.EXPENSE, TxType.INCOME -> {
                        if (row.cardLast4 == null) {
                            cmbBankCardIds.any { cardId -> matchesDirectionalWalletTx(it, cardId, type) }
                        } else {
                            matchesDirectionalWalletTx(it, primaryCardId, type)
                        }
                    }
                    TxType.TRANSFER -> when (it.type) {
                        TxType.TRANSFER -> when {
                            row.cardLast4 == null ->
                                it.accountId == cmbAccountId ||
                                    it.accountId in cmbBankCardIds ||
                                    (it.targetAccountId != null && it.targetAccountId in cmbBankCardIds)
                            !row.isCredit ->
                                it.accountId == cmbAccountId &&
                                    (it.targetAccountId == targetAccountId ||
                                        (it.reviewStatus == ReviewStatus.USER_CONFIRMED && isExternalTransfer))
                            else ->
                                it.targetAccountId == primaryCardId &&
                                    (it.accountId == cmbAccountId ||
                                        (it.reviewStatus == ReviewStatus.USER_CONFIRMED && isExternalTransfer))
                        }
                        TxType.EXPENSE -> !row.isCredit &&
                            it.reviewStatus == ReviewStatus.USER_CONFIRMED &&
                            (if (row.cardLast4 == null) it.accountId in cmbBankCardIds else it.accountId == primaryCardId)
                        TxType.INCOME -> row.isCredit &&
                            it.reviewStatus == ReviewStatus.USER_CONFIRMED &&
                            (if (row.cardLast4 == null) it.accountId in cmbBankCardIds else it.accountId == primaryCardId)
                    }
                }
                it.id !in insertedIds &&
                    accountAndTypeMatch &&
                    (!row.fromQuery || it.cmbBillKey == null || it.cmbBillKey == row.dedupHash) &&
                    it.refundOfTxId == null &&
                    it.reviewStatus != ReviewStatus.IGNORED
            }
            .minWithOrNull(
                compareBy<TransactionEntity>(
                    { if (it.type == type) 0 else 1 },
                    { if (it.enrichmentState == EnrichmentState.RAW) 0 else 1 },
                    { if (AlipayCmbCrossMerger.isPlaceholderMerchant(it.merchantRaw)) 0 else 1 },
                    { abs(it.occurredAt - row.occurredAt) },
                    { it.id },
                ),
            )
        if (nearWindowHit != null) return nearWindowHit

        val zone = LedgerZone.current
        val rowDate = Instant.ofEpochMilli(row.occurredAt).atZone(zone).toLocalDate()
        val dayStart = rowDate.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEnd = rowDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
        val incomingNorm = MerchantNormalizer.normalize(row.merchantRaw)
        return db.transactionDao()
            .findByAmountWithin(row.amountCents, dayStart, dayEnd)
            .filter {
                val sameTypeMatch = it.accountId == cmbAccountId &&
                    (type != TxType.TRANSFER || it.targetAccountId == targetAccountId) &&
                    it.type == type
                val crossTypeCsvMatch = if (type == TxType.TRANSFER) {
                    if (row.isCredit) {
                        targetAccountId == primaryCardId &&
                            it.accountId == primaryCardId &&
                            it.type == TxType.INCOME
                    } else {
                        cmbAccountId == primaryCardId &&
                            it.accountId == primaryCardId &&
                            it.type == TxType.EXPENSE
                    }
                } else {
                    false
                }
                it.id !in insertedIds &&
                    (sameTypeMatch || crossTypeCsvMatch) &&
                    it.refundOfTxId == null &&
                    it.reviewStatus != ReviewStatus.IGNORED &&
                    it.occurredAt == dayStart &&
                    isCsvImportedRow(db, it)
            }
            .minWithOrNull(
                compareBy<TransactionEntity>(
                    { if (it.type == type) 0 else 1 },
                    {
                        val candNorm = MerchantNormalizer.normalize(it.merchantRaw)
                        when {
                            candNorm.isNotEmpty() && candNorm == incomingNorm -> 0
                            candNorm.isNotEmpty() && incomingNorm.isNotEmpty() &&
                                (candNorm.contains(incomingNorm) || incomingNorm.contains(candNorm)) -> 1
                            AlipayCmbCrossMerger.isPlaceholderMerchant(it.merchantRaw) -> 2
                            else -> 3
                        }
                    },
                    { it.id },
                ),
            )
    }

    private suspend fun isCsvImportedRow(db: AppDatabase, tx: TransactionEntity): Boolean {
        if (db.rawCaptureEventDao().countForTxAndPackage(tx.id, "csv.import") > 0) {
            return true
        }
        val hasCmbScanTrace = db.rawCaptureEventDao().countForTxAndKinds(
            tx.id,
            listOf(EVENT_BILL_SCAN, LEGACY_SCAN, EVENT_QUERY),
        ) > 0
        if (hasCmbScanTrace) return false
        return tx.dedupHash == DedupHash.txHash(tx.occurredAt, tx.amountCents, tx.merchantRaw)
    }

    // 只有旧标题与同卡、同方向的记忆完全一致，且银行文字确为其截断前缀，才恢复该商户。
    private suspend fun rememberedBeforeTruncation(
        db: AppDatabase, old: TransactionEntity, incoming: String,
    ): String? {
        if (old.syncKind != "MERCHANT" || old.syncPrevious.isBlank() ||
            old.reviewStatus == ReviewStatus.USER_CONFIRMED || !isClipped(old.merchantRaw)) return null
        val prefix = old.merchantRaw.removePrefix("消费-").trimEnd('…', '.')
        val label = incoming.trimEnd('…', '.')
        if (prefix.length < 6 || label.length < 6) return null
        return db.ledgerExtrasDao().getAllMerchantMemories().singleOrNull { memory ->
            val sample = memory.rawSample.trimEnd('…', '.')
            memory.accountId == old.accountId && memory.txType == old.type.name && sample.length >= 6 &&
                old.syncPrevious == memory.displayAlias.ifBlank { memory.rawSample } &&
                (sample.startsWith(prefix) || (isClipped(memory.rawSample) && prefix.startsWith(sample))) &&
                (sample.startsWith(label) || (isClipped(memory.rawSample) && label.startsWith(sample)))
        }?.rawSample
    }

    private fun isClipped(name: String) = name.endsWith("…") || name.endsWith("...")

    private suspend fun upgradeSameAccountIfNeeded(
        db: AppDatabase,
        target: TransactionEntity,
        incomingFromAccountId: Long,
        incomingTargetAccountId: Long?,
        incomingType: TxType,
        row: NormalizedInputRow,
        effectiveExcludeBudget: Boolean,
        rulesJson: String,
        preferIncomingMerchant: Boolean = false,
    ) {
        val zone = LedgerZone.current
        val targetIsMidnight = Instant.ofEpochMilli(target.occurredAt).atZone(zone).toLocalTime() == LocalTime.MIDNIGHT
        val upgradedOccurredAt = if (targetIsMidnight && row.occurredAt != target.occurredAt) {
            db.transactionDao().updateOccurredAt(target.id, row.occurredAt)
            row.occurredAt
        } else {
            target.occurredAt
        }
        // 同日 00:00:00 历史 CSV INCOME/EXPENSE 与招行交易查询 TRANSFER 原地升级：补全时间/起止账户/类型并清零净额，绝不重复改余额
        val allowTransferUpgrade = targetIsMidnight || target.reviewStatus != ReviewStatus.USER_CONFIRMED
        if (incomingType == TxType.TRANSFER && target.type != TxType.TRANSFER && allowTransferUpgrade) {
            val cleanIncoming = row.merchantRaw.trim()
            val bestMerchant = when {
                !AlipayCmbCrossMerger.isPlaceholderMerchant(cleanIncoming) -> cleanIncoming
                !AlipayCmbCrossMerger.isPlaceholderMerchant(target.merchantRaw) -> target.merchantRaw.trim()
                else -> cleanIncoming.ifBlank { target.merchantRaw }
            }
            val bestNorm = MerchantNormalizer.normalize(bestMerchant)
            val bestTitle = bestMerchant.ifBlank { target.itemTitle }
            val newStatus = when {
                target.reviewStatus == ReviewStatus.USER_CONFIRMED -> ReviewStatus.USER_CONFIRMED
                row.needsManualReview -> ReviewStatus.PENDING
                else -> target.reviewStatus
            }
            db.transactionDao().updateCrossSourceMerge(
                id = target.id,
                type = TxType.TRANSFER,
                effectiveAmountCents = 0L,
                accountId = incomingFromAccountId,
                targetAccountId = incomingTargetAccountId,
                merchantRaw = bestMerchant,
                merchantNormalized = bestNorm,
                itemTitle = bestTitle,
                orderId = target.orderId,
                enrichmentState = EnrichmentState.ENRICHED,
                mergedRolesMask = target.mergedRolesMask or CaptureRole.BANK_NOTIFY.bit,
            )
            db.transactionDao().updateClassification(
                id = target.id,
                categoryId = TRANSFER_CATEGORY,
                tier = target.classifyTier,
                status = newStatus,
                isFirstSeen = target.isFirstSeen,
            )
            if (target.excludeFromBudget) {
                db.transactionDao().updateExcludeFromBudget(target.id, false)
            }
            return
        }
        if (effectiveExcludeBudget && !target.excludeFromBudget && !target.budgetLocked && !target.monthlySpread) {
            db.transactionDao().updateExcludeFromBudget(target.id, true)
        }
        enrichMerchant(db, target, row, rulesJson, upgradedOccurredAt, preferIncomingMerchant)
    }

    private suspend fun enrichMerchant(
        db: AppDatabase, target: TransactionEntity, row: NormalizedInputRow, rulesJson: String,
        upgradedOccurredAt: Long, preferIncomingMerchant: Boolean = false, previousBankName: String? = null,
    ) {
        val incomingReal = if (row.fromQuery) !row.needsManualReview && !incompleteMerchant(row.merchantRaw)
            else !AlipayCmbCrossMerger.isPlaceholderMerchant(row.merchantRaw)
        val missingName = if (row.fromQuery) incompleteMerchant(target.merchantRaw)
            else AlipayCmbCrossMerger.isPlaceholderMerchant(target.merchantRaw)
        // 若先到记录只是前后台上下文猜测出来的平台名（如 CONTEXT_LINKED + "京东"）且用户尚未手工改名，
        // 即使此前已确认分类（USER_CONFIRMED），后续招行交易查询读到银行真实商户名时仍应升级补全。
        val isUnrenamedContextLinked = target.enrichmentState == EnrichmentState.CONTEXT_LINKED &&
            (
                target.itemTitle.isBlank() ||
                    target.itemTitle.trim() == target.merchantRaw.trim() ||
                    target.itemTitle.trim() == "待分类" ||
                    AlipayCmbCrossMerger.isPlaceholderMerchant(target.itemTitle)
                )
        val preserveTransferMerchant = target.type == TxType.TRANSFER &&
            !isUnrenamedContextLinked &&
            (target.reviewStatus == ReviewStatus.USER_CONFIRMED || !AlipayCmbCrossMerger.isPlaceholderMerchant(target.merchantRaw))
        val restored = if (row.fromQuery) rememberedBeforeTruncation(db, target, row.merchantRaw) else null
        val extendsOriginal = row.fromQuery && completesBankName(target.merchantRaw, row.merchantRaw)
        val protectedName = row.fromQuery && restored == null && !isUnrenamedContextLinked &&
            !missingName &&
            (target.reviewStatus == ReviewStatus.USER_CONFIRMED || isClipped(row.merchantRaw) ||
                (!extendsOriginal && target.classifyTier == ClassifyTier.TIER1_MEMORY &&
                    target.enrichmentState == EnrichmentState.ENRICHED) ||
                (target.merchantRaw.startsWith(row.merchantRaw) && target.merchantRaw.length > row.merchantRaw.length))
        val shouldUpgrade = !protectedName && !preserveTransferMerchant && incomingReal && (
            preferIncomingMerchant ||
                missingName ||
                target.reviewStatus != ReviewStatus.USER_CONFIRMED ||
                isUnrenamedContextLinked
            )
        val confirmed = target.reviewStatus == ReviewStatus.USER_CONFIRMED
        val manual = confirmed && target.classifyTier == ClassifyTier.TIER1_MEMORY
        // 已有完整商户时仍可命中后来新增的记忆。不要因重扫而清掉原别名或重跑时段猜测。
        val sameName = row.fromQuery && incomingReal && target.type != TxType.TRANSFER &&
            target.merchantRaw == row.merchantRaw.trim() && !isClipped(target.merchantRaw)
        if (!shouldUpgrade && !sameName) return
        if (row.fromQuery && manual && !missingName) return
        val clean = restored ?: row.merchantRaw.trim()
        val norm = MerchantNormalizer.normalize(clean)
        // 仅沿本笔已核实的原名找同卡、同方向的精确记忆。绝不按前缀遍历商户或扩写记忆。
        val oldName = previousBankName?.trim()?.takeIf { completesBankName(it, clean) }
            ?: target.merchantRaw.takeIf { extendsOriginal }
        val extras = db.ledgerExtrasDao()
        val memory = extras.findMerchantMemoryForScope(norm, target.accountId, target.type.name)
            ?: oldName?.let { name ->
                extras.findExactMerchantMemory(MerchantNormalizer.normalize(name), target.accountId, target.type.name)
                    ?.takeIf { it.rawSample.trim() == name }
            }
        val existingTitle = target.itemTitle.takeIf { sameName && !incompleteMerchant(it) }
        if (existingTitle != null && memory == null) return
        val memAlias = memory?.displayAlias?.trim()?.takeIf { it.isNotEmpty() }
        val manualTitle = target.itemTitle.takeIf {
            confirmed && it.isNotBlank() && it != "待分类" && it != target.merchantRaw &&
                (row.fromQuery || (manual && !AlipayCmbCrossMerger.isPlaceholderMerchant(it)))
        }
        val resolvedTitle = manualTitle ?: memAlias ?: existingTitle ?: clean
        if (target.merchantRaw != clean || target.merchantNormalized != norm || target.itemTitle != resolvedTitle ||
            target.enrichmentState != EnrichmentState.ENRICHED) {
            db.transactionDao().updateMerchantAndEnrichment(
                id = target.id,
                merchantRaw = clean,
                merchantNormalized = norm,
                itemTitle = resolvedTitle,
                orderId = target.orderId,
                enrichmentState = EnrichmentState.ENRICHED,
            )
        }
        if (target.type == TxType.EXPENSE || (row.fromQuery && target.type == TxType.INCOME && memory != null)) {
            if (target.merchantNormalized != norm) applyBudgetDefault(db, db.transactionDao().findById(target.id) ?: return)
            // 仅点确认会保留时段推断层级；手选分类则是 TIER1_MEMORY，必须尊重。
            val confirmedGuess = confirmed && memory != null &&
                (target.classifyTier == ClassifyTier.TIER3_HEURISTIC ||
                    (row.fromQuery && target.classifyTier == ClassifyTier.UNCLASSIFIED))
            if (confirmed && !confirmedGuess) return
            if (memory != null) {
                if (target.categoryId != memory.categoryId || target.classifyTier != ClassifyTier.TIER1_MEMORY) {
                    db.transactionDao().updateClassification(target.id, memory.categoryId, ClassifyTier.TIER1_MEMORY,
                        if (confirmedGuess) ReviewStatus.USER_CONFIRMED else ReviewStatus.AUTO_CONFIRMED, false)
                }
                return
            }
            if (sameName) return
            val verdict = LedgerCaptureBridge.classify(
                db, rulesJson, clean, target.amountCents, upgradedOccurredAt,
                accountId = target.accountId, txType = target.type,
            )
            db.transactionDao().updateClassification(
                id = target.id,
                categoryId = verdict.categoryId,
                tier = verdict.tier,
                status = verdict.reviewStatus,
                isFirstSeen = verdict.isFirstSeen,
            )
        }
    }

    private suspend fun applyBudgetDefault(db: AppDatabase, tx: TransactionEntity) {
        if (tx.budgetLocked || tx.excludeFromBudget || tx.monthlySpread || tx.type != TxType.EXPENSE) return
        val dao = db.transactionDao()
        val mode = dao.merchantBudget(tx.accountId, tx.merchantNormalized) ?: return
        dao.setBudget(tx.id, mode == "SPREAD", mode == "EXCLUDED", locked = false)
    }

    private suspend fun markMerchantUpdate(
        db: AppDatabase, old: TransactionEntity, after: TransactionEntity? = null,
    ): Boolean {
        val current = after ?: db.transactionDao().findById(old.id) ?: return false
        if (old.merchantRaw == current.merchantRaw && old.itemTitle == current.itemTitle) return false
        if (old.syncKind == "MERCHANT" && old.syncPrevious == current.itemTitle) {
            db.transactionDao().markSync(old.id, "")
            return false
        }
        db.transactionDao().markSync(old.id, "MERCHANT", old.itemTitle.ifBlank { old.merchantRaw }.ifBlank { "待分类" })
        return true
    }

    suspend fun adjacentMatches(
        db: AppDatabase, review: SyncReviewEntity, includeSameDay: Boolean = true,
    ): List<TransactionEntity> {
        if (CmbNotificationGuard.isNotice(review)) return CmbNotificationGuard.matches(db, review)
        if (review.fundingHint == WeChatCmbMatcher.CARD_REVIEW) return WeChatCmbMatcher.walletMatches(db, review)
            .filter { WeChatCmbMatcher.canMove(db, it, manual = true) }
        val zone = LedgerZone.current
        val local = Instant.ofEpochMilli(review.occurredAt).atZone(zone)
        val month = local.toLocalDate().withDayOfMonth(1)
        val start = month.minusMonths(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = month.plusMonths(2).atStartOfDay(zone).toInstant().toEpochMilli() - 1
        val peerLast4 = extractTransferLast4(review.merchantRaw)
        val peer = peerLast4?.let { suffix ->
            db.accountDao().getAll().singleOrNull { BankCardLookup.isEnabledBankCard(it) && it.cardLast4 == suffix }
        }
        val transfer = peer != null || TransferRules.isTransferMerchant(review.merchantRaw, review.isCredit)
        val credit = review.isCredit
        val schoolDebit = !credit && peer == null && CampusTransferRules.requiresLegacyAccount(review.merchantRaw)
        val historicalCardId = if (schoolDebit) db.accountDao().findByAccountKey("NEU_CAMPUS")?.id else null
        val merchant = MerchantNormalizer.normalize(review.merchantRaw)
        return db.transactionDao().findByAmountWithin(review.amountCents, start, end).filter { tx ->
            if (tx.reviewStatus == ReviewStatus.IGNORED) return@filter false
            val isTransfer = tx.type == TxType.TRANSFER
            val sameSide = when (tx.type) {
                TxType.TRANSFER -> transfer && if (credit) {
                    tx.targetAccountId == review.accountId && (peer == null || tx.accountId == peer.id)
                } else {
                    tx.accountId == review.accountId && (peer == null || tx.targetAccountId == peer.id) &&
                        (!schoolDebit || matchesSchoolTransfer(tx, review.merchantRaw, historicalCardId))
                }
                else -> tx.accountId == review.accountId && (tx.type == TxType.INCOME) == credit
            }
            if (!sameSide) return@filter false
            if (review.dedupHash.startsWith("cmbq:") && tx.id == review.originTxId) return@filter true
            val other = Instant.ofEpochMilli(tx.occurredAt).atZone(zone)
            val days = abs(other.toLocalDate().toEpochDay() - local.toLocalDate().toEpochDay())
            val timeGap = abs(other.toLocalTime().toNanoOfDay() - local.toLocalTime().toNanoOfDay()) / 1_000_000
            if (timeGap > MATCH_WINDOW_MS) return@filter false
            if (days == 0L) return@filter includeSameDay
            // 保留普通收支的邻日保护。更远的日期还要有商户或确定的互转双方作证。
            val related = merchant.isNotEmpty() && (merchant == MerchantNormalizer.normalize(tx.merchantRaw) ||
                AccountRefundRules.matchesBillMerchant(tx.merchantRaw, review.merchantRaw) ||
                AccountRefundRules.matchesBillMerchant(tx.itemTitle, review.merchantRaw))
            (days == 1L && !isTransfer && !transfer && tx.refundOfTxId == null) ||
                (isTransfer && peer != null) || related ||
                (days == 1L && transfer && AlipayCmbCrossMerger.isPlaceholderMerchant(tx.merchantRaw))
        }.sortedBy { abs(it.occurredAt - review.occurredAt) }
    }

    suspend fun ignoreBankReview(db: AppDatabase, hash: String): Boolean =
        UnifiedLedgerWriter.withIngestLock(db) {
            val review = db.transactionDao().review(hash) ?: return@withIngestLock false
            if (review.resolved || CmbNotificationGuard.isNotice(review) ||
                (com.quietledger.app.feature.capture.WalletNotificationGuard.owns(hash) &&
                    review.fundingHint != WeChatCmbMatcher.BILL_REVIEW)) return@withIngestLock false
            // 主动忽略没有合并目标，候选账单日后删除也不应重开。
            db.transactionDao().resolveReview(hash, 0L)
            true
        }

    /** 在同一事务内重查原单。选中原单时只补商户，不改时间、余额、退款关系或预算。 */
    suspend fun resolveDuplicate(db: AppDatabase, hash: String, mergeId: Long?, rules: String = LedgerCaptureBridge.rulesJson): Boolean =
        UnifiedLedgerWriter.withIngestLock(db) {
            val dao = db.transactionDao()
            val review = dao.review(hash)?.takeUnless { it.resolved } ?: return@withIngestLock false
            val card = db.accountDao().findById(review.accountId)?.takeIf(BankCardLookup::isCmbBankCard)
                ?: return@withIngestLock false
            val notice = CmbNotificationGuard.isNotice(review)
            val txHash = if (notice) CmbNotificationGuard.transactionHash(review) else hash
            if (dao.findByDedupHash(txHash) != null || dao.findByCmbBill(txHash) != null) {
                dao.removeReview(hash)
                return@withIngestLock true
            }
            if (mergeId != null) {
                val original = adjacentMatches(db, review).singleOrNull { it.id == mergeId }
                    ?: return@withIngestLock false
                if (review.fundingHint == WeChatCmbMatcher.CARD_REVIEW) {
                    val target = if (WeChatCmbMatcher.isCampusSale(review.merchantRaw)) null
                        else CmbCaptureCoordinator.campusTarget(db, review.merchantRaw)?.id
                    if (!WeChatCmbMatcher.moveToCard(db, original, review, target, manual = true)) return@withIngestLock false
                    dao.resolveReview(hash, original.id)
                    return@withIngestLock true
                }
                if (notice) {
                    // 同额通知的合并只确认身份，保留原账单以及已同步的转账、预算和手工分类。
                    if (AlipayOrderMatcher.verifiedOrder(original)) {
                        check(dao.addCaptureRole(original.id, CaptureRole.BANK_NOTIFY.bit) == 1)
                    }
                    dao.resolveReview(hash, original.id)
                    db.rawCaptureEventDao().confirmNotification(review.occurredAt, "notice=$txHash ",
                        original.id, " confirmed=merge")
                    return@withIngestLock true
                }
                // 同分钟的交易查询合并也要升级为银行卡真实商户名并重算商户记忆，避免丢弃银行商户名。
                if (original.type == TxType.TRANSFER || original.refundOfTxId != null ||
                    AccountRefundRules.isExplicitRefund(review.merchantRaw)) {
                    dao.resolveReview(hash, original.id)
                    return@withIngestLock true
                }
                val row = NormalizedInputRow(review.merchantRaw, review.amountCents, review.isCredit, card.cardLast4,
                    original.occurredAt, hash, false, false, EVENT_QUERY)
                upgradeSameAccountIfNeeded(
                    db, original, card.id, null, original.type, row, false, rules,
                    preferIncomingMerchant = true,
                )
                dao.setBudget(original.id, original.monthlySpread, original.excludeFromBudget, original.budgetLocked)
                markMerchantUpdate(db, original)
                dao.resolveReview(hash, original.id)
            } else {
                val repayment = CmbNotificationGuard.isRepayment(review)
                val peerSuffix = if (notice) null else extractTransferLast4(review.merchantRaw)
                val peer = peerSuffix?.let { suffix ->
                    db.accountDao().getAll().singleOrNull { BankCardLookup.isEnabledBankCard(it) && it.cardLast4 == suffix }
                        ?: return@withIngestLock false
                }
                if (peer?.id == card.id) return@withIngestLock false
                val merchant = review.merchantRaw
                val explicitRefund = !notice && review.isCredit && AccountRefundRules.isExplicitRefund(merchant)
                val wxReview = review.fundingHint == WeChatCmbMatcher.CARD_REVIEW
                val untracked = !review.isCredit && peer == null && CampusTransferRules.requiresLegacyAccount(merchant) &&
                    db.accountDao().findByAccountKey("NEU_CAMPUS")?.isEnabled != true
                val transfer = !notice && !explicitRefund && !untracked &&
                    !(wxReview && WeChatCmbMatcher.isCampusSale(merchant)) &&
                    (peer != null || TransferRules.isTransferMerchant(merchant, review.isCredit))
                val campus = transfer && !review.isCredit && peer == null &&
                    CampusTransferRules.isRechargeMerchant(merchant) &&
                    listOf("支付宝充值", "余额充值", "零钱充值").none(merchant::contains)
                val counterpart = when {
                    peer != null -> peer
                    campus -> db.accountDao().findByAccountKey("NEU_CAMPUS")?.takeIf { it.isEnabled }
                        ?: return@withIngestLock false
                    transfer -> resolveOrCreateExternalAccount(db, db.accountDao().getAll().toMutableList(), System.currentTimeMillis())
                    else -> null
                }
                val from = if (transfer && review.isCredit) counterpart ?: return@withIngestLock false else card
                val target = when {
                    transfer -> if (review.isCredit) card else counterpart
                    repayment -> db.accountDao().findByAccountKey("ALIPAY_HUABEI")?.takeIf { it.isEnabled }
                        ?: return@withIngestLock false
                    notice && !review.isCredit -> CmbCaptureCoordinator.campusTarget(db, review.merchantRaw)
                    else -> null
                }
                val type = when {
                    target != null -> TxType.TRANSFER
                    review.isCredit -> TxType.INCOME
                    else -> TxType.EXPENSE
                }
                val input = NormalizedInputRow(merchant, review.amountCents, review.isCredit, card.cardLast4,
                    review.occurredAt, hash, review.excludeFromBudget, false, EVENT_QUERY)
                val refund = !notice && type == TxType.INCOME &&
                    (explicitRefund || looksLikeRefundOfEarlierExpense(db, card.id, input))
                if (refund) {
                    val linked = AccountRefundLedger.recordInTx(db, AccountRefundLedger.Request(
                        accountId = card.id, amountCents = review.amountCents, occurredAt = review.occurredAt,
                        title = merchant, merchantHint = merchant, dedupHash = txHash,
                        captureSource = CaptureSource.CMB_APP_NOTIF, packageName = PackageWhitelist.CMB,
                        reportUnmatched = false, requireBillEvidence = explicitRefund,
                    ))
                    if (linked is AccountRefundLedger.Result.Linked || linked is AccountRefundLedger.Result.NeedsReview) {
                        dao.removeReview(hash)
                        return@withIngestLock true
                    }
                }
                val result = UnifiedLedgerWriter.ingestInTx(db, CaptureSignal(
                    source = CaptureSource.CMB_APP_NOTIF, packageName = PackageWhitelist.CMB,
                    type = type, targetAccountId = target?.id,
                    effectiveAmountCents = if (target != null) 0L else review.amountCents,
                    fixedCategoryId = if (target != null) TRANSFER_CATEGORY else null,
                    amountCents = review.amountCents, accountId = from.id,
                    fixedReviewStatus = if (refund) ReviewStatus.PENDING else null,
                    merchantRaw = if (repayment) review.merchantRaw.ifBlank { "花呗还款" } else review.merchantRaw,
                    dedupHash = txHash, occurredAt = review.occurredAt,
                    enrichmentState = if (notice) EnrichmentState.RAW else EnrichmentState.ENRICHED,
                    applyBalanceDelta = true, excludeFromBudget = review.excludeFromBudget && type == TxType.EXPENSE,
                    traceEventKind = if (notice) "CMB_NOTICE_CONFIRMED" else EVENT_QUERY,
                    traceSanitizedText = "手动确认招行新增账单",
                ), rules) as? UnifiedLedgerWriter.ItemOutcome.Inserted ?: return@withIngestLock false
                if (notice) {
                    db.rawCaptureEventDao().confirmNotification(review.occurredAt, "notice=$txHash ",
                        result.entity.id, " confirmed=new")
                } else {
                    if (wxReview) {
                        if (hash.startsWith("cmbq:")) WeChatCmbMatcher.rememberBank(db, result.entity, hash, Channel.WECHAT)
                        else check(dao.linkPayment(result.entity.id, Channel.WECHAT.name) == 1)
                    }
                    if (refund) dao.updateExcludeFromStats(result.entity.id, true)
                    dao.markSync(result.entity.id, "NEW")
                }
                dao.removeReview(hash)
            }
            true
        }
}
