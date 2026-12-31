package com.quietledger.app.feature.ledger.ledger

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.ComposeView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import org.junit.Rule
import org.robolectric.shadows.ShadowDialog
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-xxhdpi")
class MerchantUiTest {
    @get:Rule val sheetFrames = ComposeFrames()
    private lateinit var activity: ComponentActivity
    private val frames = BroadcastFrameClock()
    private var frameTime = 0L

    private fun mount(dark: Boolean, content: @Composable () -> Unit, check: () -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        // 使用本测试自己的帧时钟，避免依赖其他 Robolectric 窗口残留的 Choreographer 回调。
        val dispatcher = android.os.Handler(Looper.getMainLooper()).asCoroutineDispatcher().immediate
        val scope = CoroutineScope(dispatcher + frames)
        val recomposer = Recomposer(scope.coroutineContext)
        val root = ComposeView(controller.get())
        try {
            activity = controller.get()
            root.setParentCompositionContext(recomposer)
            root.setContent { QuietLedgerTheme(darkTheme = dark, content = content) }
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            activity.setContentView(root)
            val main = shadowOf(Looper.getMainLooper())
            main.idle()
            val view = activity.window.decorView
            view.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 960, 1920)
            main.idle()
            check()
        } finally {
            root.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun scrollTo(index: Int) {
        val scroll = collectSemanticsNodes(activity).firstNotNullOf { node ->
            node.config.getOrNull(SemanticsActions.ScrollToIndex)?.action
        }
        assertTrue(scroll(index))
    }

    private fun visibleNodes(): List<SemanticsNode> {
        val dialog = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
        return if (dialog == null) collectSemanticsNodes(activity)
            else sheetFrames.nodes(requireNotNull(dialog.window).decorView, 6)
    }

    private fun await(label: String, click: Boolean = false) {
        var texts: List<String> = emptyList()
        repeat(30) {
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            frameTime += 32_000_000L
            frames.sendFrame(frameTime)
            shadowOf(Looper.getMainLooper()).idleFor(32L, java.util.concurrent.TimeUnit.MILLISECONDS)
            val view = activity.window.decorView
            fun remeasure(v: View) {
                v.forceLayout()
                if (v is ViewGroup) for (i in 0 until v.childCount) remeasure(v.getChildAt(i))
            }
            remeasure(view)
            view.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 960, 1920)
            val nodes = visibleNodes()
            fun text(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
            texts = nodes.flatMap(::text)
            val node = nodes.firstOrNull { label in text(it) && (!click || it.config.getOrNull(SemanticsActions.OnClick) != null) }
            if (node == null && "正在统计…" in texts) Thread.sleep(5L)
            if (node != null) {
                if (click) assertTrue(label, node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
                return
            }
        }
        throw AssertionError("未找到 $label，当前显示 $texts")
    }

    @Test fun rankDetailAndMergePreviewOnNarrowScreen() {
        val day = LocalDate.of(2026,12,24)
        val sample = listOf("京东商城", "京东自营").mapIndexed { index, name ->
            ShopPayment(index.toLong()+1, ShopName(name,name,null,name),"网购","微信",day,
                1798048800000L, 6990L, 0L, 6990L, 6990L)
        }
        val book = ShopBook(sample, emptyMap(), day)
        mount(false, { MerchantPages(book, null, {}, Modifier) {} }) {
            await("常用商家")
            await("2 家")
            // 320dp 窄屏按真实滚动顺序展开惰性列表。顶部汇总和筛选项占前三项。
            scrollTo(3)
            await("京东商城", true)
            await("商家详情")
            scrollTo(1)
            await("近六个月趋势")
            await("11月", true)
            scrollTo(0)
            await("2026-11 · 净支出")
            await("归并", true)
            await("商家归并")
            await("还需选择 1 个商家")
            await("选择「京东」相关名称", true)
            await("预览归并结果", true)
            await("2 家商家 · 2 次")
            await("净支出")
            await("¥139.80")
            await("京东自营")
            val nodes = visibleNodes()
            fun bounds(vararg labels: String) = nodes.filter { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text in labels } == true
            }.map { it.boundsInRoot }
            val names = bounds("京东商城", "京东自营", "2 家商家 · 2 次")
            val values = bounds("¥139.80", "¥69.90")
            assertEquals(4, names.size)
            assertEquals(3, values.size)
            assertTrue("商家名须与汇总首字对齐", names.maxOf { it.left } - names.minOf { it.left } <= 1f)
            assertTrue("金额须与合计右对齐", values.maxOf { it.right } - values.minOf { it.right } <= 1f)
            await("返回修改", true)
            await("商家归并")
        }
    }

    @Test fun compactSwitchChangesAmountsInDarkMode() {
        val day = LocalDate.of(2026, 12, 24)
        val payment = ShopPayment(1L, ShopName("小路", "小路", null, "小路"), "餐饮", "微信", day,
            1798048800000L, 9600L, 0L, 4800L, 9600L)
        val book = ShopBook(listOf(payment), emptyMap(), day)
        mount(true, { MerchantPages(book, null, {}, Modifier) {} }) {
            await("¥48.00")
            await("总支出", true)
            await("¥96.00")
            await("净支出", true)
            await("¥48.00")
        }
    }

    @Test fun darkRefundPreviewRequiresConfirmation() {
        var picked = 0L
        val option = RefundOption(8L, "12月21日 14:07", "京东商城", 6990L, 2635L, 0L, false, reason = "同一商家")
        mount(true, {
            Column(Modifier.fillMaxWidth().heightIn(max = 377.dp)) {
                RefundPicker("京东 · 退款", "微信", 2635L, listOf(option), {}, {}, { picked = it.originId })
            }
        }) {
            await("京东商城", true)
            await("确认退款关联")
            await("¥43.55")
            assertEquals(0L, picked)
            await("确认关联退款", true)
            assertEquals(8L, picked)
        }
    }

    @Test fun ordinaryIncomeCanStillBeAssignedToAa() {
        val income = Transaction(id = 1L, type = TxType.INCOME, amountCents = 2635L, effectiveAmountCents = 2635L,
            accountId = 1L, merchantRaw = "转账", categoryId = "transfer",
            reviewStatus = ReviewStatus.USER_CONFIRMED, occurredAt = 1798048800000L)
        fun allowed(tx: Transaction) = LedgerPresenter.detail(tx, emptyList(), emptyMap())
            .copy(refundOptions = emptyList()).canLinkAaRepayment
        assertTrue(allowed(income))
        assertFalse(allowed(income.copy(merchantRaw = "京东退款")))
        assertFalse(allowed(income.copy(refundOfTxId = 2L)))
        assertFalse(allowed(income.copy(aaReceivableId = 3L)))
    }

    private fun collectSemanticsNodes(activity: ComponentActivity): List<SemanticsNode> {
        fun findCompose(v: View): View? {
            if (v.javaClass.name.contains("AndroidComposeView")) return v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) findCompose(v.getChildAt(i))?.let { return it }
            }
            return null
        }
        val compose = findCompose(activity.window.decorView) ?: return emptyList()
        val ownerMethod = generateSequence<Class<*>>(compose.javaClass) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name.startsWith("getSemanticsOwner") } ?: return emptyList()
        val owner = ownerMethod.invoke(compose) ?: return emptyList()
        val root = owner.javaClass.methods.firstOrNull { it.name.startsWith("getRootSemanticsNode") }
            ?.invoke(owner) as? SemanticsNode ?: return emptyList()
        val out = mutableListOf<SemanticsNode>()
        fun walk(n: SemanticsNode) { out.add(n); n.children.forEach { walk(it) } }
        walk(root)
        return out
    }
}
