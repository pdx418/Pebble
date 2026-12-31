package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.campus.CampusTransferRules
import com.quietledger.app.core.engine.ledger.TransferRules
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.AlipayFunding
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.AccountKeys
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.AlipayCmbCrossMerger
import com.quietledger.app.feature.capture.BankWalletMatcher
import com.quietledger.app.feature.capture.CaptureSignal
import com.quietledger.app.feature.capture.UnifiedLedgerWriter
import com.quietledger.app.feature.capture.WalletNotificationGuard

/** 未知付款方式只提供候选。点击时再次在入账事务内校验，避免旧界面覆盖新流水。 */
internal object AlipayBillReview {
    private const val NOTICE = "ali-notice:"
    fun owns(key: String) = key.startsWith("ali-bill:") || key.startsWith(NOTICE)

    suspend fun deferNotice(db: AppDatabase, notice: SyncReviewEntity, origin: Long = 0L) {
        val dao = db.transactionDao()
        dao.addReview(notice.copy(dedupHash = NOTICE + notice.dedupHash.substringAfterLast(':'),
            originTxId = origin, fundingHint = "未显示付款方式"))
        dao.addReview(notice.copy(originTxId = origin, resolved = true))
    }

    /** 缺少付款方式且有可能对应的银行卡原单时，保留通知令牌，单独挂一条可核对的候选。 */
    suspend fun holdBankConflict(db: AppDatabase, notice: SyncReviewEntity): Boolean {
        val dao = db.transactionDao()
        val minute = notice.occurredAt / 60_000 * 60_000
        val pending = dao.bankReviewsAt(notice.accountId, notice.amountCents, false, minute, minute + 59_999)
        val orders = pending.filter { it.dedupHash.startsWith("ali-bill:") && !it.resolved &&
            AlipayCmbCrossMerger.sameMerchant(it.merchantRaw, notice.merchantRaw) }
        if (orders.isNotEmpty()) {
            // 详情先到、银行卡还没来。复用已处理的通知令牌记录唯一的订单摘要，不再扣余额或新增待办。
            val order = orders.singleOrNull()?.takeIf {
                WalletNotificationGuard.kind(notice) == PaymentKind.PAYMENT &&
                    it.dedupHash.startsWith("ali-bill:out:order:") &&
                    AlipayFunding.detect(it.fundingHint).kind == AlipayFunding.Kind.BANK
            }
            dao.addReview(notice.copy(resolved = true, fundingHint = order?.dedupHash ?: notice.fundingHint))
            return true
        }
        val cards = db.accountDao().getEnabled().filter { it.type == AccountType.BANK_CARD }
        val possible = matches(db, notice, cards).any { tx ->
            tx.occurredAt / 60_000 == notice.occurredAt / 60_000 &&
                (AlipayCmbCrossMerger.isPlaceholderMerchant(tx.merchantRaw) ||
                    AlipayCmbCrossMerger.sameMerchant(tx.merchantRaw, notice.merchantRaw) ||
                    AlipayCmbCrossMerger.isPlaceholderMerchant(notice.merchantRaw))
        }
        if (possible) deferNotice(db, notice)
        return possible
    }

    suspend fun noticeFor(db: AppDatabase, wallet: Long, amount: Long, time: Long, merchant: String): SyncReviewEntity? {
        val minute = time / 60_000 * 60_000
        val notices = db.transactionDao().bankReviewsAt(wallet, amount, false, minute, minute + 59_999)
            .filter { it.dedupHash.startsWith(NOTICE) }
        return notices.singleOrNull { AlipayCmbCrossMerger.sameMerchant(it.merchantRaw, merchant) }
            ?: notices.singleOrNull()?.takeIf { !it.resolved && it.originTxId > 0 }
    }

    fun choices(review: SyncReviewEntity, accounts: List<AccountEntity>): List<AccountEntity> {
        val funding = AlipayFunding.detect(review.fundingHint)
        val recharge = review.isCredit && AlipayBillWriter.isBalanceRecharge(review.merchantRaw)
        return accounts.filter { account ->
            if (account.accountKey == AccountKeys.EXTERNAL_TRANSFER ||
                (recharge && account.type != AccountType.BANK_CARD)) return@filter false
            account.isEnabled && when (funding.kind) {
                AlipayFunding.Kind.BANK -> AlipayCmbCrossMerger.cardMatches(account, funding)
                AlipayFunding.Kind.HUABEI -> account.type == AccountType.ALIPAY_HUABEI
                AlipayFunding.Kind.WALLET -> account.id == review.accountId
                AlipayFunding.Kind.MIXED -> false
                AlipayFunding.Kind.UNKNOWN -> account.id == review.accountId ||
                    account.type == AccountType.BANK_CARD || account.type == AccountType.ALIPAY_HUABEI
            }
        }
    }

