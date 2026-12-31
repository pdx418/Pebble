package com.quietledger.app.feature.capture.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.wechat.WeChatBillRowParser
import com.quietledger.app.core.engine.payment.AlipayBillPageParser

/**
 * 三个同进程无障碍服务共用的安全节点读取工具。
 *
 * `AccessibilityNodeInfo` 在系统页面快速刷新时可能已被回收，直接访问 `text` / `contentDescription` /
 * `childCount` 会抛 [IllegalStateException]。三个服务共享同一进程，任一处未捕获异常都会导致系统将
 * 全部三个服务一起记入 `Crashed services`；此处统一用 `runCatching` 隔离节点级异常。
 */
internal object AccessibilityNodes {

    fun safeText(node: AccessibilityNodeInfo): String? =
        runCatching { node.text?.toString()?.takeIf { it.isNotBlank() } }.getOrNull()

    fun safeDesc(node: AccessibilityNodeInfo): String? =
        runCatching { node.contentDescription?.toString()?.takeIf { it.isNotBlank() } }.getOrNull()

    fun safeChild(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? =
        runCatching { node.getChild(index) }.getOrNull()

    fun safeChildCount(node: AccessibilityNodeInfo): Int =
        runCatching { node.childCount }.getOrDefault(0)

    fun collectLabels(root: AccessibilityNodeInfo?, maxDepth: Int, maxNodes: Int): List<String> =
        collectLabels(root, maxDepth, maxNodes, null)

    /** 仅读取可见详情，折叠同一节点原样重复的朗读描述。不同节点的相同值仍参与冲突检查。 */
    internal fun wechatDetailLabels(root: AccessibilityNodeInfo): List<String> =
        collectLabels(root, 40, 2500, null, wechatDetail = true)

    private class VisibleBillRows(private val alipay: Boolean = false) {
        fun isRow(label: String) = if (alipay) AlipayBillPageParser.isRowLabel(label) else WeChatBillRowParser.isRowLabel(label)

        private data class Position(
            val node: Int, val parent: Int, val depth: Int, val rect: Rect, val index: Int?, val button: Boolean,
        )
        private val positions = mutableMapOf<String, MutableList<Position>>()

        fun isNew(node: AccessibilityNodeInfo, label: String, id: Int, parent: Int, depth: Int): Boolean {
            val key = label.trim().substringBefore(",按钮").substringBefore(",按鈕")
            val seen = positions.getOrPut(key) { mutableListOf() }
            // 同一节点的文字与描述、父行及镜像子节点只算一次。
            if (seen.any { it.node == id || it.node == parent }) return false
            val bounds = Rect()
            runCatching { node.getBoundsInScreen(bounds) }
            val index = runCatching { node.collectionItemInfo?.rowIndex?.takeIf { it >= 0 } }.getOrNull()
            val button = runCatching { node.isClickable }.getOrDefault(false) ||
                label.contains(",按钮") || label.contains(",按鈕")
            val position = Position(id, parent, depth, bounds, index, button)
            for ((i, old) in seen.withIndex()) {
                val siblings = parent != 0 && parent == old.parent
                val overlap = minOf(old.rect.bottom, bounds.bottom) - maxOf(old.rect.top, bounds.top)
                val same = when {
                    siblings && old.index != null && index != null -> old.index == index
                    // 微信滚动后会保留屏外流水，每一行都可能裁成同一个零高度矩形。
                    // 每个独立行容器内的同层按钮仍各算一次，普通文本和嵌套副本不增加笔数。
                    alipay && (bounds.isEmpty || old.rect.isEmpty) -> old.depth != depth
                    bounds.isEmpty || old.rect.isEmpty ->
                        !(parent != 0 && old.depth == depth && old.button && button &&
                            (!siblings || (bounds.isEmpty && old.rect.isEmpty)))
                    // 微信相邻行有时共享边缘像素，只有主体重合才视为镜像。
                    else -> overlap * 2 >= minOf(bounds.height(), old.rect.height())
                }
                SyncTrace(if (alipay) "alipay_screen" else "wechat_screen").event("row_position", "same" to same, "siblings" to siblings,
                    "sameLevel" to (old.depth == depth),
                    "firstY" to old.rect.centerY(), "secondY" to bounds.centerY(), "overlap" to overlap,
                    "firstHeight" to old.rect.height(), "secondHeight" to bounds.height(),
                    "indexed" to (index != null && old.index != null), "buttons" to (button && old.button))
                if (same) {
                    if (old.rect.isEmpty && !bounds.isEmpty) seen[i] = position
                    return false
                }
            }
            seen += position
            return true
        }
    }

    private fun collectLabels(
        root: AccessibilityNodeInfo?, maxDepth: Int, maxNodes: Int, rows: VisibleBillRows?,
        wechatDetail: Boolean = false,
        onRow: ((AccessibilityNodeInfo) -> Unit)? = null,
    ): List<String> {
        root ?: return emptyList()
        val out = mutableListOf<String>()
        var visited = 0
        fun visit(node: AccessibilityNodeInfo?, depth: Int, parent: Int) {
            node ?: return
            if (depth > maxDepth || visited >= maxNodes) return
            val id = ++visited
            fun add(label: String) {
                if (rows != null && rows.isRow(label)) {
                    if (!rows.isNew(node, label, id, parent, depth)) return
                    onRow?.invoke(node)
                }
                out += label
            }
            if (!wechatDetail || runCatching { node.isVisibleToUser }.getOrDefault(false)) {
                val text = safeText(node)
                text?.let(::add)
                safeDesc(node)?.takeUnless { wechatDetail && it == text }?.let(::add)
            }
            val count = safeChildCount(node)
            for (i in 0 until count) visit(safeChild(node, i), depth + 1, id)
        }
        visit(root, 0, 0)
        return out
    }

    /** 重用列表采集的去镜像规则，只有整个列表顺序未变、目标仍在屏幕内才允许点开。 */
    internal fun wechatRowNode(
        root: AccessibilityNodeInfo, expected: List<com.quietledger.app.core.engine.wechat.WeChatBillRow>,
        index: Int, pageAt: Long, width: Int, height: Int,
    ): AccessibilityNodeInfo? {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val labels = collectLabels(root, 40, 2500, VisibleBillRows()) { nodes += it }
        if (nodes.size != expected.size || !WeChatNavNavigator.isBillPage(labels, pageAt) ||
            WeChatBillRowParser.parseNodeRows(labels, pageAt).rows != expected) return null
        val hit = nodes.getOrNull(index) ?: return null
        val rect = Rect()
        return hit.takeIf {
            runCatching {
                it.getBoundsInScreen(rect)
                it.isVisibleToUser && !rect.isEmpty && rect.centerX() in 1 until width && rect.centerY() in 1 until height
            }.getOrDefault(false)
        }
    }

    /** 仅采集当前屏幕可见区域内的节点文本（排除 ViewPager 离屏页签，专供自动导航状态机判断当前页）。 */
    fun collectVisibleLabels(
        root: AccessibilityNodeInfo?,
        maxDepth: Int,
        maxNodes: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): List<String> {
        root ?: return emptyList()
        val out = mutableListOf<String>()
        var visited = 0
        val rect = Rect()
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            node ?: return
            if (depth > maxDepth || visited >= maxNodes) return
            visited++
            val visible = runCatching {
                if (!node.isVisibleToUser) return@runCatching false
                node.getBoundsInScreen(rect)
                !rect.isEmpty && rect.centerX() in 0..screenWidth && rect.centerY() in 0..screenHeight
            }.getOrDefault(false)
            if (visible) {
                safeText(node)?.let(out::add)
                safeDesc(node)?.let(out::add)
            }
            val count = safeChildCount(node)
            for (i in 0 until count) visit(safeChild(node, i), depth + 1)
        }
        visit(root, 0)
        return out
    }

