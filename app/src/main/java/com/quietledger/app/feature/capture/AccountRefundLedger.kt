package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.feature.ledger.ledger.ReceivedRefund
import com.quietledger.app.feature.ledger.ledger.RefundOption
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.ledger.AccountRefundRules
import com.quietledger.app.core.engine.ledger.RefundRules
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.ledger.ledger.LedgerReconciler

/**
 * 「按账户配对」退款的落库层：招行退款通知、京东金融退款通知、微信账单页退款行 / 「已全额退款」标记共用。
 * 配对裁决全部在 [AccountRefundRules]（纯函数）；这里只做查询、插行、重算原支出净额与余额回补。
 *
 * **调用方必须已持有 `UnifiedLedgerWriter` 的 ingest 锁并处于事务内**（与其它 `*InTx` 同约定）。
 *
 * 余额口径：退款行只有在原支出真的扣过余额（`balance_applied = 1`）时才把钱加回，并如实记录
 * `balance_applied`，删除退款行时才会正确回滚。
 */
object AccountRefundLedger {

    const val EVENT_LINKED: String = "ACCOUNT_REFUND_LINKED"
    const val EVENT_UNMATCHED: String = "UNMATCHED_REFUND"

    data class Request(
        val accountId: Long,
        val amountCents: Long,
        val occurredAt: Long,
        /** 退款行展示标题，例如「京东商城平台商户-退款」「招行退款」。 */
        val title: String,
        /** 商户线索（可空）：用于在同账户多笔原支出中挑出相关的那一笔。 */
        val merchantHint: String,
        val dedupHash: String,
        val captureSource: CaptureSource,
        val packageName: String,
        /** 没配上时是否写待核对记录（独立退款核对 + 脱敏事件）。微信账单页每次打开都会重放历史行，必须传 `false` 免得刷屏。 */
        val reportUnmatched: Boolean = true,
        val signalSource: SignalSource = SignalSource.JD_NOTIF,
        val windowMs: Long = TimeWindows.refundWindowMs(),
        /** 已知原支出（账单页「已全额退款」标记）时直接指定，跳过候选挑选。 */
        val anchorOriginId: Long? = null,
        /** 招行账单明示退款时，金额有差额或商户不符交给用户选单。 */
        val requireBillEvidence: Boolean = false,
    )

    sealed interface Result {
        data class Linked(val refundTxId: Long, val originId: Long) : Result
        data class NeedsReview(val refundTxId: Long, val originId: Long) : Result
        data class Duplicate(val reason: String) : Result
        data class Unmatched(val reason: String) : Result
    }

