package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.feature.capture.IngestFailures

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.campus.CampusTransferRules
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.ledger.TransferRules
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.engine.payment.AlipayFunding.Kind
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.AlipayCmbCrossMerger
import com.quietledger.app.feature.capture.AlipayNoticeMatcher
import com.quietledger.app.feature.capture.BankWalletMatcher
import com.quietledger.app.feature.capture.CalibratedWallet
import com.quietledger.app.feature.capture.CaptureSignal
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.UnifiedLedgerWriter

/** 在同一事务内绑定支付宝流水和原单。无可靠归属时只记核对项，不改余额、不删通知原单。 */
object AlipayBillWriter {

    const val EVENT_BILL_SCAN: String = "ALIPAY_A11Y_BILL"
    private const val ALIPAY_ACCOUNT_KEY = "ALIPAY_BALANCE"
    private const val MATCH_WINDOW_MS = TimeWindows.TRANSFER_WINDOW_MS

    data class Outcome(
        val inserted: Int = 0,
        val skipped: Int = 0,
        val zeroAmount: Int = 0,
        val failed: Int = 0,
        val held: Int = 0,
        val linked: Int = 0,
    )

    suspend fun write(
        db: AppDatabase,
        rows: List<AlipayBillPageParser.Row>,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
        nowMillis: Long = System.currentTimeMillis(),
    ): Outcome = IngestFailures.batchWithMatches(
        rows,
        describe = { IngestFailures.Item("支付宝", it.occurredAt, it.amountCents) },
        failed = Outcome(failed = 1),
        combine = { a, b -> Outcome(
            inserted = a.inserted + b.inserted,
            skipped = a.skipped + b.skipped,
            zeroAmount = a.zeroAmount + b.zeroAmount,
            failed = a.failed + b.failed,
            held = a.held + b.held,
            linked = a.linked + b.linked,
        ) },
    ) { part, ids ->
        val audit = SyncTrace("alipay")
        audit.attempt(part.size) { writeAtomic(db, part, rulesJson, nowMillis, ids, audit) }
    }

