package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.cmb.CmbQueryParser
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement.Kind
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.accessibility.AlipayOrderMatcher

/** 普通手机银行只消费通知。回放、待核对、账单和余额共用入账事务。 */
internal object BankNotificationLedger {
    enum class Outcome { SKIPPED, REPLAY, HELD, INSERTED, MERGED }
    private const val PREFIX = "bank-notice:"
    private const val CHECK_WECHAT = "|wx-detail"
    private const val CHECK_ALIPAY = "|ali-detail"
    const val DEBIT_EVENT = "BANK_DEBIT"

    fun cards(bank: BankApp, accounts: List<AccountEntity>) = accounts.filter {
        BankCardLookup.isEnabledBankCard(it) && !BankCardLookup.isCmbBankCard(it) &&
            BankApp.forName(it.bankName) == bank
    }

    fun owns(key: String) = key.startsWith(PREFIX)

    /** 只有多笔可移动的微信消费发生竞争才允许主动同步处理，缺尾号、同卡重报等仍由用户核对。 */
    fun isWechatConflict(review: SyncReviewEntity) = owns(review.dedupHash) && !review.isCredit &&
        review.accountId > 0 && review.fundingHint.endsWith(CHECK_WECHAT)

    fun isAlipayConflict(review: SyncReviewEntity) = owns(review.dedupHash) && !review.isCredit &&
        review.accountId > 0 && review.fundingHint.endsWith(CHECK_ALIPAY)

    fun channel(event: BankMovement) = when (event.channel) {
        PayChannel.ALIPAY -> Channel.ALIPAY
        PayChannel.WECHAT -> Channel.WECHAT
        null -> CmbQueryParser.paymentChannel(event.merchantRaw)
    }

    suspend fun campusTarget(db: AppDatabase, event: BankMovement) =
        if (event.kind != Kind.DEBIT || event.channel == PayChannel.WECHAT && WeChatCmbMatcher.isCampusSale(event.merchantRaw))
            null else CmbCaptureCoordinator.campusTarget(db, event.merchantRaw)

    private fun BankMovement.review(card: Long, token: String) = SyncReviewEntity(
        "$PREFIX${bank.name}:${kind.name}:$token", card, amountCents, occurredAt, merchantRaw,
        kind != Kind.DEBIT, false, 0L, fundingHint = cardLast4.orEmpty() + "|" + channel?.name.orEmpty()
    )

    fun movement(review: SyncReviewEntity): BankMovement {
        val parts = review.dedupHash.split(':')
        return BankMovement(
            BankApp.valueOf(parts[1]), review.fundingHint.substringBefore('|').ifBlank { null },
            Kind.valueOf(parts[2]), review.amountCents, review.merchantRaw,
            PayChannel.entries.find { it.name == review.fundingHint.substringAfter('|').substringBefore('|') },
            review.occurredAt,
        )
    }

    fun choices(event: BankMovement, accounts: List<AccountEntity>) =
        cards(event.bank, accounts).filter { event.cardLast4 == null || it.cardLast4 == event.cardLast4 }