    suspend fun recordInTx(db: AppDatabase, req: Request): Result {
        if (req.amountCents <= 0L) return Result.Unmatched("退款金额非法")
        db.transactionDao().findByDedupHash(req.dedupHash)?.let { return Result.Duplicate("该笔退款已入库") }
        val dao = db.transactionDao()
        if (hasReview(db, req.dedupHash)) return Result.Duplicate("退款已提交核对")

        val origin: Transaction = if (req.anchorOriginId != null) {
            val anchored = dao.findById(req.anchorOriginId) ?: return Result.Unmatched("原支出不存在")
            SingleSourceLedger.toDomain(anchored)
        } else {
            val from = req.occurredAt - req.windowMs
            val to = req.occurredAt + maxOf(RefundRules.DIRECTION_TOLERANCE_MS, AccountRefundRules.DUPLICATE_WINDOW_MS)
            val txs = dao.findBetween(from, to).map(SingleSourceLedger::toDomain)
            val refunds = txs.filter { it.type == TxType.EXPENSE && it.accountId == req.accountId }
                .associate { o -> o.id to dao.findRefundsOf(o.id).map(SingleSourceLedger::toDomain) }
            when (val pick = AccountRefundRules.pick(
                req.accountId, req.amountCents, req.occurredAt, req.merchantHint, txs, refunds, req.windowMs,
            )) {
                is AccountRefundRules.Pick.Linked -> {
                    val expense = pick.origin
                    if (req.requireBillEvidence &&
                        (expense.amountCents != req.amountCents ||
                            !AccountRefundRules.matchesBillMerchant(expense.merchantRaw, req.merchantHint))
                    ) return unmatched(db, req, "账单退款需确认原支出")
                    expense
                }
                is AccountRefundRules.Pick.AlreadyRecorded -> return Result.Duplicate(pick.reason)
                is AccountRefundRules.Pick.Ambiguous -> return unmatched(db, req, "多笔原支出都可能，请人工确认")
                is AccountRefundRules.Pick.None -> return unmatched(db, req, pick.reason)
            }
        }

        val alreadyRefunded = mapOf(origin.id to dao.findRefundsOf(origin.id).sumOf { it.amountCents })
        val refund = Transaction(
            type = TxType.INCOME, amountCents = req.amountCents, effectiveAmountCents = 0L, accountId = req.accountId,
            merchantRaw = req.title, merchantNormalized = MerchantNormalizer.normalize(req.title), itemTitle = req.title,
            categoryId = origin.categoryId, reviewStatus = ReviewStatus.AUTO_CONFIRMED, dedupHash = req.dedupHash,
            occurredAt = req.occurredAt, createdAt = req.occurredAt, refundOfTxId = origin.id,
        )
        val originBalanceApplied = dao.findById(origin.id)?.balanceApplied ?: false
        return when (val outcome = RefundRules.linkRefund(refund, listOf(origin), alreadyRefundedByOrigin = alreadyRefunded)) {
            is RefundRules.Outcome.Applied -> {
                val id = dao.insert(entityOf(refund, originBalanceApplied))
                LedgerReconciler.recalculateOriginEffectiveInTx(db, origin.id)
                if (originBalanceApplied) {
                    db.accountDao().applyBalanceDelta(req.accountId, req.amountCents, req.occurredAt)
                }
                trace(db, req, EVENT_LINKED, id)
                Result.Linked(id, origin.id)
            }
            // AA 互斥：只落 PENDING 退款行、不动余额（SPEC §4.2）。
            is RefundRules.Outcome.NeedsManualReview -> {
                val id = dao.insert(entityOf(refund.copy(reviewStatus = ReviewStatus.PENDING), balanceApplied = false)
                    .copy(syncKind = "AA_REFUND", excludeFromStats = true))
                Result.NeedsReview(id, origin.id)
            }
            is RefundRules.Outcome.Ambiguous -> unmatched(db, req, "多笔原支出都可能，请人工确认")
            is RefundRules.Outcome.Unmatched ->
                if (req.anchorOriginId != null) Result.Duplicate("原支出已无可退额") else unmatched(db, req, outcome.reason)
        }
    }

    private suspend fun unmatched(db: AppDatabase, req: Request, reason: String): Result {
        if (!req.reportUnmatched) return Result.Unmatched(reason)
        holdRefund(db, req.accountId, req.amountCents, req.occurredAt, req.title, req.dedupHash)
        trace(db, req, EVENT_UNMATCHED, null)
        return Result.Unmatched(reason)
    }

    data class AaRefundPlan(
        val refundId: Long, val originId: Long, val aaId: Long?, val paid: Long,
        val refunded: Long, val received: Long, val remaining: Long,
    ) {
        val cancel get() = received == 0L && refunded == paid
        val canKeep get() = remaining > 0L && refunded + received + remaining <= paid
        val outstandingReturn get() = (received - (paid - refunded)).coerceAtLeast(0L)
    }

    suspend fun aaPlan(db: AppDatabase, row: TransactionEntity): AaRefundPlan? {
        if (row.syncKind != "AA_REFUND" || row.reviewStatus != ReviewStatus.PENDING) return null
        val dao = db.transactionDao()
        val origin = row.refundOfTxId?.let { dao.findById(it) } ?: return null
        val pool = origin.aaReceivableId?.let { db.ledgerExtrasDao().findAaReceivable(it) }
        val received = pool?.let { dao.sumAaRepaid(it.id) } ?: 0L
        val refunded = row.amountCents + dao.findRefundsOf(origin.id)
            .filter { it.syncKind != "AA_REFUND" }.sumOf { it.amountCents }
        return AaRefundPlan(row.id, origin.id, pool?.id, origin.amountCents, refunded, received, pool?.remainingCents ?: 0L)
    }