    private suspend fun writeAtomic(
        db: AppDatabase,
        rows: List<AlipayBillPageParser.Row>,
        rulesJson: String,
        nowMillis: Long,
        matchedOrInsertedIds: MutableSet<Long>,
        audit: SyncTrace,
    ): Outcome {
        if (rows.isEmpty()) return Outcome()
        val account = db.accountDao().findByAccountKey(ALIPAY_ACCOUNT_KEY)
            ?.takeIf { it.type == AccountType.ALIPAY_BALANCE && it.isEnabled }
            ?: return Outcome(skipped = rows.size).also { audit.event("account_disabled") }

        var inserted = 0
        var skipped = 0
        var zero = 0
        var held = 0
        var linked = 0
        UnifiedLedgerWriter.ingestBatch(db, rulesJson) {
            val dao = db.transactionDao()
            if (db.accountDao().findById(account.id)?.isEnabled != true) {
                skipped = rows.size
                return@ingestBatch
            }

            val remaining = rows.groupingBy { it.billKey.substringBefore('#') }.eachCount().toMutableMap()
            val cardOrders = rows.filter { it.payment != null && it.funding.kind == Kind.BANK }
                .distinctBy { it.billKey }.groupBy { it.amountCents }
            for (listed in rows) {
                val row = listed.payment?.let { listed.copy(occurredAt = it.paidAt) } ?: listed
                val base = row.billKey.substringBefore('#')
                val groupSize = remaining.getValue(base)
                remaining[base] = groupSize - 1
                val fingerprint = base.take(34) + "#" + row.dedupHash.substringAfter('#', "0")
                fun decision(reason: String, id: Long? = null) {
                    audit.event("decision", "fingerprint" to fingerprint, "result" to reason, "tx" to id)
                }
                audit.event("input", "account" to account.id, "fingerprint" to fingerprint,
                    "occurredAt" to row.occurredAt, "cents" to row.amountCents, "credit" to row.isCredit, "funding" to row.funding.kind.name)
                val sign = if (row.isCredit) "+" else "-"
                val sanitized = "支付宝账单 $sign${Money.format(row.amountCents)}元 ${row.merchantRaw}"

                // 0 元行交由 UnifiedLedgerWriter 仅写留痕
                if (row.amountCents <= 0L) {
                    decision("zero")
                    val signal = CaptureSignal(
                        source = CaptureSource.ALIPAY_A11Y,
                        packageName = PackageWhitelist.ALIPAY,
                        type = if (row.isCredit) TxType.INCOME else TxType.EXPENSE,
                        amountCents = row.amountCents,
                        accountId = account.id,
                        merchantRaw = row.merchantRaw,
                        dedupHash = row.billKey,
                        occurredAt = row.occurredAt,
                        enrichmentState = EnrichmentState.ENRICHED,
                        traceEventKind = EVENT_BILL_SCAN,
                        zeroTraceEventKind = "$EVENT_BILL_SCAN.ZERO",
                        traceSanitizedText = sanitized,
                    )
                    when (ingest(signal)) {
                        is UnifiedLedgerWriter.ItemOutcome.ZeroTraced -> zero++
                        else -> skipped++
                    }
                    continue
                }

                val key = row.billKey
                suspend fun settleKnownCard(known: TransactionEntity) {
                    val method = row.payment?.funding
                    if (method?.kind == Kind.BANK && method.bank.isNotBlank() && method.last4.isNotBlank() &&
                        known.amountCents == row.amountCents && AlipayNoticeMatcher.needsLinkedProof(db, known) &&
                        db.accountDao().getEnabled().singleOrNull { AlipayOrderMatcher.matchesCard(it, method) }?.id == known.accountId) {
                        AlipayNoticeMatcher.settleVerifiedCard(db, known.id, row.merchantRaw, rulesJson)
                    }
                }
                val known = dao.findByAlipayBill(key)
                if (known != null) {
                    settleKnownCard(known)
                    decision("known", known.id)
                    matchedOrInsertedIds += known.id
                    skipped++
                    continue
                }
                // 列表的下单分钟和付款秒可能不同。旧版待核对项按原列表键原地升级，
                // 后续重扫、翻页次序变化和商户文案变化均只看支付宝订单号。
                if (row.payment != null && dao.review(key) == null) {
                    val original = dao.findByAlipayBill(row.listKey)
                    val oldReview = dao.review(row.listKey)
                    if (original != null) {
                        check(dao.identifyAlipayOrder(original.id, row.listKey, key) == 1)
                        settleKnownCard(original.copy(alipayBillKey = key))
                        matchedOrInsertedIds += original.id
                        decision("identified", original.id)
                        skipped++
                        continue
                    }
                    if (oldReview?.resolved == true) {
                        if (oldReview.originTxId == 0L || dao.findById(oldReview.originTxId) != null) {
                            decision("resolved_list")
                            skipped++
                            continue
                        }
                        dao.reopenOrphanedReview(row.listKey, account.id)
                    }
                    if (oldReview != null) {
                        // 订单号和付款方式可能分两次读到。先保留自动核实状态，交给下方完整证据决定。
                        val hint = if (oldReview.fundingHint == SyncReviewEntity.AUTO_ALIPAY)
                            SyncReviewEntity.AUTO_ALIPAY else row.funding.hint
                        check(dao.identifyAlipayReview(row.listKey, key, hint, row.occurredAt) == 1)
                    }
                }
                val review = dao.review(key)
                if (review?.resolved == true && (review.originTxId == 0L || dao.findById(review.originTxId) != null)) {
                    decision("resolved")
                    skipped++
                    continue
                }
                if (review?.resolved == true) dao.reopenOrphanedReview(key, account.id)
                val bankNotice = if (row.isCredit) null else AlipayBillReview.noticeFor(
                    db, account.id, row.amountCents, row.occurredAt, row.merchantRaw,
                )
                suspend fun link(id: Long, reason: String) {
                    check(dao.linkAlipayBill(id, key) == 1) { "支付宝原单已关联其他流水" }
                    if (!row.isCredit && row.payment?.funding?.kind == Kind.WALLET) {
                        BankWalletMatcher.settlePurchase(db, id)
                    }
                    if (reason != "insert") linked++
                    matchedOrInsertedIds += id
                    if (review != null) dao.resolveReview(key, id)
                    if (bankNotice?.resolved == false) dao.resolveReview(bankNotice.dedupHash, id)
                    decision(reason, id)
                }
                if (row.payment == null && bankNotice != null && bankNotice.resolved && bankNotice.originTxId > 0 &&
                    dao.findById(bankNotice.originTxId)?.alipayBillKey == bankNotice.dedupHash) {
                    link(bankNotice.originTxId, "confirmed_notice")
                    skipped++
                    continue
                }
                val funding = row.funding
                val direction = if (row.isCredit) TxType.INCOME else TxType.EXPENSE
                if ((review == null || review.fundingHint == SyncReviewEntity.AUTO_ALIPAY) &&
                    !isBalanceRecharge(row.merchantRaw) && AlipayNoticeMatcher.waitingForMethod(db, row)) {
                    dao.addReview(SyncReviewEntity(key, account.id, row.amountCents, row.occurredAt,
                        row.merchantRaw, false, false, 0L, fundingHint = SyncReviewEntity.AUTO_ALIPAY))
                    skipped++
                    decision("await_method")
                    continue
                }
                if (review?.fundingHint == SyncReviewEntity.AUTO_ALIPAY) dao.requireManualReview(key, funding.hint)
                if (row.payment != null && funding.kind == Kind.BANK && !isBalanceRecharge(row.merchantRaw)) {
                    val posting = AlipayOrderMatcher.post(db, this, row, account.id, rulesJson, audit,
                        cardOrders[row.amountCents].orEmpty(), bankNotice)
                    if (posting != null) {
                        link(posting.id, if (posting.inserted) "insert" else "order_bank")
                        AlipayNoticeMatcher.settleVerifiedCard(db, posting.id, row.merchantRaw, rulesJson, bankNotice)
                        if (posting.inserted) {
                            inserted++
                            continue
                        }
                    } else {
                        dao.addReview(SyncReviewEntity(key, account.id, row.amountCents, row.occurredAt,
                            row.merchantRaw, false, false, 0L, fundingHint = funding.hint))
                        if (bankNotice?.resolved == false) dao.resolveReview(bankNotice.dedupHash, 0L)
                        held++
                        decision("order_review")
                    }
                    skipped++
                    continue
                }
                // 兼容旧版不带渠道/方向的指纹，必须再核实账户和资金方向。
                val legacy = dao.findByDedupHash(row.dedupHash)?.takeIf {
                    it.alipayBillKey == null && it.amountCents == row.amountCents &&
                        matchesDirectionalWalletTx(it, account.id, direction)
                }
                if (legacy != null && funding.kind in setOf(Kind.UNKNOWN, Kind.WALLET)) {
                    link(legacy.id, "legacy")
                    skipped++
                    continue
                }
                val recharge = row.isCredit && isBalanceRecharge(row.merchantRaw)
                if (recharge && funding.kind != Kind.MIXED && funding.kind != Kind.HUABEI) {
                    val upgraded = tryUpgradeCmbRechargeInTx(db, account.id, row, sanitized, nowMillis)
                    if (upgraded != null) {
                        link(upgraded, "cmb_recharge")
                        skipped++
                        continue
                    }
                }
                val txType = TransferRules.classifyType(row.merchantRaw, row.isCredit)
                val campusTargetId = if (
                    !row.isCredit &&
                    txType == TxType.TRANSFER &&
                    !isBalanceRecharge(row.merchantRaw) &&
                    CampusTransferRules.isLegacyTopUp(row.merchantRaw)
                ) {
                    db.accountDao().findByAccountKey("NEU_CAMPUS")?.takeIf { it.isEnabled }?.id
                } else {
                    null
                }
                // 修复：TRANSFER 必须有 targetAccountId。校园卡以外的内部转账（余额提现/零钱充值等）必须推断
                // 对手账户，推断不到就降级 EXPENSE，绝不落「TRANSFER + target=null」脏数据（读出来会 init 校验崩溃）。
                val transferTargetId = campusTargetId ?: if (txType == TxType.TRANSFER && !row.isCredit) {
                    val targetKey = TransferRules.inferCounterpartAccountKey(row.merchantRaw)
                    targetKey?.let { db.accountDao().findByAccountKey(it)?.takeIf { a -> a.isEnabled && a.id != account.id }?.id }
                } else {
                    null
                }
                val finalType = if (txType == TxType.TRANSFER && transferTargetId == null) {
                    if (row.isCredit) TxType.INCOME else TxType.EXPENSE
                } else {
                    txType
                }
                // 模块 3.1：ALIPAY_BALANCE ±2 分钟 1 对 1 权威配对（通知占位记录 -> 账单真实商户 / 校园卡充值升级）
                val nearby = dao.findByAmountWithin(row.amountCents, row.occurredAt - MATCH_WINDOW_MS,
                    row.occurredAt + MATCH_WINDOW_MS)
                // 明确的余额充值只有在没有潜在扣款方时沿用单边到账口径，不能改写无关卡的支出。
                val standaloneRecharge = recharge && funding.kind == Kind.UNKNOWN && nearby.none {
                    it.accountId != account.id && it.type != TxType.INCOME && it.reviewStatus != ReviewStatus.IGNORED
                }
                val wallet = funding.kind == Kind.WALLET || standaloneRecharge ||
                    (funding.kind == Kind.UNKNOWN && row.isCredit && row.merchantRaw in AlipayBillPageParser.WALLET_INTEREST)
                val candidates = if (wallet || funding.kind == Kind.UNKNOWN) nearby.filter {
                    it.id !in matchedOrInsertedIds && it.reviewStatus != ReviewStatus.IGNORED &&
                        (it.alipayBillKey == null || it.alipayBillKey.startsWith("ali-notice:")) &&
                        matchesDirectionalWalletTx(it, account.id, direction) &&
                        (it.occurredAt / 60_000 == row.occurredAt / 60_000 ||
                            (it.enrichmentState == EnrichmentState.RAW &&
                                AlipayCmbCrossMerger.sameMerchant(it.merchantRaw, row.merchantRaw)))
                } else emptyList()
                val named = candidates.filter { AlipayCmbCrossMerger.sameMerchant(it.merchantRaw, row.merchantRaw) }
                // 只在剩余同款流水和未配对的同分钟通知数量相同时逐笔配对。
                val equivalent = named.size > 1 && named.size == groupSize &&
                    named.all {
                        it.alipayBillKey?.startsWith("ali-notice:") == true && it.type == direction &&
                            it.occurredAt / 60_000 == row.occurredAt / 60_000 && it.reviewStatus != ReviewStatus.USER_CONFIRMED &&
                            it.merchantRaw == row.merchantRaw && it.aaReceivableId == null && it.refundOfTxId == null
                    }
                val local = if (equivalent) named.minByOrNull { it.occurredAt }
                else named.singleOrNull() ?: candidates.singleOrNull()?.takeIf {
                    AlipayCmbCrossMerger.isPlaceholderMerchant(it.merchantRaw) ||
                        (it.reviewStatus == ReviewStatus.USER_CONFIRMED && transferTargetId != null) ||
                        it.enrichmentState == EnrichmentState.RAW &&
                        (it.merchantRaw.contains('*') || it.merchantRaw.contains('＊'))
                }
                val competingCard = !wallet && local != null && nearby.any {
                    it.accountId != account.id && AlipayCmbCrossMerger.acceptsAlipay(it) && it.alipayBillKey == null &&
                        it.type == direction && AlipayCmbCrossMerger.sameMerchant(it.merchantRaw, row.merchantRaw)
                }
                if (local != null && !competingCard) {
                    if (local.refundOfTxId == null && local.aaReceivableId == null && local.reviewStatus != ReviewStatus.USER_CONFIRMED) {
                        upgradeLocalAuthoritativeInTx(db, local, row, transferTargetId, audit, rulesJson, nowMillis)
                    }
                    link(local.id, "local_match")
                    skipped++
                    continue
                }
                // 两端通知只做暂时配对。列表没写付款方式时，不能用同名商户抢先绑定，遮住后来的余额凭证。
                val pairedNotice = nearby.any { it.alipayBillKey == null && it.reviewStatus != ReviewStatus.IGNORED &&
                    AlipayNoticeMatcher.isPaired(it) &&
                    it.occurredAt / 60_000 == row.occurredAt / 60_000 }
                if (!row.isCredit && candidates.isEmpty() && !wallet && !pairedNotice) {
                    val bank = AlipayCmbCrossMerger.tryMergeAlipayIncomingInTx(
                        db, row.amountCents, row.occurredAt, row.merchantRaw,
                        CaptureRole.PAYMENT_NOTIFY.bit, rulesJson, funding,
                    )
                    if (bank != null) {
                        link(bank.id, "cmb_merged")
                        skipped++
                        continue
                    }
                }
                // 账单列表不是余额明细。未知、花呗、银行卡、组合支付都不能默扣钱包。
                // 未确认的列表占位若已补到真实余额付款凭证，可以补记独立消费。已忽略或手工处理的记录在上方拦截。
                val walletProof = row.payment != null && funding.kind == Kind.WALLET && !row.isCredit
                if (!wallet || candidates.isNotEmpty() || (recharge && !standaloneRecharge) ||
                    (review != null && !walletProof)) {
                    dao.addReview(SyncReviewEntity(key, account.id, row.amountCents, row.occurredAt,
                        row.merchantRaw, row.isCredit, false, 0L, fundingHint = funding.hint))
                    // 用正式流水替代同笔临时核对卡，原通知令牌保留以拦截重放。
                    if (bankNotice?.resolved == false) dao.resolveReview(bankNotice.dedupHash, 0L)
                    held++
                    skipped++
                    decision("review")
                    continue
                }
                val calibrated = if (walletProof && finalType == TxType.EXPENSE && txType == TxType.EXPENSE)
                    CalibratedWallet.match(db, account.id, PayChannel.ALIPAY, row.amountCents, row.occurredAt, row.merchantRaw)
                else null
                val signal = CaptureSignal(
                    source = CaptureSource.ALIPAY_A11Y,
                    packageName = PackageWhitelist.ALIPAY,
                    type = finalType,
                    amountCents = row.amountCents,
                    effectiveAmountCents = if (finalType == TxType.TRANSFER) 0L else row.amountCents,
                    accountId = account.id,
                    targetAccountId = if (finalType == TxType.TRANSFER) transferTargetId else null,
                    merchantRaw = row.merchantRaw,
                    dedupHash = row.billKey,
                    occurredAt = row.occurredAt,
                    enrichmentState = EnrichmentState.ENRICHED,
                    fixedCategoryId = if (finalType == TxType.TRANSFER) "social_transfer" else null,
                    applyBalanceDelta = calibrated == null,
                    fixedReviewStatus = if (calibrated == null) null else ReviewStatus.AUTO_CONFIRMED,
                    traceEventKind = EVENT_BILL_SCAN,
                    zeroTraceEventKind = "$EVENT_BILL_SCAN.ZERO",
                    traceSanitizedText = sanitized,
                )
                when (val out = ingest(signal)) {
                    is UnifiedLedgerWriter.ItemOutcome.Inserted -> {
                        link(out.entity.id, "insert")
                        if (calibrated != null) dao.removeReview(calibrated)
                        db.transactionDao().markSync(out.entity.id, "NEW")
                        inserted++
                    }
                    else -> {
                        val target = (out as? UnifiedLedgerWriter.ItemOutcome.Merged)?.targetId
                        if (target == null) decision("skipped") else link(target, "merged")
                        skipped++
                    }
                }
            }

            db.accountDao().touchUpdatedAt(account.id, nowMillis)
        }
        return Outcome(inserted = inserted, skipped = skipped, zeroAmount = zero, held = held, linked = linked)
    }