    /** 先查主根，读空时退回所有可见窗口根（用于 WebView / 自绘页面兜底）；若指定 [expectedPackage] 则严格过滤包名，防止串窗误抓本 App 界面。 */
    fun collectLabelsWithWindowFallback(
        service: AccessibilityService,
        root: AccessibilityNodeInfo?,
        maxDepth: Int,
        maxNodes: Int,
        expectedPackage: String? = null,
    ): List<String> {
        val rootPkg = runCatching { root?.packageName?.toString() }.getOrNull()
        val rows = when (expectedPackage) {
            PackageWhitelist.WECHAT -> VisibleBillRows()
            PackageWhitelist.ALIPAY -> VisibleBillRows(alipay = true)
            else -> null
        }
        val primary = if (expectedPackage == null || rootPkg == expectedPackage) {
            collectLabels(root, maxDepth, maxNodes, rows)
        } else {
            emptyList()
        }
        if (primary.isNotEmpty()) return primary
        val out = mutableListOf<String>()
        runCatching {
            service.windows.orEmpty().forEach { w ->
                val wRoot = w?.root ?: return@forEach
                val wPkg = runCatching { wRoot.packageName?.toString() }.getOrNull()
                if (expectedPackage != null && wPkg != expectedPackage) return@forEach
                out += collectLabels(wRoot, maxDepth, maxNodes, rows)
            }
        }
        return out
    }

