package com.quietledger.app.feature.capture

import android.app.Notification
import android.os.UserHandle
import android.service.notification.NotificationListenerService.REASON_APP_CANCEL
import android.service.notification.StatusBarNotification
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.engine.notify.BankNoticeTime
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.model.DedupHash

/** 仅跟踪招行米推 → 应用主动撤回 → 自有通道补发。监听器主线程按回调次序处理，不等待异步写账。 */
internal class CmbPushReplacement {
    data class Original(val digest: String, val time: BankNoticeTime)

    private data class Candidate(
        val key: String, val id: Int, val user: UserHandle, val received: Long, val original: Original, val payment: String,
        val ambiguous: Boolean, val removed: Long? = null,
    )

    // 只认紧邻的一次替换。任何新的招行投递都会消费或作废上一个候选，不留通知原文。
    private var candidate: Candidate? = null

    fun clear() { candidate = null }

    fun removed(sbn: StatusBarNotification, reason: Int, now: Long) {
        val old = candidate ?: return
        candidate = if (reason == REASON_APP_CANCEL && !old.ambiguous && old.removed == null &&
            old.key == sbn.key && old.id == sbn.id && old.user == sbn.user && old.original.time.postedAt == sbn.postTime &&
            now - old.received in 0..CmbNotificationGuard.WINDOW_MS
        ) old.copy(removed = now) else null
    }

    fun posted(sbn: StatusBarNotification, event: NotifyEvent?, digest: String?, now: Long): Original? {
        val old = candidate
        clear()
        if (sbn.packageName != PackageWhitelist.CMB || sbn.key.isNullOrBlank() || digest.isNullOrBlank() ||
            event !is NotifyEvent.CmbDebit || event.isRepayment ||
            event.channel == Channel.UNKNOWN || event.channel == Channel.OTHER ||
            sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val time = event.noticeTime ?: return null
        if (time.folded || time.multiplicity != 1 || time.postedAt != sbn.postTime) return null
        val channel = sbn.notification.channelId ?: return null
        // 同时核对完整正文摘要和解析结果，防止标题里的尾号、商户等信息冲突。
        val payment = DedupHash.sha256Hex(time.bodyHash, time.orderHash.orEmpty(), event.cardLast4, event.amountCents.toString(),
            event.channel.name, event.merchantRaw)
        val prior = old?.original?.time
        val same = old != null && prior != null && old.user == sbn.user && old.payment == payment &&
            now - old.received in 0..CmbNotificationGuard.WINDOW_MS &&
            time.postedAt - prior.postedAt in 0..CmbNotificationGuard.WINDOW_MS &&
            time.occurredAt / 60_000 == prior.occurredAt / 60_000
        if (channel.startsWith(MI_PREFIX) && channel.length > MI_PREFIX.length) {
            // 两条相同米推先后到达，无法确定撤销的是哪一笔的副本。
            candidate = Candidate(sbn.key, sbn.id, sbn.user, now, Original(digest, time), payment, ambiguous = same)
            return null
        }
        val removed = old?.removed ?: return null
        return if (same && channel == "channelId4oppoandroidp" && old.key != sbn.key && old.id != sbn.id &&
            now - removed in 0..REISSUE_MS) old.original else null
    }

    private companion object {
        const val MI_PREFIX = "mipush|cmb.pb|"
        const val REISSUE_MS = 250L
    }
}