    internal fun isBalanceRecharge(merchantRaw: String): Boolean =
        listOf("余额充值", "支付宝充值", "餘額充值", "支付寶充值").any(merchantRaw::contains)

    private suspend fun UnifiedLedgerWriter.IngestSession.tryUpgradeCmbRechargeInTx(
        db: AppDatabase,
        alipayAccountId: Long,
        row: AlipayBillPageParser.Row,
        sanitized: String,
        nowMillis: Long,
    ): Long? {
        val cmbIds = BankCardLookup.allCmbIds(db.accountDao().getEnabled().filter {
            AlipayCmbCrossMerger.cardMatches(it, row.funding)
        })
        if (cmbIds.isEmpty()) return null
        val target = db.transactionDao()
            .findByAmountWithin(row.amountCents, row.occurredAt - MATCH_WINDOW_MS, row.occurredAt + MATCH_WINDOW_MS)
            .singleOrNull {
                it.accountId in cmbIds && AlipayCmbCrossMerger.acceptsAlipay(it) && it.alipayBillKey == null && it.refundOfTxId == null &&
                    it.aaReceivableId == null && it.reviewStatus != ReviewStatus.IGNORED &&
                    ((it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.USER_CONFIRMED &&
                        isBalanceRecharge(it.merchantRaw)) ||
                        (it.type == TxType.TRANSFER && it.targetAccountId == alipayAccountId))
            } ?: return null
        if (target.type == TxType.TRANSFER) return target.id
        traceIfAbsent(
            eventKind = "$EVENT_BILL_SCAN.RECHARGE",
            source = CaptureSource.ALIPAY_A11Y,
            packageName = PackageWhitelist.ALIPAY,
            amountCents = row.amountCents,
            occurredAt = row.occurredAt,
            sanitized = sanitized,
        )
        db.transactionDao().updateCrossSourceMerge(
            id = target.id,
            type = TxType.TRANSFER,
            effectiveAmountCents = 0L,
            accountId = target.accountId,
            targetAccountId = alipayAccountId,
            merchantRaw = target.merchantRaw.ifBlank { row.merchantRaw },
            merchantNormalized = MerchantNormalizer.normalize(target.merchantRaw.ifBlank { row.merchantRaw }),
            itemTitle = target.itemTitle.ifBlank { row.merchantRaw },
            orderId = target.orderId,
            enrichmentState = EnrichmentState.ENRICHED,
            mergedRolesMask = target.mergedRolesMask or CaptureRole.PAYMENT_NOTIFY.bit,
        )
        db.transactionDao().updateClassification(
            id = target.id,
            categoryId = "social_transfer",
            tier = target.classifyTier,
            status = target.reviewStatus,
            isFirstSeen = target.isFirstSeen,
        )
        // 仅当原招行记录入账时真的改过余额，升级为 TRANSFER 后才给 ALIPAY_BALANCE 加一次 +X，避免删除时出现单边偏差
        if (target.balanceApplied) {
            db.accountDao().applyBalanceDelta(alipayAccountId, row.amountCents, nowMillis)
        }
        return target.id
    }

