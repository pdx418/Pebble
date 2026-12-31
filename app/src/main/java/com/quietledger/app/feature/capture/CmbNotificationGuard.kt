package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.cmb.CmbQueryParser
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.notify.BankNoticeTime
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.CmbCaptureCoordinator.Outcome
import com.quietledger.app.feature.capture.accessibility.AlipayOrderMatcher

/** 只在统一入账事务中使用。通知身份能证明重放，短时间同额只能证明值得核对。 */
object CmbNotificationGuard {
    const val WINDOW_MS = 5_000L
    private const val PREFIX = "cmb-notice:"
    data class Trace(val id: Long? = null, val identity: String? = null)

    fun isNotice(review: SyncReviewEntity) = review.dedupHash.startsWith(PREFIX)
    fun isRepayment(review: SyncReviewEntity) = review.dedupHash.startsWith("${PREFIX}repay:")
    fun transactionHash(review: SyncReviewEntity) = review.dedupHash.substringAfterLast(':')

    internal fun debitKey(token: String) = PREFIX + "debit:$token"

    internal fun otherWallet(tx: TransactionEntity, channel: PayChannel?): Boolean = when (channel) {
        PayChannel.WECHAT -> tx.alipayBillKey != null || tx.paymentChannel == PayChannel.ALIPAY.name
        PayChannel.ALIPAY -> tx.wechatBillKey != null || tx.paymentChannel in setOf("WECHAT", "TENPAY")
        null -> false
    }

    internal fun onCard(tx: TransactionEntity, card: Long, credit: Boolean): Boolean =
        tx.refundOfTxId == null && when (tx.type) {
            TxType.TRANSFER -> (if (credit) tx.targetAccountId else tx.accountId) == card
            else -> tx.accountId == card && tx.type == (if (credit) TxType.INCOME else TxType.EXPENSE)
        }

    // 跨来源合并会保留另一来源的流水时间，也要回查通知时间和已关联的流水。
    private suspend fun recent(db: AppDatabase, review: SyncReviewEntity): List<RawCaptureEventEntity> {
        val at = review.occurredAt
        val kind = if (review.isCredit) LedgerCaptureBridge.EVENT_CMB_CREDIT else LedgerCaptureBridge.EVENT_CMB_DEBIT
        return db.rawCaptureEventDao().recentNotifications(at - WINDOW_MS, at + WINDOW_MS, review.amountCents, kind)
            .filter { it.linkedTransactionId != null && "decision=held" !in it.rawTextSanitized }
    }

    suspend fun matches(db: AppDatabase, review: SyncReviewEntity): List<TransactionEntity> {
        val kind = if (review.isCredit) LedgerCaptureBridge.EVENT_CMB_CREDIT else LedgerCaptureBridge.EVENT_CMB_DEBIT
        val nearby = matches(db, review, recent(db, review) + TimedBankNotice.reviewEvents(db, kind, review))
        return (nearby + alipayOrders(db, review).map { it.tx }).distinctBy { it.id }
    }

    private suspend fun alipayOrders(
        db: AppDatabase, review: SyncReviewEntity, hint: Channel = CmbQueryParser.paymentChannel(review.merchantRaw),
    ): List<AlipayOrderMatcher.NoticeMatch> {
        if (review.isCredit || isRepayment(review)) return emptyList()
        val channel = when (hint) {
            Channel.ALIPAY -> PayChannel.ALIPAY
            Channel.UNKNOWN -> null
            else -> return emptyList()
        }
        return AlipayOrderMatcher.pendingDebits(db, review.accountId, review.amountCents,
            review.occurredAt, review.merchantRaw, channel)
    }

    private suspend fun matches(
        db: AppDatabase, review: SyncReviewEntity, events: List<RawCaptureEventEntity>,
    ): List<TransactionEntity> {
        val at = review.occurredAt
        val dao = db.transactionDao()
        val ids = events.mapNotNull { it.linkedTransactionId }.distinct()
        val rows = dao.findByAmountWithin(review.amountCents, at - WINDOW_MS, at + WINDOW_MS)
        return (rows + if (ids.isEmpty()) emptyList() else dao.findByIds(ids)).distinctBy { it.id }
            .filter { it.amountCents == review.amountCents && it.reviewStatus != ReviewStatus.IGNORED &&
                onCard(it, review.accountId, review.isCredit) }
    }

