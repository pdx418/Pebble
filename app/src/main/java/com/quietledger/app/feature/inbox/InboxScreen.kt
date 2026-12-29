package com.quietledger.app.feature.inbox
import com.quietledger.app.feature.ledger.ledger.RefundOption
import com.quietledger.app.feature.ledger.ledger.RefundPicker
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background; import androidx.compose.foundation.border
import androidx.compose.foundation.clickable; import androidx.compose.foundation.interaction.MutableInteractionSource; import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn; import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState; import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape; import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api; import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*; import androidx.compose.ui.Alignment; import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip; import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role; import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics; import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.model.Money; import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.theme.*; import com.quietledger.app.core.ui.theme.tabularNumbers
import com.quietledger.app.feature.ledger.common.*
/** 收件箱规格：逐项取自 `design/ui_tokens.json` 的 `components.inboxCard` / `chip` / `countBadge` 与原型 `.inbox-*`。 */
object InboxSpec {
    val CARD_PADDING_X = Dimens.inboxCardPadding; val CARD_PADDING_TOP = 14.dp; val CARD_PADDING_BOTTOM = 12.dp
    val CARD_GAP = Dimens.cardGap; val HEADER_GAP = 11.dp
    val ICON_SIZE = 36.dp; val ICON_RADIUS = 10.dp; val ICON_GLYPH = 17.dp
    /** 商户 17sp/650（同令牌 amount）；金额 19sp/700 取 netWorth 档字号、字重按原型 700。 */
    val MERCHANT = TypeTokens.amount; val META = TypeTokens.footnote
    val AMOUNT = TypeToken("inboxAmount", 19, 700, 26, -0.5f); val AMOUNT_NOTE = TypeTokens.caption2.copy(weight = 600)
    val AMOUNT_GAP = 3.dp; val TAG_TOP_GAP = 11.dp; val TAG_GAP = 6.dp; val TAG_ROW_GAP = 6.dp
    /** 令牌 components.chip：高 18、左右 6、圆角 5、11sp/650。 */
    val CHIP_HEIGHT = 18.dp; val CHIP_PADDING_X = 6.dp; val CHIP_RADIUS = 5.dp; val CHIP_BORDER = 1.dp
    val CHIP_TEXT = TypeTokens.caption2.copy(weight = 650)
    /** 令牌 components.inboxCard.alert：purple 12%、圆角 9、padding 9/10、12sp/600。 */
    val ALERT_RADIUS = 9.dp; val ALERT_PADDING_X = 10.dp; val ALERT_PADDING_Y = 9.dp
    val ALERT_TOP_GAP = 10.dp; val ALERT_GAP = 7.dp; val ALERT_GLYPH = 14.dp
    const val ALERT_TINT = 0.12f; val ALERT_TEXT = TypeTokens.labelSmall.copy(weight = 600)
    /** 令牌 components.inboxCard.actions：1.2fr 1fr 0.95fr 0.7fr、gap 6、高 48；另含 countBadge 令牌。 */
    val ACTION_GAP = Dimens.inboxActionGap; val ACTION_HEIGHT = Dimens.touchTargetMin
    val ACTION_TOP_GAP = 12.dp; val ACTION_RADIUS = 10.dp; val ACTION_PADDING_X = 10.dp
    val actionShape = RoundedCornerShape(ACTION_RADIUS)
    val ACTION_WEIGHTS = listOf(1.2f, 1f, 0.95f, 0.7f); val ACTION_TEXT = TypeTokens.button
    val BADGE_SIZE = 44.dp; val BADGE_RADIUS = 14.dp; val BADGE_PADDING_X = 12.dp
    val BADGE_TEXT = TypeTokens.sheetTitle; val BADGE_OFFSET = 4.dp; const val BADGE_TINT = 0.14f
    /** 操作区左右留白 = 页边 16 + 卡片内 14 = 30dp；恒 ≥ 24dp 系统返回热区，卡片不做整卡左右滑动。 */
    val ACTION_EDGE_MARGIN = Dimens.screenPaddingX + Dimens.inboxCardPadding
    const val MIN_EDGE_MARGIN_DP = 24
}
/** 收件箱页：页头 + 计数徽标 + 三按钮卡片列表（确认 / 分类 / 删除），使用 LazyColumn 懒加载。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InboxContent(
    state: InboxUiState,
    onConfirm: (Long) -> Unit,
    onChangeCategory: (Long, String) -> Unit,
    onLinkAaRepayment: (Long, Long) -> Unit,
    onDelete: (Long) -> Unit,
    modifier: Modifier = Modifier,
    onResolve: (String, Long?) -> Unit = { _, _ -> },
    onIgnoreBankReview: (String) -> Unit = {},
    onAaRefund: (com.quietledger.app.feature.capture.AccountRefundLedger.AaRefundPlan, Boolean) -> Unit = { _, _ -> },
    loadRefunds: suspend (String) -> List<RefundOption> = { emptyList() },
    onAlipayAccount: (String, Long) -> Unit = { _, _ -> },
    onPickRefund: (String, RefundOption) -> Unit = { hash, choice -> onResolve(hash, choice.originId) },
) {
    var filter by remember { mutableStateOf("全部") }
    val cards = state.cards.filter { filter == "全部" || filter == it.syncLabel ||
        (filter == "退款核对" && (it.aaRefund != null || it.reviewRefund)) }
    val conflicts = state.duplicates.filter { filter == "全部" ||
        (filter == "账户核对" && it.accountReview) ||
        (filter == "疑似重复" && !it.refund && !it.accountReview) || (filter == "退款核对" && it.refund) }
    val colors = QuietLedgerTheme.colors
    var refundHash by remember { mutableStateOf<String?>(null) }
    conflicts.firstOrNull { it.hash == refundHash && it.refund }?.let { review ->
        val options by produceState<List<RefundOption>?>(null, review.hash) {
            value = loadRefunds(review.hash)
        }
        val close = { refundHash = null }
        ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            dragHandle = null, containerColor = colors.bgSecondary, scrimColor = colors.scrim, tonalElevation = 0.dp,
            shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet)) {
            Column(Modifier.fillMaxWidth().heightIn(max = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp * .59f)
                .padding(horizontal = Dimens.sheetPaddingX, vertical = 10.dp)) {
                if (options == null) QuietLedgerText("正在查找支出…")
                else RefundPicker(review.title, review.meta, review.refundCents, options.orEmpty(), close, close, {
                    onPickRefund(review.hash, it)
                    close()
                }, held = true)
            }
        }
    }
    var categoryTarget by remember { mutableStateOf<InboxCardModel?>(null) }
    var aaPoolPickerTarget by remember { mutableStateOf<InboxCardModel?>(null) }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Dimens.screenPaddingX,
            end = Dimens.screenPaddingX,
            top = Dimens.pageHeadTop,
            bottom = Dimens.screenPaddingBottom,
        ),
    ) {
        item(key = "inbox_head") {
            InboxPageHead(state.pendingCount)
            QuietLedgerText(
                "商户更新不会重复扣款。标为「暂未入账」的记录核对前不计入余额和预算。",
                token = TypeTokens.footnote,
                color = QuietLedgerTheme.colors.labelSecondary,
                tabular = false,
                maxLines = 2,
                modifier = Modifier.padding(start = 2.dp, end = 2.dp, bottom = 14.dp),
            )
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (label in listOf("全部", "新增账单", "商户更新", "疑似重复", "账户核对", "退款核对")) {
                    val count = when (label) {
                        "全部" -> state.pendingCount
                        "账户核对" -> state.duplicates.count { it.accountReview }
                        "疑似重复" -> state.duplicates.count { !it.refund && !it.accountReview } + state.cards.count { it.syncLabel == label }
                        "退款核对" -> state.duplicates.count { it.refund } + state.cards.count { it.aaRefund != null || it.reviewRefund }
                        else -> state.cards.count { it.syncLabel == label }
                    }
                    val selected = label == filter
                    QuietLedgerText("$label $count", token = TypeTokens.footnote,
                        color = if (selected) colors.white else colors.label, modifier = Modifier
                            .clip(InboxSpec.actionShape).background(if (selected) colors.green else colors.fill)
                            .clickable { filter = label }.padding(horizontal = 11.dp, vertical = 12.dp))
                }
            }
        }
        items(conflicts, key = { "review-" + it.hash }) { review ->
            QuietLedgerCard(Modifier.fillMaxWidth().padding(bottom = InboxSpec.CARD_GAP)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val dateOnly = review.bankQuery && !review.wechatFunding && review.matches.isEmpty()
                    InboxChip(when {
                        review.wechatFunding -> "付款账户待核对 · 暂未入账"
                        review.accountReview -> "账户待核对 · 暂未入账"
                        review.refund -> "退款待核对 · 暂未入账"
                        dateOnly -> "日期待核对 · 暂未入账"
                        else -> "疑似重复 · 暂未入账"
                    }, InboxChipKind.PENDING)
                    QuietLedgerText(review.title + "  " + review.amount, token = InboxSpec.MERCHANT,
                        color = colors.label, maxLines = 3)
                    QuietLedgerText(review.meta, token = InboxSpec.META, color = colors.labelSecondary, maxLines = 2)
                    if (review.refund) {
                        InboxActionButton(InboxAction("查找并关联原支出", colors.green, colors.white) {
                            refundHash = review.hash
                        }, Modifier.fillMaxWidth())
                    }
                    review.matches.forEach { (id, label) ->
                        QuietLedgerText("已有 $label", token = InboxSpec.META, color = colors.label, maxLines = 3)
                        val action = when {
                            review.wechatFunding && review.bankQuery -> "同一笔 · 改为招行卡付款"
                            review.wechatFunding -> "同一笔 · 保留银行卡账单"
                            else -> "合并到原账单 · 保留原时间"
                        }
                        InboxActionButton(InboxAction(action, colors.green, colors.white) {
                            onResolve(review.hash, id)
                        }, Modifier.fillMaxWidth())
                    }
                    if (dateOnly) QuietLedgerText("未找到匹配账单，请核对日期。日期有误可忽略这条识别。",
                        token = InboxSpec.META, color = colors.labelSecondary)
                    if (review.refund) QuietLedgerText(
                        if (review.refundRequiresOrigin) "请核对原消费和扣款账户，确认后退款将记回该账户。已入账请忽略。"
                        else "已入账请忽略。找不到原单可先记到账，以后在详情里关联。",
                        token = InboxSpec.META, color = colors.labelSecondary, maxLines = 3)
                    if (review.accountReview) {
                        var choosing by remember(review.hash) { mutableStateOf(false) }
                        if (review.fundingAccounts.isEmpty()) {
                            QuietLedgerText(if (review.alipay) "没有匹配的已开启账户。请先核对付款方式，组合支付请分开记账。"
                                else "没有匹配的已开启银行卡。请先核对发卡行和卡尾号。",
                                token = InboxSpec.META, color = colors.labelSecondary, maxLines = 3)
                        } else {
                            InboxActionButton(InboxAction(if (choosing) "收起账户" else "选择账户并新增", colors.fill, colors.label) {
                                choosing = !choosing
                            }, Modifier.fillMaxWidth())
                            if (choosing) review.fundingAccounts.forEach { (id, name) ->
                                InboxActionButton(InboxAction("确认记到 $name", colors.green, colors.white) {
                                    onAlipayAccount(review.hash, id)
                                }, Modifier.fillMaxWidth())
                            }
                        }
                    } else if (!review.refundRequiresOrigin) InboxActionButton(InboxAction(when {
                        review.refund -> "仅记到账，不计净收入"
                        review.wechatFunding && !review.bankQuery -> "另一笔 · 记到微信零钱"
                        review.wechatFunding -> "另一笔 · 记到招行卡"
                        dateOnly -> "按显示日期新增"
                        else -> "确认为新账单"
                    }, colors.fill, colors.label) {
                        onResolve(review.hash, null)
                    }, Modifier.fillMaxWidth())
                    if (review.bankQuery || review.refund || review.accountReview || review.wechatFunding) {
                        InboxActionButton(InboxAction(if (review.refund) "忽略这条退款提示" else "忽略这条识别", colors.fill, colors.label) {
                            onIgnoreBankReview(review.hash)
                        }, Modifier.fillMaxWidth())
                    }
                }
            }
        }
        if (cards.isEmpty() && conflicts.isEmpty() && filter == "全部") {
            item(key = "inbox_empty") { InboxEmptyCard() }
        } else if (cards.isEmpty() && conflicts.isEmpty()) {
            item { QuietLedgerText("该分类暂无待核对记录", token = InboxSpec.META, color = colors.labelSecondary) }
        } else {
            items(cards, key = { it.txId }) { card ->
                InboxCard(
                    card = card,
                    onConfirm = { onConfirm(card.txId) },
                    onChangeCategory = { categoryTarget = card },
                    onDelete = { onDelete(card.txId) },
                    onAaRefund = { keep -> card.aaRefund?.let { onAaRefund(it, keep) } },
                    modifier = Modifier.animateItem().padding(bottom = InboxSpec.CARD_GAP),
                )
            }
        }
    }
    categoryTarget?.let { card ->
        CategorySheet(
            card = card,
            categories = state.categories,
            onDismiss = { categoryTarget = null },
            onPickAaRepayment = if (card.type == TxType.INCOME && !card.reviewRefund) {
                {
                    categoryTarget = null
                    aaPoolPickerTarget = card
                }
            } else null,
        ) { categoryId ->
            categoryTarget = null; onChangeCategory(card.txId, categoryId)
        }
    }
    aaPoolPickerTarget?.let { card ->
        AaPoolPickerSheet(
            txTitle = card.title,
            amountCents = card.amountCents,
            pools = state.openAaPools,
            onDismiss = { aaPoolPickerTarget = null },
            onPickPool = { aaId ->
                aaPoolPickerTarget = null
                onLinkAaRepayment(card.txId, aaId)
            },
        )
    }
}
/** 收件箱页头：统一四主 Tab 眉标与大标题 + 右侧计数徽标。 */
@Composable private fun InboxPageHead(pendingCount: Int) {
    val reminderTime = com.quietledger.app.core.work.EveningReviewReminderStore.getReminderTime(
        androidx.compose.ui.platform.LocalContext.current,
    )
    val timeLabel = "%02d:%02d".format(reminderTime.hour, reminderTime.minute)
    QuietPageHead(
        eyebrow = "每晚 $timeLabel · 低打扰核对",
        title = "收件箱",
        trailing = {
            CountBadge(pendingCount, Modifier.padding(top = 2.dp))
        },
    )
}
/** 令牌 `components.countBadge`：有 PENDING 用橙 14%，清零时切绿 14%（不是隐藏）。 */
@Composable
fun CountBadge(count: Int, modifier: Modifier = Modifier) {
    val tint = if (count > 0) QuietLedgerTheme.colors.orange else QuietLedgerTheme.colors.green
    Box(modifier.sizeIn(minWidth = InboxSpec.BADGE_SIZE, minHeight = InboxSpec.BADGE_SIZE)
        .clip(RoundedCornerShape(InboxSpec.BADGE_RADIUS)).background(tint.copy(alpha = InboxSpec.BADGE_TINT))
        .padding(horizontal = InboxSpec.BADGE_PADDING_X), contentAlignment = Alignment.Center) {
        QuietLedgerText(count.toString(), token = InboxSpec.BADGE_TEXT, color = tint, maxLines = 1)
    }
}
/** 令牌 `components.inboxCard`：14dp 内边距、36dp 图标、商户 17/650、金额 19/700 右对齐。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InboxCard(
    card: InboxCardModel, onConfirm: () -> Unit, onChangeCategory: () -> Unit, onDelete: () -> Unit, modifier: Modifier = Modifier,
    onAaRefund: (Boolean) -> Unit = {},
) {
    val colors = QuietLedgerTheme.colors; val style = LedgerVisuals.ofCategory(card.categoryId)
    QuietLedgerCard(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(InboxSpec.CARD_PADDING_X, InboxSpec.CARD_PADDING_TOP,
            InboxSpec.CARD_PADDING_X, InboxSpec.CARD_PADDING_BOTTOM)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(InboxSpec.HEADER_GAP)) {
                Box(Modifier.size(InboxSpec.ICON_SIZE).clip(RoundedCornerShape(InboxSpec.ICON_RADIUS))
                    .background(LedgerVisuals.container(style)), contentAlignment = Alignment.Center) {
                    LedgerGlyph(style.kind, LedgerVisuals.foreground(style.tint), Modifier.size(InboxSpec.ICON_GLYPH))
                }
                Column(Modifier.weight(1f)) {
                    QuietLedgerText(card.title, token = InboxSpec.MERCHANT,
                        color = if (card.isIgnored) colors.labelTertiary else colors.label,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    QuietLedgerText(card.meta, token = InboxSpec.META, color = colors.labelSecondary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
                    FlowRow(Modifier.fillMaxWidth().padding(top = InboxSpec.TAG_TOP_GAP),
                        horizontalArrangement = Arrangement.spacedBy(InboxSpec.TAG_GAP),
                        verticalArrangement = Arrangement.spacedBy(InboxSpec.TAG_ROW_GAP)) {
                        InboxChip(card.pendingLabel, InboxChipKind.PENDING)
                        InboxChip(if (card.categorySuggested) "建议 " + card.categoryName else card.categoryName,
                            InboxChipKind.CATEGORY)
                    InboxChip(card.sourceLabel, InboxChipKind.OUTLINE)
                    card.syncLabel?.let { InboxChip(it, InboxChipKind.CATEGORY) }
                    }
                }
                Column(horizontalAlignment = Alignment.End) {
                    QuietLedgerText(Money.formatSigned(card.amountCents, card.type), token = InboxSpec.AMOUNT,
                        color = if (card.isIgnored) colors.labelTertiary
                        else if (card.type == TxType.INCOME) colors.green else colors.label,
                        maxLines = 1, modifier = Modifier.tabularNumbers())
                    QuietLedgerText(if (card.type == TxType.INCOME) "收入" else "支出", token = InboxSpec.AMOUNT_NOTE,
                        color = colors.labelTertiary, tabular = false, modifier = Modifier.padding(top = InboxSpec.AMOUNT_GAP))
                }
            }
            card.syncNote?.let {
                QuietLedgerText(it, token = InboxSpec.META, color = colors.labelSecondary,
                    modifier = Modifier.padding(top = 8.dp), maxLines = if (card.aaRefund == null) 4 else Int.MAX_VALUE)
            }
            card.aaAlert?.let { AaAlertStrip(it) }
            val plan = card.aaRefund
            if (plan == null) {
                InboxActions(card, onConfirm, onChangeCategory, onDelete)
            } else {
                if (plan.canKeep) {
                    InboxActionButton(InboxAction("确认退款，保留待收", colors.fill, colors.label) {
                        onAaRefund(true)
                    }, Modifier.fillMaxWidth())
                }
                val label = when {
                    plan.aaId == null -> "确认退款"
                    plan.cancel -> "确认全额退款并取消 AA"
                    else -> "确认退款并按实收结清"
                }
                InboxActionButton(InboxAction(label, colors.green, colors.white) { onAaRefund(false) },
                    Modifier.fillMaxWidth().padding(top = 8.dp))
                InboxActionButton(InboxAction("删除这条退款", colors.fill, colors.red, onDelete),
                    Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        }
    }
}
enum class InboxChipKind { PENDING, CATEGORY, OUTLINE }
/** 令牌 `components.chip`：11sp/650、高 18dp；色只是辅助，标签文字本身承载语义。 */
@Composable
fun InboxChip(text: String, kind: InboxChipKind, modifier: Modifier = Modifier) {
    val colors = QuietLedgerTheme.colors
    val background = when (kind) {
        InboxChipKind.PENDING -> colors.orange.copy(alpha = 0.14f)
        InboxChipKind.CATEGORY -> colors.fill
        InboxChipKind.OUTLINE -> Color.Transparent
    }
    val outline = RoundedCornerShape(InboxSpec.CHIP_RADIUS)
    Box(modifier.height(InboxSpec.CHIP_HEIGHT).clip(outline).background(background)
        .then(if (kind == InboxChipKind.OUTLINE) Modifier.border(InboxSpec.CHIP_BORDER, colors.separator, outline)
        else Modifier).padding(horizontal = InboxSpec.CHIP_PADDING_X), contentAlignment = Alignment.Center) {
        QuietLedgerText(text, token = InboxSpec.CHIP_TEXT,
            color = if (kind == InboxChipKind.PENDING) colors.orange else colors.labelSecondary, tabular = false, maxLines = 1)
    }
}
/** 令牌 `components.inboxCard.alert`：AA 回款预选 / AA+退款互斥提示，purple 12% 底。 */
@Composable
fun AaAlertStrip(text: String, modifier: Modifier = Modifier) {
    val colors = QuietLedgerTheme.colors
    Row(modifier.fillMaxWidth().padding(top = InboxSpec.ALERT_TOP_GAP)
        .clip(RoundedCornerShape(InboxSpec.ALERT_RADIUS)).background(colors.purple.copy(alpha = InboxSpec.ALERT_TINT))
        .padding(horizontal = InboxSpec.ALERT_PADDING_X, vertical = InboxSpec.ALERT_PADDING_Y),
        horizontalArrangement = Arrangement.spacedBy(InboxSpec.ALERT_GAP)) {
        LedgerGlyph(GlyphKind.SPLIT, colors.purple, Modifier.padding(top = 1.dp).size(InboxSpec.ALERT_GLYPH))
        QuietLedgerText(text, token = InboxSpec.ALERT_TEXT, color = colors.purple, tabular = false, maxLines = 4,
            modifier = Modifier.weight(1f))
    }
}
private class InboxAction(val label: String, val bg: Color, val fg: Color, val onClick: (() -> Unit)?)
/** 操作按钮：普通卡片为「确认/核销回款 + 分类 + 删除」；待关联退款卡片统一走「核对退款 + 删除」。 */
@Composable private fun InboxActions(
    card: InboxCardModel, onConfirm: () -> Unit, onChangeCategory: () -> Unit, onDelete: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val primaryBg = if (card.aaReceivableId != null) colors.purple else colors.green
    val primaryAction = InboxAction(card.primaryLabel, primaryBg, colors.white, onConfirm)
    val deleteAction = InboxAction("删除", colors.red.copy(alpha = 0.11f), colors.red, onDelete)
    Row(Modifier.fillMaxWidth().padding(top = InboxSpec.ACTION_TOP_GAP)
        .semantics { contentDescription = "收件箱操作区" }, horizontalArrangement = Arrangement
        .spacedBy(InboxSpec.ACTION_GAP)) {
        if (card.reviewRefund) {
            InboxActionButton(primaryAction, Modifier.weight(1.4f))
            InboxActionButton(deleteAction, Modifier.weight(0.9f))
        } else {
            InboxActionButton(primaryAction, Modifier.weight(1.2f))
            InboxActionButton(InboxAction("分类", colors.fill, colors.label, onChangeCategory), Modifier.weight(1f))
            InboxActionButton(deleteAction, Modifier.weight(0.9f))
        }
    }
}
/** 禁用态走 `alpha .4` 且 `clickable(enabled = false)`，热区仍恒 48dp；按压带 0.97f 弹簧缩放。 */
@Composable private fun InboxActionButton(action: InboxAction, modifier: Modifier = Modifier) {
    val enabled = action.onClick != null
    val interaction = remember { MutableInteractionSource() }
    Box(modifier.heightIn(min = InboxSpec.ACTION_HEIGHT).pressScale(interaction).clip(InboxSpec.actionShape)
        .background(if (enabled) action.bg else action.bg.copy(alpha = 0.4f))
        .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button) {
            action.onClick?.invoke()
        }
        .padding(horizontal = InboxSpec.ACTION_PADDING_X), contentAlignment = Alignment.Center) {
        QuietLedgerText(action.label, token = InboxSpec.ACTION_TEXT,
            color = if (enabled) action.fg else action.fg.copy(alpha = 0.4f),
            tabular = false, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
/** 空态：`components.emptyState` —— 64dp 圆形底 + 「都核对完了」17/650 + 两行说明，不是一行灰字。 */
@Composable private fun InboxEmptyCard() {
    val colors = QuietLedgerTheme.colors
    val active = com.quietledger.app.feature.settings.CapturePermissions.hasAnyEffective(
        androidx.compose.ui.platform.LocalContext.current,
    )
    QuietLedgerCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 34.dp, bottom = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(64.dp).clip(CircleShape).background(colors.green.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center) { LedgerGlyph(GlyphKind.CHECK, colors.green, Modifier.size(28.dp)) }
            Spacer(Modifier.height(14.dp))
            QuietLedgerText(
                if (active) "暂无待核对账单" else "都核对完了",
                token = TypeTokens.amount,
                color = colors.label,
                tabular = false,
            )
            Spacer(Modifier.height(5.dp))
            QuietLedgerText("今天的记录已全部归入账本\n商户记忆会在下次自动生效", token = TypeTokens.footnote,
                color = colors.labelSecondary, tabular = false, maxLines = 2)
            if (active) {
                Spacer(Modifier.height(14.dp))
                AutoCaptureActivePill()
            }
        }
    }
}
/** 改分类弹层：选择后写 `merchant_memory`，同商户下次直接 `TIER1_MEMORY`（SPEC §5）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CategorySheet(
    card: InboxCardModel,
    categories: List<InboxCategory>,
    onDismiss: () -> Unit,
    onPickAaRepayment: (() -> Unit)? = null,
    onPick: (String) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary, scrimColor = colors.scrim, tonalElevation = 0.dp, dragHandle = null) {
        Column(Modifier.fillMaxWidth().padding(start = Dimens.sheetPaddingX, end = Dimens.sheetPaddingX,
            top = 8.dp, bottom = Dimens.sheetPaddingBottom)) {
            Box(Modifier.padding(top = 5.dp, bottom = 12.dp).width(36.dp).height(5.dp)
                .clip(RoundedCornerShape(3.dp)).background(colors.separator).align(Alignment.CenterHorizontally))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    QuietLedgerText("改分类 · " + if (card.type == TxType.INCOME) "收入" else "支出", token = TypeTokens.labelSmall,
                        color = colors.labelSecondary, tabular = false, modifier = Modifier.padding(bottom = 3.dp))
                    QuietLedgerText(card.title, token = TypeTokens.sheetTitle, color = colors.label, tabular = false, maxLines = 2)
                }
                SheetCloseButton(onDismiss)
            }
            QuietLedgerText(Money.formatSigned(card.amountCents, card.type), token = AaSpec.DETAIL_AMOUNT,
                color = colors.label, maxLines = 1, modifier = Modifier.padding(top = 10.dp, bottom = 8.dp).tabularNumbers())
            QuietLedgerText("选择后写入商户记忆，下次同一商户自动归类。", token = TypeTokens.footnote,
                color = colors.labelSecondary, tabular = false, maxLines = 2)
            Column(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (onPickAaRepayment != null) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(InboxSpec.actionShape)
                            .background(colors.purple.copy(alpha = 0.14f))
                            .border(2.dp, colors.purple, InboxSpec.actionShape)
                            .clickable(role = Role.Button, onClick = onPickAaRepayment)
                            .padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        QuietLedgerText("AA回款（核销未结清 AA 账单）", token = TypeTokens.button, color = colors.purple, tabular = false)
                    }
                }
                val mainCategories = categories
                    .filter { it.id != "uncategorized" }
                    .map { it.id to it.name }
                CategoryGrid3x3(
                    categories = mainCategories,
                    selectedId = card.categoryId,
                    onSelect = { id -> if (id == card.categoryId) onDismiss() else onPick(id) },
                )
            }
            QuietLedgerText("分类优先级：商户记忆 → 规则 JSON → 时段先验。手动修改优先级最高，并会反哺记忆库。",
                token = TypeTokens.labelSmall, color = colors.labelSecondary, tabular = false, maxLines = 3,
                modifier = Modifier.padding(top = AaSpec.HINT_TOP_GAP).fillMaxWidth()
                    .clip(RoundedCornerShape(AaSpec.HINT_RADIUS)).background(colors.fill)
                    .padding(horizontal = AaSpec.HINT_PADDING_X, vertical = AaSpec.HINT_PADDING_Y))
            Box(Modifier.fillMaxWidth().padding(top = 16.dp).heightIn(min = Dimens.touchTargetMin).clip(InboxSpec.actionShape)
                .background(colors.fill).clickable(role = Role.Button, onClick = onDismiss), contentAlignment = Alignment.Center) {
                QuietLedgerText("取消", token = InboxSpec.ACTION_TEXT, color = colors.label, tabular = false)
            }
        }
    }
}

/** 二级选单：选择要核销的未结清 AA 账单（不写入 merchant_memory，支持抹零溢出结清）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AaPoolPickerSheet(
    txTitle: String,
    amountCents: Long,
    pools: List<OpenAaOption>,
    onDismiss: () -> Unit,
    onPickPool: (Long) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary,
        scrimColor = colors.scrim,
        tonalElevation = 0.dp,
        dragHandle = null,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(
                start = Dimens.sheetPaddingX,
                end = Dimens.sheetPaddingX,
                top = 8.dp,
                bottom = Dimens.sheetPaddingBottom,
            ),
        ) {
            Box(Modifier.padding(top = 5.dp, bottom = 12.dp).width(36.dp).height(5.dp)
                .clip(RoundedCornerShape(3.dp)).background(colors.separator).align(Alignment.CenterHorizontally))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    QuietLedgerText("核销 AA 回款", token = TypeTokens.labelSmall, color = colors.labelSecondary,
                        modifier = Modifier.padding(bottom = 3.dp))
                    QuietLedgerText("$txTitle · +¥${Money.format(amountCents)}", token = TypeTokens.sheetTitle, color = colors.label)
                }
                SheetCloseButton(onDismiss)
            }
            Spacer(Modifier.height(12.dp))
            if (pools.isEmpty()) {
                QuietLedgerText("当前没有未结清的 AA 账单，请先在账单详情页对原支出点「拆 AA」。",
                    token = TypeTokens.footnote, color = colors.labelSecondary, maxLines = 3)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    pools.forEach { pool ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin).clip(InboxSpec.actionShape)
                                .background(colors.fill)
                                .clickable(role = Role.Button) { onPickPool(pool.aaId) }
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                QuietLedgerText("${pool.occurredLabel} · ${pool.title}（${pool.headcount}人）",
                                    token = TypeTokens.button, color = colors.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                QuietLedgerText(
                                    "支付 ¥${Money.format(pool.totalPaidCents)} · 已收 ¥${Money.format(pool.repaidCents)} / 待收 ¥${Money.format(pool.remainingCents)}",
                                    token = TypeTokens.caption2, color = colors.labelSecondary, modifier = Modifier.padding(top = 3.dp),
                                )
                            }
                            QuietLedgerText("核销", token = TypeTokens.button, color = colors.purple)
                        }
                    }
                }
            }
            Box(Modifier.fillMaxWidth().padding(top = 16.dp).heightIn(min = Dimens.touchTargetMin).clip(InboxSpec.actionShape)
                .background(colors.fill).clickable(role = Role.Button, onClick = onDismiss), contentAlignment = Alignment.Center) {
                QuietLedgerText("取消", token = InboxSpec.ACTION_TEXT, color = colors.label, tabular = false)
            }
        }
    }
}
/** 原型 `.cat-item`：2 列等宽网格、min 52dp、圆角 10、fill 底、内容居中；当前分类用 blue 2dp 描边 + 蓝字。 */
@Composable private fun CategoryRow(
    category: InboxCategory, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier,
) {
    val colors = QuietLedgerTheme.colors; val shape = InboxSpec.actionShape
    Row(modifier.heightIn(min = 52.dp).clip(shape)
        .background(if (selected) colors.blue.copy(alpha = 0.12f) else colors.fill)
        .border(2.dp, if (selected) colors.blue else Color.Transparent, shape)
        .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        val style = LedgerVisuals.ofCategory(category.id)
        LedgerGlyph(style.kind, LedgerVisuals.foreground(style.tint), Modifier.size(15.dp))
        Spacer(Modifier.width(6.dp))
        QuietLedgerText(category.name, token = TypeTokens.button,
            color = if (selected) colors.blue else colors.label, tabular = false, maxLines = 1)
    }
}
/** 令牌 `components.sheet.close`：48dp 隐形热区 + 29dp 圆形按压缩放关闭按钮。 */
@Composable
fun SheetCloseButton(onClose: () -> Unit, modifier: Modifier = Modifier) =
    QuietCloseHitArea(onClose = onClose, modifier = modifier, innerSize = 29.dp)
