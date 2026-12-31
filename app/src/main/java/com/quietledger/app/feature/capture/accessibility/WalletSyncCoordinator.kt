package com.quietledger.app.feature.capture.accessibility

import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.model.AccountType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** 只对已启用的微信和支付宝发起页面同步，银行卡单独接收通知。 */
enum class WalletSyncTarget(val label: String) {
    WECHAT("微信"),
    ALIPAY("支付宝"),
}

object WalletSyncCoordinator {

    const val SINGLE_STEP_TIMEOUT_MS = 22_000L
    const val ONE_TAP_STEP_TIMEOUT_MS = 32_000L
    private const val BETWEEN_STEPS_MS = 600L
    private const val ALIPAY_BILL_URI = "alipays://platformapi/startapp?appId=20000003"

    const val NO_TARGETS = "当前没有开启可同步的钱包"
    val ONE_TAP_TARGETS = listOf(
        WalletSyncTarget.WECHAT, WalletSyncTarget.ALIPAY,
    )

    fun enabledTargets(accounts: List<AccountEntity>): List<WalletSyncTarget> =
        ONE_TAP_TARGETS.filter { target ->
            accounts.any { account ->
                account.isEnabled && when (target) {
                    WalletSyncTarget.WECHAT -> account.type == AccountType.WECHAT_BALANCE
                    WalletSyncTarget.ALIPAY -> account.type == AccountType.ALIPAY_BALANCE
                }
            }
        }

    fun batchTimeout(target: WalletSyncTarget): Long = when (target) {
        WalletSyncTarget.WECHAT, WalletSyncTarget.ALIPAY -> ONE_TAP_STEP_TIMEOUT_MS
    }

    @Volatile
    var isBatchSyncing: Boolean = false
        private set

    data class StepResult(
        val target: WalletSyncTarget,
        val started: Boolean,
        val inserted: Int = 0,
        val summary: String,
        val abortedByUserLeave: Boolean = false,
        val observedBalanceCents: Long? = null,
    )

    suspend fun syncAllSequential(
        targets: List<WalletSyncTarget> = ONE_TAP_TARGETS,
        onStepStart: (WalletSyncTarget, Int, Int) -> Unit = { _, _, _ -> },
        pauseBetweenStepsMs: Long = BETWEEN_STEPS_MS,
        runner: suspend (WalletSyncTarget) -> StepResult,
    ): List<StepResult> {
        val results = mutableListOf<StepResult>()
        isBatchSyncing = true
        try {
            targets.forEachIndexed { index, target ->
                onStepStart(target, index + 1, targets.size)
                val result = runCatching { runner(target) }.getOrElse { err ->
                    if (err is CancellationException) throw err
                    StepResult(target, started = false, summary = "${target.label}：异常（${err.javaClass.simpleName}）")
                }
                results += result
                if (result.abortedByUserLeave) return results
                if (pauseBetweenStepsMs > 0L && index < targets.lastIndex) delay(pauseBetweenStepsMs)
            }
        } finally {
            isBatchSyncing = false
        }
        return results
    }

    fun summarizeAll(results: List<StepResult>): String {
        if (results.isEmpty()) return NO_TARGETS
        val totalInserted = results.sumOf { it.inserted }
        val detail = results.joinToString("；") { it.summary }
        return "一键同步完成（新增 $totalInserted 笔）：$detail"
    }

    suspend fun syncSingle(
        context: Context,
        db: AppDatabase,
        target: WalletSyncTarget,
        timeoutMs: Long = SINGLE_STEP_TIMEOUT_MS,
        deepSync: Boolean = false,
    ): StepResult {
        val trace = SyncTrace("sync")
        trace.event("start", "target" to target.name, "timeoutMs" to timeoutMs, "deep" to deepSync)
        try {
            val result = when (target) {
                WalletSyncTarget.WECHAT -> runWeChat(context, timeoutMs, deepSync)
                WalletSyncTarget.ALIPAY -> if (db.accountDao().getEnabled().any { it.type == AccountType.ALIPAY_BALANCE }) {
                    runAlipay(context, timeoutMs, deepSync)
                } else StepResult(target, false, summary = "未开启支付宝余额")
            }
            trace.event("end", "started" to result.started, "inserted" to result.inserted,
                "userLeft" to result.abortedByUserLeave)
            return result
        } catch (error: Throwable) {
            trace.event("failure", "exception" to error.javaClass.name)
            throw error
        }
    }

