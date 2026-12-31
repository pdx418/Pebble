package com.quietledger.app.feature.capture

import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.GroupMergeRules
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotificationPayloadReader
import com.quietledger.app.core.engine.notify.NotificationRouter
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.work.CleanupWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * SPEC §2 的通知采集入口。`onNotificationPosted` **第一行**校验包名白名单，
 * 非白名单直接 `return`——不读 extras、不取文本、不写日志。
 *
 * 数据库生命周期已收拢至 [QuietLedgerApp]（进程级单例）：本服务不再自建或关闭库，
 * 避免 HyperOS 反复解绑通知监听时把微信/支付宝/云闪付三条无障碍服务一并连坐断库。
 */
class LedgerNotificationListener : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val banks = BankNotificationCapture()
    private val cmbReplacement = CmbPushReplacement()

    override fun dump(fd: java.io.FileDescriptor, writer: java.io.PrintWriter, args: Array<out String>?) {
        if (!com.quietledger.app.feature.capture.accessibility.SyncTrace.dump(args, writer)) {
            super.dump(fd, writer, args)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // 兜底确保桥接已装配（正常由 QuietLedgerApp.onCreate 完成；绝不在 onDestroy 卸载共享库）。
        runCatching {
            if (!LedgerCaptureBridge.isInstalled()) {
                LedgerCaptureBridge.install(QuietLedgerApp.sharedDatabase(this))
            }
            if (LedgerCaptureBridge.rulesJson.isBlank()) {
                LedgerCaptureBridge.installRules(rulesJson())
            }
        }.onFailure { Log.w(TAG, "capture bridge fallback init failed: ${it.javaClass.simpleName}") }
        // SPEC §6：采集层拉起时登记每日清理（唯一名 + KEEP，重复 onCreate 不会叠加任务）。
        runCatching { CleanupWorker.schedule(this) }
            .onFailure { Log.w(TAG, "cleanup schedule failed: ${it.javaClass.simpleName}") }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        CaptureHealthNotifier.setListenerConnected(true)
        CaptureHealthNotifier.clear(this)
    }

    override fun onListenerDisconnected() {
        cmbReplacement.clear()
        super.onListenerDisconnected()
        CaptureHealthNotifier.setListenerConnected(false)
        CaptureHealthNotifier.checkOnColdStart(this)
    }

    override fun onDestroy() {
        // 只摘通知监听连接标记并取消本服务协程；绝不卸载或关闭进程共享的 AppDatabase。
        CaptureHealthNotifier.setListenerConnected(false)
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val packageName = sbn?.packageName
        if (packageName == null || !PackageWhitelist.isAllowed(packageName)) return
        val bank = BankApp.forPackage(packageName)
        if (bank != null) {
            scope.launch {
                val db = LedgerCaptureBridge.databaseOrNull() ?: return@launch
                try {
                    val outcomes = banks.receive(db, bank, sbn.key.orEmpty(), sbn.notification?.`when` ?: 0L) {
                        NotificationPayloadReader.readBank(sbn) { activeNotifications?.toList().orEmpty() }
                    }
                    if (outcomes.isNotEmpty()) Log.i(TAG, "bank notification handled: count=${outcomes.size}")
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "bank notification capture failed: ${error.javaClass.simpleName}")
                }
            }
            return
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        val sbnKey = sbn.key.orEmpty()
        val sbnWhen = sbn.notification?.`when` ?: 0L
        val activeAll = runCatching { activeNotifications?.toList().orEmpty() }.getOrDefault(emptyList())
        // 过滤掉此前已被本服务消费过的同组兄弟通知，防止新通知到达时因旧通知仍在通知栏而被拿新 postTime 重读一遍
        // 招行与其他手机银行一样逐条用自己的系统身份和投递时间，摘要有子通知时不再入账。
        val cmb = PackageWhitelist.isCmb(packageName)
        val unseenSiblings = if (cmb) emptyList() else activeAll.filter { other ->
            if (other.packageName != packageName ||
                !GroupMergeRules.shouldMerge(sbn.groupKey, sbnKey, other.groupKey, other.key.orEmpty())
            ) {
                return@filter false
            }
            val otherOwn = runCatching { NotificationPayloadReader.read(other) }.getOrNull() ?: return@filter false
            !recentCache.isDuplicate(
                packageName = other.packageName,
                sbnKey = other.key.orEmpty(),
                notificationWhen = other.notification?.`when` ?: 0L,
                combinedText = otherOwn.combinedText,
                nowElapsedMs = nowElapsed,
            )
        }
        // 同组合并由 GroupMergeRules 兜底：groupKey 为 null 时不会读入任何外部通知文本。
        val payload = runCatching {
            if (cmb) NotificationPayloadReader.readBank(sbn) { activeAll }
            else NotificationPayloadReader.read(sbn, unseenSiblings)
        }.getOrNull() ?: run {
            if (cmb) cmbReplacement.clear()
            return
        }
        // combinedText 会把两条相同明细压成一条。缓存和系统身份都必须保留折叠行次数。
        val identityText = if (cmb && payload.textLines.size > 1)
            payload.textLines.joinToString("\u001f", prefix = payload.title + "\u001f") else payload.combinedText
        if (!recentCache.markIfNew(packageName, sbnKey, sbnWhen, identityText, nowElapsed)) {
            if (cmb) cmbReplacement.clear()
            return
        }
        unseenSiblings.forEach { other ->
            val otherOwn = runCatching { NotificationPayloadReader.read(other) }.getOrNull() ?: return@forEach
            recentCache.markIfNew(
                packageName = other.packageName,
                sbnKey = other.key.orEmpty(),
                notificationWhen = other.notification?.`when` ?: 0L,
                combinedText = otherOwn.combinedText,
                nowElapsedMs = nowElapsed,
            )
        }
        // 折叠通知的每一行是一笔独立扣款，必须逐条落库，不能只取第一条。
        val events = if (cmb) {
            freshCmbEvents(payload, sbnKey, nowElapsed)
        } else NotificationRouter.routeAll(payload)
        // 支付裁决只在主线程算这一次，落库分支直接消费结果（不重复跑正则/关键词闸门）。
        val payments = PaymentCaptureCoordinator.decide(payload)
        val identityTime = sbnWhen.takeIf { it > 0 } ?: payload.postTime
        val cmbDigest = if (cmb && sbnKey.isNotBlank())
            NotificationIdentityCache.digestOf(packageName, sbnKey, identityTime, identityText) else null
        val original = if (cmb) cmbReplacement.posted(sbn, events.singleOrNull(), cmbDigest, nowElapsed) else null
        if (events.isEmpty() && payments.isEmpty()) return
        // 优先使用已缓存在桥接里的规则 JSON，避免高频回调每次重复读 assets。
        val rulesJson = LedgerCaptureBridge.rulesJson.ifBlank { runCatching { rulesJson() }.getOrDefault("") }
        scope.launch {
            val digest = original?.digest ?: cmbDigest ?: if (sbnKey.isNotBlank() && payments.isNotEmpty()) {
                NotificationIdentityCache.digestOf(packageName, sbnKey, identityTime, identityText)
            } else null
            for ((index, event) in events.withIndex()) {
                // 先留脱敏审计（SPEC §2 只记尾号与金额），再转成账单行。
                val traceId = runCatching { LedgerCaptureBridge.persist(event) }
                    .onFailure {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        Log.w(TAG, "capture persist failed: ${it.javaClass.simpleName}")
                    }.getOrNull()
                // 同一折叠通知中两条同金额明细仍须区分。
                val notice = CmbNotificationGuard.Trace(traceId, digest?.let { "$it/$index" })
                // 阶段 20 修复：招行扣款此前只落原始事件、`transactions` 恒 0 行，这里补上转换。
                when (event) {
                    is NotifyEvent.CmbDebit -> runCatching {
                        // 两次投递各留审计。即使补发协程先取得写锁，也按首条身份和时间入账。
                        val debit = if (original == null) event else event.copy(
                            occurredAt = original.time.occurredAt, noticeTime = original.time)
                        bridgeCmb(debit, rulesJson, notice)
                    }
                        .onFailure {
                            if (it is kotlinx.coroutines.CancellationException) throw it
                            if (it is android.database.SQLException) {
                                IngestFailures.record(IngestFailures.Item("招行通知", event.occurredAt, event.amountCents), it)
                            } else Log.w(TAG, "cmb ledger failed: ${it.javaClass.simpleName}")
                        }
                    is NotifyEvent.CmbCredit -> runCatching { bridgeCmbCredit(event, rulesJson, notice) }
                        .onFailure {
                            if (it is kotlinx.coroutines.CancellationException) throw it
                            if (it is android.database.SQLException) {
                                IngestFailures.record(IngestFailures.Item("招行通知", event.occurredAt, event.amountCents), it)
                            } else Log.w(TAG, "cmb credit failed: ${it.javaClass.simpleName}")
                        }
                    is NotifyEvent.CmbRefund -> runCatching { bridgeRefund { db -> CmbCaptureCoordinator.recordRefund(db, event, notice) } }
                        .onFailure {
                            if (it is kotlinx.coroutines.CancellationException) throw it
                            if (it is android.database.SQLException) {
                                IngestFailures.record(IngestFailures.Item("招行通知", event.occurredAt, event.amountCents), it)
                            } else Log.w(TAG, "cmb refund failed: ${it.javaClass.simpleName}")
                        }
                    is NotifyEvent.JdFinanceRefund -> runCatching { bridgeRefund { db -> JdFinanceRefundCoordinator.record(db, event) } }
                        .onFailure {
                            if (it is kotlinx.coroutines.CancellationException) throw it
                            if (it is android.database.SQLException) {
                                IngestFailures.record(IngestFailures.Item("京东退款", event.occurredAt, event.amountCents), it)
                            } else Log.w(TAG, "jd finance refund failed: ${it.javaClass.simpleName}")
                        }
                    is NotifyEvent.EcommerceSignal, is NotifyEvent.BankMovement -> Unit
                }
            }
            // 阶段 10：微信/支付宝走单源直录，缺金额的只留降级标记（不入库，阶段 13 落 pending_signals）。
            runCatching { PaymentCaptureCoordinator.record(payments, digest) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; Log.w(TAG, "payment persist failed: ${it.javaClass.simpleName}") }
                .onSuccess { outcome -> outcome.fallbacks.forEach(::noteFallback) }
        }
    }

    /** 退款事件 → 按账户冲销原支出；数据库未注入时静默跳过。 */
    private suspend fun bridgeRefund(block: suspend (com.quietledger.app.core.database.AppDatabase) -> AccountRefundLedger.Result) {
        val db = LedgerCaptureBridge.databaseOrNull() ?: return
        Log.i(TAG, "refund: ${block(db).javaClass.simpleName}")
    }

    /** 招行事件 → `transactions`；数据库未注入时静默跳过，绝不崩溃（与 [LedgerCaptureBridge] 同约定）。 */
    private suspend fun bridgeCmb(event: NotifyEvent.CmbDebit, rulesJson: String, notice: CmbNotificationGuard.Trace) {
        val db = LedgerCaptureBridge.databaseOrNull() ?: return
        val outcome = CmbCaptureCoordinator.record(db, event, rulesJson, event.occurredAt, notice)
        if (outcome.inserted) {
            Log.i(TAG, "cmb ledger ok filled=${outcome.merchantFilled}")
        } else if (outcome.deduplicated) {
            Log.i(TAG, "cmb ledger dedup")
        } else {
            Log.i(TAG, "cmb ledger skipped")
        }
    }

    /** 招行入账 → `transactions`（INCOME）并累加招行卡余额。 */
    private suspend fun bridgeCmbCredit(event: NotifyEvent.CmbCredit, rulesJson: String, notice: CmbNotificationGuard.Trace) {
        val db = LedgerCaptureBridge.databaseOrNull() ?: return
        val outcome = CmbCaptureCoordinator.recordCredit(db, event, rulesJson, event.occurredAt, notice)
        if (outcome.inserted) {
            Log.i(TAG, "cmb credit ok")
        } else if (outcome.deduplicated) {
            Log.i(TAG, "cmb credit dedup")
        }
    }

    /** assets 里的分类规则；读失败返回空串，由分类器走 `uncategorized` 兜底而不是丢账。 */
    private fun rulesJson(): String = assets.open(RULES_ASSET).bufferedReader().use { it.readText() }

    /** 降级标记的脱敏留痕：仅保留流程状态，绝不写通知原文或商户细节（SPEC §2）。 */
    private fun noteFallback(@Suppress("UNUSED_PARAMETER") decision: CaptureDecision.NeedsAccessibilityFallback) =
        Log.i(TAG, "payment fallback pending")

    // 同一条通知从单行扩展成多行时，只处理新增明细。单行的新推送仍交给身份令牌和 5 秒核对。
    private fun freshCmbEvents(payload: NotificationPayload, key: String, now: Long): List<NotifyEvent> {
        val events = NotificationRouter.routeAll(payload)
        if (key.isBlank()) return events
        val counts = mutableMapOf<String, Int>()
        val rows = events.map { event ->
            val row = when (event) {
                is NotifyEvent.CmbDebit -> event.noticeTime?.bodyHash ?: event.copy(occurredAt = 0L).toString()
                is NotifyEvent.CmbCredit -> event.noticeTime?.bodyHash ?: event.copy(occurredAt = 0L).toString()
                is NotifyEvent.CmbRefund -> event.noticeTime?.bodyHash ?: event.copy(occurredAt = 0L).toString()
                else -> error("非招行事件")
            }
            val digest = NotificationIdentityCache.digestOf(payload.packageName, key, 0, row)
            val occurrence = counts.getOrDefault(digest, 0)
            counts[digest] = occurrence + 1
            "$digest/$occurrence" to event
        }
        if (rows.isEmpty()) return emptyList()
        val previous = synchronized(cmbSnapshots) {
            cmbSnapshots.entries.removeAll { now - it.value.first > NotificationIdentityCache.DEFAULT_TIMED_TTL_MS }
            val old = cmbSnapshots.remove(key)?.second.orEmpty()
            if (cmbSnapshots.size >= NotificationIdentityCache.DEFAULT_MAX_ENTRIES) {
                cmbSnapshots.remove(cmbSnapshots.keys.first())
            }
            cmbSnapshots[key] = now to rows.map { it.first }.toSet()
            old
        }
        return rows.filterNot { rows.size > 1 && it.first in previous }.map { it.second }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?, rankingMap: RankingMap?, reason: Int) {
        removed(sbn, reason)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) = removed(sbn, 0)

    private fun removed(sbn: StatusBarNotification?, reason: Int) {
        if (sbn != null && PackageWhitelist.isCmb(sbn.packageName)) {
            cmbReplacement.removed(sbn, reason, SystemClock.elapsedRealtime())
        }
        if (sbn != null && BankApp.forPackage(sbn.packageName) != null) {
            scope.launch { banks.removed(sbn.packageName, sbn.key.orEmpty()) }
        }
        if (sbn != null) synchronized(cmbSnapshots) { cmbSnapshots.remove(sbn.key) }
    }

    private companion object {
        const val TAG = "LedgerNotify"

        /** 分类规则资产（与 `QuietLedgerApp` / `DemoReplay` / 设置页同一份）。 */
        const val RULES_ASSET = QuietLedgerApp.RULES_ASSET

        /** 进程级通知去重缓存：即使服务被系统短暂重绑，只要进程存活就能拦截同一通知重复投递。 */
        val recentCache = NotificationIdentityCache()
        val cmbSnapshots = linkedMapOf<String, Pair<Long, Set<String>>>()
    }
}
