package com.quietledger.app.feature.settings

import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import com.quietledger.app.feature.capture.CaptureHealthRules
import com.quietledger.app.feature.capture.LedgerNotificationListener

/**
 * 通知和无障碍服务的授权探测与跳转。
 *
 * 判定口径（全部只读系统设置，不写、不申请权限）：
 *
 * - **通知使用权**：`enabled_notification_listeners` 是否含本包组件。
 * - **无障碍服务**：`enabled_accessibility_services` 是否含该组件。该值可能是 `null` / 空串 / 冒号分隔列表，
 *   也可能被某些 ROM 写成带包名的短形式，因此用 `ComponentName.unflattenFromString` 逐项比对，
 *   而不是字符串 `contains`（`contains` 会把 `com.x.Fake` 误判成 `com.x.Fake2` 已启用）。
 * - **无障碍总开关**：[Settings.Secure.ACCESSIBILITY_ENABLED]。它一关，就算单个服务的开关是开的，
 *   服务也完全不工作。这是最容易被误判成「已开启」的情况，所以单列成一个状态。
 */
object CapturePermissions {

    /** 显示通知使用权和唯一的账单读取无障碍服务。 */
    enum class Item { NOTIFICATION, PAYMENT }

    /**
     * 单项状态。
     *
     * - [ENABLED]：授权在、总开关开着，且进程内确实已连接运行。
     * - [BLOCKED_BY_MASTER]：单个开关开着、但无障碍总开关关着，服务完全不工作。
     * - [ENABLED_BUT_NOT_RUNNING]：授权与总开关都在，但进程内服务实例尚未绑定/未连上（如进程被杀后系统
     *   停止主动重绑，或冷启动尚在绑定中）。不能只看设置字符串把它误判成「已开启」。
     * - [DISABLED]：系统设置里未开启。
     */
    enum class State { ENABLED, BLOCKED_BY_MASTER, ENABLED_BUT_NOT_RUNNING, DISABLED }

    /** 一项的快照：给 UI 直接渲染。 */
    data class Entry(
        val item: Item,
        val title: String,
        val subtitle: String,
        val state: State,
    ) {
        /** 是否真的在采集（`BLOCKED_BY_MASTER` 不算）。 */
        val isEffective: Boolean get() = state == State.ENABLED
    }

    /** 两项一起的快照 + 总开关状态。 */
    data class Snapshot(
        val masterEnabled: Boolean,
        val entries: List<Entry>,
    ) {
        val effectiveCount: Int get() = entries.count { it.isEffective }
        /** 全部生效才算「自动采集完整开启」。 */
        val allEffective: Boolean get() = entries.all { it.isEffective }
    }

    private val TITLES = mapOf(
        Item.NOTIFICATION to "通知使用权",
        Item.PAYMENT to "账单读取与自动翻页",
    )

    private val SUBTITLES = mapOf(
        Item.NOTIFICATION to "银行 / 支付 / 电商通知",
        Item.PAYMENT to "微信 / 支付宝",
    )

    @Volatile
    private var processStartedElapsedMs: Long = SystemClock.elapsedRealtime()

    fun resetProcessStartForTest(elapsedMs: Long = SystemClock.elapsedRealtime()) {
        processStartedElapsedMs = elapsedMs
    }

    /** 通知监听或无障碍任一已开启即视为已开启自动采集（只读，测试环境安全回落 false）。 */
    fun hasAnyEffective(context: Context): Boolean =
        runCatching { snapshot(context).effectiveCount > 0 }.getOrDefault(false)

    /**
     * 冷启动宽限剩余毫秒数：复用 [CaptureHealthRules.GRACE_MS]（20 秒），
     * 覆盖系统拉起进程后缓慢回调 `bindService`（真机实测约 7.6 秒）的窗口。
     */
    fun coldStartRemainingMs(
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        startedElapsedMs: Long = processStartedElapsedMs,
    ): Long {
        val elapsed = (nowElapsedMs - startedElapsedMs).coerceAtLeast(0L)
        return (CaptureHealthRules.GRACE_MS - elapsed).coerceAtLeast(0L)
    }

    /** 是否仍处于冷启动 20 秒宽限期内；UI 在此期间不得对「已开启但未连上」弹异常警告。 */
    fun isWithinColdStartGrace(
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        startedElapsedMs: Long = processStartedElapsedMs,
    ): Boolean = coldStartRemainingMs(nowElapsedMs, startedElapsedMs) > 0L

