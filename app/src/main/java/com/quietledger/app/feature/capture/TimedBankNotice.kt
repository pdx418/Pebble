package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.engine.notify.BankNoticeTime
import com.quietledger.app.core.model.DedupHash
import kotlin.math.abs

/** 只对有可信交易时间的银行通知补充证据。原始订单号和通知正文均不写入数据库。 */
internal class TimedBankNotice(
    private val time: BankNoticeTime,
    account: Long,
    private val channel: Channel,
    repayment: Boolean = false,
) {
    private val scope = "$account/${if (repayment) "repay" else "normal"}"
    private val order = time.orderHash ?: "-"
    private val second = if (time.hasSeconds) time.occurredAt / 1000 else -1L

    // 审计记录按交易时间检索。单独保留投递时间，避免把后一次投递的秒数当作新的交易秒数。
    val evidence = " clock=$scope/${channel.name}/${time.postedAt}/$second/$order/${time.bodyHash}/${time.occurrence}"

    data class Decision(
        val replay: RawCaptureEventEntity? = null,
        val independent: Set<Long> = emptySet(),
        val ambiguous: Boolean = false,
        val origin: Long? = null,
    )

    private data class Previous(
        val raw: RawCaptureEventEntity, val scope: String, val channel: String, val posted: Long, val second: Long,
        val order: String, val body: String, val occurrence: Int,
    )

    /** 不改变其他来源的五秒保护。不同订单、明确到秒的不同时间、不同渠道及折叠多行各自入账。 */
    suspend fun check(db: AppDatabase, kind: String, cents: Long): Decision {
        val at = time.occurredAt
        val start = at / MINUTE * MINUTE
        val guard = CmbNotificationGuard.WINDOW_MS
        val previous = db.rawCaptureEventDao().recentNotifications(
            minOf(start, at - guard), maxOf(start + MINUTE - 1, at + guard), cents, kind,
        ).mapNotNull(::read).filter { it.scope == scope }
        val independent = mutableSetOf<Long>()
        val possible = previous.filter { old ->
            val sameOrder = order != "-" && order == old.order
            val different = old.raw.capturedAt / MINUTE != at / MINUTE ||
                channel != Channel.UNKNOWN && old.channel != Channel.UNKNOWN.name && old.channel != channel.name ||
                second >= 0 && old.second >= 0 && second != old.second ||
                order != "-" && old.order != "-" && order != old.order ||
                !sameOrder && time.folded && old.posted == time.postedAt && old.body != time.bodyHash ||
                !sameOrder && time.multiplicity > 1 && old.body == time.bodyHash && old.occurrence != time.occurrence
            if (different && "decision=held" !in old.raw.rawTextSanitized) old.raw.linkedTransactionId?.let(independent::add)
            !different
        }
        val matching = possible.filter {
            it.channel == channel.name && (it.body == time.bodyHash || order != "-" && it.order == order)
        }
        val only = matching.singleOrNull()
        // 同一自然分钟内的两次普通投递保留各自的系统身份。只有独立凭据或明显延后且唯一的同文重发才自动拦截。
        if (only != null && (order != "-" && only.order == order || second >= 0 && only.second == second ||
                abs(only.posted - time.postedAt) >= MINUTE)) {
            return Decision(replay = only.raw)
        }
        val uncertain = possible.filter {
            abs(it.posted - time.postedAt) >= MINUTE ||
                it.body == time.bodyHash && (it.posted / MINUTE != start / MINUTE || time.postedAt / MINUTE != start / MINUTE)
        }
        return Decision(independent = independent, ambiguous = uncertain.isNotEmpty(),
            origin = uncertain.singleOrNull()?.raw?.linkedTransactionId)
    }

    /** 退款沿用按原单冲销的规则。先挡住已处理的通知，避免同一笔未匹配退款被多次送去核对。 */
    suspend fun refundInTx(
        db: AppDatabase, kind: String, request: AccountRefundLedger.Request, traceId: Long? = null,
    ): AccountRefundLedger.Result {
        val decision = check(db, kind, request.amountCents)
        if (decision.replay != null) return AccountRefundLedger.Result.Duplicate("退款通知重发")
        val result = AccountRefundLedger.recordInTx(db, request)
        val linked = when (result) {
            is AccountRefundLedger.Result.Duplicate -> return result
            is AccountRefundLedger.Result.Linked -> result.refundTxId
            is AccountRefundLedger.Result.NeedsReview -> result.refundTxId
            is AccountRefundLedger.Result.Unmatched -> null
        }
        val audit = db.rawCaptureEventDao()
        val suffix = " notice=${request.dedupHash}$evidence"
        if (traceId != null) audit.finishNotification(traceId, linked, suffix)
        else audit.insert(RawCaptureEventEntity(
            eventKind = kind, source = request.captureSource, packageName = request.packageName,
            rawTextSanitized = suffix, parsedAmountCents = request.amountCents, linkedTransactionId = linked,
            capturedAt = request.occurredAt,
        ))
        return result
    }

    companion object {
        private const val MINUTE = 60_000L

        private fun read(raw: RawCaptureEventEntity): Previous? {
            val parts = raw.rawTextSanitized.substringAfter(" clock=", "").substringBefore(' ').split('/')
            if (parts.size != 8) return null
            return Previous(raw, "${parts[0]}/${parts[1]}", parts[2], parts[3].toLongOrNull() ?: return null,
                parts[4].toLongOrNull() ?: return null, parts[5], parts[6], parts[7].toIntOrNull() ?: return null)
        }

        /** 仅为已有待核对通知还原同文候选。重推可能落在整分，原来的两笔却都在五秒以外。 */
        suspend fun reviewEvents(db: AppDatabase, kind: String, review: SyncReviewEntity): List<RawCaptureEventEntity> {
            val start = review.occurredAt / MINUTE * MINUTE
            val events = db.rawCaptureEventDao().recentNotifications(start, start + MINUTE - 1, review.amountCents, kind)
                .mapNotNull(::read)
            val marker = "notice=${review.dedupHash.substringAfterLast(':')} "
            val held = events.firstOrNull {
                marker in it.raw.rawTextSanitized && "decision=held " in it.raw.rawTextSanitized
            } ?: return emptyList()
            return events.filter {
                it.scope == held.scope && it.channel == held.channel && it.body == held.body &&
                    it.raw.linkedTransactionId != null && "decision=held" !in it.raw.rawTextSanitized
            }.map { it.raw }
        }

        /** 无系统键的调用仍要区分同一批里的相同行，不能用交易整分替换投递时刻。 */
        fun identity(time: BankNoticeTime): String =
            DedupHash.sha256Hex(time.postedAt.toString(), time.bodyHash, time.occurrence.toString())
    }
}
