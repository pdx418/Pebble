package com.quietledger.app.feature.ledger.ledger

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Insets
import android.os.Looper
import android.view.View
import android.view.WindowInsets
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
    private fun layoutWindow() {
        fun refresh(view: View) {
            view.forceLayout()
            if (view is android.view.ViewGroup) repeat(view.childCount) { refresh(view.getChildAt(it)) }
        }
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
        fun sendIme(pixels: Int) {
            val type = WindowInsets.Type.ime()
            root.dispatchApplyWindowInsets(WindowInsets.Builder().setVisible(type, pixels > 0)
                .setInsets(type, Insets.of(0, 0, 0, pixels)).build())
            layoutWindow()
        }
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
