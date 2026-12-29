package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.engine.ledger.AccountRefundRules
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.wechat.WeChatBillRow
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType

/** 两个方向都在入账事务内运行。金额和分钟只限范围，渠道、商户、方向及一对一关系决定身份。 */
internal object WeChatCmbMatcher {
    const val BALANCE = "WECHAT_BALANCE"
    const val CALIBRATED = "WECHAT_CALIBRATED"
    const val CARD_REVIEW = "招行微信支付"
    const val BILL_REVIEW = "微信账单待核对"
    private const val MINUTE = 60_000L

    // 仅有校名的微信消费不代表充值，带有明确充值用途的记录仍按原规则处理。
    fun isCampusSale(name: String) = "东北大学" in name &&
        listOf("充值", "圈存", "圈款", "缴费服务大厅", "统一支付平台", "校园卡", "一卡通").none(name::contains)

    fun sameShop(a: String, b: String): Boolean {
        val name = MerchantNormalizer.normalize(a)
        return !AlipayCmbCrossMerger.isPlaceholderMerchant(name) && name == MerchantNormalizer.normalize(b)
    }

    private suspend fun near(db: AppDatabase, cents: Long, at: Long): List<TransactionEntity> {
        val start = at / MINUTE * MINUTE
        return db.transactionDao().findByAmountWithin(cents, start, start + MINUTE - 1).filter {
            it.reviewStatus != ReviewStatus.IGNORED && it.refundOfTxId == null && it.alipayBillKey == null
        }
    }

    suspend fun bankMatches(
        db: AppDatabase, review: SyncReviewEntity, forBill: Boolean = true,
    ): List<TransactionEntity> {
        val accounts = db.accountDao().getEnabled()
        val cards = accounts.filter(BankCardLookup::isEnabledBankCard).mapTo(mutableSetOf()) { it.id }
        if (cards.isEmpty()) return emptyList()
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")?.id
        val receipts = BankWalletMatcher.bankChannels(db, review.amountCents, review.occurredAt)
        return near(db, review.amountCents, review.occurredAt).filter { tx ->
            val explicit = tx.paymentChannel == Channel.WECHAT.name || receipts[tx.id] == PayChannel.WECHAT
            val notice = tx.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit != 0
            val query = tx.cmbBillKey != null || tx.dedupHash.startsWith("cmbq:")
            tx.accountId in cards && (tx.type == TxType.EXPENSE ||
                tx.type == TxType.TRANSFER && campus != null && tx.targetAccountId == campus) &&
                (!forBill || tx.wechatBillKey == null) &&
                (query || notice && (explicit || tx.paymentChannel == Channel.TENPAY.name)) &&
                tx.paymentChannel in setOf("", Channel.UNKNOWN.name, Channel.TENPAY.name, Channel.WECHAT.name) &&
                (sameShop(tx.merchantRaw, review.merchantRaw) || !query && notice &&
                    AlipayCmbCrossMerger.isPlaceholderMerchant(tx.merchantRaw))
        }
    }

    suspend fun walletMatches(db: AppDatabase, review: SyncReviewEntity): List<TransactionEntity> {
        val account = db.accountDao().findByAccountKey(PayChannel.WECHAT.accountKey)?.takeIf { it.isEnabled }
            ?: return emptyList()
        val mask = CaptureRole.PAYMENT_PAGE.bit or CaptureRole.PAYMENT_NOTIFY.bit
        val start = review.occurredAt / MINUTE * MINUTE
        val confirmed = db.transactionDao().bankReviewsAt(account.id, review.amountCents, false, start, start + MINUTE - 1)
            .filter { it.resolved && it.fundingHint == "微信零钱" }.mapTo(mutableSetOf()) { it.originTxId }
        return near(db, review.amountCents, review.occurredAt).filter {
            it.accountId == account.id && it.type == TxType.EXPENSE && it.id !in confirmed &&
                it.paymentChannel != BALANCE && it.cmbBillKey == null &&
                it.mergedRolesMask and mask != 0 &&
                (it.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit == 0 || it.wechatBillKey != null) &&
                it.categoryId != PaymentIntent.SOCIAL_TRANSFER && (sameShop(it.merchantRaw, review.merchantRaw) ||
                !review.dedupHash.startsWith("cmbq:") && review.fundingHint == CARD_REVIEW &&
                    AlipayCmbCrossMerger.isPlaceholderMerchant(review.merchantRaw))
        }
    }