    /** 在确认事务中重新核对实收和待收。保留所有回款流水，绝不代用户发起退回。 */
    suspend fun confirmAaInTx(db: AppDatabase, plan: AaRefundPlan, keepOpen: Boolean): Boolean {
        val dao = db.transactionDao()
        val row = dao.findById(plan.refundId) ?: return false
        if (aaPlan(db, row) != plan || plan.refunded > plan.paid || (keepOpen && !plan.canKeep)) return false
        val origin = dao.findById(plan.originId) ?: return false
        val account = db.accountDao().findById(row.accountId) ?: return false
        val apply = origin.balanceApplied && account.balanceCents != null
        if (dao.confirmAaRefund(row.id, apply) != 1) return false
        if (plan.aaId != null && !keepOpen) {
            if (plan.cancel) {
                db.ledgerExtrasDao().deleteAaReceivable(plan.aaId)
            } else {
                db.ledgerExtrasDao().settleAaPool(plan.aaId, (plan.paid - plan.received).coerceAtLeast(0L),
                    0L, com.quietledger.app.core.model.AaStatus.SETTLED)
            }
        }
        LedgerReconciler.recalculateOriginEffectiveInTx(db, origin.id)
        if (apply) db.accountDao().applyBalanceDelta(row.accountId, row.amountCents, row.occurredAt)
        return true
    }

    private const val REVIEW_PREFIX = "refund:"
    private const val WECHAT_REFUND_ACCOUNT = "微信退款待核对付款账户"
    fun requiresRefundOrigin(review: SyncReviewEntity) = isRefundReview(review.dedupHash) &&
        review.fundingHint == WECHAT_REFUND_ACCOUNT

    fun isRefundReview(hash: String) = hash.startsWith(REVIEW_PREFIX)
    internal suspend fun hasReview(db: AppDatabase, hash: String) =
        db.transactionDao().review(REVIEW_PREFIX + hash) != null

    internal suspend fun holdRefund(
        db: AppDatabase, accountId: Long, cents: Long, at: Long, title: String, hash: String,
        wechatAccountUncertain: Boolean = false,
    ) {
        val name = if (AccountRefundRules.isExplicitRefund(title)) title else "$title-退款"
        db.transactionDao().addReview(SyncReviewEntity(
            REVIEW_PREFIX + hash, accountId, cents, at, name, true, false, 0L,
            fundingHint = if (wechatAccountUncertain) WECHAT_REFUND_ACCOUNT else "",
        ))
    }

    suspend fun dismissReview(db: AppDatabase, hash: String): Boolean =
        UnifiedLedgerWriter.withIngestLock(db) {
            val dao = db.transactionDao()
            if (!isRefundReview(hash) || dao.review(hash)?.resolved != false) return@withIngestLock false
            dao.resolveReview(hash, 0L)
            true
        }

    private fun reviewRow(review: SyncReviewEntity) = TransactionEntity(
        type = TxType.INCOME, amountCents = review.amountCents, effectiveAmountCents = 0L,
        accountId = review.accountId, merchantRaw = review.merchantRaw, itemTitle = review.merchantRaw,
        merchantNormalized = MerchantNormalizer.normalize(review.merchantRaw),
        categoryId = "uncategorized", reviewStatus = ReviewStatus.USER_CONFIRMED,
        occurredAt = review.occurredAt, createdAt = System.currentTimeMillis(),
        dedupHash = review.dedupHash.removePrefix(REVIEW_PREFIX), excludeFromStats = true,
    )

