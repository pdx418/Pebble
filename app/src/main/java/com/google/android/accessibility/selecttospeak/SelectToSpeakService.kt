package com.google.android.accessibility.selecttospeak

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.engine.wechat.WeChatBillParser
import com.quietledger.app.core.engine.wechat.WeChatPageParser
import com.quietledger.app.core.engine.wechat.WeChatTextNormalizer
import com.quietledger.app.core.engine.wechat.WeChatWalletBalanceParser
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.accessibility.AccessibilityNodes
import com.quietledger.app.feature.capture.accessibility.AlipayPatrol
import com.quietledger.app.feature.capture.accessibility.AlipayDetailReader
import com.quietledger.app.feature.capture.accessibility.AlipayIncremental
import com.quietledger.app.feature.capture.accessibility.AlipaySyncReport
import com.quietledger.app.feature.capture.accessibility.SyncTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import com.quietledger.app.feature.capture.accessibility.PatrolForeground
import com.quietledger.app.feature.capture.accessibility.RpaGesture
import com.quietledger.app.feature.capture.accessibility.WalletSyncCoordinator
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityHandler
import com.quietledger.app.feature.capture.accessibility.WeChatDetailReader
import com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator
import com.quietledger.app.feature.ledger.common.QuietToastController
import com.quietledger.app.feature.ledger.common.ToastTone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield

/**
 * 无障碍服务只处理微信与支付宝。银行卡由独立的通知监听服务处理。
 *
 * 按 `event.packageName` 路由给独立纯 Kotlin Handler：
 * - 第 3 层账单列表页仅在主动点击「同步」巡检（[isActiveBillSyncFor]）时抓取；平时浏览账单/年报/月报绝不触发；
 * - 微信平时保留第 2 层实时旁听（`handlePassiveScreen` + `handleToast`），保障收/发红包、转账与支付页识别；
 * - 仅在本轮微信主动同步时打开少量待核对的银行卡冲突，不逐笔读取；
 * - 支付宝只在主动同步时读取列表，按需打开账单详情核对付款方式和订单号；
 * - XML 订阅范围仅包含上述两个应用；
 * - 落库统一通过各 Handler 走 `UnifiedLedgerWriter` 串行互斥管线。
 */
