package com.quietledger.app.feature.ledger.ledger

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.ui.theme.*
import com.quietledger.app.feature.ledger.common.*
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

// AppRoot 的外层已为底栏预留空间，商家归并只需再避让键盘超出底栏的部分。
internal fun merchantTabInsets(tab: LedgerSubTab, inner: PaddingValues): Modifier =
    if (tab == LedgerSubTab.MERCHANTS) Modifier.consumeWindowInsets(inner) else Modifier

private sealed interface MergePanel {
    data object Picked : MergePanel
    data object Groups : MergePanel
    data class Preview(val name: String, val rows: List<ShopSummary>, val remove: Boolean) : MergePanel
    data class Saved(val group: Preview) : MergePanel
}

private fun List<ShopSummary>.totals() = ShopStats(sumOf { it.stats.count }, sumOf { it.stats.total })

// 历史分组可能有成员已没有流水。解除时仍要保留完整的原始键集合。
private fun Map<String, ShopSummary>.member(key: String) =
    this[key] ?: ShopSummary(ShopName(key, key, null, key), "暂无消费", ShopStats(0, 0L), "")

@Composable
private fun MergeSection(fraction: Float, content: @Composable () -> Unit) {
    if (fraction <= 0f) return
    // 按原尺寸测量，只裁剪、平移和淡出。保留同一个输入框，不缩放文字或重置光标。
    val motion = if (fraction >= 1f) Modifier else Modifier.clipToBounds().layout { measurable, constraints ->
        val child = measurable.measure(constraints)
        val height = (child.height * fraction).roundToInt()
        layout(child.width, height) {
            child.placeRelativeWithLayer(0, height - child.height) { alpha = fraction * fraction }
        }
    }
    Box(motion) { content() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MergePage(
    book: ShopBook, store: MerchantGroups?, initial: ShopName?, modifier: Modifier,
    back: () -> Unit, latestBook: () -> ShopBook? = { book }, viewStats: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val seed = initial?.takeIf { it.key.isNotBlank() && it.group == null }
    var picked by rememberSaveable { mutableStateOf(listOfNotNull(seed?.key)) }
    // null 才跟随首选项。手动清空名称后，继续勾选也不能覆盖用户的输入。
    var customName by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var panel by remember { mutableStateOf<MergePanel?>(null) }
    var busy by remember { mutableStateOf(false) }
    val originals = remember(book) { book.originals.associateBy { it.name.key } }
    val available = remember(book) { book.originals.filter { it.name.group == null } }
    val chosen = remember(picked, book) { picked.mapNotNull { originals[it]?.takeIf { row -> row.name.group == null } } }
    // 账本异步刷新时，已被其他操作归并或已无流水的选项不能在稍后重新冒出。
    if (chosen.size != picked.size) {
        val originalSelection = picked
        LaunchedEffect(originalSelection, book) {
            if (picked == originalSelection) {
                picked = chosen.map { it.name.key }
                if (chosen.isEmpty() && panel == MergePanel.Picked) panel = null
            }
        }
    }
    val keys = remember(chosen) { chosen.mapTo(linkedSetOf()) { it.name.key } }
    val label = customName ?: chosen.firstOrNull()?.name?.title.orEmpty().substringBefore(" · ")
        .take(30).dropLastWhile { it.isHighSurrogate() }
    val totals = remember(chosen) { chosen.totals() }
    val filtered = remember(available, query) {
        val term = merchantKey(query)
        if (term.isEmpty()) available else available.filter { term in it.search }
    }
    val prefix = (chosen.firstOrNull()?.name?.key ?: merchantKey(query)).take(2)
    val related = remember(available, keys, prefix) {
        if (prefix.length < 2) emptyList() else available.filter { it.name.key !in keys && it.name.key.startsWith(prefix) }
    }
    val hint = when {
        chosen.isEmpty() -> "请至少选择两个商家"
        chosen.size == 1 -> "还需选择 1 个商家"
        merchantKey(label).isBlank() -> "请填写归并后的名称"
        else -> null
    }
    fun closeInput() = focus.clearFocus()
    fun show(next: MergePanel?) {
        closeInput()
        panel = next
    }
    fun clear() {
        closeInput()
        query = ""
        picked = emptyList()
        customName = null
    }
    fun toggle(row: ShopSummary) {
        closeInput()
        val key = row.name.key
        picked = if (key in picked) picked - key else picked + key
        if (picked.isEmpty() && panel == MergePanel.Picked) panel = null
    }
    fun conflict(name: String, source: ShopBook): Boolean {
        val normalized = merchantKey(name)
        return source.groups.keys.any { merchantKey(it) == normalized } ||
            source.originals.any { it.name.key !in keys && it.name.key == normalized }
    }
    fun preview() {
        closeInput()
        if (hint != null) return
        if (conflict(label, book)) QuietToastController.show("已有同名商家，请一起选中或换个名称")
        else panel = MergePanel.Preview(label.trim(), chosen, false)
    }
    fun save(draft: MergePanel.Preview) {
        if (busy || panel != draft) return
        if (store == null) {
            panel = null
            QuietToastController.show("无法读取商家设置")
            return
        }
        val members = draft.rows.mapTo(linkedSetOf()) { it.name.key }
        // 新账本可以先于 Compose 下一帧到达。按已预览的顺序检查参与归并的商家，
        // 不因无关商家刷新而中断，也不把新成员或新金额静默带入旧预览。
        val current = latestBook()?.takeIf { latest ->
            if (draft.remove) latest.groups[draft.name] == members
            else picked == members.toList() && !conflict(draft.name, latest)
        }?.originals?.associateBy { it.name.key }
        if (current == null || draft.rows.any { current.member(it.name.key) != it }) {
            panel = null
            QuietToastController.show("商家信息已变化，请重新预览")
            return
        }
        busy = true
        scope.launch {
            try {
                val error = store.change(draft.name, members, draft.remove)
                when {
                    error != null -> {
                        panel = null
                        QuietToastController.show(error)
                    }
                    draft.remove -> {
                        panel = null
                        query = ""
                        QuietToastController.show("已解除归并，恢复独立统计")
                    }
                    else -> {
                        clear()
                        panel = MergePanel.Saved(draft)
                    }
                }
            } finally {
                busy = false
            }
        }
    }

    var focused by remember { mutableStateOf<ImeAction?>(null) }
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val imeVisible by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    val imeStart = WindowInsets.imeAnimationSource
    val imeEnd = WindowInsets.imeAnimationTarget
    // 点选商家可能先失焦再收起键盘，保持输入布局直到键盘完全退出。
    var imeField by remember { mutableStateOf<ImeAction?>(null) }
    val editing = if (imeVisible) focused ?: imeField else null
    // 只在软键盘收起时清理原输入框。硬键盘输入和切换焦点不会触发。
    LaunchedEffect(imeVisible, focused) {
        if (!imeVisible && imeField != null && imeField == focused) closeInput()
        imeField = editing
    }
    BackHandler(editing != null && panel == null) { closeInput() }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val narrow = maxWidth <= 360.dp
        val inset = if (narrow) 11.dp else Dimens.screenPaddingX
        // 常规尺寸由窗口决定，避免随输入法每一帧的剩余空间切换布局。
        val compact = maxHeight < 600.dp
        val short = maxHeight < 450.dp
        val fullHeight = constraints.maxHeight
        BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
            // imePadding 已扣除底栏占用。用当前位移和剩余行程计算开合进度，返回时沿原路展开。
            val moved = fullHeight - constraints.maxHeight
            val start = imeStart.getBottom(density)
            val end = imeEnd.getBottom(density)
            val remaining = if (start > 0 && end > 0) 0 else (maxOf(start, end) - ime.getBottom(density)).coerceAtLeast(0)
            val fold = if (editing != null && moved > 0) moved.toFloat() / (moved + remaining) else 0f
            val expanded = 1f - fold
            // 以完全弹起时的空间决定哪些区域要收起，停稳后不能留下半行字或半个按钮。
            val available = with(density) { (constraints.maxHeight - remaining).toDp() }
            val details = when {
                short -> 0f
                available < 300.dp -> expanded
                else -> 1f
            }
            val dock = if (available < 190.dp) expanded else 1f
            Column(Modifier.fillMaxSize()) {
                MergeSection(expanded) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = inset).heightIn(min = 52.dp), Alignment.Center) {
                        if (!short) QuietLedgerText("商家归并", token = TypeTokens.netWorth)
                        SmallAction("‹ 返回", Modifier.align(Alignment.CenterStart), compact = true) {
                            if (editing != null) closeInput() else back()
                        }
                        SmallAction("清空", Modifier.align(Alignment.CenterEnd), compact = true,
                            enabled = chosen.isNotEmpty() || label.isNotEmpty() || query.isNotEmpty(), onClick = ::clear)
                    }
                }
                val form = Modifier.fillMaxWidth().padding(horizontal = inset)
                Column(form.quietLedgerCard(QuietLedgerTheme.isDark)
                    .padding(horizontal = if (narrow) 10.dp else 14.dp)) {
                    MergeSection(expanded) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 46.dp), verticalAlignment = Alignment.CenterVertically) {
                            QuietLedgerText("归并后的名称", Modifier.weight(1f), TypeTokens.buttonLarge)
                            MergeLink("已归并 ${book.groups.size} 组", arrow = true) { show(MergePanel.Groups) }
                        }
                    }
                    MergeSection(if (editing == ImeAction.Search) expanded else 1f) {
                        MergeInput(label, false, { focused = it }) { customName = it }
                    }
                    MergeSection(details) {
                        SelectionTotals(chosen.size, totals) { show(MergePanel.Picked) }
                    }
                }
                Column(form) {
                    MergeSection(if (short) 0f else expanded) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                            QuietLedgerText("选择原商家", Modifier.weight(1f), TypeTokens.buttonLarge)
                            if (related.isEmpty()) {
                                QuietLedgerText(if (query.isBlank()) "共 ${filtered.size} 家" else "找到 ${filtered.size} 家",
                                    token = TypeTokens.footnote, color = QuietLedgerTheme.colors.labelSecondary)
                            } else MergeLink("选择「$prefix」相关名称") {
                                closeInput()
                                picked = (picked + related.map { it.name.key }).distinct()
                                query = ""
                            }
                        }
                    }
                    MergeSection(if (editing == ImeAction.Done) expanded else 1f) {
                        Box(Modifier.padding(top = 4.dp)) {
                            MergeInput(query, true, { focused = it }) { query = it }
                        }
                    }
                }
                val list = Modifier.weight(1f).fillMaxWidth().padding(horizontal = inset, vertical = if (short) 5.dp else 9.dp)
                BoxWithConstraints(list) {
                    val gap = 7.dp
                    // 按页面初次布局能容纳的整行数确定行高。键盘开合、搜索和勾选都沿用该值。
                    val rowHeight = remember(fullHeight, constraints.maxWidth, density) {
                        with(density) {
                            val gapPx = gap.roundToPx()
                            val minPx = (40.dp * fontScale + 10.dp).coerceAtLeast(56.dp).roundToPx()
                            val space = constraints.maxHeight + gapPx
                            val rows = (space / (minPx + gapPx)).coerceAtLeast(1)
                            (space / rows - gapPx).coerceIn(minPx, maxOf(minPx, 62.dp.roundToPx())).toDp()
                        }
                    }
                    if (filtered.isEmpty()) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center) {
                            val emptySearch = query.isNotBlank()
                            QuietLedgerText(when {
                                emptySearch -> "没有找到匹配的商家"
                                book.groups.isNotEmpty() -> "所有商家都已归并"
                                else -> "暂无可归并的商家"
                            }, token = TypeTokens.subheadline)
                            if (emptySearch) MergeLink("清除搜索") { closeInput(); query = "" }
                            else if (book.groups.isNotEmpty()) MergeLink("查看已归并商家") { show(MergePanel.Groups) }
                        }
                    } else {
                        // 解除归并后原来的首行可能降到恢复的商家之后，不能继续锚定它。
                        key(query, book.groups) { MerchantChoices(filtered, keys, rowHeight, gap, ::toggle) }
                    }
                }
                MergeSection(dock) {
                    MergeDock(hint, details, compact, onPreview = ::preview)
                }
            }
        }
    }
    panel?.let { active ->
        MergeSheet(active, chosen, book.groups, originals, busy, ::toggle, ::show, ::save, viewStats)
    }
}