    private suspend fun runWeChat(
        context: Context,
        timeoutMs: Long = SINGLE_STEP_TIMEOUT_MS,
        deepSync: Boolean = false,
    ): StepResult {
        val service = SelectToSpeakService.billCurrent
            ?: return StepResult(WalletSyncTarget.WECHAT, started = false, summary = "微信：未开账单读取无障碍")
        val effectiveTimeout = if (deepSync) maxOf(timeoutMs, 35_000L) else timeoutMs
        val maxScrolls = if (deepSync) 6 else 2
        var launched = false
        val patrol = withTimeoutOrNull(effectiveTimeout) {
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine<SelectToSpeakService.PatrolSummary?> { cont ->
                    val done: (SelectToSpeakService.PatrolSummary) -> Unit = { res ->
                        if (cont.isActive) cont.resume(res)
                    }
                    service.preparePatrol(
                        timeoutMs = (effectiveTimeout - 1_000L).coerceAtLeast(1L),
                        autoNavigatePackage = PackageWhitelist.WECHAT,
                        expectedForegroundPackage = PackageWhitelist.WECHAT,
                        maxBillScrolls = maxScrolls,
                        deepSync = deepSync,
                        onSummaryDone = done,
                    )
                    cont.invokeOnCancellation { service.cancelWeChat(done) }
                    if (!cont.isActive) return@suspendCancellableCoroutine
                    launched = launchPackage(context, PackageWhitelist.WECHAT)
                    if (!launched) {
                        service.cancelWeChat(done)
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        }
        if (!launched) return StepResult(WalletSyncTarget.WECHAT, started = false, summary = "微信：未安装")
        return when {
            patrol == null -> StepResult(
                target = WalletSyncTarget.WECHAT,
                started = true,
                summary = "微信账单：同步超时，已停止",
                abortedByUserLeave = true,
            )
            patrol.abortedByUserLeave -> StepResult(
                target = WalletSyncTarget.WECHAT,
                started = true,
                inserted = patrol.inserted,
                summary = patrol.abortMessage ?: "已切出微信，已停止同步",
                abortedByUserLeave = true,
                observedBalanceCents = patrol.observedBalanceCents,
            )
            else -> StepResult(
                target = WalletSyncTarget.WECHAT,
                started = true,
                inserted = patrol.inserted,
                summary = "微信账单：新增 ${patrol.inserted} 笔",
                observedBalanceCents = patrol.observedBalanceCents,
            )
        }
    }

    private suspend fun runAlipay(context: Context, timeoutMs: Long, deepSync: Boolean): StepResult {
        val target = WalletSyncTarget.ALIPAY
        val service = SelectToSpeakService.billCurrent
            ?: return StepResult(target, false, summary = "支付宝：未开只读采集无障碍")
        // 首次走详情需逐笔打开、核对并返回；命中增量标记时立即结束，不固定等待。
        val budget = maxOf(timeoutMs, if (deepSync) 180_000L else 120_000L)
        var launched = false
        val patrol = withTimeoutOrNull(budget) {
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine<SelectToSpeakService.PatrolSummary?> { cont ->
                    val done: (SelectToSpeakService.PatrolSummary) -> Unit = { if (cont.isActive) cont.resume(it) }
                    // 先登记本轮回调，再打开页面，避免已驻留的账单页首屏早于监听。
                    service.preparePatrol(
                        timeoutMs = (budget - 1_000L).coerceAtLeast(1L),
                        expectedForegroundPackage = PackageWhitelist.ALIPAY,
                        maxBillScrolls = if (deepSync) 60 else 32,
                        deepSync = deepSync,
                        onSummaryDone = done,
                    )
                    cont.invokeOnCancellation { service.cancelAlipay(done) }
                    if (!cont.isActive) return@suspendCancellableCoroutine
                    launched = launchUri(context, ALIPAY_BILL_URI, PackageWhitelist.ALIPAY) ||
                        launchPackage(context, PackageWhitelist.ALIPAY)
                    if (!launched) {
                        service.cancelAlipay(done)
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        }
        if (!launched) return StepResult(target, false, summary = "支付宝：无法打开，请检查是否已安装")
        val report = patrol?.alipay ?: AlipaySyncReport(reason = "等待超时")
        SyncTrace("alipay_screen").event("finish", "read" to report.read, "inserted" to report.inserted,
            "held" to report.held, "linked" to report.linked, "failed" to report.failed, "partial" to report.partial,
            "reason" to report.reason, "left" to (patrol?.abortedByUserLeave == true))
        return if (patrol?.abortedByUserLeave == true) {
            StepResult(target, true, report.inserted, summary = patrol.abortMessage ?: "已切出支付宝，已停止同步",
                abortedByUserLeave = true)
        } else StepResult(target, true, report.inserted, summary = report.summary())
    }

    fun bringAppToForeground(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return false
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
        )
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun launchSelf(context: Context) {
        bringAppToForeground(context)
    }

    private fun launchPackage(context: Context, pkg: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return runCatching {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    private fun launchUri(context: Context, uri: String, pkg: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, uri.toUri()).apply {
            setPackage(pkg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}

/** 系统指纹窗口短暂出现不表示用户切走。其他应用（包括桌面）不继续操作。 */
internal object PatrolForeground {
    private val systemOverlays = listOf(
        "com.android.systemui", "com.miui.securitycenter", "com.android.permissioncontroller",
        "com.google.android.permissioncontroller", "com.oplus.securitypermission", "com.coloros.safecenter",
        "com.vivo.permissionmanager", "com.android.biometrics", "com.miui.biometrics",
    )
    fun isSystemOverlay(pkg: String?): Boolean =
        pkg != null && systemOverlays.any { pkg == it || pkg.startsWith("$it/") }

    fun hasLeftTargetPackage(currentPkg: String?, targetPkg: String): Boolean =
        currentPkg != null && currentPkg != targetPkg && !isSystemOverlay(currentPkg)
}
