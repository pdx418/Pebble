package com.quietledger.app.feature.capture.accessibility

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityNodeInfo
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.wechat.WeChatBillRow
import com.quietledger.app.core.engine.wechat.WeChatBillRowParser
import com.quietledger.app.core.engine.wechat.WeChatPageParser
import com.quietledger.app.core.engine.wechat.WeChatPaymentDetail
import com.quietledger.app.feature.capture.WeChatCmbMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** 仅跟随本轮用户主动发起的微信同步。一个冲突最多看一次，不另外翻页找订单。 */
internal class WeChatDetailReader(private val waitFrame: suspend () -> Unit = { delay(150L) }) {
    private val attempted = mutableSetOf<String>()
    private val seenOrders = mutableSetOf<String>()
    @Volatile var busy = false
        private set

    enum class Route { LIST, FINISH, LEFT }
    data class Result(val added: Int, val route: Route = Route.LIST) {
        val onList get() = route == Route.LIST
    }

    /** 无障碍节点仅在主线程、当前微信窗口中即时读取。不保留节点，不使用坐标兜底。 */
    suspend fun check(
        db: AppDatabase, labels: List<String>, at: Long, service: AccessibilityService, active: () -> Boolean,
    ): Result {
        if (attempted.size >= LIMIT) return Result(0)
        val rows = WeChatBillRowParser.parseNodeRows(labels, at).rows
        if (rows.isEmpty()) return Result(0)
        val pending = WeChatCmbMatcher.pendingRows(db, rows).filterNot { it.dedupHash in attempted }
        if (pending.isEmpty()) return Result(0)
        var added = 0
        busy = true
        try {
            for (row in pending) {
                if (attempted.size >= LIMIT) break
                if (!active()) return Result(added, Route.LEFT)
                if (!WeChatCmbMatcher.canInspect(db, row)) continue
                if (row.dedupHash in attempted) continue
                val trace = SyncTrace("wechat_detail")
                val result = withContext(Dispatchers.Main.immediate) {
                    open(service, rows, row, at, active)
                }
                if (!active() || result.route == Route.LEFT) {
                    trace.event("finish", "route" to Route.LEFT.name, "back" to result.back)
                    return Result(added, Route.LEFT)
                }
                // 列表重载可能跳回顶部。只要仍在本轮同步中，就保留已经独立校验过的详情。
                val proof = result.proof
                val fresh = proof != null && seenOrders.add(proof.fingerprint)
                if (fresh) added += WeChatCmbMatcher.confirmDetail(db, row, proof)
                trace.event("finish", "route" to result.route.name, "back" to result.back,
                    "parsed" to (proof != null), "fresh" to fresh)
                if (result.route != Route.LIST) return Result(added, result.route)
            }
            return Result(added)
        } finally {
            busy = false
        }
    }

    private data class Visit(
        val route: Route, val proof: WeChatPaymentDetail? = null, val back: Boolean = false,
    )

