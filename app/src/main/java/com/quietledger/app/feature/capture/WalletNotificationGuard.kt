package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.AlipayFunding
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType

/** 只有系统通知走这里。核对键保存支付类型，供人工确认为新账单时还原转账、红包和退款语义。 */
internal object WalletNotificationGuard {
    private const val PREFIX = "wallet-notice:"
    private const val WINDOW_MS = CmbNotificationGuard.WINDOW_MS

    fun owns(hash: String) = hash.startsWith(PREFIX)
    fun isPage(hash: String) = owns(hash) && WeChatOutgoing.isPage(hash.substringAfterLast(':'))

    suspend fun fingerprint(db: AppDatabase, intent: PaymentIntent, identity: String?): String {
        val legacy = SingleSourceLedger.dedupHashOf(intent)
        if (intent.captureSource != intent.channel.notifSource) return legacy
        if (identity == null) {
            // 未提供系统身份的旧入口保留原指纹，但不能把不同钱包或方向当成相同交易。
            val existing = db.transactionDao().findByDedupHash(legacy) ?: return legacy
            if (existing.type == intent.type && db.accountDao().findById(existing.accountId)?.accountKey == intent.accountKey) {
                return legacy
            }
        }
        return DedupHash.sha256Hex("wallet", intent.accountKey, intent.kind.name,
            intent.amountCents.toString(), identity ?: legacy)
    }

    fun reviewHash(kind: PaymentKind, token: String) = "$PREFIX${kind.name}:$token"

    fun candidate(accountId: Long, intent: PaymentIntent, token: String) = SyncReviewEntity(
        reviewHash(intent.kind, token), accountId, intent.amountCents, intent.capturedAt,
        intent.merchantRaw, intent.type == TxType.INCOME, false, 0L,
        fundingHint = if (intent.channel == PayChannel.ALIPAY) AlipayFunding.detect(intent.payMethod).hint else "",
    )

    internal fun kind(review: SyncReviewEntity) = PaymentKind.entries.firstOrNull {
        it.name == review.dedupHash.removePrefix(PREFIX).substringBefore(':')
    }

    suspend fun matches(db: AppDatabase, review: SyncReviewEntity): List<TransactionEntity> {
        val type = kind(review) ?: return emptyList()
        val at = review.occurredAt
        val page = isPage(review.dedupHash)
        val account = db.accountDao().findById(review.accountId)
        if (WeChatCmbMatcher.isBillCheck(review)) return WeChatCmbMatcher.bankMatches(db, review)
        if (review.fundingHint == BankWalletMatcher.REVIEW_HINT) {
            val channel = PayChannel.entries.find { it.accountKey == account?.accountKey } ?: return emptyList()
            return BankWalletMatcher.liveCandidates(db, channel, review).map { it.tx }
        }
        val alipay = account?.accountKey == PayChannel.ALIPAY.accountKey
        val allowLinkedCard = alipay && AlipayFunding.detect(review.fundingHint).kind == AlipayFunding.Kind.UNKNOWN
        val window = if (page || alipay) com.quietledger.app.core.model.TimeWindows.MERGE_WINDOW_MS else WINDOW_MS
        val evidence = if (WeChatOutgoing.isSocial(type) &&
            account?.accountKey == PayChannel.WECHAT.accountKey)
            WeChatOutgoing.evidence(db, review.accountId, review.amountCents, at) else null
        return db.transactionDao().findByAmountWithin(review.amountCents, at - window, at + window)
            .filter { tx ->
                // 支付宝列表只精确到分钟。先扫到账单、后收到实时通知时不能再扣一次。
                val late = alipay && tx.alipayBillKey?.startsWith("ali-bill:") == true &&
                    tx.occurredAt / 60_000 == at / 60_000 &&
                    (AlipayCmbCrossMerger.sameMerchant(tx.merchantRaw, review.merchantRaw) ||
                        AlipayCmbCrossMerger.isPlaceholderMerchant(review.merchantRaw))
                (!alipay || kotlin.math.abs(tx.occurredAt - at) <= WINDOW_MS || late) &&
                    evidence?.canPair(tx, type, review.merchantRaw) != false &&
                    tx.reviewStatus != ReviewStatus.IGNORED &&
                    (tx.refundOfTxId != null) == (type == PaymentKind.REFUND) &&
                    when {
                        late && allowLinkedCard && !review.isCredit -> tx.type != TxType.INCOME
                        tx.type == TxType.TRANSFER -> (if (review.isCredit) tx.targetAccountId else tx.accountId) == review.accountId
                        else -> tx.accountId == review.accountId && tx.type == type.type
                    }
            }
    }

    /** 与查重、写流水和改余额共用同一个入账事务。 */
    suspend fun holdIfNeeded(db: AppDatabase, review: SyncReviewEntity, intent: PaymentIntent): Boolean {
        val dao = db.transactionDao()
        if (dao.review(review.dedupHash) != null) return true
        val matches = matches(db, review)
        if (matches.isEmpty()) return false
        val origin = matches.singleOrNull()?.id
        dao.addReview(review.copy(originTxId = origin ?: 0L))
        val token = review.dedupHash.substringAfterLast(':')
        db.rawCaptureEventDao().insert(RawCaptureEventEntity(
            eventKind = if (isPage(review.dedupHash)) "WECHAT_PAGE_HELD" else "WALLET_NOTICE_HELD",
            source = intent.captureSource, packageName = intent.packageName,
            rawTextSanitized = "notice=$token decision=held", parsedAmountCents = review.amountCents,
            linkedTransactionId = origin, capturedAt = review.occurredAt,
        ))
        return true
    }