    internal suspend fun recordInTx(
        db: AppDatabase, card: Long, cents: Long, at: Long, merchant: String, credit: Boolean,
        repayment: Boolean, trace: Trace, time: BankNoticeTime? = null, channel: Channel = Channel.UNKNOWN,
        write: suspend (String) -> Outcome,
    ): Outcome {
        val dao = db.transactionDao()
        val audit = db.rawCaptureEventDao()
        val kind = when {
            credit -> "credit"
            repayment -> "repay"
            else -> "debit"
        }
        // 无可靠系统身份时仅对完全相同的事件幂等。卡、方向、折叠行均隔离。
        val timed = time?.let { TimedBankNotice(it, card, channel, repayment) }
        val eventKind = if (credit) LedgerCaptureBridge.EVENT_CMB_CREDIT else LedgerCaptureBridge.EVENT_CMB_DEBIT
        val token = DedupHash.sha256Hex("cmb", card.toString(), kind, cents.toString(), merchant,
            trace.identity ?: time?.let(TimedBankNotice::identity) ?: at.toString())
        val key = "$PREFIX$kind:$token"
        suspend fun finish(result: Outcome, action: String, linked: Long? = result.transactionId): Outcome {
            // 同一通知的多次回放只算一份原始证据。
            val proof = timed?.takeUnless { action.endsWith("replay") }?.evidence.orEmpty()
            val suffix = " notice=$token decision=$action$proof"
            if (trace.id != null) audit.finishNotification(trace.id, linked, suffix)
            else if (proof.isNotEmpty()) audit.insert(RawCaptureEventEntity(
                eventKind = eventKind, source = CaptureSource.CMB_APP_NOTIF, packageName = PackageWhitelist.CMB,
                rawTextSanitized = suffix, parsedAmountCents = cents, linkedTransactionId = linked, capturedAt = at,
            ))
            return result
        }
        val oldTitle = when {
            credit -> "$merchant#入账"
            repayment -> merchant.ifBlank { "花呗还款" } + "#还款"
            else -> merchant
        }
        val exact = dao.findByDedupHash(token)
            ?: dao.findByDedupHash(DedupHash.txHash(time?.postedAt ?: at, cents, oldTitle))?.takeIf {
                onCard(it, card, credit) && (time == null || it.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit != 0)
            }
        if (exact != null) return finish(Outcome(exact.id, deduplicated = true), "replay")
        val held = dao.review(key) ?: dao.review(token)?.takeIf { it.fundingHint == WeChatCmbMatcher.CARD_REVIEW }
        if (held != null) return finish(Outcome(skippedReason = "已核对或待核对"), "held-replay",
            held.originTxId.takeIf { it > 0 })
        val review = SyncReviewEntity(key, card, cents, at, merchant, credit, false, 0L)
        val decision = timed?.check(db, eventKind, cents)
        decision?.replay?.let { prior ->
            val id = prior.linkedTransactionId
            if (id == null || "decision=held" in prior.rawTextSanitized)
                return finish(Outcome(skippedReason = "已核对或待核对"), "held-replay", id)
            return finish(Outcome(id, deduplicated = true), "replay")
        }
        val events = recent(db, review)
        val route = when (channel) {
            Channel.WECHAT, Channel.TENPAY -> PayChannel.WECHAT
            Channel.ALIPAY -> PayChannel.ALIPAY
            else -> null
        }
        val nearby = matches(db, review, events)
            .filterNot { it.id in decision?.independent.orEmpty() || !credit && !repayment && otherWallet(it, route) }.associateBy { it.id }
        for (entry in events) {
            val id = entry.linkedTransactionId ?: continue
            if (id in nearby && "notice=$token " in entry.rawTextSanitized) {
                return finish(Outcome(id, deduplicated = true), "replay")
            }
        }
        val orders = alipayOrders(db, review, channel)
        if (orders.isNotEmpty() && decision?.ambiguous != true) {
            val order = orders.singleOrNull()
            if (order?.confirmed == true && nearby.keys.all { it == order.tx.id }) {
                val id = order.tx.id
                check(dao.addCaptureRole(id, CaptureRole.BANK_NOTIFY.bit) == 1)
                BankWalletMatcher.settlePurchase(db, id)
                dao.addReview(review.copy(originTxId = id, resolved = true))
                return finish(Outcome(id, deduplicated = true), "merge")
            }
            val origin = order?.tx?.id
            dao.addReview(review.copy(originTxId = origin ?: 0L))
            return finish(Outcome(skippedReason = "支付宝银行卡订单待核对"), "held", origin)
        }
        if (nearby.isNotEmpty() || decision?.ambiguous == true) {
            val origin = if (decision?.ambiguous == true) decision.origin else nearby.keys.singleOrNull()
            dao.addReview(review.copy(originTxId = origin ?: 0L))
            return finish(Outcome(skippedReason = "疑似重复，待核对"), "held", origin)
        }
        val result = write(token)
        return finish(result, when {
            result.inserted -> "insert"
            result.transactionId == null -> "held"
            else -> "merge"
        })
    }
}