    /** 读取当前两项状态。任何读失败都按「未开启」处理，不抛异常——设置页不能因为探测失败就打不开。 */
    fun snapshot(
        context: Context,
        connected: (Item) -> Boolean = ::defaultConnected,
    ): Snapshot {
        val master = isMasterEnabled(context)
        val entries = Item.entries.map { item ->
            Entry(item, TITLES.getValue(item), SUBTITLES.getValue(item), stateOf(context, item, master, connected))
        }
        return Snapshot(master, entries)
    }

    /** 只开通知也能记银行卡动账。主动选择了账单读取但未连上时，仍提醒检查服务。 */
    fun warningText(
        context: Context,
        withinGrace: Boolean = isWithinColdStartGrace(),
        snap: Snapshot = snapshot(context),
    ): String? {
        val notification = snap.entries.first { it.item == Item.NOTIFICATION }
        val wallet = snap.entries.first { it.item == Item.PAYMENT }
        return when (wallet.state) {
            State.DISABLED -> if (notification.isEffective) null else "自动采集未开启，可按需启用通知或账单同步"
            State.BLOCKED_BY_MASTER -> "微信和支付宝账单读取已暂停，请检查无障碍总开关"
            State.ENABLED_BUT_NOT_RUNNING -> if (withinGrace) null else "账单读取服务未连上，请到无障碍设置关一次再重开"
            State.ENABLED -> if (notification.isEffective) null else "如需识别银行卡动账通知，请开启通知使用权"
        }
    }

    fun stateOf(
        context: Context,
        item: Item,
        masterEnabled: Boolean = isMasterEnabled(context),
        connected: (Item) -> Boolean = ::defaultConnected,
    ): State = when (item) {
        // 通知使用权不依赖无障碍总开关，掉线提醒由 CaptureHealthNotifier 独立负责。
        Item.NOTIFICATION ->
            if (isListenerEnabled(context)) State.ENABLED else State.DISABLED
        else -> when {
            !isServiceEnabled(context, componentOf(item)) -> State.DISABLED
            !masterEnabled -> State.BLOCKED_BY_MASTER
            !connected(item) -> State.ENABLED_BUT_NOT_RUNNING
            else -> State.ENABLED
        }
    }

    private fun defaultConnected(item: Item): Boolean = when (item) {
        Item.NOTIFICATION -> true
        Item.PAYMENT -> SelectToSpeakService.billCurrent != null
    }

    /** 无障碍总开关。 */
    fun isMasterEnabled(context: Context): Boolean = runCatching {
        Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
    }.getOrDefault(false)

    fun isListenerEnabled(context: Context): Boolean = runCatching {
        val enabled = Settings.Secure.getString(
            context.contentResolver, "enabled_notification_listeners",
        ).orEmpty()
        val target = ComponentName(context.packageName, LedgerNotificationListener::class.java.name)
        parseComponents(enabled).any { it == target }
    }.getOrDefault(false)

    /**
     * 某个无障碍服务是否在启用列表里。
     *
     * 用 [ComponentName] 逐项比对而不是 `contains`：后者会被相似包名骗过，
     * 也会在系统存成短形式（未展开）时漏判。
     */
    fun isServiceEnabled(context: Context, service: Class<*>): Boolean = runCatching {
        val enabled = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
        val target = ComponentName(context.packageName, service.name)
        parseComponents(enabled).any { it == target }
    }.getOrDefault(false)

    /** 把 `a/b:c/d` 解析成组件集合；`unflattenFromString` 失败时回退为按包名比对。 */
    private fun parseComponents(flat: String): Set<ComponentName> {
        if (flat.isBlank()) return emptySet()
        return flat.split(':').mapNotNull { part ->
            val trimmed = part.trim()
            if (trimmed.isEmpty()) return@mapNotNull null
            ComponentName.unflattenFromString(trimmed)
                ?: trimmed.takeIf { it.contains('/') }?.let { spec ->
                    val pkg = spec.substringBefore('/')
                    val cls = spec.substringAfter('/')
                    runCatching { ComponentName(pkg, cls) }.getOrNull()
                }
        }.toSet()
    }

    private fun componentOf(item: Item): Class<*> = when (item) {
        Item.PAYMENT -> SelectToSpeakService::class.java
        // 通知使用权不走无障碍，调用方不会传进来；给个明确异常好过返回错误的服务。
        Item.NOTIFICATION -> error("通知使用权不是无障碍服务，请用 isListenerEnabled")
    }

    /**
     * 该跳哪个系统页面：通知使用权与无障碍是两套不同的设置页，跳错就等于没给入口。
     */
    fun settingsAction(item: Item): String = when (item) {
        Item.NOTIFICATION -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
        Item.PAYMENT -> Settings.ACTION_ACCESSIBILITY_SETTINGS
    }
}
