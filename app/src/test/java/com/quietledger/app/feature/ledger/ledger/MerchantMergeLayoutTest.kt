package com.quietledger.app.feature.ledger.ledger

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Insets
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.animation.LinearInterpolator
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MerchantMergeLayoutTest {
    @get:Rule val frames = ComposeFrames()
    private lateinit var root: View
    private val search = "搜索商家、别名或原始名称"

    private fun render(dark: Boolean = false, scale: Float = 1f, check: () -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val day = LocalDate.of(2026, 1, 10)
        val names = listOf("朝露超市 · 东门", "朝露超市 · 湖畔", "清风茶屋", "西溪文具", "四月咖啡",
            "向阳面馆", "小湖书屋", "星空影院", "晴天便利店", "云朵快印", "春日印务")
        val groups = mapOf("打印店" to names.takeLast(2).toSet())
        val payments = names.mapIndexed { i, name ->
            val shop = ShopName(merchantKey(name), name, "打印店".takeIf { name in groups.getValue("打印店") }, name)
            val paid = (i + 1L) * 1290
            ShopPayment(i.toLong(), shop, if (i < 2) "日用" else "其他", "微信", day, 0L, paid, 0, paid, paid)
        }
        val book = ShopBook(payments, groups, day)
        try {
            val activity = controller.get()
            root = activity.window.decorView
            WindowCompat.setDecorFitsSystemWindows(activity.window, false)
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                    QuietLedgerTheme(darkTheme = dark) {
                        Scaffold(bottomBar = { Spacer(Modifier.fillMaxWidth().height(76.dp)) }) { inner ->
                            Box(Modifier.fillMaxSize().padding(inner)) {
                                MergePage(book, null, null, merchantTabInsets(LedgerSubTab.MERCHANTS, inner), {}) {}
                            }
                        }
                    }
                }
            }
            frames.advance(root, 12)
            check()
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    // Robolectric 不会为手动派发的 IME 变化安排完整的窗口测量。
    private fun refresh(view: View) {
        view.forceLayout()
        if (view is android.view.ViewGroup) repeat(view.childCount) { refresh(view.getChildAt(it)) }
    }

    private fun layoutWindow() {
        frames.advance(root)
        refresh(root)
        frames.advance(root)
    }

    private fun node(label: String, action: SemanticsPropertyKey<*>? = null): SemanticsNode {
        layoutWindow()
        val all = frames.nodes(root)
        return all.firstOrNull {
            (it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == label } == true ||
                label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()) &&
                (action == null || it.config.contains(action))
        } ?: error("找不到 $label，当前 ${all.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }}")
    }

    private fun click(label: String) {
        assertTrue(node(label, SemanticsActions.OnClick).config[SemanticsActions.OnClick].action!!.invoke())
    }

    private fun drawPage(file: String) {
        layoutWindow()
        val view = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView ?: root
        if (view !== root) frames.advance(view, 24)
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(image)
            root.draw(canvas)
            if (view !== root) view.draw(canvas)
            val colors = mutableSetOf<Int>()
            for (x in 0 until image.width step 8) for (y in 0 until image.height step 8) colors.add(image.getPixel(x, y))
            assertTrue("界面没有实际绘制", colors.size > 20)
            java.io.File("build/reports/merchant-merge/$file.png").apply { parentFile.mkdirs() }.outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }

    private fun verifyRows() {
        val rows = frames.nodes(root).filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Checkbox }
            .map { it.boundsInRoot }.filterNot { it.isEmpty }
        assertTrue("需要至少一行", rows.isNotEmpty())
        assertTrue("有半行被遮挡 $rows", rows.maxOf { it.height } - rows.minOf { it.height } <= 1f)
        assertTrue(rows.last().bottom <= node("仅影响商家统计和退款推荐").boundsInRoot.top)
        assertTrue("整行至少 48dp", rows.first().height >= 48 * root.resources.displayMetrics.density)
        assertTrue(node("原账单的名称和分类保持不变").boundsInRoot.bottom <= node("预览归并结果").boundsInRoot.top)
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun largerTextKeepsTheFooterAndRowsSeparate() = render(scale = 1.4f) {
        click("朝露超市 · 东门")
        click("选择「朝露」相关名称")
        drawPage("large-font")
        verifyRows()
        val times = node(" · 2 次").boundsInRoot
        val net = node("净支出").boundsInRoot
        assertTrue("次数与净支出应分开", net.top >= times.bottom || net.left - times.right >= 7 * root.resources.displayMetrics.density)
        val button = node("预览归并结果").boundsInRoot
        assertTrue(button.height >= 46 * root.resources.displayMetrics.density)
    }

    @Test fun duplicateNameIsNotPreviewedAndTheOtherLedgerTabsKeepTheirInsets() = render {
        LedgerSubTab.entries.filter { it != LedgerSubTab.MERCHANTS }.forEach {
            assertEquals(Modifier, merchantTabInsets(it, PaddingValues(bottom = 76.dp)))
        }
        click("朝露超市 · 东门")
        click("清风茶屋")
        for (name in listOf("晴天便利店", "打印店")) {
            val field = node("归并后的名称", SemanticsActions.SetText)
            assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(name)))
            click("预览归并结果")
            layoutWindow()
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
            node("已选 2 家")
        }
    }

    @Test fun selectionUsesWholeRowsAndClearResetsTheDraft() = render {
        assertTrue(node("请至少选择两个商家").config.contains(SemanticsProperties.Disabled))
        click("朝露超市 · 东门")
        click("选择「朝露」相关名称")
        drawPage("light")
        verifyRows()
        node("¥38.70")
        click("预览归并结果")
        drawPage("preview")
        val dialog = requireNotNull(ShadowDialog.getLatestDialog()?.window?.decorView)
        val popup = frames.nodes(dialog)
        fun control(name: String) = popup.single {
            it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == name } == true
        }
        assertTrue(control("确认归并").boundsInRoot.bottom <= control("返回修改").boundsInRoot.top)
        assertTrue(control("返回修改").config[SemanticsActions.OnClick].action!!.invoke())
        click("清空")
        node("已选 0 家")
        node("请至少选择两个商家")
        assertEquals("", node("归并后的名称", SemanticsActions.SetText).config[SemanticsProperties.EditableText].text)
    }

    private fun keyboardInsets(pixels: Int): WindowInsets {
        val type = WindowInsets.Type.ime()
        return WindowInsets.Builder().setVisible(type, pixels > 0)
            .setInsets(type, Insets.of(0, 0, 0, pixels)).build()
    }

    private fun sendIme(pixels: Int) {
        root.dispatchApplyWindowInsets(keyboardInsets(pixels))
        layoutWindow()
    }

    @Test fun nameSlidesWithTheListAndReturnsOnKeyboardDismissal() = keyboardMotion("归并后的名称")

    @Test fun searchSlidesWithTheListAndReturnsOnKeyboardDismissal() = keyboardMotion(search)

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun narrowKeyboardMotionDoesNotExposeExtraRows() = keyboardMotion(search, peakDp = 240)

    @Test @Config(qualifiers = "w360dp-h480dp-xhdpi")
    fun smallWindowKeepsItsCompactLayoutAsKeyboardCrossesBottomBar() =
        keyboardMotion("归并后的名称", peakDp = 240, hasTitle = false)

    @Test @Config(qualifiers = "w360dp-h540dp-xhdpi")
    fun smallWindowNeverLeavesHalfVisibleControlsWhenKeyboardStops() = render {
        val density = root.resources.displayMetrics.density
        val button = "请至少选择两个商家"
        val fullButton = node(button).boundsInRoot.height
        assertTrue(node(search, SemanticsActions.RequestFocus).config[SemanticsActions.RequestFocus].action!!.invoke())
        for (dp in listOf(300, 380, 300, 0)) {
            sendIme((dp * density).toInt())
            val labels = frames.nodes(root).flatMap { n ->
                n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text to n.boundsInRoot }
            }.toMap()
            assertEquals(dp == 0, "净支出" in labels)
            assertEquals(dp == 0, "仅影响商家统计和退款推荐" in labels)
            if (dp == 380) assertFalse(button in labels)
            else assertEquals(fullButton, labels.getValue(button).height, 1f)
        }
    }

    @Test fun reversingKeyboardMidwayRetracesTheSamePath() = keyboardMotion(search, reverse = true)

    private fun keyboardMotion(field: String, peakDp: Int = 300, hasTitle: Boolean = true, reverse: Boolean = false) = render {
        val density = root.resources.displayMetrics.density
        val peak = (peakDp * density).toInt()
        val input = node(field, SemanticsActions.RequestFocus)
        assertTrue(input.config[SemanticsActions.RequestFocus].action!!.invoke())
        frames.advance(root)
        val origin = frames.nodes(root, 0)
        val anchor = origin.first { it.config.getOrNull(SemanticsProperties.Role) == Role.Checkbox }
        fun List<SemanticsNode>.fieldTop() = single { it.id == input.id }.boundsInRoot.top
        val firstTop = anchor.boundsInRoot.top
        val firstInput = origin.fieldTop()
        val height = anchor.boundsInRoot.height
        val path = mutableListOf(firstTop)
        val inputPath = mutableListOf(firstInput)
        val titleHeights = mutableListOf<Float>()
        val counts = mutableListOf<Int>()
        val keyboardPath = mutableListOf(0)
        val button = origin.single { it.config.getOrNull(SemanticsProperties.Text)?.any { t ->
            t.text == "请至少选择两个商家"
        } == true }
        val bottom = button.boundsInRoot.bottom

        fun animate(opening: Boolean) {
            val animation = WindowInsetsAnimation(WindowInsets.Type.ime(), LinearInterpolator(), 240L)
            root.dispatchWindowInsetsAnimationPrepare(animation)
            root.dispatchApplyWindowInsets(keyboardInsets(if (opening) peak else 0))
            root.dispatchWindowInsetsAnimationStart(animation,
                WindowInsetsAnimation.Bounds(Insets.NONE, Insets.of(0, 0, 0, peak)))
            for (tick in 0..15) {
                val phase = if (reverse && opening && tick < 8) listOf(0, 2, 4, 6, 8, 7, 6, 7)[tick]
                    else tick.coerceAtMost(12)
                val keyboard = peak * (if (opening) phase else 12 - phase) / 12
                animation.fraction = phase / 12f
                if (tick <= 12) root.dispatchWindowInsetsAnimationProgress(keyboardInsets(keyboard), listOf(animation))
                if (tick == 12) root.dispatchWindowInsetsAnimationEnd(animation)
                // 一步只前进 20ms。普通的 node() 会等布局稳定，跳过整段动画。
                refresh(root)
                frames.advance(root, 1)
                val nodes = frames.nodes(root, 0)
                val rows = nodes.filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Checkbox &&
                    !it.boundsInRoot.isEmpty }
                assertEquals(anchor.id, rows.first().id)
                val bounds = rows.map { it.boundsInRoot }
                assertTrue(bounds.all { it.height == height })
                assertTrue(bounds.zipWithNext().all { (a, b) -> b.top - a.bottom == 7 * density })
                counts += rows.size
                keyboardPath += keyboard
                path += bounds.first().top
                inputPath += nodes.fieldTop()
                titleHeights += nodes.firstOrNull { it.config.getOrNull(SemanticsProperties.Text)?.any { t ->
                    t.text == "商家归并"
                } == true }?.boundsInRoot?.height ?: 0f
                assertEquals("底栏只避让一次键盘", bottom - (keyboard - 76 * density).coerceAtLeast(0f),
                    nodes.single { it.id == button.id }.boundsInRoot.bottom, 2f)
            }
        }
        animate(true)
        val turn = path.lastIndex
        assertTrue(frames.nodes(root, 0).single { it.id == input.id }.config[SemanticsProperties.Focused])
        animate(false)
        val range = minOf(counts.first(), counts[turn - 1])..maxOf(counts.first(), counts[turn - 1])
        assertTrue("中途不应多露或少露商家行 $counts", counts.all { it in range })
        for (track in listOf(path, inputPath)) {
            val up = track.take(turn + 1)
            val down = track.drop(turn)
            assertTrue("展开和收起都要经过中间帧 $track", up.distinct().size >= 6 && down.distinct().size >= 6)
            if (reverse) {
                assertTrue(up[5] < up[7])
                assertEquals(up[4], up[7], 1f)
            } else assertTrue("不能回跳 $track", up.zipWithNext().all { (a, b) -> b <= a })
            assertTrue("收起时不能回跳 $track", down.zipWithNext().all { (a, b) -> b >= a })
            assertEquals(track.first(), track.last(), 1f)
            for (i in track.indices) {
                val progress = ((keyboardPath[i] - 76 * density) / (peak - 76 * density)).coerceIn(0f, 1f)
                assertEquals("包括首尾在内都应跟随键盘行程，帧 $i",
                    track.first() + (track[turn] - track.first()) * progress, track[i], 3f)
            }
        }
        if (hasTitle) {
            assertTrue("标题逐步移出和恢复 $titleHeights", titleHeights.distinct().size >= 4 &&
                titleHeights[turn - 1] == 0f && titleHeights.last() > 0f)
        } else assertTrue(titleHeights.all { it == 0f })
        assertFalse(node(field, SemanticsActions.SetText).config[SemanticsProperties.Focused])
    }

    @Test fun searchKeyboardKeepsRowsStableThroughOpeningAndSystemBack() =
        verifyKeyboardFrames(search, dismissBySelection = false)

    @Test fun nameKeyboardKeepsRowsStableWhenSelectionClearsFocusBeforeClosing() =
        verifyKeyboardFrames("归并后的名称", dismissBySelection = true)

    private fun verifyKeyboardFrames(field: String, dismissBySelection: Boolean) = render {
        val density = root.resources.displayMetrics.density
        val scroller = frames.nodes(root).firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }
        assertTrue(scroller(1))
        node("朝露超市 · 湖畔")
        val heights = mutableListOf<Float>()
        val gaps = mutableListOf<Float>()
        val tops = mutableListOf<Float>()
        val anchors = mutableListOf<String>()
        val bottoms = mutableListOf<Float>()
        val steps = listOf(0, 20, 90, 160, 230, 250, 300, 330, 300, 245, 160, 80, 20, 0)
        steps.forEachIndexed { i, dp ->
            if (i == 1) assertTrue(node(field, SemanticsActions.RequestFocus)
                .config[SemanticsActions.RequestFocus].action!!.invoke())
            if (i == 8 && dismissBySelection) click("朝露超市 · 湖畔")
            sendIme((dp * density).toInt())
            val nodes = frames.nodes(root)
            val visible = nodes.filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Checkbox &&
                !it.boundsInRoot.isEmpty }
            assertTrue("键盘高度 ${dp}dp 时需要两条完整的商家行", visible.size >= 2)
            anchors += visible.first().config[SemanticsProperties.Text].first().text
            val bounds = visible.map { it.boundsInRoot }
            heights += bounds.map { it.height }
            gaps += bounds.zipWithNext { current, next -> next.top - current.bottom }
            tops += bounds.first().top
            bottoms += nodes.single { n -> n.config.getOrNull(SemanticsProperties.Text)?.any {
                it.text == "请至少选择两个商家" || it.text == "还需选择 1 个商家"
            } == true }.boundsInRoot.bottom
        }
        assertEquals("开合过程不能反复缩放商家行，像素高度 ${heights.distinct()}", 1, heights.distinct().size)
        assertEquals("开合过程不能改变行距", 1, gaps.distinct().size)
        // 直接派发静态高度时没有系统开合轨迹。底栏内保持原位，越过底栏后保持输入布局。
        for (group in steps.indices.groupBy { steps[it] > 76 }.values) {
            assertEquals("同一布局内不应上下跳动 $tops", 1, group.map { tops[it] }.distinct().size)
        }
        assertEquals("首行不能被重新吸附", setOf("朝露超市 · 湖畔"), anchors.toSet())
        for (i in 2 until steps.lastIndex) {
            val movement = (steps[i] - 76).coerceAtLeast(0) * density
            assertEquals("操作区应跟随键盘移动一次", movement, bottoms[1] - bottoms[i], 2f)
        }
        assertEquals(bottoms.first(), bottoms.last(), 2f)
        assertFalse(node(field, SemanticsActions.SetText).config[SemanticsProperties.Focused])
    }

    @Test fun focusWithoutASoftKeyboardSurvivesInputAndFiltering() = render {
        val field = node(search, SemanticsActions.RequestFocus)
        assertTrue(field.config[SemanticsActions.RequestFocus].action!!.invoke())
        val input = node(search, SemanticsActions.SetText)
        assertTrue(input.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("清风")))
        node("清风茶屋")
        assertTrue(node(search, SemanticsActions.SetText).config[SemanticsProperties.Focused])
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun narrowDarkLayoutAndImeOnlyUseTheRemainingSpace() = render(dark = true) {
        click("朝露超市 · 东门")
        click("朝露超市 · 湖畔")
        drawPage("narrow-dark")
        verifyRows()
        val scroller = frames.nodes(root).firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }
        assertTrue(scroller(3))
        node("西溪文具")
        verifyRows()
        val initial = node("预览归并结果").boundsInRoot.bottom
        val field = node(search, SemanticsActions.RequestFocus)
        assertTrue(field.config[SemanticsActions.RequestFocus].action!!.invoke())
        frames.advance(root)
        val density = root.resources.displayMetrics.density
        val keyboard = (240 * density).toInt()
        sendIme(keyboard)
        assertTrue(node(search, SemanticsActions.SetText).config[SemanticsProperties.Focused])
        drawPage("keyboard")
        verifyRows()
        val visible = node("预览归并结果").boundsInRoot.bottom
        assertEquals(keyboard - 76 * density, initial - visible, 2f)
        assertTrue(node(search, SemanticsActions.SetText).boundsInRoot.bottom < visible)
        sendIme(0)
        drawPage("keyboard-closed")
        assertFalse(node(search, SemanticsActions.SetText).config[SemanticsProperties.Focused])
        assertEquals(initial, node("预览归并结果").boundsInRoot.bottom, 2f)
        verifyRows()
        val name = node("归并后的名称", SemanticsActions.RequestFocus)
        assertTrue(name.config[SemanticsActions.RequestFocus].action!!.invoke())
        sendIme(keyboard)
        drawPage("name-keyboard")
        assertTrue(node("归并后的名称", SemanticsActions.SetText).boundsInRoot.bottom < visible)
        assertEquals(visible, node("预览归并结果").boundsInRoot.bottom, 2f)
        verifyRows()
        sendIme(0)
        assertFalse(node("归并后的名称", SemanticsActions.SetText).config[SemanticsProperties.Focused])
    }
}