    suspend fun reviewOptions(
        db: AppDatabase, review: SyncReviewEntity, groups: Map<String, Set<String>> = emptyMap(),
    ): List<RefundOption> {
        val refund = reviewRow(review)
        if (!requiresRefundOrigin(review)) return ReceivedRefund.options(db, refund, manualSearch = true, groups = groups)
        // 微信只提供了商户，未说明退到哪张卡。按每个可能的原账户独立计算已有退款和可退额。
        val nearby = db.transactionDao().findBetween(review.occurredAt - TimeWindows.refundWindowMs(),
            review.occurredAt + RefundRules.DIRECTION_TOLERANCE_MS)
        val merchant = AccountRefundRules.stripRefundWords(review.merchantRaw)
        val candidates = WeChatCmbMatcher.refundCandidates(nearby, review.amountCents, merchant)
            .groupBy { it.accountId }
        return db.accountDao().getEnabled().flatMap { account ->
            val rows = candidates[account.id] ?: return@flatMap emptyList()
            if (account.id != review.accountId && !BankCardLookup.isEnabledBankCard(account)) return@flatMap emptyList()
            val ids = rows.mapTo(mutableSetOf()) { it.id }
            val label = listOfNotNull(account.name, account.cardLast4?.takeUnless(account.name::contains)).joinToString(" ")
            ReceivedRefund.options(db, refund.copy(accountId = account.id), manualSearch = true, groups = groups)
                .filter { it.originId in ids }.map {
                    it.copy(merchant = "$label · ${it.merchant}", search = "$label ${it.search}")
                }
        }.sortedByDescending { it.timestamp }
    }

    /** 核对前不写流水。原单可退额和钱包状态在事务内重查，关联失败则整笔回滚。 */
    suspend fun resolveReview(
        db: AppDatabase, hash: String, originId: Long?, expected: RefundOption? = null,
        groups: Map<String, Set<String>> = emptyMap(),
    ): Boolean =
        UnifiedLedgerWriter.withIngestLock(db) {
            val dao = db.transactionDao()
            val review = dao.review(hash)?.takeIf { isRefundReview(hash) && !it.resolved }
                ?: return@withIngestLock false
            val row = reviewRow(review)
            val known = dao.findByDedupHash(row.dedupHash)
            if (known != null) {
                dao.resolveReview(hash, known.id)
                return@withIngestLock true
            }
            val selectAccount = requiresRefundOrigin(review)
            if (selectAccount && originId == null) return@withIngestLock false
            val option = originId?.let { id ->
                reviewOptions(db, review, groups).singleOrNull {
                    it.originId == id && (expected == null || it == expected)
                } ?: return@withIngestLock false
            }
            val origin = option?.let { dao.findById(it.originId) ?: return@withIngestLock false }
            val accountId = if (selectAccount) requireNotNull(origin).accountId else row.accountId
            val account = db.accountDao().findById(accountId)?.takeIf { it.isEnabled }
                ?: return@withIngestLock false
            val apply = account.balanceCents != null && (origin == null || origin.balanceApplied)
            val id = dao.insert(row.copy(
                accountId = accountId, balanceApplied = apply, refundOfTxId = origin?.id,
                categoryId = origin?.categoryId ?: row.categoryId, excludeFromStats = origin == null,
                effectiveAmountCents = if (option?.crossMonth == false) option.incomeCents else 0L,
            ))
            if (origin != null) LedgerReconciler.recalculateOriginEffectiveInTx(db, origin.id)
            if (apply) db.accountDao().applyBalanceDelta(account.id, row.amountCents, row.occurredAt)
            dao.resolveReview(hash, id)
            true
        }

    private suspend fun trace(db: AppDatabase, req: Request, kind: String, txId: Long?) {
        db.rawCaptureEventDao().insert(
            RawCaptureEventEntity(
                eventKind = kind, source = req.captureSource, packageName = req.packageName,
                rawTextSanitized = "退款 ${Money.format(req.amountCents)} 元", parsedAmountCents = req.amountCents,
                linkedTransactionId = txId, capturedAt = req.occurredAt,
            )
        )
    }

    private fun entityOf(t: Transaction, balanceApplied: Boolean) = TransactionEntity(
        type = t.type, amountCents = t.amountCents, effectiveAmountCents = t.effectiveAmountCents, accountId = t.accountId,
        merchantRaw = t.merchantRaw, merchantNormalized = t.merchantNormalized, itemTitle = t.itemTitle,
        categoryId = t.categoryId, reviewStatus = t.reviewStatus, refundOfTxId = t.refundOfTxId,
        dedupHash = t.dedupHash, occurredAt = t.occurredAt, createdAt = t.createdAt, balanceApplied = balanceApplied,
    )
}
