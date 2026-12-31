package com.quietledger.app.feature.ledger.ledger

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import java.time.LocalDate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xhdpi")
class MerchantMergeFlowTest {
    @get:Rule val frames = ComposeFrames()
    private lateinit var activity: ComponentActivity
    private val today = LocalDate.of(2026, 12, 24)
    private val east = "晴岚茶铺 · 东门"
    private val west = "晴岚茶铺 · 西门"
    private val other = "纸鸢书店"
    private val nameField = "归并后的名称"
    private val searchField = "搜索商家、别名或原始名称"

    private fun payment(id: Long, title: String, paid: Long, net: Long = paid): TransactionEntity {
        val stamp = today.atTime(11, id.toInt()).atZone(LedgerZone.DEFAULT).toInstant().toEpochMilli()
        return TransactionEntity(
            id = id, type = TxType.EXPENSE, amountCents = paid, effectiveAmountCents = net,
            accountId = 1L, categoryId = "dining", occurredAt = stamp, createdAt = stamp, dedupHash = "fake-$id",
            merchantRaw = if (title == west) "云杉巷茶饮" else title, itemTitle = title,
            classifyTier = ClassifyTier.TIER1_MEMORY, reviewStatus = ReviewStatus.USER_CONFIRMED,
        )
    }

    // 东门第一笔只由自己承担 8 元。预览和商家排行应使用相同的净支出及次数。
    private val rows = listOf(
        payment(1, east, 2_000, 800), payment(2, east, 900), payment(3, west, 1_250), payment(4, other, 3_000),
    )

    private val transactions = MutableStateFlow(rows)

    private fun book(groups: Map<String, Set<String>>, payments: List<TransactionEntity> = transactions.value) =
        ShopBook.build(payments, emptyList(), groups, emptyMap(), mapOf("dining" to "餐饮"), LedgerZone.DEFAULT, today)

    private fun savedGroups() = runBlocking { MerchantGroups(activity.applicationContext).read() }

    private fun withMerchants(check: () -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity = controller.get()
            val store = MerchantGroups(activity.applicationContext)
            activity.setContent {
                QuietLedgerTheme(darkTheme = false) {
                    val groups by store.changes.collectAsState(initial = emptyMap())
                    val payments by transactions.collectAsState()
                    val current = remember(groups, payments) { book(groups, payments) }
                    MerchantPages(current, store, {}, Modifier, latestBook = { book(groups) }) {}
                }
            }
            click("归并商家")
            find("请至少选择两个商家")
            check()
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun confirmInTheSameFrameAsANetChangeRequiresAnotherPreview() = withMerchants {
        click(east)
        click(west)
        click("预览归并结果")
        find("¥29.50")
        val confirm = find("确认归并").config[SemanticsActions.OnClick].action!!
        // 不推进帧。模拟最新账本已发出、画面仍是旧预览时点下确认。
        transactions.value = rows.map { if (it.id == 1L) it.copy(effectiveAmountCents = 900L) else it }
        assertTrue(confirm())
        find("商家归并")
        assertTrue(savedGroups().isEmpty())
        find("已选 2 家")
        click("预览归并结果")
        find("¥30.50")
        click("确认归并")
        find("已完成归并")
        assertEquals(1, savedGroups().size)
    }

    @Test fun unmergeShowsBothRestoredShopsAboveThePriorFirstRow() {
        transactions.value = rows + payment(5, west, 500) +
            (6L..25L).map { payment(it, "纸鸢书店$it", 100) }
        withMerchants {
            click(east)
            click(west)
            click("预览归并结果")
            click("确认归并")
            click("继续归并")
            click("已归并 1 组")
            click("解除")
            click("确认解除")
            find("已归并 0 组")
            val visibleRows = visible().filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Checkbox &&
                !it.boundsInRoot.isEmpty }
            assertEquals(setOf(east, west), visibleRows.take(2).map { it.labels().first() }.toSet())
        }
    }

    @Test fun savedGroupCanOpenAllTimeStatistics() = withMerchants {
        click(east)
        click("选择「晴岚」相关名称")
        click("预览归并结果")
        click("确认归并")
        click("查看商家统计")
        find("常用商家")
        find("晴岚茶铺")
        find("餐饮 · 已归并")
        assertEquals(1, savedGroups().size)
    }