    suspend fun record(db: AppDatabase, event: BankMovement, token: String, legacy: String? = null): Outcome =
        UnifiedLedgerWriter.withIngestLock(db) {
            val accounts = choices(event, db.accountDao().getEnabled())
            if (accounts.isEmpty()) return@withIngestLock Outcome.SKIPPED
            val dao = db.transactionDao()
            val card = accounts.singleOrNull()?.takeIf { event.cardLast4 != null }
            val review = event.review(card?.id ?: 0L, token)
            suspend fun recorded(hash: String) = dao.findByDedupHash(hash) != null ||
                dao.review(event.review(review.accountId, hash).dedupHash) != null || AccountRefundLedger.hasReview(db, hash)
            if (recorded(token) || legacy != null && recorded(legacy)) return@withIngestLock Outcome.REPLAY
            if (card == null) {
                dao.addReview(review)
                return@withIngestLock Outcome.HELD
            }
            if (event.kind == Kind.REFUND) return@withIngestLock refund(db, card.id, event, token).first

            val decision = event.noticeTime?.let {
                TimedBankNotice(it, card.id, channel(event)).check(db, "BANK_" + event.kind.name, event.amountCents)
            }
            if (decision?.replay != null) return@withIngestLock Outcome.REPLAY
            val orders = if (event.kind == Kind.DEBIT) AlipayOrderMatcher.pendingDebits(db, card.id,
                event.amountCents, event.occurredAt, event.merchantRaw, event.channel) else emptyList()
            val sameCard = cardMatches(db, review).filterNot {
                it.id in decision?.independent.orEmpty() ||
                    event.kind == Kind.DEBIT && CmbNotificationGuard.otherWallet(it, event.channel)
            }
            val wallet = BankWalletMatcher.walletCandidates(db, event, review)
            if (orders.isNotEmpty() && decision?.ambiguous != true) {
                val order = orders.singleOrNull()
                if (order?.confirmed == true && wallet.isEmpty() && sameCard.all { it.id == order.tx.id }) {
                    val id = order.tx.id
                    check(dao.addCaptureRole(id, CaptureRole.BANK_NOTIFY.bit) == 1)
                    BankWalletMatcher.settlePurchase(db, id)
                    dao.addReview(review.copy(originTxId = id, resolved = true))
                    audit(db, event, token, "merge", id, card.id, PayChannel.ALIPAY)
                    return@withIngestLock Outcome.MERGED
                }
                dao.addReview(review.copy(originTxId = order?.tx?.id ?: 0L))
                audit(db, event, token, "held", null, card.id)
                return@withIngestLock Outcome.HELD
            }
            if (decision?.ambiguous == true || sameCard.isNotEmpty() || wallet.size > 1 || wallet.singleOrNull()?.confident == false) {
                val origin = if (decision?.ambiguous == true) decision.origin else (sameCard + wallet.map { it.tx }).singleOrNull()?.id
                val detail = when {
                    decision?.ambiguous == true || sameCard.isNotEmpty() || wallet.size < 2 || wallet.any { !it.confident } -> ""
                    wallet.all { it.wechatNotice } -> CHECK_WECHAT
                    wallet.all { !it.wechatNotice && AlipayNoticeMatcher.isWalletNotice(it.tx) } &&
                        campusTarget(db, event) == null -> CHECK_ALIPAY
                    else -> ""
                }
                dao.addReview(review.copy(originTxId = origin ?: 0L, fundingHint = review.fundingHint + detail))
                audit(db, event, token, "held", null, card.id)
                return@withIngestLock Outcome.HELD
            }
            val candidate = wallet.singleOrNull()
            if (candidate != null) {
                val original = candidate.tx
                val channel = if (candidate.wechatNotice) {
                    check(WeChatCmbMatcher.moveToCard(db, original, review, null, noticeChannel = channel(event)))
                    PayChannel.WECHAT
                } else {
                    val source = BankWalletMatcher.moveToCard(db, original, card.id, event)
                    dao.addReview(review.copy(resolved = true, originTxId = original.id))
                    source
                }
                audit(db, event, token, "merge", original.id, card.id, channel)
                Outcome.MERGED
            } else {
                insert(db, card.id, event, token)
                Outcome.INSERTED
            }
        }

    private suspend fun cardMatches(
        db: AppDatabase, review: SyncReviewEntity, includeHeld: Boolean = false,
    ): List<TransactionEntity> {
        val from = review.occurredAt - CmbNotificationGuard.WINDOW_MS
        val to = review.occurredAt + CmbNotificationGuard.WINDOW_MS
        val kind = if (review.isCredit) "BANK_CREDIT" else DEBIT_EVENT
        val nearby = db.rawCaptureEventDao().recentNotifications(from, to, review.amountCents, kind)
        val related = if (includeHeld) TimedBankNotice.reviewEvents(db, kind, review) else emptyList()
        val ids = (nearby + related).mapNotNull { it.linkedTransactionId }.distinct()
        val dao = db.transactionDao()
        val rows = dao.findByAmountWithin(review.amountCents, from, to)
        return (rows + if (ids.isEmpty()) emptyList() else dao.findByIds(ids)).distinctBy { it.id }.filter {
            it.amountCents == review.amountCents && it.reviewStatus != ReviewStatus.IGNORED &&
                CmbNotificationGuard.onCard(it, review.accountId, review.isCredit)
        }
    }

