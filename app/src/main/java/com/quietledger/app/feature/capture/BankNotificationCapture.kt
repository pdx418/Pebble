package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotificationRouter
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement
import com.quietledger.app.core.model.DedupHash
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 仅保留折叠行的摘要及出现次数，整个批次完成前不推进快照。 */
internal class BankNotificationCapture {
    private val mutex = Mutex()
    private val snapshots = linkedMapOf<String, Pair<Long, Set<String>>>()

    suspend fun receive(
        db: AppDatabase, bank: BankApp, key: String, postedWhen: Long, read: () -> NotificationPayload?,
    ): List<BankNotificationLedger.Outcome> = mutex.withLock {
        if (BankNotificationLedger.cards(bank, db.accountDao().getEnabled()).isEmpty()) return@withLock emptyList()
        val payload = read() ?: return@withLock emptyList()
        if (payload.packageName != bank.packageName) return@withLock emptyList()
        val events = NotificationRouter.routeAll(payload).filterIsInstance<BankMovement>()
        if (events.isEmpty()) return@withLock emptyList()

        val at = postedWhen.takeIf { it > 0 } ?: payload.postTime
        val snapshotKey = DedupHash.sha256Hex(bank.packageName, key)
        snapshots.entries.removeAll { payload.postTime - it.value.first > NotificationIdentityCache.DEFAULT_TIMED_TTL_MS }
        val previous = snapshots[snapshotKey]?.second.orEmpty()
        val counts = mutableMapOf<String, Int>()
        val current = mutableSetOf<String>()
        val results = mutableListOf<BankNotificationLedger.Outcome>()
        var failed = false
        for (event in events) {
            val identity = DedupHash.sha256Hex(snapshotKey, event.cardLast4.orEmpty(), event.kind.name,
                event.amountCents.toString())
            val row = DedupHash.sha256Hex(identity, event.merchantRaw, event.channel?.name.orEmpty()) +
                event.noticeTime?.bodyHash.orEmpty()
            val occurrence = counts.getOrDefault(row, 0)
            counts[row] = occurrence + 1
            val fingerprint = "$row/$occurrence"
            current += fingerprint
            if (key.isNotEmpty() && events.size > 1 && fingerprint in previous) continue
            // 旧版单条只有系统身份。带时间的明细还需区分同一系统键下不同交易秒数或订单。
            val discriminator = if (events.size == 1 && event.noticeTime == null) identity else fingerprint
            val token = DedupHash.sha256Hex("bank", discriminator, at.toString())
            val legacy = if (events.size == 1 && event.noticeTime != null)
                DedupHash.sha256Hex("bank", identity, at.toString()) else null
            try {
                results += BankNotificationLedger.record(db, event, token, legacy)
            } catch (error: android.database.SQLException) {
                IngestFailures.record(IngestFailures.Item(bank.label + "通知", event.occurredAt, event.amountCents), error)
                // 批内其他独立流水仍可入账。整个快照不推进，重送时由持久化身份拦截已成功的行。
                failed = true
            }
        }
        if (key.isNotEmpty() && !failed) {
            snapshots.remove(snapshotKey)
            if (snapshots.size >= NotificationIdentityCache.DEFAULT_MAX_ENTRIES) snapshots.remove(snapshots.keys.first())
            snapshots[snapshotKey] = payload.postTime to current
        }
        results
    }

    suspend fun removed(pkg: String, key: String) = mutex.withLock {
        snapshots.remove(DedupHash.sha256Hex(pkg, key))
    }
}