    @Test fun selectAcrossSearchEditPreviewSaveAndConfirmUnmerge() = withMerchants {
        click(east)
        find("还需选择 1 个商家")
        assertField(nameField, "晴岚茶铺")
        type(nameField, "茶铺日常")
        type(searchField, "不存在的商家")
        assertField(searchField, "不存在的商家")
        assertFalse(visible().any { it.config.getOrNull(SemanticsProperties.Role) == Role.Checkbox })
        find("还需选择 1 个商家")
        // 西门仅原始名称含“云杉”。筛选后东门仍在已选集合里。
        type(searchField, "云杉")
        assertField(searchField, "云杉")
        assertFalse(visible().any { it.isRow(east) })
        click(west)
        assertField(nameField, "茶铺日常")
        click("已选 2 家")
        requireSheet()
        find(east)
        find(west)
        click("取消选择$west")
        click("继续选择")
        find("还需选择 1 个商家")
        type(searchField, "")
        assertRow(east, ToggleableState.On)
        assertRow(west, ToggleableState.Off)
        assertField(nameField, "茶铺日常")
        click(west)
        type(nameField, "")
        find("请填写归并后的名称")
        type(nameField, "两店茶饮")
        click("预览归并结果")
        requireSheet()
        find("两店茶饮")
        find("2 家商家 · 3 次")
        find("¥29.50")
        assertTrue(savedGroups().isEmpty())
        click("返回修改")
        assertField(nameField, "两店茶饮")
        assertRow(east, ToggleableState.On)
        assertRow(west, ToggleableState.On)
        type(nameField, "晴岚两店")
        click("预览归并结果")
        find("晴岚两店")
        assertTrue(savedGroups().isEmpty())
        click("确认归并")
        find("已完成归并")
        val saved = savedGroups()
        assertEquals(mapOf("晴岚两店" to setOf(merchantKey(east), merchantKey(west))), saved)
        val ranking = book(saved).rank(ShopPeriod.ALL, CategoryExpenseMode.NET, ShopSort.COUNT)
        assertEquals(listOf("晴岚两店", other), ranking.map { it.name.label })
        assertEquals(ShopStats(3, 2_950L), ranking.first().stats)
        click("继续归并")
        find("已归并 1 组")
        assertRow(other, ToggleableState.Off)
        assertFalse(visible().any { it.isRow(east) || it.isRow(west) })
        click("已归并 1 组")
        requireSheet()
        find("晴岚两店")
        click("解除")
        find("确认解除")
        assertEquals(saved, savedGroups())
        click("取消")
        find("解除")
        assertEquals(saved, savedGroups())
        click("完成")
        click("已归并 1 组")
        click("解除")
        click("确认解除")
        assertRow(east, ToggleableState.Off)
        assertRow(west, ToggleableState.Off)
        assertRow(other, ToggleableState.Off)
        assertTrue(savedGroups().isEmpty())
    }

    private fun visible(): List<SemanticsNode> {
        val root = activity.window.decorView
        fun refresh(view: android.view.View) {
            view.forceLayout()
            if (view is android.view.ViewGroup) repeat(view.childCount) { refresh(view.getChildAt(it)) }
        }
        refresh(root)
        val page = frames.nodes(root, 2)
        val dialog = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing } ?: return page
        val popup = requireNotNull(dialog.window).decorView
        refresh(popup)
        return frames.nodes(popup, 4)
    }

    private fun requireSheet() {
        visible()
        assertTrue("应在弹层中核对", ShadowDialog.getLatestDialog()?.isShowing == true)
    }

    private fun SemanticsNode.labels() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
        config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    private fun SemanticsNode.isRow(title: String) =
        config.getOrNull(SemanticsProperties.Role) == Role.Checkbox && title in labels()

    private fun find(label: String, matches: (SemanticsNode) -> Boolean = { true }): SemanticsNode {
        var nodes = emptyList<SemanticsNode>()
        repeat(30) {
            nodes = visible()
            nodes.firstOrNull { label in it.labels() && matches(it) }?.let { return it }
            if (nodes.any { "正在保存…" in it.labels() }) Thread.sleep(10)
        }
        throw AssertionError("未找到 $label，当前显示 ${nodes.flatMap { it.labels() }}，已保存 ${savedGroups().keys}")
    }

    private fun click(label: String) {
        val node = find(label) { it.config.contains(SemanticsActions.OnClick) && !it.config.contains(SemanticsProperties.Disabled) }
        assertTrue(label, node.config[SemanticsActions.OnClick].action?.invoke() == true)
    }

    private fun type(field: String, value: String) {
        val node = find(field) { it.config.contains(SemanticsActions.SetText) }
        assertTrue(field, node.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value)) == true)
    }

    private fun assertField(field: String, expected: String) {
        val node = find(field) { it.config.contains(SemanticsProperties.EditableText) }
        assertEquals(field, expected, node.config[SemanticsProperties.EditableText].text)
    }

    private fun assertRow(title: String, expected: ToggleableState) {
        val row = find(title) { it.isRow(title) }
        assertEquals(title, expected, row.config[SemanticsProperties.ToggleableState])
    }
}