@Composable
private fun MergeLink(text: String, enabled: Boolean = true, arrow: Boolean = false,
                      token: TypeToken = TypeTokens.button, onClick: () -> Unit) {
    val c = QuietLedgerTheme.colors
    Row(Modifier.heightIn(min = 40.dp).clickable(enabled, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically) {
        QuietLedgerText(text, token = token, color = if (enabled) c.green else c.labelSecondary)
        if (arrow && enabled) LedgerGlyph(GlyphKind.CHEVRON, c.green, Modifier.size(16.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SelectionTotals(count: Int, stats: ShopStats, onClick: () -> Unit) {
    val c = QuietLedgerTheme.colors
    FlowRow(Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween) {
        val large = LocalDensity.current.fontScale > 1.25f
        val caption = if (large) TypeTokens.labelSmall else TypeTokens.footnote
        Row(Modifier.padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            MergeLink("已选 $count 家", count > 0, arrow = true,
                token = if (large) TypeTokens.labelSmall else TypeTokens.button, onClick = onClick)
            QuietLedgerText(" · ${stats.count} 次", token = caption, color = c.labelSecondary)
        }
        Row(Modifier.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            QuietLedgerText("净支出", Modifier.padding(end = 6.dp), caption, c.labelSecondary)
            QuietLedgerText(Money.formatYuan(stats.total),
                token = if (large) TypeTokens.buttonLarge else TypeTokens.amount, color = c.green)
        }
    }
}

@Composable
private fun MergeInput(value: String, search: Boolean, focusChanged: (ImeAction?) -> Unit, update: (String) -> Unit) {
    val c = QuietLedgerTheme.colors
    val focus = LocalFocusManager.current
    val action = if (search) ImeAction.Search else ImeAction.Done
    val hint = if (search) "搜索商家、别名或原始名称" else "勾选后自动填入，可修改"
    val shape = RoundedCornerShape(13.dp)
    var active by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clip(shape).background(if (search || active) c.bgSecondary else c.fill)
        .border(if (active) 1.5.dp else 1.dp, when {
            active -> c.green
            search -> c.separator
            else -> Color.Transparent
        }, shape).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (search) {
            Canvas(Modifier.size(18.dp)) {
                val stroke = 1.7.dp.toPx()
                val tint = if (active) c.green else c.labelSecondary
                drawCircle(tint, size.width * .33f, center * .84f,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
                drawLine(tint, center * 1.32f, center * 1.88f, stroke)
            }
        } else LedgerGlyph(GlyphKind.EDIT, if (active) c.green else c.labelSecondary, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        BasicTextField(value, {
            val limit = if (search) 80 else 30
            update(it.replace("\n", "").take(limit).dropLastWhile(Char::isHighSurrogate))
        },
            Modifier.weight(1f).onFocusChanged {
                if (active != it.isFocused) {
                    active = it.isFocused
                    focusChanged(if (active) action else null)
                }
            }.semantics { contentDescription = if (search) hint else "归并后的名称" },
            textStyle = TypeTokens.subheadline.style.copy(color = c.label), singleLine = true,
            cursorBrush = SolidColor(c.green), keyboardOptions = KeyboardOptions(imeAction = action),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }, onSearch = { focus.clearFocus() }),
            decorationBox = { inner ->
                Box(Modifier.heightIn(min = 46.dp), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) QuietLedgerText(hint, token = TypeTokens.footnote,
                        color = c.labelSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    inner()
                }
            })
        if (value.isNotEmpty()) ClearIcon(if (search) "清除搜索" else "清除归并名称") { update("") }
    }
}

@Composable
private fun ClearIcon(description: String, onClick: () -> Unit) {
    Box(Modifier.size(46.dp).semantics { contentDescription = description }
        .clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        LedgerGlyph(GlyphKind.CLOSE, QuietLedgerTheme.colors.labelSecondary, Modifier.size(18.dp))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BoxWithConstraintsScope.MerchantChoices(
    rows: List<ShopSummary>, picked: Set<String>, rowHeight: Dp, gap: Dp, toggle: (ShopSummary) -> Unit,
) {
    val c = QuietLedgerTheme.colors
    val density = LocalDensity.current
    val state = rememberLazyListState()
    val viewport = with(density) {
        val gapPx = gap.roundToPx()
        val stride = rowHeight.roundToPx() + gapPx
        val slots = ((constraints.maxHeight + gapPx) / stride).coerceAtLeast(1)
        (slots * stride - gapPx).toDp()
    }
    val shape = RoundedCornerShape(15.dp)
    val check = RoundedCornerShape(7.dp)
    LazyColumn(Modifier.fillMaxWidth().height(viewport), state = state, verticalArrangement = Arrangement.spacedBy(gap),
        flingBehavior = rememberSnapFlingBehavior(state, snapPosition = SnapPosition.Start)) {
        items(rows, key = { it.name.key }) { row ->
            val active = row.name.key in picked
            Row(Modifier.fillMaxWidth().height(rowHeight).clip(shape)
                .background(c.bgSecondary).background(if (active) c.green.copy(.10f) else Color.Transparent)
                .border(if (active) 1.5.dp else 1.dp, if (active) c.green else c.separator, shape)
                .toggleable(active, role = Role.Checkbox) { toggle(row) }
                .padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Box(Modifier.size(22.dp).clip(check).background(if (active) pineButton else c.bgSecondary)
                    .border(1.5.dp, if (active) pineButton else c.labelSecondary, check),
                    contentAlignment = Alignment.Center) {
                    if (active) LedgerGlyph(GlyphKind.CHECK, Color.White, Modifier.size(16.dp))
                }
                MerchantLine(row, selected = active, compact = true)
            }
        }
    }
}

@Composable
private fun RowScope.MerchantLine(row: ShopSummary, selected: Boolean = false, compact: Boolean = false) {
    val c = QuietLedgerTheme.colors
    Column(Modifier.weight(1f)) {
        QuietLedgerText(row.name.title, token = TypeTokens.subheadline, maxLines = if (compact) 1 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis)
        QuietLedgerText("${row.stats.count} 次 · ${row.category}", token = TypeTokens.footnote,
            color = c.labelSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    val amount = Money.formatYuan(row.stats.total)
    QuietLedgerText(amount, token = if (amount.length > 12) TypeTokens.labelSmall else TypeTokens.subheadline,
        color = if (selected) c.green else c.label)
}

@Composable
private fun MergeDock(hint: String?, details: Float, compact: Boolean, onPreview: () -> Unit) {
    val c = QuietLedgerTheme.colors
    Column(Modifier.fillMaxWidth().quietLedgerCard(QuietLedgerTheme.isDark)
        .padding(horizontal = 14.dp, vertical = if (compact) 8.dp else 12.dp)) {
        MergeSection(details) {
            Row(Modifier.padding(bottom = if (compact) 6.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                LedgerGlyph(GlyphKind.PRIVACY, c.green, Modifier.size(21.dp))
                Column {
                    QuietLedgerText("仅影响商家统计和退款推荐", token = TypeTokens.button)
                    QuietLedgerText("原账单的名称和分类保持不变", token = TypeTokens.footnote, color = c.labelSecondary)
                }
            }
        }
        MergeButton(hint ?: "预览归并结果", enabled = hint == null, arrow = hint == null, onClick = onPreview)
    }
}

@Composable
private fun MergeButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true,
                        arrow: Boolean = false, destructive: Boolean = false, onClick: () -> Unit) {
    val c = QuietLedgerTheme.colors
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp))
        .background(when { !enabled -> c.fillStrong; destructive -> c.red; else -> pineButton })
        .clickable(enabled, role = Role.Button, onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        QuietLedgerText(text, token = TypeTokens.buttonLarge, color = if (enabled) Color.White else c.labelSecondary)
        if (arrow) LedgerGlyph(GlyphKind.CHEVRON, Color.White, Modifier.size(18.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MergeSheet(
    panel: MergePanel, chosen: List<ShopSummary>, groups: Map<String, Set<String>>,
    originals: Map<String, ShopSummary>, busy: Boolean, toggle: (ShopSummary) -> Unit,
    show: (MergePanel?) -> Unit, save: (MergePanel.Preview) -> Unit, viewStats: () -> Unit,
) {
    val c = QuietLedgerTheme.colors
    val saving by rememberUpdatedState(busy)
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || !saving })
    val group = when (panel) {
        is MergePanel.Preview -> panel
        is MergePanel.Saved -> panel.group
        else -> null
    }
    val title = when (panel) {
        MergePanel.Picked -> "已选 ${chosen.size} 家"
        MergePanel.Groups -> "已归并 ${groups.size} 组"
        is MergePanel.Preview -> if (panel.remove) "确认解除归并？" else "预览归并结果"
        is MergePanel.Saved -> "已完成归并"
    }
    val close = { if (!saving) show(null) }
    ModalBottomSheet(onDismissRequest = close, sheetState = state, containerColor = c.bgSecondary,
        dragHandle = null) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
            Box(Modifier.fillMaxWidth().heightIn(min = 56.dp), contentAlignment = Alignment.Center) {
                if (panel is MergePanel.Preview && panel.remove) {
                    Box(Modifier.align(Alignment.CenterStart)) {
                        MergeLink("返回", enabled = !busy) { show(MergePanel.Groups) }
                    }
                }
                QuietLedgerText(title, Modifier.padding(horizontal = 48.dp), TypeTokens.netWorth)
                Box(Modifier.align(Alignment.CenterEnd)) { ClearIcon("关闭", close) }
            }
            key(panel) {
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false),
                    contentPadding = PaddingValues(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (panel) {
                        MergePanel.Groups -> {
                            if (groups.isEmpty()) item {
                                QuietLedgerText("暂无已归并的商家。选中至少两个原商家，即可预览归并结果。",
                                    token = TypeTokens.subheadline, color = c.labelSecondary)
                            }
                            items(groups.keys.toList(), key = { it }) { name ->
                                val rows = groups.getValue(name).map(originals::member)
                                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                                        QuietLedgerText(name, token = TypeTokens.subheadline)
                                        QuietLedgerText(rows.joinToString("、") { it.name.title },
                                            token = TypeTokens.footnote, color = c.labelSecondary)
                                    }
                                    SmallAction("解除", compact = true) {
                                        show(MergePanel.Preview(name, rows, true))
                                    }
                                }
                            }
                        }
                        MergePanel.Picked -> items(chosen, key = { it.name.key }) { row ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                MerchantLine(row)
                                ClearIcon("取消选择${row.name.title}") { toggle(row) }
                            }
                        }
                        is MergePanel.Preview, is MergePanel.Saved -> {
                            val draft = requireNotNull(group)
                            item {
                                val stats = draft.rows.totals()
                                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                                    .background(c.green.copy(.09f)).padding(12.dp)) {
                                    QuietLedgerText(draft.name, token = TypeTokens.amount)
                                    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        QuietLedgerText("${draft.rows.size} 家商家 · ${stats.count} 次",
                                            Modifier.weight(1f), TypeTokens.footnote, color = c.labelSecondary)
                                        QuietLedgerText("净支出", Modifier.padding(end = 6.dp), TypeTokens.footnote, c.labelSecondary)
                                        QuietLedgerText(Money.formatYuan(stats.total), token = TypeTokens.amount, color = c.green)
                                    }
                                }
                                QuietLedgerText(when {
                                    panel is MergePanel.Saved -> "原账单保持不变。可以在「已归并」中查看或解除这次归并。"
                                    draft.remove -> "这些商家将恢复独立统计。原账单名称、分类和金额都不会改变。"
                                    else -> "以下商家将合并统计并用于退款推荐。原账单的名称和分类保持不变。"
                                }, Modifier.padding(vertical = 10.dp), TypeTokens.footnote, c.labelSecondary)
                            }
                            if (panel is MergePanel.Preview) {
                                items(draft.rows, key = { it.name.key }) { row ->
                                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)) { MerchantLine(row) }
                                }
                            }
                        }
                    }
                }
            }
            when (panel) {
                MergePanel.Picked -> MergeButton("继续选择", onClick = close)
                MergePanel.Groups -> MergeButton("完成", onClick = close)
                is MergePanel.Preview -> {
                    MergeButton(when { busy -> "正在保存…"; panel.remove -> "确认解除"; else -> "确认归并" },
                        enabled = !busy, destructive = panel.remove) { save(panel) }
                    SmallAction(if (panel.remove) "取消" else "返回修改",
                        Modifier.fillMaxWidth().padding(top = 8.dp), enabled = !busy) {
                        show(if (panel.remove) MergePanel.Groups else null)
                    }
                }
                is MergePanel.Saved -> {
                    MergeButton("查看商家统计", onClick = viewStats)
                    SmallAction("继续归并", Modifier.fillMaxWidth().padding(top = 8.dp), onClick = close)
                }
            }
        }
    }
}