    suspend fun matches(db: AppDatabase, review: SyncReviewEntity, accounts: List<AccountEntity>): List<TransactionEntity> {
        val ids = choices(review, accounts).mapTo(mutableSetOf()) { it.id }
        val window = TimeWindows.TRANSFER_WINDOW_MS
        val channels = BankWalletMatcher.bankChannels(db, review.amountCents, review.occurredAt)
        return db.transactionDao().findByAmountWithin(review.amountCents, review.occurredAt - window, review.occurredAt + window)
            .filter { tx ->
                AlipayCmbCrossMerger.acceptsAlipay(tx) && channels[tx.id] != PayChannel.WECHAT &&
                (tx.alipayBillKey == null || tx.alipayBillKey.startsWith("ali-notice:")) &&
                    tx.reviewStatus != ReviewStatus.IGNORED &&
                    when {
                        review.isCredit && AlipayBillWriter.isBalanceRecharge(review.merchantRaw) ->
                            tx.type == TxType.TRANSFER && tx.targetAccountId == review.accountId && tx.accountId in ids
                        review.isCredit -> (tx.type == TxType.INCOME && tx.accountId in ids) ||
                            (tx.type == TxType.TRANSFER && tx.targetAccountId in ids)
                        else -> tx.type != TxType.INCOME && tx.accountId in ids
                    }
            }
    }

    suspend fun ignore(db: AppDatabase, key: String): Boolean = UnifiedLedgerWriter.withIngestLock(db) {
        if (!owns(key) || db.transactionDao().review(key)?.resolved != false) return@withIngestLock false
        db.transactionDao().resolveReview(key, 0L)
        true
    }

    suspend fun resolve(db: AppDatabase, key: String, mergeId: Long? = null, accountId: Long? = null): Boolean =
        UnifiedLedgerWriter.withIngestLock(db) {
            if (!owns(key) || (mergeId == null) == (accountId == null)) return@withIngestLock false
            val dao = db.transactionDao()
            val review = dao.review(key)?.takeUnless { it.resolved } ?: return@withIngestLock false
            if (dao.findByAlipayBill(key) != null) return@withIngestLock false
            val enabled = db.accountDao().getEnabled()
            val id = if (mergeId != null) {
                matches(db, review, enabled).singleOrNull { it.id == mergeId }?.id ?: return@withIngestLock false
            } else {
                val account = choices(review, enabled).singleOrNull { it.id == accountId } ?: return@withIngestLock false
                val merchant = review.merchantRaw
                val recharge = review.isCredit && AlipayBillWriter.isBalanceRecharge(merchant)
                val targetKey = when {
                    recharge -> "ALIPAY_BALANCE"
                    review.isCredit -> null
                    CampusTransferRules.isLegacyTopUp(merchant) -> "NEU_CAMPUS"
                    TransferRules.classifyType(merchant, false) == TxType.TRANSFER -> TransferRules.inferCounterpartAccountKey(merchant)
                    else -> null
                }
                val target = targetKey?.let { k -> enabled.singleOrNull { it.accountKey == k && it.id != account.id } }
                if (recharge && target == null) return@withIngestLock false
                val type = when {
                    target != null -> TxType.TRANSFER
                    review.isCredit -> TxType.INCOME
                    else -> TxType.EXPENSE
                }
                val signal = CaptureSignal(
                    source = CaptureSource.ALIPAY_A11Y, packageName = PackageWhitelist.ALIPAY,
                    type = type, amountCents = review.amountCents,
                    effectiveAmountCents = if (target != null) 0 else review.amountCents,
                    accountId = account.id, targetAccountId = target?.id,
                    merchantRaw = merchant, occurredAt = review.occurredAt, dedupHash = key,
                    enrichmentState = EnrichmentState.ENRICHED, applyBalanceDelta = true,
                    fixedCategoryId = if (target != null) "social_transfer" else null,
                )
                val result = UnifiedLedgerWriter.ingestInTx(db, signal)
                if (result !is UnifiedLedgerWriter.ItemOutcome.Inserted) return@withIngestLock false
                result.entity.id
            }
            check(dao.linkAlipayBill(id, key) == 1)
            dao.resolveReview(key, id)
            true
        }
}
