package com.quietledger.app.core.engine.notify

import android.app.Notification
import android.service.notification.StatusBarNotification
import com.quietledger.app.core.database.entity.PendingSignalEntity
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TimeWindows

/**
 * `StatusBarNotification` → [NotificationPayload] 的唯一转换点。只做文本搬运、不做判定；
 * 折叠通知的金额常在 `EXTRA_TEXT_LINES` 或同 `groupKey` 子通知里，`groupKey == null` 时不合并外部通知。
 */
object NotificationPayloadReader {

    /** 系统同时投递子通知时，摘要只是展示副本。只检查分组元数据，绝不展开其他通知正文。 */
    internal fun readBank(sbn: StatusBarNotification, active: () -> List<StatusBarNotification>): NotificationPayload? {
        fun summary(n: StatusBarNotification) = n.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0
        if (summary(sbn) && active().any {
                it.packageName == sbn.packageName && !summary(it) &&
                    GroupMergeRules.shouldMerge(sbn.groupKey, sbn.key, it.groupKey, it.key)
            }) return null
        return read(sbn)
    }

    fun read(sbn: StatusBarNotification, active: List<StatusBarNotification> = emptyList()): NotificationPayload {
        val own = extract(sbn)
        val self = NotificationNotice(sbn.packageName, sbn.key, sbn.groupKey, own.title, own.text, own.lines)
        if (BankApp.forPackage(sbn.packageName) != null) return assemblePayload(self, emptyList(), sbn.postTime)
        // 先筛后读：白名单外包名与不同组通知不进候选集，extract 绝不触碰它们的 extras。
        val siblings = active.filter {
            it.packageName == sbn.packageName && PackageWhitelist.isAllowed(it.packageName) && sbn.groupKey != null &&
                GroupMergeRules.shouldMerge(sbn.groupKey, sbn.key, it.groupKey, it.key)
        }
        return assemblePayload(self, listOf(self) + siblings.map { it.asNotice(extract(it)) }, sbn.postTime)
    }

    private fun StatusBarNotification.asNotice(e: Extracted) =
        NotificationNotice(packageName, key, groupKey, e.title, e.text, e.lines)
    private class Extracted(val title: String, val text: String, val lines: List<String>)

    private fun extract(sbn: StatusBarNotification): Extracted {
        val extras = sbn.notification?.extras ?: return Extracted("", "", emptyList())
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }.orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        return Extracted(
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(),
            lines.ifEmpty { if (bigText.isNotBlank()) listOf(bigText) else emptyList() })
    }

    /** 电商信号 → `pending_signals` 实体；`consumed` 恒为 false，交由融合引擎消费。 */
    fun toEntity(event: NotifyEvent.EcommerceSignal): PendingSignalEntity =
        signalEntity(event.signal.source, event.signal.merchantHint, event.signal.packageName, event.signal.capturedAt)

    /** 页面/无障碍抓到的纯文本也复用同一入口，避免各处重复 +60s 计算。 */
    fun signalEntity(
        source: SignalSource, merchantHint: String, packageName: String, capturedAt: Long
    ): PendingSignalEntity = PendingSignalEntity(
        source = source, merchantHint = merchantHint, packageName = packageName,
        capturedAt = capturedAt, expiresAt = capturedAt + TimeWindows.SIGNAL_EXPIRE_MS, consumed = false)
}