    suspend fun matches(db: AppDatabase, review: SyncReviewEntity): List<TransactionEntity> {
        val event = movement(review)
        if (event.kind == Kind.REFUND) return emptyList()
        val ids = choices(event, db.accountDao().getEnabled()).map { it.id }
            .filter { review.accountId == 0L || review.accountId == it }
        val same = ids.flatMap { cardMatches(db, review.copy(accountId = it), includeHeld = true) }
            .filterNot { event.kind == Kind.DEBIT && CmbNotificationGuard.otherWallet(it, event.channel) }
        if (review.accountId == 0L || ids.isEmpty()) return same
        val orders = if (event.kind == Kind.DEBIT) AlipayOrderMatcher.pendingDebits(db, review.accountId,
            event.amountCents, event.occurredAt, event.merchantRaw, event.channel).map { it.tx } else emptyList()
        return (same + orders + BankWalletMatcher.walletCandidates(db, event, review).map { it.tx }).distinctBy { it.id }
    }

    private suspend fun pendingWechat(db: AppDatabase, review: SyncReviewEntity): BankMovement? {
        if (!isWechatConflict(review) || review.resolved) return null
        val event = movement(review)
        if (event.kind != Kind.DEBIT || event.cardLast4 == null || event.channel == PayChannel.ALIPAY ||
            choices(event, db.accountDao().getEnabled()).singleOrNull()?.id != review.accountId ||
            campusTarget(db, event) != null || cardMatches(db, review).isNotEmpty() ||
            db.transactionDao().findByDedupHash(review.dedupHash.substringAfterLast(':')) != null) return null
        return event
    }

    suspend fun confirmWechatInTx(db: AppDatabase, review: SyncReviewEntity, tx: TransactionEntity) {
        val event = pendingWechat(db, review) ?: return
        if (!WeChatCmbMatcher.moveToCard(db, tx, review, null)) return
        db.transactionDao().resolveReview(review.dedupHash, tx.id)
        audit(db, event.copy(channel = PayChannel.WECHAT), review.dedupHash.substringAfterLast(':'), "wechat-detail", tx.id)
    }

    suspend fun postIndependentInTx(db: AppDatabase, review: SyncReviewEntity): Boolean {
        val event = pendingWechat(db, review) ?: return false
        if (BankWalletMatcher.walletCandidates(db, event, review).isNotEmpty()) return false
        val id = insert(db, review.accountId, event, review.dedupHash.substringAfterLast(':'))
        db.transactionDao().resolveReview(review.dedupHash, id)
        return true
    }

    private suspend fun insert(db: AppDatabase, card: Long, event: BankMovement, token: String): Long {
        val target = campusTarget(db, event)
        val credit = event.kind == Kind.CREDIT
        val signal = CaptureSignal(
            source = CaptureSource.BANK_APP_NOTIF, packageName = event.bank.packageName,
            type = when {
                credit -> TxType.INCOME
                target != null -> TxType.TRANSFER
                else -> TxType.EXPENSE
            },
            accountId = card, targetAccountId = target?.id, amountCents = event.amountCents,
            effectiveAmountCents = if (target == null) event.amountCents else 0L,
            fixedCategoryId = if (target == null) null else "social_transfer",
            merchantRaw = event.merchantRaw, itemTitle = event.merchantRaw.ifBlank {
                (event.channel?.label ?: event.bank.label) + if (credit) "入账" else "扣款"
            },
            dedupHash = token, occurredAt = event.occurredAt, applyBalanceDelta = true,
        )
        val result = UnifiedLedgerWriter.ingestInTx(db, signal)
        check(result is UnifiedLedgerWriter.ItemOutcome.Inserted)
        if (!credit) check(db.transactionDao().linkPayment(result.entity.id, channel(event).name) == 1)
        audit(db, event, token, "insert", result.entity.id, card)
        if (!credit) BankWalletMatcher.linkPendingAlipayOrder(db, result.entity.id)
        return result.entity.id
    }