    fun findNodeByLabel(
        node: AccessibilityNodeInfo?,
        targets: List<String>,
        exact: Boolean,
        maxDepth: Int,
        depth: Int = 0,
        requireVisible: Boolean = false,
    ): AccessibilityNodeInfo? {
        node ?: return null
        if (depth > maxDepth) return null
        val t = safeText(node).orEmpty()
        val d = safeDesc(node).orEmpty()
        val matched = targets.any { target ->
            if (exact) t == target || d == target else t.contains(target) || d.contains(target)
        }
        if (matched && (!requireVisible || runCatching { node.isVisibleToUser }.getOrDefault(true))) {
            return node
        }
        val count = safeChildCount(node)
        for (i in 0 until count) {
            findNodeByLabel(safeChild(node, i), targets, exact, maxDepth, depth + 1, requireVisible)?.let { return it }
        }
        return null
    }

    /** 仅通过原生 `ACTION_CLICK` 向上寻找可点击祖先节点触发点击，不注入手势或滑动。 */
    fun clickClickableAncestor(hit: AccessibilityNodeInfo, maxHops: Int = 12): Boolean {
        var cur: AccessibilityNodeInfo? = hit
        repeat(maxHops) {
            val node = cur ?: return false
            if (runCatching { node.isClickable }.getOrDefault(false)) {
                if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                    return true
                }
            }
            cur = runCatching { node.parent }.getOrNull()
        }
        return false
    }

    /** 检查节点或其向上 [maxHops] 级祖先中是否存在可点击节点。 */
    fun hasClickableAncestor(node: AccessibilityNodeInfo, maxHops: Int = 6): Boolean {
        var cur: AccessibilityNodeInfo? = node
        repeat(maxHops) {
            val current = cur ?: return false
            if (runCatching { current.isClickable }.getOrDefault(false)) return true
            cur = runCatching { current.parent }.getOrNull()
        }
        return false
    }

    /**
     * 按繁简归一 + 可点击祖先 + 屏幕位置偏好，查找最佳微信导航目标节点。
     * 解决「錢包¥41.15」拼接文本、「賬單」在右上角/需祖先点击、或「我」与顶栏重名的问题。
     */
    fun findBestNavNode(
        root: AccessibilityNodeInfo?,
        simplifiedTargets: List<String>,
        screenWidth: Int,
        screenHeight: Int,
        preferTopMaxYRatio: Float? = null,
        preferBottomMinYRatio: Float? = null,
        maxDepth: Int = 40,
        normalizer: (String) -> String = { it },
    ): AccessibilityNodeInfo? {
        root ?: return null
        val normalizedTargets = simplifiedTargets.map { normalizer(it.trim()) }.filter { it.isNotEmpty() }.toSet()
        if (normalizedTargets.isEmpty()) return null

        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        val rect = Rect()

        fun scoreText(raw: String, bounds: Rect, clickable: Boolean, visible: Boolean): Int? {
            val norm = normalizer(raw.trim())
            if (norm.isEmpty()) return null
            val exact = norm in normalizedTargets
            val prefix = !exact && normalizedTargets.any { t ->
                norm.startsWith(t) && (norm.length <= t.length + 14)
            }
            if (!exact && !prefix) return null

            var score = if (exact) 100 else 60
            if (clickable) score += 40
            if (visible && !bounds.isEmpty && bounds.width() > 0 && bounds.height() > 0 &&
                bounds.centerX() in 1 until screenWidth && bounds.centerY() in 1 until screenHeight
            ) {
                score += 30
            }
            if (preferTopMaxYRatio != null && screenHeight > 0 && !bounds.isEmpty &&
                bounds.centerY() <= screenHeight * preferTopMaxYRatio
            ) {
                score += 35
            }
            if (preferBottomMinYRatio != null && screenHeight > 0 && !bounds.isEmpty &&
                bounds.centerY() >= screenHeight * preferBottomMinYRatio
            ) {
                score += 35
            }
            return score
        }

        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            node ?: return
            if (depth > maxDepth) return
            val t = safeText(node).orEmpty()
            val d = safeDesc(node).orEmpty()
            if (t.isNotEmpty() || d.isNotEmpty()) {
                val visible = runCatching { node.isVisibleToUser }.getOrDefault(true)
                runCatching { node.getBoundsInScreen(rect) }
                val clickable = hasClickableAncestor(node)
                val s1 = if (t.isNotEmpty()) scoreText(t, rect, clickable, visible) else null
                val s2 = if (d.isNotEmpty()) scoreText(d, rect, clickable, visible) else null
                val s = listOfNotNull(s1, s2).maxOrNull()
                if (s != null && s > bestScore) {
                    bestScore = s
                    bestNode = node
                }
            }
            val count = safeChildCount(node)
            for (i in 0 until count) {
                visit(safeChild(node, i), depth + 1)
            }
        }
        visit(root, 0)
        return bestNode
    }
}