    private suspend fun upgradeLocalAuthoritativeInTx(
        db: AppDatabase,
        target: TransactionEntity,
        row: AlipayBillPageParser.Row,
        campusTargetId: Long?,
        audit: SyncTrace,
        rulesJson: String,
        nowMillis: Long,
    ) {
        val clean = row.merchantRaw.trim()
        if (clean.isEmpty()) return
        if (campusTargetId != null && target.type == TxType.EXPENSE && target.reviewStatus != ReviewStatus.USER_CONFIRMED) {
            // 原通知记录为 EXPENSE（已扣 ALIPAY_BALANCE）：原地升级为 TRANSFER(ALIPAY -> NEU_CAMPUS)，仅给校园卡加一次钱
            db.transactionDao().updateCrossSourceMerge(
                id = target.id,
                type = TxType.TRANSFER,
                effectiveAmountCents = 0L,
                accountId = target.accountId,
                targetAccountId = campusTargetId,
                merchantRaw = clean,
                merchantNormalized = MerchantNormalizer.normalize(clean),
                itemTitle = clean,
                orderId = target.orderId,
                enrichmentState = EnrichmentState.ENRICHED,
                mergedRolesMask = target.mergedRolesMask or CaptureRole.PAYMENT_NOTIFY.bit,
            )
            db.transactionDao().updateClassification(
                id = target.id,
                categoryId = "social_transfer",
                tier = target.classifyTier,
                status = target.reviewStatus,
                isFirstSeen = target.isFirstSeen,
            )
            if (target.balanceApplied) {
                db.accountDao().applyBalanceDelta(campusTargetId, row.amountCents, nowMillis)
            }
            return
        }
        val preserveConvertedTransfer = target.type == TxType.TRANSFER &&
            (target.reviewStatus == ReviewStatus.USER_CONFIRMED || !AlipayCmbCrossMerger.isPlaceholderMerchant(target.merchantRaw))
        val shouldReplaceMerchant = target.enrichmentState == EnrichmentState.RAW ||
            AlipayCmbCrossMerger.isPlaceholderMerchant(target.merchantRaw) ||
            !AlipayCmbCrossMerger.isPlaceholderMerchant(clean)
        if (!preserveConvertedTransfer && shouldReplaceMerchant) {
            enrichWalletBill(db, target, clean, rulesJson,
                placeholder = AlipayCmbCrossMerger.isPlaceholderMerchant(target.merchantRaw),
                classify = target.type == TxType.EXPENSE, audit = audit)
        }
    }
}