    /** 收银台或微信流水独立确认了待核对记录，保留原令牌拦截重放。 */
    internal suspend fun linkInTx(db: AppDatabase, review: SyncReviewEntity, id: Long, reason: String) {
        db.transactionDao().resolveReview(review.dedupHash, id)
        val token = review.dedupHash.substringAfterLast(':')
        db.rawCaptureEventDao().confirmNotification(review.occurredAt, "notice=$token ", id, " confirmed=$reason")
    }

    suspend fun resolve(db: AppDatabase, hash: String, mergeId: Long?, rules: String = LedgerCaptureBridge.rulesJson): Boolean =
        resolve(db, hash, mergeId, rules, verifiedPaidAt = null)

    suspend fun confirmWechatBalance(db: AppDatabase, hash: String, paidAt: Long): Boolean =
        resolve(db, hash, null, LedgerCaptureBridge.rulesJson, verifiedPaidAt = paidAt)

    private suspend fun resolve(
        db: AppDatabase, hash: String, mergeId: Long?, rules: String, verifiedPaidAt: Long?,
    ): Boolean =
        UnifiedLedgerWriter.withIngestLock(db) {
            val dao = db.transactionDao()
            val review = dao.review(hash)?.takeIf { owns(hash) && !it.resolved } ?: return@withIngestLock false
            val account = db.accountDao().findById(review.accountId)?.takeIf { it.isEnabled } ?: return@withIngestLock false
            val channel = PayChannel.entries.singleOrNull { it.accountKey == account.accountKey } ?: return@withIngestLock false
            val kind = kind(review)?.takeIf { (it.type == TxType.INCOME) == review.isCredit } ?: return@withIngestLock false
            val token = hash.substringAfterLast(':')
            val id = if (mergeId != null) {
                val original = matches(db, review).singleOrNull { it.id == mergeId } ?: return@withIngestLock false
                if (WeChatCmbMatcher.isBillCheck(review)) {
                    WeChatCmbMatcher.bindBill(db, original, token)
                }
                if (review.fundingHint == BankWalletMatcher.REVIEW_HINT) {
                    BankWalletMatcher.bindChannel(db, original, channel, review.occurredAt)
                }
                if (original.accountId == account.id && original.type == kind.type && kind != PaymentKind.REFUND) {
                    SingleSourceLedger.fillPlaceholderInTx(db, original, review.merchantRaw, rules)
                }
                dao.resolveReview(hash, original.id)
                original.id
            } else {
                val pkg = if (channel == PayChannel.WECHAT) PackageWhitelist.WECHAT else PackageWhitelist.ALIPAY
                val intent = PaymentIntent(channel, kind, review.amountCents, review.merchantRaw,
                    capturedAt = review.occurredAt, packageName = pkg,
                    captureSource = if (isPage(hash) || WeChatCmbMatcher.isBillCheck(review))
                        channel.a11ySource else channel.notifSource)
                val marker = if (verifiedPaidAt != null && channel == PayChannel.WECHAT && kind == PaymentKind.PAYMENT &&
                    WeChatCmbMatcher.isBillCheck(review) && review.originTxId > 0 &&
                    WeChatCmbMatcher.bankMatches(db, review).singleOrNull()?.id == review.originTxId) {
                    CalibratedWallet.match(db, account.id, channel, review.amountCents, verifiedPaidAt,
                        review.merchantRaw, review.originTxId, billKey = token)
                } else null
                val inserted = if (marker == null) {
                    SingleSourceLedger.recordInTx(db, intent, rules, dedupHashOverride = token,
                        confirmedIndependent = true) ?: return@withIngestLock false
                } else {
                    // 已校准的零钱只补流水。删除这条记录时也不能倒加一笔从未重复扣过的余额。
                    val signal = CaptureSignal(
                        source = intent.captureSource, packageName = pkg, type = intent.type,
                        amountCents = intent.amountCents, accountId = account.id, merchantRaw = intent.merchantRaw,
                        itemTitle = intent.title, dedupHash = token, occurredAt = intent.capturedAt,
                        enrichmentState = EnrichmentState.ENRICHED, fixedReviewStatus = ReviewStatus.AUTO_CONFIRMED,
                        applyBalanceDelta = false,
                    )
                    val result = UnifiedLedgerWriter.ingestInTx(db, signal, rules) as? UnifiedLedgerWriter.ItemOutcome.Inserted
                        ?: return@withIngestLock false
                    BankWalletMatcher.rememberWallet(db, result.entity, intent)
                    dao.removeReview(marker)
                    result.entity
                }
                if (WeChatCmbMatcher.isBillCheck(review)) {
                    check(dao.linkPayment(inserted.id, WeChatCmbMatcher.BALANCE, wechatKey = token) == 1)
                    BankWalletMatcher.settlePurchase(db, inserted.id)
                }
                dao.removeReview(hash)
                inserted.id
            }
            db.rawCaptureEventDao().confirmNotification(review.occurredAt, "notice=$token ", id,
                if (mergeId == null) " confirmed=new" else " confirmed=merge")
            true
        }
}