    private suspend fun open(
        service: AccessibilityService, page: List<WeChatBillRow>, row: WeChatBillRow, at: Long, active: () -> Boolean,
    ): Visit {
        fun root() = runCatching { service.rootInActiveWindow }.getOrNull()
        fun packageOf(node: AccessibilityNodeInfo?) = runCatching { node?.packageName?.toString() }.getOrNull()
        fun texts(node: AccessibilityNodeInfo) = AccessibilityNodes.wechatDetailLabels(node)
        fun leftOrder(labels: List<String>) = WeChatPageParser.hasChatControls(labels) ||
            WeChatPaymentDetail.isOtherPayment(labels, row)
        fun listRoute(labels: List<String>): Route? {
            if (!WeChatNavNavigator.isBillPage(labels, at)) return null
            return if (WeChatBillRowParser.parseNodeRows(labels, at).rows.any { it == row }) Route.LIST else Route.FINISH
        }
        // 加载中、空白窗口都不能证明用户切走了。只有明确离开时才放弃回到 Pebble。
        fun otherPage(labels: List<String>) = if (WeChatPageParser.hasChatControls(labels) ||
            WeChatPageParser.isReturnedToChatWindow(labels) ||
            WeChatNavNavigator.nextTarget(labels, at) != null) Route.LEFT else Route.FINISH
        val current = root() ?: return Visit(Route.FINISH)
        val currentPkg = packageOf(current)
        if (!active() || PatrolForeground.hasLeftTargetPackage(currentPkg, PackageWhitelist.WECHAT)) return Visit(Route.LEFT)
        if (currentPkg != PackageWhitelist.WECHAT) return Visit(Route.FINISH)
        val dm = service.resources.displayMetrics
        val target = AccessibilityNodes.wechatRowNode(current, page, page.indexOf(row), at, dm.widthPixels, dm.heightPixels)
            ?: return texts(current).let { Visit(listRoute(it) ?: otherPage(it)) }
        if (!active()) return Visit(Route.LEFT)
        if (!AccessibilityNodes.clickClickableAncestor(target, maxHops = 3)) return Visit(Route.LIST)
        // 屏外或暂不可点击的行可以在滚动后重试。仅成功发出的点击占用本轮额度。
        attempted.add(row.dedupHash)
        var sawDetail = false
        for (i in 1..DETAIL_FRAMES) {
            waitFrame()
            if (!active()) return Visit(Route.LEFT)
            val frame = root()
            val pkg = packageOf(frame)
            if (PatrolForeground.hasLeftTargetPackage(pkg, PackageWhitelist.WECHAT)) return Visit(Route.LEFT)
            if (frame == null || pkg != PackageWhitelist.WECHAT) continue
            val labels = texts(frame)
            if (leftOrder(labels)) return Visit(Route.LEFT)
            val list = listRoute(labels)
            if (list != null) {
                if (sawDetail || i == DETAIL_FRAMES) return Visit(list)
                continue
            }
            val proof = WeChatPaymentDetail.parse(labels, row)
            if (proof == null && !WeChatPaymentDetail.isDetailPage(labels, row)) {
                if (i == DETAIL_FRAMES) return Visit(otherPage(labels))
                continue
            }
            sawDetail = true
            if (proof == null && i < DETAIL_FRAMES) continue

            // 只从本轮点开的详情返回一次。发出返回动作后即使页面加载慢，也不能再按第二次。
            val latest = root()
            val latestPkg = packageOf(latest)
            if (!active() || PatrolForeground.hasLeftTargetPackage(latestPkg, PackageWhitelist.WECHAT)) return Visit(Route.LEFT)
            if (latest == null || latestPkg != PackageWhitelist.WECHAT) return Visit(Route.FINISH)
            val fresh = texts(latest)
            if (leftOrder(fresh)) return Visit(Route.LEFT)
            listRoute(fresh)?.let { return Visit(it, proof) }
            if (!WeChatPaymentDetail.isDetailPage(fresh, row)) return Visit(otherPage(fresh))
            val checked = WeChatPaymentDetail.parse(fresh, row)
            if (proof != null && proof != checked) return Visit(if (checked == null) Route.FINISH else Route.LEFT)
            if (!active()) return Visit(Route.LEFT)
            val sent = runCatching { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }.getOrDefault(false)
            if (!sent) return Visit(Route.FINISH, checked)
            for (poll in 1..RETURN_FRAMES) {
                waitFrame()
                if (!active()) return Visit(Route.LEFT)
                val next = root()
                val nextPkg = packageOf(next)
                if (PatrolForeground.hasLeftTargetPackage(nextPkg, PackageWhitelist.WECHAT)) return Visit(Route.LEFT)
                if (next == null || nextPkg != PackageWhitelist.WECHAT) continue
                val after = texts(next)
                if (leftOrder(after)) return Visit(Route.LEFT)
                val route = listRoute(after)
                if (route == Route.LIST) return Visit(route, checked, back = true)
                if (poll == RETURN_FRAMES && route == null && !WeChatPaymentDetail.isDetailPage(after, row)) {
                    return Visit(otherPage(after), checked, back = true)
                }
            }
            return Visit(Route.FINISH, checked, back = true)
        }
        return Visit(Route.FINISH)
    }

    private companion object {
        const val LIMIT = 4
        const val DETAIL_FRAMES = 20
        const val RETURN_FRAMES = 12
    }
}