class SelectToSpeakService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val wechatHandler = WeChatAccessibilityHandler()
    private val wechatQueue = Mutex()
    @Volatile private var wechatDetails: WeChatDetailReader? = null

    // 先在事件回调内排队，再切到 IO。收银台、顶部提示和返回聊天不能被不同线程打乱顺序。
    private fun dispatchWeChat(block: suspend () -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            wechatQueue.withLock {
                yield()
                block()
            }
        }
    }
    private var alipayPatrol: AlipayPatrol? = null
    private var alipayRead: Job? = null
    private var alipaySettling = false
    private val alipayPoll = object : Runnable {
        override fun run() {
            val current = alipayPatrol ?: return
            if (!isActiveBillSyncFor(PackageWhitelist.ALIPAY)) return
            alipaySettling = false
            dispatchCapture(PackageWhitelist.ALIPAY, isScrolled = true)
            if (alipayPatrol === current && alipayRead == null) handler.postDelayed(this, NAV_POLL_DELAY_MS)
        }
    }

    private fun clearAlipay() {
        handler.removeCallbacks(alipayPoll)
        alipayRead?.cancel()
        alipayRead = null
        alipayPatrol = null
        alipaySettling = false
    }

    internal fun cancelAlipay(callback: (PatrolSummary) -> Unit) {
        handler.post {
            if (onPatrolSummaryFinished === callback && patrolExpectedPackage == PackageWhitelist.ALIPAY) {
                finishPatrolIfPending(abortedByUserLeave = true, abortMessage = "支付宝同步已取消")
            }
        }
    }

    internal fun cancelWeChat(callback: (PatrolSummary) -> Unit) {
        handler.post {
            if (onPatrolSummaryFinished === callback && wechatDetails != null) {
                finishPatrolIfPending(abortedByUserLeave = true, abortMessage = "微信同步已取消")
            }
        }
    }

    private var lastContentAt = 0L
    private var pendingScan: Runnable? = null

    data class PatrolSummary(
        val inserted: Int,
        val observedBalanceCents: Long? = null,
        val abortedByUserLeave: Boolean = false,
        val abortMessage: String? = null,
        val alipay: AlipaySyncReport? = null,
    )

    @Volatile
    var onPatrolFinished: ((Int) -> Unit)? = null

    @Volatile
    var onPatrolSummaryFinished: ((PatrolSummary) -> Unit)? = null
    private var patrolInsertedCount = 0
    @Volatile
    private var observedWeChatBalanceCents: Long? = null
    private var autoNavigatePackage: String? = null
    @Volatile
    private var patrolExpectedPackage: String? = null
    @Volatile
    private var enteredExpectedPackage = false
    private var reachedBillPage = false
    private var billScrollRemaining = 0
    private var billDeepSync = false
    private var lastNavTarget: WeChatNavNavigator.Target? = null
    private var lastNavAt = 0L
    private var lastNavUsedGesture = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        billCurrent = this
    }

    /** 主动同步入口登记回调：等待目标账单页并累计本轮新增条数；支持切出中止与顺带抓取微信钱包余额。 */
    fun preparePatrol(
        timeoutMs: Long = PATROL_TIMEOUT_MS,
        autoNavigatePackage: String? = null,
        expectedForegroundPackage: String? = autoNavigatePackage,
        maxBillScrolls: Int = 0,
        deepSync: Boolean = false,
        onSummaryDone: ((PatrolSummary) -> Unit)? = null,
        onDone: (Int) -> Unit = {},
    ) {
        clearAlipay()
        wechatDetails = if (expectedForegroundPackage == PackageWhitelist.WECHAT) WeChatDetailReader() else null
        if (expectedForegroundPackage == PackageWhitelist.ALIPAY) {
            alipayPatrol = AlipayPatrol(maxBillScrolls.coerceAtLeast(0)).also {
                it.incremental = AlipayIncremental(getSharedPreferences("alipay_sync", MODE_PRIVATE), deepSync)
            }
            handler.postDelayed(alipayPoll, NAV_POLL_DELAY_MS)
        }
        patrolInsertedCount = 0
        observedWeChatBalanceCents = null
        this.autoNavigatePackage = autoNavigatePackage
        this.patrolExpectedPackage = expectedForegroundPackage
        this.enteredExpectedPackage = false
        reachedBillPage = false
        billScrollRemaining = maxBillScrolls.coerceAtLeast(0)
        billDeepSync = deepSync
        lastNavTarget = null
        lastNavAt = 0L
        lastNavUsedGesture = false
        onPatrolFinished = onDone
        onPatrolSummaryFinished = onSummaryDone
        handler.removeCallbacks(timeoutRunnable)
        handler.removeCallbacks(settleRunnable)
        handler.removeCallbacks(navPollRunnable)
        handler.removeCallbacks(billScrollPollRunnable)
        handler.removeCallbacks(fgWatchRunnable)
        handler.postDelayed(timeoutRunnable, timeoutMs)
        if (expectedForegroundPackage != null) {
            handler.postDelayed(fgWatchRunnable, FG_WATCH_INTERVAL_MS)
        }
        if (autoNavigatePackage == PackageWhitelist.WECHAT) {
            handler.postDelayed(navPollRunnable, NAV_POLL_DELAY_MS)
        }
    }

    private val timeoutRunnable = Runnable {
        alipayPatrol?.stop("等待超时")
        finishPatrolIfPending()
    }
    private val settleRunnable = Runnable {
        if (wechatDetails?.busy != true) finishPatrolIfPending()
    }
    private var activeBillScrollPkg: String? = null
    private val navPollRunnable = Runnable {
        if (autoNavigatePackage == PackageWhitelist.WECHAT && !reachedBillPage && hasPendingPatrol()) {
            dispatchCapture(PackageWhitelist.WECHAT, isScrolled = false)
        }
    }
    private val billScrollPollRunnable = Runnable {
        val pkg = activeBillScrollPkg ?: return@Runnable
        if (hasPendingPatrol()) {
            dispatchCapture(pkg, isScrolled = true)
        }
    }
    private val fgWatchRunnable: Runnable = object : Runnable {
        override fun run() {
            val expectedPkg = patrolExpectedPackage ?: return
            if (!hasPendingPatrol()) return
            val fgPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
            if (fgPkg == expectedPkg) {
                enteredExpectedPackage = true
            } else if (enteredExpectedPackage && PatrolForeground.hasLeftTargetPackage(fgPkg, expectedPkg)) {
                abortPatrolByUserLeave(expectedPkg)
                return
            }
            handler.postDelayed(this, FG_WATCH_INTERVAL_MS)
        }
    }

    private fun hasPendingPatrol(): Boolean =
        onPatrolFinished != null || onPatrolSummaryFinished != null

    internal fun isActiveBillSyncFor(pkg: String): Boolean =
        hasPendingPatrol() && (patrolExpectedPackage == null || patrolExpectedPackage == pkg)

    private fun finishPatrolIfPending(
        abortedByUserLeave: Boolean = false,
        abortMessage: String? = null,
    ) {
        if (!abortedByUserLeave && enteredExpectedPackage && patrolExpectedPackage == PackageWhitelist.WECHAT) {
            val current = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
            if (PatrolForeground.hasLeftTargetPackage(current, PackageWhitelist.WECHAT)) {
                abortPatrolByUserLeave(PackageWhitelist.WECHAT)
                return
            }
        }
        var intCb: ((Int) -> Unit)? = null
        var summaryCb: ((PatrolSummary) -> Unit)? = null
        synchronized(this) {
            if (onPatrolFinished == null && onPatrolSummaryFinished == null) return
            intCb = onPatrolFinished
            summaryCb = onPatrolSummaryFinished
            onPatrolFinished = null
            onPatrolSummaryFinished = null
        }
        wechatDetails = null
        val expectedPkg = patrolExpectedPackage
        val alipayReport = alipayPatrol?.report
        clearAlipay()
        autoNavigatePackage = null
        patrolExpectedPackage = null
        enteredExpectedPackage = false
        activeBillScrollPkg = null
        billScrollRemaining = 0
        billDeepSync = false
        handler.removeCallbacks(timeoutRunnable)
        handler.removeCallbacks(settleRunnable)
        handler.removeCallbacks(navPollRunnable)
        handler.removeCallbacks(billScrollPollRunnable)
        handler.removeCallbacks(fgWatchRunnable)
        val count = patrolInsertedCount
        val capturedBalance = observedWeChatBalanceCents
        patrolInsertedCount = 0
        observedWeChatBalanceCents = null
        if (!abortedByUserLeave && !WalletSyncCoordinator.isBatchSyncing && expectedPkg != null) {
            val fgPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
            if (fgPkg != packageName) {
                WalletSyncCoordinator.bringAppToForeground(this)
            }
        } else if (!abortedByUserLeave && !WalletSyncCoordinator.isBatchSyncing && expectedPkg == null) {
            val fgPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
            if (fgPkg != packageName) {
                WalletSyncCoordinator.bringAppToForeground(this)
            }
        }
        val summary = PatrolSummary(
            inserted = count,
            observedBalanceCents = capturedBalance,
            abortedByUserLeave = abortedByUserLeave,
            abortMessage = abortMessage,
            alipay = alipayReport,
        )
        handler.post {
            intCb?.invoke(count)
            summaryCb?.invoke(summary)
        }
    }

    private fun abortPatrolByUserLeave(expectedPkg: String) {
        val label = when (expectedPkg) {
            PackageWhitelist.WECHAT -> "微信"
            PackageWhitelist.ALIPAY -> "支付宝"
            else -> "应用"
        }
        val count = patrolInsertedCount
        val msg = if (count > 0) {
            "已切出$label，已停止同步（新增 $count 笔）"
        } else {
            "已切出$label，已停止同步"
        }
        Log.i(TAG, "patrol aborted by user leave: pkg=$expectedPkg inserted=$count")
        finishPatrolIfPending(abortedByUserLeave = true, abortMessage = msg)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        val expectedPkg = patrolExpectedPackage
        if (hasPendingPatrol() &&
            enteredExpectedPackage &&
            expectedPkg != null &&
            PatrolForeground.hasLeftTargetPackage(pkg, expectedPkg)
        ) {
            abortPatrolByUserLeave(expectedPkg)
            return
        }
        if (pkg != PackageWhitelist.WECHAT && pkg != PackageWhitelist.ALIPAY) return
        if (pkg == PackageWhitelist.WECHAT && wechatDetails?.busy == true) return
        val eventType = event.eventType
        if (eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            if (pkg == PackageWhitelist.WECHAT) {
                val toastTexts = event.text.orEmpty().mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }
                if (toastTexts.isNotEmpty()) {
                    val db = LedgerCaptureBridge.databaseOrNull() ?: return
                    val now = System.currentTimeMillis()
                    dispatchWeChat {
                        runCatching { wechatHandler.handleToast(db, toastTexts, now) }
                            .onFailure { Log.w(TAG, "wechat toast handling failed: ${it.javaClass.simpleName}") }
                    }
                }
            }
            return
        }
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) {
            return
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            when (pkg) {
                PackageWhitelist.WECHAT -> dispatchWeChat { wechatHandler.onWindowStateChanged() }
            }
        }
        // 支付宝只在用户发起的一轮同步内读取。
        if (pkg == PackageWhitelist.ALIPAY && !isActiveBillSyncFor(pkg)) return
        val isScrolled = eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
        lastContentAt = System.currentTimeMillis()
        pendingScan?.let(handler::removeCallbacks)
        val task = Runnable { dispatchCapture(pkg, isScrolled) }
        pendingScan = task
        val delayMs = if (pkg == PackageWhitelist.WECHAT &&
            autoNavigatePackage != PackageWhitelist.WECHAT &&
            !isScrolled
        ) {
            PASSIVE_DEBOUNCE_MS
        } else {
            DEBOUNCE_MS
        }
        handler.postDelayed(task, delayMs)
    }

    private fun dispatchCapture(pkg: String, isScrolled: Boolean) {
        val root = runCatching { rootInActiveWindow }.getOrNull()
        val rootPkg = runCatching { root?.packageName?.toString() }.getOrNull()
        val expectedPkg = patrolExpectedPackage
        if (hasPendingPatrol() && expectedPkg != null) {
            if (rootPkg == expectedPkg) {
                enteredExpectedPackage = true
            } else if (enteredExpectedPackage && PatrolForeground.hasLeftTargetPackage(rootPkg, expectedPkg)) {
                abortPatrolByUserLeave(expectedPkg)
                return
            }
        }
        if (rootPkg != null && rootPkg != pkg) return
        val now = System.currentTimeMillis()
        val db = LedgerCaptureBridge.databaseOrNull() ?: return

        when (pkg) {
            PackageWhitelist.WECHAT -> {
                if (wechatDetails?.busy == true) return
                val texts = runCatching { labels(root, pkg) }.getOrDefault(emptyList())
                handleWeChatTexts(db, root, texts, isScrolled, now)
            }
            PackageWhitelist.ALIPAY -> {
                if (alipayPatrol == null || alipaySettling || alipayRead != null || rootPkg != pkg) return
                val texts = runCatching { labels(root, pkg) }.getOrDefault(emptyList())
                handleAlipayTexts(db, texts, isScrolled, now)
            }
        }
    }

    internal fun handleWeChatTexts(
        db: AppDatabase,
        root: AccessibilityNodeInfo?,
        texts: List<String>,
        isScrolled: Boolean,
        now: Long,
        onDone: (() -> Unit)? = null,
    ) {
        val activeBillSync = isActiveBillSyncFor(PackageWhitelist.WECHAT)
        val details = wechatDetails
        if (texts.isEmpty()) {
            if (autoNavigatePackage == PackageWhitelist.WECHAT && !reachedBillPage && hasPendingPatrol()) {
                scheduleNavPoll(NAV_TRANSITION_POLL_MS)
            }
            onDone?.invoke()
            return
        }
        if (activeBillSync && observedWeChatBalanceCents == null) {
            WeChatWalletBalanceParser.parseBalanceCents(texts)?.let { captured ->
                observedWeChatBalanceCents = captured
                Log.i(TAG, "wechat wallet balance captured")
            }
        }
        if (details != null && WeChatPageParser.hasChatControls(texts)) {
            abortPatrolByUserLeave(PackageWhitelist.WECHAT)
            onDone?.invoke()
            return
        }
        val isBillPage = WeChatNavNavigator.isBillPage(texts, now)
        val isReportPage = WeChatBillParser.isReportOrStatsPage(texts)
        if (autoNavigatePackage == PackageWhitelist.WECHAT) {
            if (isBillPage) {
                enteredExpectedPackage = true
                reachedBillPage = true
                autoNavigatePackage = null
                handler.removeCallbacks(navPollRunnable)
            } else if (root != null) {
                val dm = resources.displayMetrics
                val visibleTexts = runCatching {
                    AccessibilityNodes.collectVisibleLabels(root, MAX_TREE_DEPTH, MAX_TREE_NODES, dm.widthPixels, dm.heightPixels)
                }.getOrDefault(texts)
                val navTarget = WeChatNavNavigator.nextTarget(visibleTexts, now)
                    ?: WeChatNavNavigator.nextTarget(texts, now)
                if (navTarget != null && (navTarget != lastNavTarget || now - lastNavAt >= NAV_COOLDOWN_MS)) {
                    val retrySameTarget = navTarget == lastNavTarget
                    val preferGesture = if (retrySameTarget) !lastNavUsedGesture else true
                    val clicked = clickWeChatTarget(root, navTarget, preferGesture)
                    Log.i(TAG, "wechat nav: target=$navTarget clicked=$clicked gesture=$preferGesture")
                    if (clicked) {
                        lastNavTarget = navTarget
                        lastNavAt = now
                        lastNavUsedGesture = preferGesture
                    }
                    scheduleNavPoll(if (clicked) NAV_POLL_DELAY_MS else NAV_TRANSITION_POLL_MS)
                } else if (hasPendingPatrol()) {
                    scheduleNavPoll(NAV_TRANSITION_POLL_MS)
                }
                onDone?.invoke()
                return
            }
        }
        dispatchWeChat {
            try {
                if (details !== wechatDetails) return@dispatchWeChat
                val stats = runCatching {
                    if (isBillPage) {
                        // 第 3 层账单列表页仅在用户主动点击同步时抓取；平时自己看账单不自动写入。
                        if (activeBillSync) {
                            wechatHandler.handleScreenWithStats(db, texts, now, lastContentAt, isScrolled)
                        } else {
                            WeChatAccessibilityHandler.ScreenCaptureStats(0, 0)
                        }
                    } else if (details == null && !isScrolled && !isReportPage) {
                        // 第 2 层平时无障碍旁听：收银台暂存、发/收红包、转账、支付成功页等不受影响。
                        WeChatAccessibilityHandler.ScreenCaptureStats(
                            parsedRows = 0,
                            inserted = wechatHandler.handlePassiveScreen(db, texts, now),
                        )
                    } else {
                        WeChatAccessibilityHandler.ScreenCaptureStats(0, 0)
                    }
                }.onFailure { Log.w(TAG, "wechat capture failed: ${it.javaClass.simpleName}") }
                    .getOrDefault(WeChatAccessibilityHandler.ScreenCaptureStats(0, 0))
                if (isBillPage && activeBillSync) {
                    if (details !== wechatDetails) return@dispatchWeChat
                    val checked = if (details != null && root != null && stats.parsedRows > 0) {
                        try {
                            details.check(db, texts, now, this@SelectToSpeakService) {
                                details === wechatDetails && isActiveBillSyncFor(PackageWhitelist.WECHAT)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            SyncTrace("wechat_detail").event("failed", "exception" to error.javaClass.simpleName)
                            WeChatDetailReader.Result(0, WeChatDetailReader.Route.FINISH)
                        }
                    } else WeChatDetailReader.Result(0)
                    if (details !== wechatDetails) return@dispatchWeChat
                    val added = stats.inserted + checked.added
                    if (!checked.onList) {
                        handler.post {
                            if (details !== wechatDetails) return@post
                            patrolInsertedCount += added
                            val fg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
                            if (checked.route == WeChatDetailReader.Route.LEFT ||
                                PatrolForeground.hasLeftTargetPackage(fg, PackageWhitelist.WECHAT)) {
                                abortPatrolByUserLeave(PackageWhitelist.WECHAT)
                            } else {
                                // 列表重新定位或返回未生效，只结束本轮，仍按普通同步回到 Pebble。
                                finishPatrolIfPending()
                            }
                        }
                    } else if (!billDeepSync && stats.parsedRows >= 2 && added == 0) {
                        Log.i(TAG, "wechat bill whole screen 0 inserted (parsed=${stats.parsedRows}), early stop")
                        handler.post {
                            if (details === wechatDetails) finishPatrolIfPending()
                        }
                    } else if (billScrollRemaining > 0) {
                        scheduleNextBillScroll(PackageWhitelist.WECHAT, added, details)
                    } else {
                        handler.post {
                            if (details === wechatDetails) onPatrolProgress(added, forceSettle = true)
                        }
                    }
                }
            } finally {
                onDone?.invoke()
            }
        }
    }

    internal fun handleAlipayTexts(
        db: AppDatabase,
        texts: List<String>,
        isScrolled: Boolean,
        now: Long,
        onDone: (() -> Unit)? = null,
    ) {
        val current = alipayPatrol
        if (current == null || alipaySettling || alipayRead != null ||
            !isActiveBillSyncFor(PackageWhitelist.ALIPAY) || !AlipayBillPageParser.looksLikeBillPage(texts)) {
            onDone?.invoke()
            return
        }
        reachedBillPage = true
        handler.removeCallbacks(alipayPoll)
        val atEnd = texts.any { it.trim() in ALIPAY_END_LABELS }
        val session = checkNotNull(current.incremental)
        val detail = AlipayDetailReader(this) {
            alipayPatrol === current && isActiveBillSyncFor(PackageWhitelist.ALIPAY)
        }
        alipayRead = scope.launch {
            try {
                val result = session.scan(db, texts, now, LedgerCaptureBridge.rulesJson, atEnd, detail::read)
                handler.post {
                    if (alipayPatrol !== current) return@post
                    alipayRead = null
                    val action = current.page(result, atEnd)
                    patrolInsertedCount = current.report.inserted
                    SyncTrace("alipay_screen").event("page", "next" to action.name, "read" to current.report.read,
                        "fresh" to result.fresh, "scrollEvent" to isScrolled, "end" to atEnd,
                        "overlap" to current.overlap, "loading" to result.loading)
                    when (action) {
                        AlipayPatrol.Action.WAIT -> handler.postDelayed(alipayPoll, NAV_POLL_DELAY_MS)
                        AlipayPatrol.Action.SCROLL -> scrollAlipay(current)
                        AlipayPatrol.Action.STOP -> {
                            session.finish(current.report, System.currentTimeMillis())?.let(current::stop)
                            finishPatrolIfPending()
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (stopped: AlipayDetailReader.Stopped) {
                handler.post {
                    if (alipayPatrol !== current) return@post
                    current.stop(stopped.reason)
                    finishPatrolIfPending(stopped.leave, "支付宝：" + stopped.reason)
                }
            } catch (err: Exception) {
                Log.w(TAG, "alipay capture failed: " + err.javaClass.simpleName)
                handler.post {
                    if (alipayPatrol !== current) return@post
                    current.stop("读取或保存失败")
                    finishPatrolIfPending()
                }
            } finally {
                onDone?.invoke()
            }
        }
    }

    private fun scrollAlipay(current: AlipayPatrol) {
        // 确认仍是支付宝账单页。异步写账结束时用户可能已经切换应用或打开了别的页面。
        val root = rootInActiveWindow
        if (root?.packageName?.toString() != PackageWhitelist.ALIPAY ||
            !AlipayBillPageParser.looksLikeBillPage(labels(root, PackageWhitelist.ALIPAY))) {
            current.stop("账单页已变化")
            if (PatrolForeground.hasLeftTargetPackage(root?.packageName?.toString(), PackageWhitelist.ALIPAY)) {
                abortPatrolByUserLeave(PackageWhitelist.ALIPAY)
            } else {
                finishPatrolIfPending()
            }
            return
        }
        val dm = resources.displayMetrics
        val scrolled = runCatching {
            dispatchGesture(RpaGesture.scrollAlipay(dm.widthPixels, dm.heightPixels), null, null)
        }.getOrDefault(false)
        if (!scrolled) {
            current.stop("未能继续翻页")
            finishPatrolIfPending()
            return
        }
        // 滚动中间态会触发多次内容更新，等稳定后统一读一次。
        alipaySettling = true
        handler.postDelayed(alipayPoll, ALIPAY_SCROLL_DELAY_MS)
    }

    private fun scheduleNavPoll(delayMs: Long) {
        handler.removeCallbacks(navPollRunnable)
        handler.postDelayed(navPollRunnable, delayMs)
    }

    private fun clickWeChatTarget(
        root: AccessibilityNodeInfo,
        target: WeChatNavNavigator.Target,
        preferGesture: Boolean = true,
    ): Boolean {
        val dm = resources.displayMetrics
        val preferTop = if (target == WeChatNavNavigator.Target.BILL) 0.28f else null
        val preferBottom = if (target == WeChatNavNavigator.Target.ME_TAB) 0.72f else null
        val simplifiedTargets = target.labels.map(WeChatTextNormalizer::toSimplified).distinct()
        val candidateRoots = buildList {
            add(root)
            runCatching {
                windows.orEmpty().forEach { w ->
                    val wRoot = w?.root ?: return@forEach
                    val wPkg = runCatching { wRoot.packageName?.toString() }.getOrNull()
                    if (wPkg == PackageWhitelist.WECHAT && wRoot !== root) add(wRoot)
                }
            }
        }
        val hit = candidateRoots.firstNotNullOfOrNull { r ->
            AccessibilityNodes.findBestNavNode(
                root = r,
                simplifiedTargets = simplifiedTargets,
                screenWidth = dm.widthPixels,
                screenHeight = dm.heightPixels,
                preferTopMaxYRatio = preferTop,
                preferBottomMinYRatio = preferBottom,
                maxDepth = MAX_TREE_DEPTH,
                normalizer = WeChatTextNormalizer::toSimplified,
            )
        } ?: return false

        if (!preferGesture && AccessibilityNodes.clickClickableAncestor(hit)) {
            return true
        }
        val bounds = Rect()
        hit.getBoundsInScreen(bounds)
        if (!bounds.isEmpty && bounds.centerX() in 1 until dm.widthPixels && bounds.centerY() in 1 until dm.heightPixels) {
            val gestureTarget = RpaGesture.targetOf(hit, dm.widthPixels, dm.heightPixels, 0.5f, 0.5f)
            val desc = RpaGesture.tap(gestureTarget, dm.widthPixels, dm.heightPixels)
            if (runCatching { dispatchGesture(desc, null, null) }.getOrDefault(false)) return true
        }
        return AccessibilityNodes.clickClickableAncestor(hit)
    }

    private fun scheduleNextBillScroll(pkg: String, added: Int, details: WeChatDetailReader?) {
        handler.post {
            if (!hasPendingPatrol() || details !== wechatDetails || details?.busy == true) return@post
            if (added > 0) patrolInsertedCount += added
            if (billScrollRemaining <= 0) {
                onPatrolProgress(0, forceSettle = true)
                return@post
            }
            val window = runCatching { rootInActiveWindow }.getOrNull()
            if (PatrolForeground.hasLeftTargetPackage(window?.packageName?.toString(), pkg)) {
                abortPatrolByUserLeave(pkg)
                return@post
            }
            if (window?.packageName?.toString() != pkg ||
                !WeChatNavNavigator.isBillPage(AccessibilityNodes.wechatDetailLabels(window), System.currentTimeMillis())) {
                finishPatrolIfPending()
                return@post
            }
            billScrollRemaining--
            activeBillScrollPkg = pkg
            val dm = resources.displayMetrics
            val scrolled = runCatching {
                dispatchGesture(RpaGesture.scrollDown(dm.widthPixels, dm.heightPixels), null, null)
            }.getOrDefault(false)
            Log.i(TAG, "bill scroll: pkg=$pkg remaining=$billScrollRemaining dispatched=$scrolled")
            if (scrolled) {
                handler.removeCallbacks(billScrollPollRunnable)
                handler.postDelayed(billScrollPollRunnable, BILL_SCROLL_DELAY_MS)
            } else {
                onPatrolProgress(0, forceSettle = true)
            }
        }
    }

    private fun onPatrolProgress(added: Int, forceSettle: Boolean = false) {
        if (!hasPendingPatrol()) return
        if (added > 0) patrolInsertedCount += added
        if (added > 0 || patrolInsertedCount > 0 || forceSettle || reachedBillPage) {
            handler.removeCallbacks(settleRunnable)
            handler.postDelayed(settleRunnable, SETTLE_AFTER_CAPTURE_MS)
        }
    }

    private fun labels(root: AccessibilityNodeInfo?, expectedPackage: String): List<String> =
        AccessibilityNodes.collectLabelsWithWindowFallback(this, root, MAX_TREE_DEPTH, MAX_TREE_NODES, expectedPackage)

    override fun onInterrupt() {
        if (wechatDetails != null) finishPatrolIfPending(true, "微信同步已中止")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        wechatDetails = null
        clearAlipay()
        pendingScan?.let(handler::removeCallbacks)
        handler.removeCallbacks(timeoutRunnable)
        handler.removeCallbacks(settleRunnable)
        handler.removeCallbacks(navPollRunnable)
        handler.removeCallbacks(billScrollPollRunnable)
        handler.removeCallbacks(fgWatchRunnable)
        onPatrolFinished = null
        onPatrolSummaryFinished = null
        if (billCurrent === this) billCurrent = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        wechatDetails = null
        clearAlipay()
        pendingScan?.let(handler::removeCallbacks)
        handler.removeCallbacks(timeoutRunnable)
        handler.removeCallbacks(settleRunnable)
        handler.removeCallbacks(navPollRunnable)
        handler.removeCallbacks(billScrollPollRunnable)
        handler.removeCallbacks(fgWatchRunnable)
        onPatrolFinished = null
        onPatrolSummaryFinished = null
        scope.cancel()
        if (billCurrent === this) billCurrent = null
        super.onDestroy()
    }

    companion object {
        private val ALIPAY_END_LABELS = setOf("没有更多了", "暂无更多", "沒有更多了", "没有更多记录", "没有更多账单了", "到底了")
        private const val TAG = "PassiveA11y"
        private const val DEBOUNCE_MS = 300L
        private const val PASSIVE_DEBOUNCE_MS = 120L
        private const val MAX_TREE_DEPTH = 40
        private const val MAX_TREE_NODES = 2500
        private const val PATROL_TIMEOUT_MS = 20_000L
        private const val SETTLE_AFTER_CAPTURE_MS = 1_500L
        private const val NAV_COOLDOWN_MS = 1_000L
        private const val NAV_POLL_DELAY_MS = 900L
        private const val NAV_TRANSITION_POLL_MS = 600L
        private const val BILL_SCROLL_DELAY_MS = 950L
        private const val ALIPAY_SCROLL_DELAY_MS = 1_050L
        private const val FG_WATCH_INTERVAL_MS = 400L

        /** 进程内唯一只读无障碍服务实例，由系统连接时登记。 */
        @Volatile
        var billCurrent: SelectToSpeakService? = null
            private set
    }
}