    internal fun refundCandidates(rows: List<TransactionEntity>, amount: Long, merchant: String) = rows.filter {
        it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED && it.amountCents >= amount &&
            it.alipayBillKey == null && it.paymentChannel !in setOf(Channel.ALIPAY.name, Channel.OTHER.name) &&
            sameShop(it.merchantRaw, merchant)
    }

    /** 同一商户在钱包、银行卡均有消费时不能猜退款账户。仅对已关联银行卡的原单接管退款。 */
    suspend fun cardRefund(
        db: AppDatabase, rows: List<TransactionEntity>, request: AccountRefundLedger.Request,
    ): AccountRefundLedger.Result? {
        val merchant = AccountRefundRules.stripRefundWords(request.merchantHint)
        val possible = refundCandidates(rows, request.amountCents, merchant)
        if (possible.none { it.wechatBillKey != null && it.paymentChannel == Channel.WECHAT.name &&
                it.accountId != request.accountId }) return null
        val original = possible.singleOrNull()
        if (original == null || db.accountDao().findById(original.accountId)?.let { BankCardLookup.isEnabledBankCard(it) } != true) {
            // 纯列表中的孤立退款仍按原规则处理。已有关联银行卡且存在歧义时必须保留核对入口。
            AccountRefundLedger.holdRefund(db, request.accountId, request.amountCents, request.occurredAt,
                request.title, request.dedupHash, wechatAccountUncertain = true)
            return AccountRefundLedger.Result.Unmatched("微信退款原单待核对")
        }
        // 已有退款时仍用原有同额、时间和剩余可退额保护，避免两端重报再次加钱。
        val first = db.transactionDao().findRefundsOf(original.id).isEmpty()
        return AccountRefundLedger.recordInTx(db, request.copy(accountId = original.accountId,
            merchantHint = merchant, anchorOriginId = original.id.takeIf { first }))
    }

    /** 只新增关联，尤其不能覆盖用户已编辑的银行卡交易。 */
    suspend fun bindBill(db: AppDatabase, original: TransactionEntity, key: String) {
        check(db.transactionDao().linkPayment(original.id, Channel.WECHAT.name, wechatKey = key) == 1)
    }

    /** null 表示继续走钱包逻辑，0 表示已暂存核对或用户明确忽略。 */
    suspend fun incomingBill(
        db: AppDatabase, wallet: Long, row: WeChatBillRow, unique: Boolean, uniqueAmount: Boolean = unique,
    ): Long? {
        val dao = db.transactionDao()
        val review = WalletNotificationGuard.candidate(wallet, row.toIntent(), row.dedupHash)
            .copy(fundingHint = BILL_REVIEW)
        val prior = dao.review(review.dedupHash)
        if (prior?.resolved == true) return prior.originTxId
        val matches = bankMatches(db, review)
        if (matches.isEmpty()) return if (prior == null) null else 0L
        val original = matches.singleOrNull()
        // 同屏商户都相同，或银行只给渠道且有多笔同额款项，滚动后不能把歧义当成已消失。
        val named = original != null && sameShop(original.merchantRaw, row.title)
        val unambiguous = unique && (named || uniqueAmount)
        val channel = original?.let { tx ->
            tx.paymentChannel == Channel.WECHAT.name ||
                (tx.paymentChannel == Channel.TENPAY.name && named && tx.cmbBillKey == null &&
                    !tx.dedupHash.startsWith("cmbq:")) ||
                BankWalletMatcher.bankChannels(db, row.amountCents, row.occurredAt)[tx.id] == PayChannel.WECHAT
        } == true
        if (!unambiguous || original == null || !channel || prior != null && prior.originTxId != original.id) {
            dao.addReview(review.copy(originTxId = original?.id?.takeIf { unambiguous } ?: 0L))
            return 0L
        }
        bindBill(db, original, row.dedupHash)
        if (original.aaReceivableId == null && original.effectiveAmountCents == original.amountCents &&
            dao.findRefundsOf(original.id).isEmpty()) {
            SingleSourceLedger.fillPlaceholderInTx(db, original, row.title, LedgerCaptureBridge.rulesJson)
        }
        if (prior != null) dao.resolveReview(review.dedupHash, original.id)
        return original.id
    }