    private suspend fun refund(db: AppDatabase, card: Long, event: BankMovement, token: String): Pair<Outcome, Long> {
        val dao = db.transactionDao()
        val origin = event.channel?.let { channel ->
            val paid = dao.findByAmountWithin(event.amountCents,
                event.occurredAt - TimeWindows.refundWindowMs(), event.occurredAt).filter { it.accountId == card }
            BankWalletMatcher.refundOrigin(db, paid, event.amountCents, event.merchantRaw, channel)
        }
        val request = AccountRefundLedger.Request(
            accountId = card, amountCents = event.amountCents, occurredAt = event.occurredAt,
            title = event.merchantRaw.ifBlank { event.bank.label } + "退款", merchantHint = event.merchantRaw,
            dedupHash = token, captureSource = CaptureSource.BANK_APP_NOTIF, packageName = event.bank.packageName,
            requireBillEvidence = true, anchorOriginId = origin?.id?.takeIf { dao.findRefundsOf(it).isEmpty() },
        )
        val result = event.noticeTime?.let {
            TimedBankNotice(it, card, channel(event)).refundInTx(db, "BANK_REFUND", request)
        } ?: AccountRefundLedger.recordInTx(db, request)
        return when (result) {
            is AccountRefundLedger.Result.Linked -> Outcome.INSERTED to result.refundTxId
            is AccountRefundLedger.Result.NeedsReview -> Outcome.HELD to result.refundTxId
            is AccountRefundLedger.Result.Unmatched -> Outcome.HELD to 0L
            is AccountRefundLedger.Result.Duplicate -> Outcome.REPLAY to 0L
        }
    }

    suspend fun ignore(db: AppDatabase, key: String): Boolean = UnifiedLedgerWriter.withIngestLock(db) {
        if (!owns(key) || db.transactionDao().review(key)?.resolved != false) return@withIngestLock false
        db.transactionDao().resolveReview(key, 0L)
        true
    }

    suspend fun resolve(db: AppDatabase, key: String, mergeId: Long?, choice: Long? = null): Boolean =
        UnifiedLedgerWriter.withIngestLock(db) {
            val dao = db.transactionDao()
            val review = dao.review(key)?.takeIf { owns(key) && !it.resolved } ?: return@withIngestLock false
            val event = movement(review)
            val token = key.substringAfterLast(':')
            val cards = choices(event, db.accountDao().getEnabled())
            val id = if (mergeId != null) {
                val tx = matches(db, review).singleOrNull { it.id == mergeId } ?: return@withIngestLock false
                val channel = if (cards.none { it.id == tx.accountId || it.id == tx.targetAccountId }) {
                    val card = cards.singleOrNull { it.id == review.accountId } ?: return@withIngestLock false
                    BankWalletMatcher.moveToCard(db, tx, card.id, event)
                } else {
                    check(dao.addCaptureRole(tx.id, CaptureRole.BANK_NOTIFY.bit) == 1)
                    if (tx.alipayBillKey != null) PayChannel.ALIPAY else event.channel
                }
                audit(db, event.copy(channel = channel), token, "confirmed", tx.id)
                tx.id
            } else {
                val selected = if (review.accountId == 0L) choice else review.accountId
                val card = cards.singleOrNull { it.id == selected } ?: return@withIngestLock false
                if (dao.findByDedupHash(token) != null) return@withIngestLock false
                if (event.kind == Kind.REFUND) refund(db, card.id, event, token).second
                else insert(db, card.id, event, token)
            }
            dao.resolveReview(key, id)
            true
        }

    private suspend fun audit(
        db: AppDatabase, event: BankMovement, token: String, action: String, id: Long?,
        card: Long? = null, pairedChannel: PayChannel? = event.channel,
    ) {
        val proof = if (card != null && event.noticeTime != null)
            TimedBankNotice(event.noticeTime, card, channel(event)).evidence else ""
        db.rawCaptureEventDao().insert(RawCaptureEventEntity(
            eventKind = "BANK_" + event.kind.name, source = CaptureSource.BANK_APP_NOTIF,
            packageName = event.bank.packageName, parsedAmountCents = event.amountCents,
            rawTextSanitized = "notice=$token channel=${pairedChannel?.name ?: "-"} decision=$action$proof",
            linkedTransactionId = id, capturedAt = event.occurredAt,
        ))
    }
}