    suspend fun rememberBank(db: AppDatabase, tx: TransactionEntity, bankKey: String, channel: Channel) {
        if (channel == Channel.UNKNOWN || tx.cmbBillKey != null && tx.cmbBillKey != bankKey) return
        if (tx.alipayBillKey != null || tx.paymentChannel == BALANCE) return
        val source = if (tx.wechatBillKey != null || tx.paymentChannel == Channel.WECHAT.name && channel == Channel.TENPAY)
            Channel.WECHAT.name else channel.name
        if (tx.cmbBillKey != bankKey || tx.paymentChannel != source) {
            check(db.transactionDao().linkPayment(tx.id, source, bankKey = bankKey) == 1)
        }
    }

    /** null 表示没有微信候选，0 表示暂存，正数为保留的原账单。 */
    suspend fun incomingCard(
        db: AppDatabase, review: SyncReviewEntity, channel: Channel, unique: Boolean, campus: Long?,
    ): Long? {
        val candidates = walletMatches(db, review)
        if (candidates.isEmpty()) return null
        val only = candidates.singleOrNull()
        val identified = channel == Channel.WECHAT || (channel == Channel.TENPAY && only != null &&
            !review.dedupHash.startsWith("cmbq:") && sameShop(only.merchantRaw, review.merchantRaw))
        if (identified && unique && only != null && moveToCard(db, only, review, campus)) return only.id
        db.transactionDao().addReview(review.copy(originTxId = only?.id ?: 0L))
        return 0L
    }

    suspend fun canMove(db: AppDatabase, tx: TransactionEntity, manual: Boolean = false) =
        tx.balanceApplied && tx.aaReceivableId == null && tx.effectiveAmountCents == tx.amountCents &&
            (manual || tx.reviewStatus != ReviewStatus.USER_CONFIRMED) && db.transactionDao().findRefundsOf(tx.id).isEmpty()

    /** 已入账的原单只迁移账户，保留原 id、指纹、分类、分摊及预算选项。 */
    suspend fun moveToCard(
        db: AppDatabase, tx: TransactionEntity, review: SyncReviewEntity, campus: Long?, manual: Boolean = false,
    ): Boolean {
        val dao = db.transactionDao()
        if (!canMove(db, tx, manual)) return false
        val accounts = db.accountDao()
        val time = review.occurredAt
        if (tx.paymentChannel != CALIBRATED) accounts.applyBalanceDelta(tx.accountId, tx.amountCents, time)
        accounts.applyBalanceDelta(review.accountId, -tx.amountCents, time)
        if (campus != null) accounts.applyBalanceDelta(campus, tx.amountCents, time)
        dao.updateCrossSourceMerge(tx.id, if (campus == null) TxType.EXPENSE else TxType.TRANSFER,
            if (campus == null) tx.effectiveAmountCents else 0L, review.accountId, campus, tx.merchantRaw,
            tx.merchantNormalized, tx.itemTitle, tx.orderId, EnrichmentState.ENRICHED,
            tx.mergedRolesMask or CaptureRole.BANK_NOTIFY.bit)
        if (campus != null) dao.updateClassification(tx.id, PaymentIntent.SOCIAL_TRANSFER, tx.classifyTier,
            tx.reviewStatus, tx.isFirstSeen)
        // 银行通知的事件令牌不能占用随后交易查询的正式指纹。
        val bankKey = review.dedupHash.takeIf { it.startsWith("cmbq:") }
        check(dao.linkPayment(tx.id, Channel.WECHAT.name, bankKey = bankKey) == 1)
        if (bankKey == null) dao.addReview(review.copy(originTxId = tx.id, resolved = true))
        if (!manual && tx.occurredAt != time) dao.updateOccurredAt(tx.id, time)
        return true
    }
}
