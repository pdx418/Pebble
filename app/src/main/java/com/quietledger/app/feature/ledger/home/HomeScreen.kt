package com.quietledger.app.feature.ledger.home
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background; import androidx.compose.foundation.border; import androidx.compose.foundation.clickable; import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*; import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState; import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape; import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person; import androidx.compose.material.icons.filled.Refresh; import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api; import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet; import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable; import androidx.compose.runtime.LaunchedEffect; import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf; import androidx.compose.runtime.remember; import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment; import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip; import androidx.compose.ui.draw.drawBehind; import androidx.compose.ui.geometry.CornerRadius; import androidx.compose.ui.graphics.Brush; import androidx.compose.ui.graphics.Color; import androidx.compose.ui.graphics.PathEffect; import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap; import androidx.compose.ui.graphics.drawscope.Stroke; import androidx.compose.ui.graphics.graphicsLayer; import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource; import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription; import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString; import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow; import androidx.compose.ui.unit.dp; import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.R; import com.quietledger.app.core.engine.budget.BudgetCalculator
import com.quietledger.app.core.model.Money; import com.quietledger.app.core.ui.theme.*
import com.quietledger.app.core.ui.theme.tabularNumbers
import com.quietledger.app.feature.ledger.common.*
/** 首页：整页只有一个滚动容器；2×2 钱包用 `Column` + 两行 `Row` + `weight(1f)`，严禁嵌套 `LazyVerticalGrid`。 */
@Composable
fun HomeContent(
    state: HomeUiState, onOpenInbox: () -> Unit, onOpenLedger: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    /** 账户开关：默认回落到首页 VM 单例，未接线的调用点（`AppRoot.kt`）也能真正生效。 */
    onToggleAccount: ((Long, Boolean) -> Unit)? = null,
    /**
     * 当前外观档位与切换回调：由 `AppRoot` 从 Activity 层传下来，首页只负责打开弹层。
     * 判定「是否深色」在 [ThemePreference.isDark] 里，这里不做任何换算。
     */
    themeMode: ThemeMode = ThemePreference.DEFAULT,
    onSelectThemeMode: ((ThemeMode) -> Unit)? = null,
    /** 打开「采集与权限」二级页：首页横幅与「去开启自动采集」都走这里。 */
    onOpenCapturePermissions: (() -> Unit)? = null,
    /** 采集权限缺失/总开关关闭提示；非空时展示在首页顶部。 */
    captureWarning: String? = null,
    /** 点击单张银行卡按账户跳转账单筛选（首页多卡汇总弹层用）。 */
    onOpenLedgerAccount: ((Long) -> Unit)? = null,
    /** 单钱包卡片右上角「同步」点击回调；默认走首页 VM。 */
    onSyncWallet: ((com.quietledger.app.feature.capture.accessibility.WalletSyncTarget) -> Unit)? = null,
    /** 钱包区块「管理账户」左侧的一键顺序「同步」；按已启用的钱包依次同步。 */
    onSyncAll: (() -> Unit)? = null,
    /** 从首页「存款基金」弹层直接跳转到「账单 · 存款」子窗口。 */
    onOpenSavingsInLedger: (() -> Unit)? = null,
) {
    var managing by remember { mutableStateOf(false) }
    var bankCardsSheet by remember { mutableStateOf(false) }
    var addBankCardSheet by remember { mutableStateOf(false) }
    var editingWallet by remember { mutableStateOf<WalletCardModel?>(null) }
    var savingsFundSheet by remember { mutableStateOf(false) }
    // 右上角齿轮弹层：含「外观」与「修改预算和存款」两张嵌套小卡片。
    var settingsSheet by remember { mutableStateOf(false) }
    // 预算弹层：首页总览卡「一键配置」直接打开月预算与固定存款设置。
    var budgetSheet by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val homeVm: HomeViewModel = viewModel(factory = QuietLedgerApp.containerOf(context).homeViewModelFactory)
    var savedBudget by remember { mutableStateOf<BudgetConfigEntity?>(null) }
    LaunchedEffect(budgetSheet, settingsSheet) {
        if (budgetSheet || settingsSheet) savedBudget = homeVm.budgetOf(homeVm.currentMonthKey())
    }
    val openBudget: () -> Unit = { budgetSheet = true }
    val toggle = onToggleAccount ?: { id: Long, enabled: Boolean -> homeVm.setAccountEnabled(id, enabled) }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Dimens.screenPaddingX,
            end = Dimens.screenPaddingX,
            top = Dimens.pageHeadTop,
            bottom = Dimens.screenPaddingBottom,
        ),
    ) {
        item(key = "home_head") {
            HomePageHead(state.dateLabel, onOpenSettings, onOpenTheme = { settingsSheet = true })
            if (captureWarning != null && onOpenCapturePermissions != null) {
                CaptureWarningBanner(captureWarning, onOpenCapturePermissions)
                Spacer(Modifier.height(Dimens.cardGap))
            }
            if (state.pendingCount > 0) {
                PendingBanner(state.pendingCount, onOpenInbox); Spacer(Modifier.height(Dimens.cardGap))
            }
        }
        item(key = "home_overview") {
            OverviewCard(state.quota, state.netWorthCents, state.connectedWallets, openBudget)
        }
        item(key = "home_wallets") {
            SectionHead(stringResource(R.string.section_wallets), action = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    SyncAllEntry { (onSyncAll ?: { homeVm.syncAll(context) })() }
                    AccountManageEntry { managing = true }
                }
            }) {
                // 原型 `.section-note`：11sp/600（不是 caption2 的 650）。
                QuietLedgerText(stringResource(R.string.section_wallets_note), token = TypeTokens.caption2.copy(weight = 600),
                    color = QuietLedgerTheme.colors.labelTertiary)
            }
            WalletGrid(
                wallets = state.wallets + listOfNotNull(state.liability),
                onWalletClick = { wallet ->
                    when {
                        wallet.isSavingsFund -> if (state.savingsProblem != null) onOpenSavingsInLedger?.invoke() else savingsFundSheet = true
                        (wallet.isBankSummary || wallet.typeName == "BANK_CARD") && state.bankCards.isNotEmpty() -> bankCardsSheet = true
                        else -> editingWallet = wallet
                    }
                },
                onSyncWallet = { wallet ->
                    val target = wallet.syncTarget
                    if (target != null) {
                        (onSyncWallet ?: { t -> homeVm.syncWallet(context, t, deepSync = false) })(target)
                    }
                },
                onSyncWalletDeep = { wallet ->
                    // WalletGrid 已经限定支持长按的账户，避免在回调里再次过滤掉支付宝。
                    wallet.syncTarget?.let { target ->
                        homeVm.syncWallet(context, target, deepSync = true)
                    }
                },
                onAddBankCard = { addBankCardSheet = true },
            )
        }
    }
    if (settingsSheet) {
        HomeSettingsSheet(
            currentTheme = themeMode,
            monthKey = homeVm.currentMonthKey(),
            currentBudget = savedBudget,
            onDismiss = { settingsSheet = false },
            onSelectTheme = { mode -> onSelectThemeMode?.invoke(mode) },
            onSaveBudget = { entity ->
                homeVm.saveBudget(entity.monthKey, entity.monthlyLimitCents, entity.fixedReserveCents)
                settingsSheet = false
            },
            budgetPoolSpentCents = state.budgetPoolSpentCents,
        )
    }
    if (managing) {
        AccountManageSheet(
            accounts = state.accounts,
            onDismiss = { managing = false },
            onToggle = { id, enabled -> toggle(id, enabled) },
            onAddBankCard = {
                managing = false
                addBankCardSheet = true
            },
        )
    }
    if (bankCardsSheet && state.bankCards.isNotEmpty()) {
        BankCardsSheet(
            cards = state.bankCards,
            onDismiss = { bankCardsSheet = false },
            onSelectCard = { card ->
                bankCardsSheet = false
                editingWallet = card
            },
            onAddCard = { addBankCardSheet = true },
            onDeleteCard = { card -> homeVm.deleteBankCard(card.accountId) },
            onReorderCards = homeVm::reorderBankCards,
        )
    }
    if (addBankCardSheet) {
        AddBankCardSheet(
            onDismiss = { addBankCardSheet = false },
            onConfirm = { name, bankName, cardLast4, onError ->
                homeVm.addManualBankCard(name, bankName, cardLast4) { msg ->
                    if (msg.startsWith("已添加")) {
                        addBankCardSheet = false
                    } else {
                        onError(msg)
                    }
                }
            },
        )
    }
    editingWallet?.let { targetWallet ->
        val latestWallet = state.bankCards.firstOrNull { it.accountId == targetWallet.accountId }
            ?: state.wallets.firstOrNull { it.accountId == targetWallet.accountId }
            ?: state.accounts.firstOrNull { it.accountId == targetWallet.accountId }
            ?: targetWallet
        WalletBalanceEditSheet(
            wallet = latestWallet,
            onDismiss = { editingWallet = null },
            onSave = { cents ->
                homeVm.updateWalletBalance(latestWallet.accountId, cents)
                editingWallet = null
            },
            onRename = { newName ->
                homeVm.renameAccount(latestWallet.accountId, newName)
            },
        )
    }
    if (savingsFundSheet && state.savingsProblem == null) {
        val fundWallet = state.wallets.firstOrNull { it.isSavingsFund }
        SavingsFundSheet(
            totalCents = fundWallet?.balanceCents ?: state.savingsAdjustmentCents,
            records = state.savingsFundRecords,
            onDismiss = { savingsFundSheet = false },
            onApplyDelta = { delta, note ->
                homeVm.adjustSavingsFundByDelta(context, delta, note)
            },
            onSetTargetTotal = { target ->
                homeVm.setSavingsFundTotal(context, target)
            },
            onOpenLedgerSavings = onOpenSavingsInLedger,
        )
    }
    if (budgetSheet) {
        BudgetSetupSheet(
            monthKey = homeVm.currentMonthKey(),
            current = savedBudget,
            onDismiss = { budgetSheet = false },
            onSave = { entity ->
                // 弹层不会自动关闭：保存成功后由这里收起，并立刻触发首页重算（总览卡切换成「今日可花」）。
                homeVm.saveBudget(entity.monthKey, entity.monthlyLimitCents, entity.fixedReserveCents)
                budgetSheet = false
            },
            spentCents = state.budgetPoolSpentCents,
        )
    }
}
/** 原型 `.icon-btn`：48×48 热区、圆角 14dp、图标 21dp、间距 2dp、`margin-bottom:-6px`。 */
object HeadSpec {
    val ICON_RADIUS = 14.dp; val GLYPH = 21.dp; val GAP = 2.dp; val BOTTOM_OFFSET = (-6).dp
}
/** `.page-head`：四主 Tab 统一左上角眉标（11.5sp）与大标题（25sp Bold），右上角仅保留设置按钮。 */
@Composable private fun HomePageHead(
    dateLabel: String, onOpenSettings: () -> Unit, onOpenTheme: () -> Unit,
) {
    QuietPageHead(
        eyebrow = dateLabel,
        title = stringResource(R.string.app_name),
        trailing = {
            Row(Modifier.offset(y = HeadSpec.BOTTOM_OFFSET)) {
                HeadIconButton(Icons.Filled.Settings, stringResource(R.string.head_theme), onOpenTheme)
            }
        },
    )
}
@Composable private fun HeadIconButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    val borderColor = if (QuietLedgerTheme.isDark) {
        Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK)
    } else {
        Color(ColorTokens.CARD_BORDER_LIGHT)
    }
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier.size(Dimens.touchTargetMin)
            .pressScale(interaction)
            .semantics { contentDescription = label }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(38.dp)
                .clip(RoundedCornerShape(HeadSpec.ICON_RADIUS))
                .background(colors.bgSecondary)
                .border(Dimens.cardBorderWidth, borderColor, RoundedCornerShape(HeadSpec.ICON_RADIUS)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = colors.label, modifier = Modifier.size(HeadSpec.GLYPH))
        }
    }
}
@Composable private fun SectionHead(
    title: String,
    action: (@Composable () -> Unit)? = null,
    trailing: @Composable () -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(top = Dimens.sectionGapTop, bottom = Dimens.sectionGapBottom),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        QuietLedgerText(title, token = TypeTokens.captionStrong, color = QuietLedgerTheme.colors.labelSecondary)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            action?.invoke()
            trailing()
        }
    }
}
@Composable
private fun TextLinkHitArea(
    text: String,
    contentDesc: String? = null,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier.sizeIn(minWidth = Dimens.touchTargetMin, minHeight = Dimens.touchTargetMin)
            .let { base -> if (contentDesc != null) base.semantics { contentDescription = contentDesc } else base }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.pressScale(interaction).clip(RoundedCornerShape(8.dp))
                .padding(horizontal = 6.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            QuietLedgerText(text, token = TypeTokens.footnote.copy(weight = 600), color = QuietLedgerTheme.colors.green)
        }
    }
}

/** 一键顺序同步微信和支付宝的入口：48×48 无水波纹热区 + 内层圆角缩放。 */
@Composable private fun SyncAllEntry(onSyncAll: () -> Unit) =
    TextLinkHitArea(text = stringResource(R.string.wallet_sync), contentDesc = "一键同步", onClick = onSyncAll)

/** 「管理账户」入口：48×48 无水波纹热区 + 内层圆角缩放。 */
@Composable private fun AccountManageEntry(onOpen: () -> Unit) =
    TextLinkHitArea(text = "管理账户", contentDesc = "管理账户", onClick = onOpen)
/**
 * 管理账户弹层：`components.walletCard.states.disabledAccount` 要求关闭账户收进「管理账户」，
 * 这里列出全部账户（含默认关闭的花呗），逐行 48dp 开关，切换即写库并刷新首页。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountManageSheet(
    accounts: List<WalletCardModel>,
    onDismiss: () -> Unit,
    onToggle: (Long, Boolean) -> Unit,
    onAddBankCard: (() -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary, scrimColor = colors.scrim, tonalElevation = 0.dp, dragHandle = null) {
        AccountManageList(accounts, onDismiss, onToggle, onAddBankCard)
    }
}
/** 弹层内容独立成 Composable：不依赖 Dialog 窗口即可被单测直接测量与点击。 */
@Composable
fun AccountManageList(
    accounts: List<WalletCardModel>,
    onDismiss: () -> Unit,
    onToggle: (Long, Boolean) -> Unit,
    onAddBankCard: (() -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    val pinePrimary = if (QuietLedgerTheme.isDark) colors.green else Color(0xFF194336)
    val pineSoft = if (QuietLedgerTheme.isDark) colors.green.copy(alpha = 0.14f) else Color(0xFFE9F2EE)
    // 原型 `.sheet{overflow-y:auto}`：账户变多时弹层自身滚动，不裁剪「完成」按钮。
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
        .padding(start = Dimens.sheetPaddingX, end = Dimens.sheetPaddingX,
            top = 8.dp, bottom = Dimens.sheetPaddingBottom)) {
        Box(Modifier.padding(top = 5.dp, bottom = 12.dp).width(36.dp).height(5.dp)
            .clip(RoundedCornerShape(3.dp)).background(colors.separator).align(Alignment.CenterHorizontally))
        QuietLedgerText("管理账户", token = TypeTokens.sheetTitle, color = colors.label, tabular = false)
        QuietLedgerText("可按需开启支付宝余额或花呗，也可随时添加个人银行卡。",
            token = TypeTokens.footnote, color = colors.labelSecondary, tabular = false, maxLines = 2,
            modifier = Modifier.padding(top = 6.dp, bottom = 10.dp))
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            accounts.forEach { card ->
                AccountToggleRow(card, onToggle = { onToggle(card.accountId, !card.isEnabled) })
            }
        }
        if (onAddBankCard != null) {
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                    .clip(RoundedCornerShape(Dimens.radiusCard))
                    .background(pineSoft)
                    .border(1.dp, pinePrimary.copy(alpha = 0.25f), RoundedCornerShape(Dimens.radiusCard))
                    .semantics { contentDescription = "添加银行卡" }
                    .clickable(role = Role.Button, onClick = onAddBankCard)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                LedgerGlyph(GlyphKind.PLUS, pinePrimary, Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
                QuietLedgerText("添加银行卡", token = TypeTokens.button, color = pinePrimary, tabular = false)
            }
        }
        // 原型 `.btn.btn-text.btn-lg`：透明底、label2 字、min-height 52px、16sp。
        Box(Modifier.fillMaxWidth().padding(top = 14.dp).heightIn(min = 52.dp)
            .clip(RoundedCornerShape(Dimens.radiusCard))
            .clickable(role = Role.Button, onClick = onDismiss), contentAlignment = Alignment.Center) {
            QuietLedgerText("完成", token = TypeTokens.buttonLarge, color = colors.labelSecondary, tabular = false)
        }
    }
}
/** 单账户开关行：整行 48dp 可点，右侧状态胶囊说明当前是「已启用」还是「未启用」。 */
@Composable private fun AccountToggleRow(card: WalletCardModel, onToggle: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    Row(Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
        .clip(RoundedCornerShape(Dimens.radiusCard)).background(colors.fill)
        .semantics { contentDescription = "${card.name} ${if (card.isEnabled) "已启用" else "未启用"}" }
        .clickable(role = Role.Switch, onClick = onToggle)
        .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) {
            QuietLedgerText(card.name, token = TypeTokens.footnote.copy(weight = 550), color = colors.label,
                tabular = false, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (card.isLiability) {
                QuietLedgerText(LiabilityWallet.MANUAL_HINT, token = WalletGridSpec.SUBTITLE,
                    color = colors.labelSecondary, tabular = false, maxLines = 1)
            }
        }
        QuietLedgerText(if (card.isEnabled) "已启用" else "未启用", token = TypeTokens.caption2.copy(weight = 600),
            color = if (card.isEnabled) colors.green else colors.labelTertiary, tabular = false, maxLines = 1)
    }
}
/** 令牌 `pendingBanner`：8dp 圆点 + 4dp 同色光晕；标题 15/650、副标题 11/500。 */
object PendingSpec {
    val DOT = 8.dp; val GLOW = 16.dp; val GLOW_ALPHA = 0.14f
    val TITLE = TypeTokens.subheadline.copy(weight = 650); val SUB = TypeTokens.caption2.copy(weight = 500)
}
@Composable
private fun CaptureWarningBanner(message: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = QuietLedgerTheme.colors
    Row(modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin).clip(RoundedCornerShape(Dimens.radiusCard))
        .background(colors.red.copy(alpha = 0.12f)).clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 13.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        LedgerGlyph(GlyphKind.SCAN, colors.red, Modifier.size(16.dp))
        QuietLedgerText(message, token = TypeTokens.footnote.copy(weight = 600), color = colors.red,
            tabular = false, maxLines = 2, modifier = Modifier.weight(1f))
        LedgerGlyph(GlyphKind.CHEVRON, colors.red.copy(alpha = 0.8f), Modifier.size(16.dp))
    }
}
@Composable
fun PendingBanner(count: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    if (count <= 0) return
    val colors = QuietLedgerTheme.colors
    Row(modifier.fillMaxWidth().heightIn(min = 54.dp).clip(RoundedCornerShape(Dimens.radiusCard))
        .background(colors.orange.copy(alpha = 0.14f)).clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 13.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(PendingSpec.GLOW).clip(CircleShape).background(colors.orange.copy(alpha = PendingSpec.GLOW_ALPHA)),
            contentAlignment = Alignment.Center) {
            Box(Modifier.size(PendingSpec.DOT).clip(CircleShape).background(colors.orange))
        }
        Column(Modifier.weight(1f)) {
            QuietLedgerText(stringResource(R.string.pending_title, count), token = PendingSpec.TITLE, color = colors.orange)
            QuietLedgerText(stringResource(R.string.pending_sub), token = PendingSpec.SUB,
                color = colors.orange.copy(alpha = 0.85f))
        }
        // 原型 `#pending-slot` 右侧是 `ic-chevron` 右箭头。
        LedgerGlyph(GlyphKind.CHEVRON, colors.orange.copy(alpha = 0.8f), Modifier.size(16.dp))
    }
}
/** 钱包卡令牌：112dp 最小高、12dp 间距、26dp 图标、标题 footnote 13/550、余额 27sp。 */
object WalletGridSpec {
    const val COLUMNS = 2; const val ORANGE_TINT = 0.14f
    val TITLE = TypeTokens.footnote.copy(weight = 550)
    val MIN_HEIGHT = 112.dp; val GAP = 12.dp; val PADDING_X = 15.dp; val PADDING_TOP = 14.dp
    val PADDING_BOTTOM = 15.dp; val ICON_SIZE = 26.dp; val ICON_RADIUS = 7.dp; val ICON_GLYPH = 15.dp
    val TOP_ROW_HEIGHT = 30.dp; val ICON_GAP = 7.dp; val BALANCE_GAP = 8.dp
    /** 令牌 `walletCard.subtitle`：11sp/550（caption2 原为 650）。 */
    val SUBTITLE = TypeTokens.caption2.copy(weight = 550)
    val SYNC_VISUAL_HEIGHT = 28.dp; val SYNC_RADIUS = 7.dp
}
/** 2×2 核心资产钱包网格 + 存款基金全宽横向横幅卡片。 */
@Composable
fun WalletGrid(
    wallets: List<WalletCardModel>,
    onWalletClick: (WalletCardModel) -> Unit,
    modifier: Modifier = Modifier,
    onSyncWallet: (WalletCardModel) -> Unit,
    onSyncWalletDeep: ((WalletCardModel) -> Unit)? = null,
    onAddBankCard: (() -> Unit)? = null,
) {
    val gridWallets = wallets.filter { !it.isSavingsFund }
    val savingsFund = wallets.firstOrNull { it.isSavingsFund }
    val showAddBankCardTile = onAddBankCard != null && gridWallets.none { it.typeName == "BANK_CARD" }
    var syncingId by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(syncingId) {
        if (syncingId != null) {
            kotlinx.coroutines.delay(2_200L)
            syncingId = null
        }
    }
    val slots: List<WalletCardModel?> = if (showAddBankCardTile) {
        gridWallets + listOf(null)
    } else {
        gridWallets
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WalletGridSpec.GAP)) {
        slots.chunked(WalletGridSpec.COLUMNS).forEach { line ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(WalletGridSpec.GAP)) {
                line.forEach { wallet ->
                    if (wallet == null) {
                        AddBankCardGridTile(onClick = { onAddBankCard?.invoke() }, modifier = Modifier.weight(1f))
                    } else {
                        val allowDeepSync = wallet.syncTarget != null
                        WalletCard(
                            wallet = wallet,
                            isSyncing = syncingId == wallet.accountId,
                            onClick = { onWalletClick(wallet) },
                            onSync = {
                                syncingId = wallet.accountId
                                onSyncWallet(wallet)
                            },
                            onLongSync = if (allowDeepSync && onSyncWalletDeep != null) {
                                {
                                    syncingId = wallet.accountId
                                    onSyncWalletDeep(wallet)
                                }
                            } else null,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                repeat(WalletGridSpec.COLUMNS - line.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        if (savingsFund != null) {
            SavingsFundBannerCard(savingsFund, onClick = { onWalletClick(savingsFund) })
        }
    }
}
@Composable
private fun AddBankCardGridTile(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val pinePrimary = if (isDark) colors.green else Color(0xFF194336)
    val pineSoft = if (isDark) colors.green.copy(alpha = 0.14f) else Color(0xFFE9F2EE)
    val dashColor = if (isDark) colors.green.copy(alpha = 0.38f) else Color(0x42194336)
    val tileBg = if (isDark) colors.bgSecondary else Color(0xFFFAF9F5)
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier.fillMaxWidth().heightIn(min = WalletGridSpec.MIN_HEIGHT)
            .pressScale(interaction)
            .clip(Dimens.walletCardShape)
            .background(tileBg)
            .drawBehind {
                val strokePx = 1.4.dp.toPx()
                val r = 16.dp.toPx()
                drawRoundRect(
                    color = dashColor,
                    cornerRadius = CornerRadius(r, r),
                    style = Stroke(
                        width = strokePx,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f),
                    ),
                )
            }
            .semantics { contentDescription = "添加银行卡" }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(WalletGridSpec.PADDING_X, WalletGridSpec.PADDING_TOP,
                WalletGridSpec.PADDING_X, WalletGridSpec.PADDING_BOTTOM),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = WalletGridSpec.TOP_ROW_HEIGHT),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(WalletGridSpec.ICON_GAP),
            ) {
                Box(
                    Modifier.size(WalletGridSpec.ICON_SIZE).clip(RoundedCornerShape(WalletGridSpec.ICON_RADIUS))
                        .background(pineSoft),
                    contentAlignment = Alignment.Center,
                ) {
                    LedgerGlyph(GlyphKind.PLUS, pinePrimary, Modifier.size(WalletGridSpec.ICON_GLYPH))
                }
                QuietLedgerText("添加银行卡", token = WalletGridSpec.TITLE, color = pinePrimary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(WalletGridSpec.BALANCE_GAP))
            QuietLedgerText("点击绑定", token = TypeTokens.subheadline.copy(weight = 650),
                color = colors.label, maxLines = 1)
            Spacer(Modifier.height(4.dp))
            QuietLedgerText("设置银行与尾号", token = WalletGridSpec.SUBTITLE,
                color = colors.labelSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
@Composable
private fun WalletCard(
    wallet: WalletCardModel,
    isSyncing: Boolean,
    onClick: () -> Unit,
    onSync: () -> Unit,
    modifier: Modifier = Modifier,
    onLongSync: (() -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    val style = LedgerVisuals.ofAccountType(wallet.typeName)
    val showSync = wallet.syncTarget != null
    val interaction = remember { MutableInteractionSource() }
    val syncInteraction = remember { MutableInteractionSource() }
    QuietLedgerCard(
        modifier.fillMaxWidth().heightIn(min = WalletGridSpec.MIN_HEIGHT)
            .pressScale(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        shape = Dimens.walletCardShape,
    ) {
        Box(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(WalletGridSpec.PADDING_X, WalletGridSpec.PADDING_TOP,
                WalletGridSpec.PADDING_X, WalletGridSpec.PADDING_BOTTOM)) {
                Row(Modifier.fillMaxWidth().heightIn(min = WalletGridSpec.TOP_ROW_HEIGHT),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(WalletGridSpec.ICON_GAP)) {
                    Box(Modifier.size(WalletGridSpec.ICON_SIZE).clip(RoundedCornerShape(WalletGridSpec.ICON_RADIUS))
                        .background(LedgerVisuals.container(style)), contentAlignment = Alignment.Center) {
                        LedgerGlyph(style.kind, LedgerVisuals.foreground(style.tint), Modifier.size(WalletGridSpec.ICON_GLYPH))
                    }
                    QuietLedgerText(wallet.name, token = WalletGridSpec.TITLE, color = colors.labelSecondary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (showSync) SyncPill(isSyncing = isSyncing, modifier = Modifier.pressScale(syncInteraction))
                }
                Spacer(Modifier.height(WalletGridSpec.BALANCE_GAP))
                // 余额默认展示 ¥0.00（已校准后展示实时余额，支持负值；仅保留一处 Money.format 兼容规格测试）。
                val displayCents = wallet.balanceCents ?: 0L
                val negPrefix = if (!wallet.isLiability && displayCents < 0L) "-" else ""
                QuietLedgerText(
                    LiabilityWallet.amountPrefix(wallet.isLiability) + negPrefix + "¥" +
                        Money.format(displayCents).removePrefix("-"),
                    token = TypeTokens.walletBalance,
                    color = when {
                        wallet.isLiability -> colors.red
                        displayCents < 0L -> colors.red
                        else -> colors.label
                    },
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.tabularNumbers())
                val subtitleText = if (!wallet.isLiability && displayCents < 0L) {
                    "${wallet.subtitle} · 待校准"
                } else {
                    wallet.subtitle
                }
                QuietLedgerText(subtitleText, token = WalletGridSpec.SUBTITLE, color = colors.labelSecondary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // 点击热区独立于 30dp 顶行，作为卡片内的 48×48 无水波纹覆盖层，视觉反馈由内层胶囊承担。
            if (showSync) SyncHitArea(onSync, syncInteraction, Modifier.align(Alignment.TopEnd), onLongSync = onLongSync)
        }
    }
}
@Composable private fun SyncPill(isSyncing: Boolean = false, modifier: Modifier = Modifier) {
    val colors = QuietLedgerTheme.colors
    val rotation = if (isSyncing) {
        val transition = rememberInfiniteTransition(label = "wallet_sync_spin")
        val angle by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
            label = "wallet_sync_angle",
        )
        angle
    } else 0f
    Row(
        modifier.height(WalletGridSpec.SYNC_VISUAL_HEIGHT).clip(RoundedCornerShape(WalletGridSpec.SYNC_RADIUS))
            .background(colors.green.copy(alpha = 0.11f)).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(
            Icons.Filled.Refresh,
            contentDescription = null,
            tint = colors.green,
            modifier = Modifier.size(12.dp).graphicsLayer { rotationZ = rotation },
        )
        QuietLedgerText(stringResource(R.string.wallet_sync), token = TypeTokens.caption2.copy(weight = 700),
            color = colors.green)
    }
}
@Composable
private fun SavingsFundBannerCard(wallet: WalletCardModel, onClick: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    val style = LedgerVisuals.ofAccountType(wallet.typeName)
    val interaction = remember { MutableInteractionSource() }
    val displayCents = wallet.balanceCents ?: 0L
    QuietLedgerCard(
        Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin).pressScale(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        shape = Dimens.walletCardShape,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = WalletGridSpec.PADDING_X, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(36.dp).clip(RoundedCornerShape(10.dp))
                    .background(LedgerVisuals.container(style)),
                contentAlignment = Alignment.Center,
            ) {
                LedgerGlyph(style.kind, LedgerVisuals.foreground(style.tint), Modifier.size(19.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                QuietLedgerText(wallet.name, token = TypeTokens.subheadline, color = colors.label, maxLines = 1)
                QuietLedgerText(wallet.subtitle, token = WalletGridSpec.SUBTITLE, color = colors.labelSecondary, maxLines = 1)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                QuietLedgerText(
                    if (wallet.balanceCents == null) "暂不可用" else "¥" + Money.format(displayCents),
                    token = TypeTokens.netWorth,
                    color = colors.green,
                    maxLines = 1,
                    modifier = Modifier.tabularNumbers(),
                )
                LedgerGlyph(GlyphKind.CHEVRON, colors.labelTertiary, Modifier.size(15.dp))
            }
        }
    }
}
@OptIn(ExperimentalFoundationApi::class)
@Composable private fun SyncHitArea(
    onSync: () -> Unit,
    interactionSource: MutableInteractionSource,
    modifier: Modifier = Modifier,
    onLongSync: (() -> Unit)? = null,
) {
    val label = stringResource(R.string.wallet_sync)
    val haptic = LocalHapticFeedback.current
    Box(
        modifier.padding(end = 5.dp, top = 5.dp).size(Dimens.touchTargetMin)
            .clip(RoundedCornerShape(WalletGridSpec.SYNC_RADIUS))
            .semantics { contentDescription = label }
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onSync,
                onLongClick = if (onLongSync != null) {
                    {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onLongSync()
                    }
                } else null,
            ),
    )
}
object OverviewSpec {
    val PADDING_TOP = 15.dp; val PADDING_X = 16.dp; val PADDING_BOTTOM = 14.dp
    val BAR_HEIGHT = 4.dp; val BAR_RADIUS = 2.dp; val BAR_TOP_GAP = 13.dp
    val NOTE_TOP_GAP = 4.dp; val FOOTNOTE_TOP_GAP = 9.dp; val COLUMN_GAP = 12.dp; val LABEL_GAP = 3.dp
}
/**
 * 首页「松间月色」预算卡（26dp 圆角）：
 * - 左侧「今日可花」大号等宽数字（小数部分缩小 + alpha 0.78f）+ 超支/剩余胶囊徽章 + AnimatedContent 过渡；
 * - 右侧 62dp 环形预算进度条（带百分比数字），750ms 展开描边；
 * - 下方细分割线后左列「总净资产 · N 个钱包」、右列「月预算 / 固定存款 / 剩余天数」。
 */
@Composable
fun OverviewCard(
    quota: BudgetCalculator.Outcome, netWorthCents: Long, connectedWallets: Int,
    onSetupBudget: () -> Unit, modifier: Modifier = Modifier,
) {
    val heroText = Color(0xFFF3F4E9)
    val heroSub = Color(0xFFB2CAC8)
    val heroMint = Color(0xFFC1EADC)
    val heroCoral = Color(0xFFFF9DA0)
    val interaction = remember { MutableInteractionSource() }

    Box(
        modifier.fillMaxWidth()
            .pressScale(interaction)
            .clip(Dimens.heroCardShape)
            .background(Color(0xFF233C41))
            .border(Dimens.cardBorderWidth, Color.White.copy(alpha = 0.08f), Dimens.heroCardShape),
    ) {
        Column(
            Modifier.padding(
                OverviewSpec.PADDING_X, 0.dp,
                OverviewSpec.PADDING_X, OverviewSpec.PADDING_BOTTOM,
            ),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(OverviewSpec.COLUMN_GAP),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 外层先留出进度环，内层优先量出文字，月景只用剩余宽度。
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.padding(top = OverviewSpec.PADDING_TOP, bottom = 14.dp)) {
                        QuietLedgerText(
                            stringResource(R.string.overview_today_quota),
                            token = TypeTokens.footnote,
                            color = heroSub,
                        )
                        when (quota) {
                            is BudgetCalculator.Outcome.Ready -> ReadyQuota(quota, heroText, heroMint, heroCoral)
                            BudgetCalculator.Outcome.NotConfigured -> NoBudget(onSetupBudget, heroSub, heroMint)
                        }
                    }
                    Image(
                        painter = painterResource(R.drawable.home_moonlit_pines),
                        contentDescription = null,
                        modifier = Modifier.weight(1f).padding(start = 4.dp).heightIn(max = 88.dp),
                    )
                }
                if (quota is BudgetCalculator.Outcome.Ready) {
                    val pool = (quota.config.monthlyLimitCents - quota.config.fixedReserveCents).coerceAtLeast(1L)
                    val ratio = ((quota.spentBeforeTodayCents + quota.spentTodayCents).toFloat() / pool).coerceIn(0f, 1f)
                    val overspent = quota.overspentCents > 0L
                    BudgetRing(
                        ratio = ratio,
                        ringColor = if (overspent) heroCoral else Color(0xFFA1D4C3),
                        textColor = heroText,
                    )
                }
            }

            Box(Modifier.fillMaxWidth().height(Dimens.tabBarTopLine).background(Color(0xFF486166)))
            Spacer(Modifier.height(11.dp))

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                Column {
                    QuietLedgerText(
                        stringResource(R.string.overview_net_worth) + " · " +
                            stringResource(R.string.overview_wallets_connected, connectedWallets),
                        token = TypeTokens.caption2,
                        color = heroSub,
                    )
                    AnimatedContent(
                        targetState = netWorthCents,
                        transitionSpec = {
                            (slideInVertically { it / 4 } + fadeIn(tween(220))) togetherWith
                                (slideOutVertically { -it / 4 } + fadeOut(tween(180)))
                        },
                        label = "hero_net_worth",
                    ) { targetNetWorth ->
                        QuietLedgerText(
                            Money.formatYuan(targetNetWorth),
                            token = TypeTokens.netWorth,
                            color = if (targetNetWorth < 0L) heroCoral else heroText,
                            modifier = Modifier.padding(top = 2.dp).tabularNumbers(),
                        )
                    }
                }
                if (quota is BudgetCalculator.Outcome.Ready) {
                    Column(horizontalAlignment = Alignment.End) {
                        QuietLedgerText(
                            "月预算 ${Money.formatYuan(quota.config.monthlyLimitCents)} · 存款 ${Money.formatYuan(quota.config.fixedReserveCents)}",
                            token = TypeTokens.caption2,
                            color = heroSub,
                            maxLines = 1,
                        )
                        QuietLedgerText(
                            "本月剩余 ${quota.remainingDays} 天",
                            token = TypeTokens.labelSmall,
                            color = heroText.copy(alpha = 0.88f),
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }
        }
    }
}
@Composable private fun ReadyQuota(
    quota: BudgetCalculator.Outcome.Ready,
    heroText: Color,
    heroMint: Color,
    heroCoral: Color,
) {
    val overspent = quota.overspentCents > 0L
    val displayCents = quota.displayQuotaCents.coerceAtLeast(0L)
    AnimatedContent(
        targetState = displayCents,
        transitionSpec = {
            (slideInVertically { it / 4 } + fadeIn(tween(240))) togetherWith
                (slideOutVertically { -it / 4 } + fadeOut(tween(180)))
        },
        label = "hero_quota",
    ) { cents ->
        val full = "¥" + Money.format(cents)
        val dotIdx = full.indexOf('.')
        val styled = if (dotIdx >= 0) {
            AnnotatedString.Builder().apply {
                append(full.substring(0, dotIdx))
                pushStyle(SpanStyle(fontSize = 20.sp, color = (if (overspent) heroCoral else heroText).copy(alpha = 0.78f)))
                append(full.substring(dotIdx))
                pop()
            }.toAnnotatedString()
        } else AnnotatedString(full)
        QuietLedgerText(
            styled,
            token = TypeTokens.overviewValue,
            color = if (overspent) heroCoral else heroText,
            modifier = Modifier.padding(top = OverviewSpec.LABEL_GAP).tabularNumbers(),
        )
    }
    val badgeColor = if (overspent) heroCoral else heroMint
    val badgeText = if (overspent) {
        stringResource(R.string.overview_overspent, "¥" + Money.format(quota.overspentCents))
    } else {
        "预算内 · 剩余 ${quota.remainingDays} 天"
    }
    Box(
        Modifier.padding(top = 6.dp)
            .clip(Dimens.pillShape)
            .background(if (overspent) Color(0xFF583E45) else Color(0xFF355753))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        QuietLedgerText(badgeText, token = TypeTokens.caption2.copy(weight = 650), color = badgeColor, tabular = false)
    }
}
@Composable private fun NoBudget(onSetupBudget: () -> Unit, heroSub: Color, heroMint: Color) {
    QuietLedgerText(stringResource(R.string.overview_no_budget), token = TypeTokens.subheadline,
        color = heroSub, modifier = Modifier.padding(top = OverviewSpec.LABEL_GAP))
    QuietLedgerText(stringResource(R.string.overview_budget_setup), token = TypeTokens.footnote, color = heroMint,
        modifier = Modifier.sizeIn(minWidth = Dimens.touchTargetMin, minHeight = Dimens.touchTargetMin)
            .clickable(onClick = onSetupBudget))
}
@Composable private fun BudgetRing(ratio: Float, ringColor: Color, textColor: Color) {
    val animatedRatio by animateFloatAsState(
        targetValue = ratio,
        animationSpec = tween(durationMillis = 750, easing = FastOutSlowInEasing),
        label = "budget_ring_progress",
    )
    val pct = (animatedRatio * 100f).toInt().coerceIn(0, 100)
    Box(Modifier.size(62.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val sw = 5.5.dp.toPx()
            val stroke = Stroke(width = sw, cap = StrokeCap.Round)
            drawArc(
                color = Color(0xFF405C60),
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                style = stroke,
            )
            drawArc(
                color = ringColor,
                startAngle = -90f,
                sweepAngle = 360f * animatedRatio,
                useCenter = false,
                style = stroke,
            )
        }
        QuietLedgerText("$pct%", token = TypeTokens.caption2.copy(weight = 700), color = textColor)
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BankCardsSheet(
    cards: List<WalletCardModel>,
    onDismiss: () -> Unit,
    onSelectCard: (WalletCardModel) -> Unit,
    onAddCard: () -> Unit,
    onDeleteCard: (WalletCardModel) -> Unit,
    onReorderCards: (List<Long>) -> Unit = {},
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val sheetBg = if (isDark) colors.bgSecondary else Color(0xFFFFFFFF)
    val inkPrimary = if (isDark) colors.label else Color(0xFF15241E)
    val inkMuted = if (isDark) colors.labelSecondary else Color(0xFF8A9690)
    val grabberColor = if (isDark) colors.separator else Color(0x2415241E)
    val pinePrimary = if (isDark) colors.green else Color(0xFF194336)
    val pineSoft = if (isDark) colors.green.copy(alpha = 0.14f) else Color(0xFFE9F2EE)
    val addCardBg = if (isDark) colors.fill else Color(0xFFFAF9F5)
    val dashColor = if (isDark) colors.green.copy(alpha = 0.38f) else Color(0x42194336)
    val redAccent = if (isDark) colors.red else Color(0xFFD1433A)
    val closeColor = if (isDark) colors.labelSecondary else Color(0xFF5A6962)

    var openedCardId by remember { mutableStateOf<Long?>(null) }
    var confirmingDelete by remember { mutableStateOf<WalletCardModel?>(null) }

    var orderedCards by remember { mutableStateOf(cards) }
    val listState = rememberLazyListState()
    var draggingCardId by remember { mutableStateOf<Long?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var fingerYInList by remember { mutableFloatStateOf(-1f) }
    val currentOrderedCards by rememberUpdatedState(orderedCards)

    LaunchedEffect(cards, draggingCardId) {
        if (draggingCardId == null) {
            orderedCards = cards
        }
    }
    LaunchedEffect(draggingCardId) {
        if (draggingCardId != null) {
            openedCardId = null
        }
    }

    fun performSwapIfNeeded(dragId: Long) {
        val visible = listState.layoutInfo.visibleItemsInfo
        val draggedInfo = visible.firstOrNull { it.key == dragId } ?: return
        val list = orderedCards
        val curIdx = list.indexOfFirst { it.accountId == dragId }
        if (curIdx < 0) return

        val draggedCenter = draggedInfo.offset + dragOffsetY + draggedInfo.size / 2f
        if (curIdx < list.lastIndex) {
            val nextCard = list[curIdx + 1]
            val nextInfo = visible.firstOrNull { it.key == nextCard.accountId }
            if (nextInfo != null && draggedCenter > nextInfo.offset + nextInfo.size / 2f) {
                val delta = nextInfo.offset - draggedInfo.offset
                orderedCards = list.toMutableList().apply {
                    removeAt(curIdx)
                    add(curIdx + 1, list[curIdx])
                }
                dragOffsetY -= delta.toFloat()
                return
            }
        }
        if (curIdx > 0) {
            val prevCard = list[curIdx - 1]
            val prevInfo = visible.firstOrNull { it.key == prevCard.accountId }
            if (prevInfo != null && draggedCenter < prevInfo.offset + prevInfo.size / 2f) {
                val delta = draggedInfo.offset - prevInfo.offset
                orderedCards = list.toMutableList().apply {
                    removeAt(curIdx)
                    add(curIdx - 1, list[curIdx])
                }
                dragOffsetY += delta.toFloat()
            }
        }
    }

    // 拖到 3 张视窗上下边缘时平滑自动滚动列表
    LaunchedEffect(draggingCardId) {
        val dragId = draggingCardId ?: return@LaunchedEffect
        val edgeThresholdPx = with(density) { 44.dp.toPx() }
        val maxStepPx = with(density) { 6.dp.toPx() }
        while (draggingCardId == dragId) {
            val viewportH = listState.layoutInfo.viewportSize.height.toFloat()
            val fy = fingerYInList
            if (viewportH > 0f && fy >= 0f) {
                val scrollDelta = when {
                    fy < edgeThresholdPx && listState.canScrollBackward -> {
                        val ratio = ((edgeThresholdPx - fy) / edgeThresholdPx).coerceIn(0f, 1f)
                        -(maxStepPx * (0.35f + 0.65f * ratio))
                    }
                    fy > viewportH - edgeThresholdPx && listState.canScrollForward -> {
                        val ratio = ((fy - (viewportH - edgeThresholdPx)) / edgeThresholdPx).coerceIn(0f, 1f)
                        maxStepPx * (0.35f + 0.65f * ratio)
                    }
                    else -> 0f
                }
                if (scrollDelta != 0f) {
                    val consumed = listState.scrollBy(scrollDelta)
                    if (consumed != 0f) {
                        dragOffsetY += consumed
                        performSwapIfNeeded(dragId)
                    }
                }
            }
            delay(16L)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
        containerColor = sheetBg, scrimColor = colors.scrim, tonalElevation = 0.dp, dragHandle = null,
    ) {
        Column(
            Modifier.fillMaxWidth()
                .padding(start = 18.dp, end = 18.dp, bottom = Dimens.sheetPaddingBottom),
        ) {
            Box(
                Modifier.padding(top = 10.dp, bottom = 14.dp)
                    .width(36.dp).height(4.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(grabberColor)
                    .align(Alignment.CenterHorizontally),
            )
            BasicText(
                text = "银行卡明细",
                style = TypeTokens.sheetTitle.style.copy(
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = inkPrimary,
                ),
            )
            Spacer(Modifier.height(4.dp))
            BasicText(
                text = "点击改名或校余额 · 长按拖动排序 · 左滑移除",
                style = TypeTokens.footnote.style.copy(
                    fontSize = 12.sp,
                    color = inkMuted,
                ),
                maxLines = 2,
            )
            Spacer(Modifier.height(14.dp))

            // 固定最大 3 张卡片视窗高度（约 252.dp），超 3 张内部滚动，顶部标题与底部操作区保持固定
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 252.dp),
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val hitItem = listState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                                    val top = item.offset.toFloat()
                                    val bottom = top + item.size.toFloat()
                                    down.position.y in top..bottom
                                } ?: return@awaitEachGesture
                                val targetCardId = hitItem.key as? Long ?: return@awaitEachGesture

                                val touchSlop = viewConfiguration.touchSlop
                                var longPressed = false
                                var activeChange = down
                                val deadline = SystemClock.uptimeMillis() + 260L

                                while (true) {
                                    val remaining = deadline - SystemClock.uptimeMillis()
                                    if (remaining <= 0L) {
                                        longPressed = true
                                        break
                                    }
                                    val event = withTimeoutOrNull(remaining) { awaitPointerEvent() }
                                    if (event == null) {
                                        longPressed = true
                                        break
                                    }
                                    val ch = event.changes.firstOrNull { it.id == down.id } ?: break
                                    activeChange = ch
                                    if (!ch.pressed) {
                                        longPressed = false
                                        break
                                    }
                                    if ((ch.position - down.position).getDistance() > touchSlop) {
                                        longPressed = false
                                        break
                                    }
                                }
                                if (!longPressed) return@awaitEachGesture

                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                openedCardId = null
                                draggingCardId = targetCardId
                                dragOffsetY = 0f
                                fingerYInList = activeChange.position.y

                                try {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val dragChange = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!dragChange.pressed) break
                                        val dy = dragChange.positionChange().y
                                        dragChange.consume()
                                        dragOffsetY += dy
                                        fingerYInList = dragChange.position.y
                                        performSwapIfNeeded(targetCardId)
                                    }
                                } finally {
                                    draggingCardId = null
                                    dragOffsetY = 0f
                                    fingerYInList = -1f
                                    onReorderCards(currentOrderedCards.map { it.accountId })
                                }
                            }
                        },
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(orderedCards, key = { it.accountId }) { card ->
                        val isDraggingThis = draggingCardId == card.accountId
                        val itemMod = if (isDraggingThis) Modifier else Modifier.animateItem()
                        SwipeableBankCardRow(
                            card = card,
                            isOpened = openedCardId == card.accountId,
                            isDragging = isDraggingThis,
                            isAnyDragging = draggingCardId != null,
                            dragTranslationY = if (isDraggingThis) dragOffsetY else 0f,
                            pinePrimary = pinePrimary,
                            modifier = itemMod,
                            onDraggingOpen = { openedCardId = card.accountId },
                            onOpenChanged = { open ->
                                openedCardId = if (open) card.accountId else if (openedCardId == card.accountId) null else openedCardId
                            },
                            onClickCard = {
                                if (openedCardId == card.accountId) {
                                    openedCardId = null
                                } else {
                                    openedCardId = null
                                    onSelectCard(card)
                                }
                            },
                            onRequestDelete = { confirmingDelete = card },
                        )
                    }
                }

                if (orderedCards.size > 3 && listState.canScrollForward && draggingCardId == null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(26.dp)
                            .background(Brush.verticalGradient(listOf(Color.Transparent, sheetBg))),
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            // 底部添加银行卡卡片：高 66.dp、圆角 18.dp、1.5dp 虚线松墨描边（固定不随卡片列表滚动）
            Row(
                Modifier.fillMaxWidth().height(66.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(addCardBg)
                    .drawBehind {
                        val strokePx = 1.5.dp.toPx()
                        val r = 18.dp.toPx()
                        drawRoundRect(
                            color = dashColor,
                            cornerRadius = CornerRadius(r, r),
                            style = Stroke(
                                width = strokePx,
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f),
                            ),
                        )
                    }
                    .semantics { contentDescription = "手动添加银行卡" }
                    .clickable(role = Role.Button) {
                        openedCardId = null
                        onAddCard()
                    }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    BasicText(
                        text = "手动添加银行卡",
                        style = TypeTokens.footnote.style.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = pinePrimary,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    BasicText(
                        text = "输入名称、所属银行与尾号",
                        style = TypeTokens.caption2.style.copy(
                            fontSize = 11.5.sp,
                            color = inkMuted,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    Modifier.size(34.dp).clip(CircleShape).background(pineSoft),
                    contentAlignment = Alignment.Center,
                ) {
                    LedgerGlyph(GlyphKind.PLUS, pinePrimary, Modifier.size(16.dp))
                }
            }
            Spacer(Modifier.height(14.dp))
            Box(
                Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                    .clip(RoundedCornerShape(Dimens.radiusCard))
                    .clickable(role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = "关闭",
                    style = TypeTokens.buttonLarge.style.copy(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = closeColor,
                    ),
                )
            }
        }
    }

    confirmingDelete?.let { card ->
        AlertDialog(
            onDismissRequest = { confirmingDelete = null },
            containerColor = if (isDark) colors.bgSecondary else Color(0xFFF6F4EE),
            title = { QuietLedgerText("确认移除「${card.name}」", token = TypeTokens.sheetTitle, color = colors.label, tabular = false) },
            text = {
                QuietLedgerText(
                    "无历史流水的银行卡将直接删除；已关联历史流水的银行卡会保留流水并仅移出卡包与净资产。",
                    token = TypeTokens.footnote,
                    color = colors.labelSecondary,
                    tabular = false,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val target = card
                    confirmingDelete = null
                    openedCardId = null
                    onDeleteCard(target)
                }) { QuietLedgerText("删除", token = TypeTokens.button, color = redAccent) }
            },
            dismissButton = {
                TextButton(onClick = { confirmingDelete = null }) {
                    QuietLedgerText("取消", token = TypeTokens.button, color = colors.labelSecondary)
                }
            },
        )
    }
}

@Composable
private fun SwipeableBankCardRow(
    card: WalletCardModel,
    isOpened: Boolean,
    isDragging: Boolean,
    isAnyDragging: Boolean,
    dragTranslationY: Float,
    pinePrimary: Color,
    modifier: Modifier = Modifier,
    onDraggingOpen: () -> Unit,
    onOpenChanged: (Boolean) -> Unit,
    onClickCard: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f) }
    val snapSpring = remember { spring<Float>(dampingRatio = 0.78f, stiffness = Spring.StiffnessMedium) }
    val animatedScale by animateFloatAsState(
        targetValue = if (isDragging) 0.94f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
        label = "bank_card_drag_scale",
    )

    val maxDragPx = with(density) { 96.dp.toPx() }
    val balanceShiftPx = with(density) { 12.dp.toPx() }
    val pillSlidePx = with(density) { 96.dp.toPx() }
    val dragShadowPx = with(density) { 12.dp.toPx() }

    LaunchedEffect(isOpened, isAnyDragging) {
        if ((!isOpened || isAnyDragging) && progress.value > 0f) {
            progress.animateTo(0f, snapSpring)
        }
    }

    val p = progress.value
    val expandedState = p > 0.55f
    val targetBg = when {
        isDark -> colors.fill
        expandedState -> Color(0xFFF8F6F1)
        else -> Color(0xFFF4F2EB)
    }
    val targetBorder = when {
        isDragging -> pinePrimary
        expandedState -> Color(0x2ED1433A)
        isDark -> Color.White.copy(alpha = 0.08f)
        else -> Color(0x1415241E)
    }
    val animatedBg by animateColorAsState(targetValue = targetBg, label = "card_bg")
    val animatedBorder by animateColorAsState(targetValue = targetBorder, label = "card_border")

    val inkPrimary = if (isDark) colors.label else Color(0xFF15241E)
    val inkMuted = if (isDark) colors.labelTertiary else Color(0xFF8A9690)
    val handleColor = if (isDark) colors.separator else Color(0x2415241E)
    val gripDotColor = if (isDragging) pinePrimary else if (isDark) colors.labelTertiary else Color(0x4715241E)
    val pillBg = if (isDark) colors.red.copy(alpha = 0.16f) else Color(0xFFFCECEB)
    val pillBorder = if (isDark) colors.red.copy(alpha = 0.30f) else Color(0x3DD1433A)
    val pillFg = if (isDark) colors.red else Color(0xFFD1433A)

    Box(
        modifier
            .zIndex(if (isDragging || animatedScale < 0.995f) 10f else 0f)
            .graphicsLayer {
                scaleX = animatedScale
                scaleY = animatedScale
                translationY = if (isDragging) dragTranslationY else 0f
                shadowElevation = if (isDragging) dragShadowPx else 0f
                shape = RoundedCornerShape(18.dp)
                clip = false
            }
            .fillMaxWidth()
            .height(72.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(animatedBg)
            .border(if (isDragging) 1.5.dp else 1.dp, animatedBorder, RoundedCornerShape(18.dp))
            .pointerInput(card.accountId, isAnyDragging) {
                if (isAnyDragging) return@pointerInput
                detectHorizontalDragGestures(
                    onHorizontalDrag = { change, dragAmount ->
                        if (dragAmount < 0f || progress.value > 0f) {
                            change.consume()
                            val next = (progress.value - dragAmount / maxDragPx).coerceIn(0f, 1f)
                            if (next > 0.02f) onDraggingOpen()
                            scope.launch { progress.snapTo(next) }
                        }
                    },
                    onDragEnd = {
                        val open = progress.value >= 0.38f
                        onOpenChanged(open)
                        scope.launch { progress.animateTo(if (open) 1f else 0f, snapSpring) }
                    },
                    onDragCancel = {
                        val open = progress.value >= 0.38f
                        onOpenChanged(open)
                        scope.launch { progress.animateTo(if (open) 1f else 0f, snapSpring) }
                    },
                )
            }
            .clickable(enabled = !isAnyDragging, role = Role.Button) {
                if (progress.value > 0.08f) {
                    onOpenChanged(false)
                    scope.launch { progress.animateTo(0f, snapSpring) }
                } else {
                    onClickCard()
                }
            },
    ) {
        // 内部主行：左侧 6 点抓手 + 卡名与尾号，右侧余额 + 3dp×18dp 极简拉手平滑淡出左移
        Row(
            Modifier.fillMaxSize().padding(start = 12.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Canvas(modifier = Modifier.width(10.dp).height(18.dp)) {
                val dotRadius = 1.3.dp.toPx()
                val colX = listOf(size.width * 0.28f, size.width * 0.72f)
                val rowY = listOf(size.height * 0.20f, size.height * 0.50f, size.height * 0.80f)
                for (y in rowY) {
                    for (x in colX) {
                        drawCircle(color = gripDotColor, radius = dotRadius, center = Offset(x, y))
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                BasicText(
                    text = card.name,
                    style = TypeTokens.footnote.style.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = inkPrimary,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                BasicText(
                    text = card.subtitle,
                    style = TypeTokens.caption2.style.copy(
                        fontSize = 11.5.sp,
                        color = inkMuted,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.graphicsLayer {
                    alpha = (1f - p * 1.45f).coerceIn(0f, 1f)
                    translationX = -p * balanceShiftPx
                },
            ) {
                BasicText(
                    text = card.balanceCents?.let { Money.formatYuan(it) } ?: "¥0.00",
                    style = TypeTokens.footnote.style.tabularNumbers().copy(
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (card.balanceCents != null && card.balanceCents < 0L) colors.red else inkPrimary,
                    ),
                    maxLines = 1,
                )
                Box(
                    Modifier.width(3.dp).height(18.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(handleColor),
                )
            }
        }

        // 右侧悬浮柔雾绯红删除胶囊
        if (p >= 0.08f) {
            val delInteraction = remember { MutableInteractionSource() }
            Box(
                Modifier.align(Alignment.CenterEnd)
                    .padding(end = 12.dp)
                    .sizeIn(minWidth = Dimens.touchTargetMin, minHeight = Dimens.touchTargetMin)
                    .graphicsLayer {
                        alpha = ((p - 0.08f) / 0.6f).coerceIn(0f, 1f)
                        translationX = (1f - p) * pillSlidePx
                        val scale = 0.88f + 0.12f * p
                        scaleX = scale
                        scaleY = scale
                    }
                    .semantics { contentDescription = "删除 ${card.name}" }
                    .clickable(
                        interactionSource = delInteraction,
                        indication = null,
                        enabled = p > 0.55f,
                        role = Role.Button,
                        onClick = onRequestDelete,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    Modifier.height(36.dp)
                        .pressScale(delInteraction)
                        .clip(RoundedCornerShape(999.dp))
                        .background(pillBg)
                        .border(1.dp, pillBorder, RoundedCornerShape(999.dp))
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    LedgerGlyph(GlyphKind.TRASH, pillFg, Modifier.size(14.dp))
                    BasicText(
                        text = "删除",
                        style = TypeTokens.footnote.style.copy(
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = pillFg,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddBankCardSheet(
    onDismiss: () -> Unit,
    onConfirm: (name: String, bankName: String, cardLast4: String, onError: (String) -> Unit) -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val isDark = QuietLedgerTheme.isDark
    val pinePrimary = if (isDark) colors.green else Color(0xFF194336)
    val pineSoft = if (isDark) colors.green.copy(alpha = 0.14f) else Color(0xFFE9F2EE)
    val embedBg = if (isDark) colors.fill else Color(0xFFF3F1EA)

    var nameDraft by remember { mutableStateOf("") }
    var bankDraft by remember { mutableStateOf("招商银行") }
    var last4Draft by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val quickBanks = listOf("招商银行", "中国银行", "平安银行", "工商银行", "建设银行", "农业银行", "交通银行")
    val canSubmit = bankDraft.trim().isNotEmpty() && last4Draft.length == 4

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = Dimens.radiusSheet, topEnd = Dimens.radiusSheet),
        containerColor = colors.bgSecondary, scrimColor = colors.scrim, tonalElevation = 0.dp, dragHandle = null,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = Dimens.sheetPaddingX, end = Dimens.sheetPaddingX, top = 8.dp, bottom = Dimens.sheetPaddingBottom),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.padding(top = 5.dp, bottom = 4.dp).width(36.dp).height(5.dp)
                .clip(RoundedCornerShape(3.dp)).background(colors.separator).align(Alignment.CenterHorizontally))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    QuietLedgerText("银行卡管理", token = TypeTokens.labelSmall, color = colors.labelSecondary, tabular = false)
                    QuietLedgerText("手动添加银行卡", token = TypeTokens.sheetTitle, color = colors.label, tabular = false)
                }
                QuietCloseHitArea(onClose = onDismiss, innerSize = 32.dp)
            }

            // 1. 卡片名称（选填）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                QuietLedgerText("卡片名称（选填）", token = TypeTokens.caption2.copy(weight = 650), color = colors.labelSecondary)
                Box(
                    Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                        .clip(RoundedCornerShape(12.dp)).background(embedBg)
                        .border(1.dp, colors.separatorSoft, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (nameDraft.isEmpty()) {
                        QuietLedgerText("留空默认按「银行[尾号]」命名", token = TypeTokens.subheadline, color = colors.labelTertiary, tabular = false)
                    }
                    BasicTextField(
                        value = nameDraft,
                        onValueChange = { nameDraft = it; errorMsg = null },
                        singleLine = true,
                        textStyle = TypeTokens.subheadline.style.copy(color = colors.label),
                        cursorBrush = SolidColor(pinePrimary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // 2. 所属银行 + 7 个常用银行快捷点选胶囊
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                QuietLedgerText("所属银行", token = TypeTokens.caption2.copy(weight = 650), color = colors.labelSecondary)
                Box(
                    Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                        .clip(RoundedCornerShape(12.dp)).background(embedBg)
                        .border(1.dp, colors.separatorSoft, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (bankDraft.isEmpty()) {
                        QuietLedgerText("例如 招商银行", token = TypeTokens.subheadline, color = colors.labelTertiary, tabular = false)
                    }
                    BasicTextField(
                        value = bankDraft,
                        onValueChange = { bankDraft = it; errorMsg = null },
                        singleLine = true,
                        textStyle = TypeTokens.subheadline.style.copy(color = colors.label),
                        cursorBrush = SolidColor(pinePrimary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                val bankRows = listOf(quickBanks.take(4), quickBanks.drop(4))
                bankRows.forEach { rowBanks ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        rowBanks.forEach { bank ->
                            val selected = bankDraft.trim() == bank
                            Box(
                                Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) pineSoft else embedBg)
                                    .border(1.dp, if (selected) pinePrimary else colors.separatorSoft, RoundedCornerShape(10.dp))
                                    .clickable(role = Role.RadioButton) { bankDraft = bank; errorMsg = null },
                                contentAlignment = Alignment.Center,
                            ) {
                                QuietLedgerText(
                                    bank,
                                    token = TypeTokens.caption2.copy(weight = if (selected) 650 else 500),
                                    color = if (selected) pinePrimary else colors.labelSecondary,
                                    tabular = false,
                                    maxLines = 1,
                                )
                            }
                        }
                        repeat(4 - rowBanks.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }

            // 3. 卡号后四位
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                QuietLedgerText("卡号后四位（尾号）", token = TypeTokens.caption2.copy(weight = 650), color = colors.labelSecondary)
                Box(
                    Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
                        .clip(RoundedCornerShape(12.dp)).background(embedBg)
                        .border(1.dp, colors.separatorSoft, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (last4Draft.isEmpty()) {
                        QuietLedgerText("例如 0000", token = TypeTokens.subheadline, color = colors.labelTertiary, tabular = false)
                    }
                    BasicTextField(
                        value = last4Draft,
                        onValueChange = { s ->
                            last4Draft = s.filter { it.isDigit() }.take(4)
                            errorMsg = null
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        textStyle = TypeTokens.subheadline.style.copy(color = colors.label).tabularNumbers(),
                        cursorBrush = SolidColor(pinePrimary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            errorMsg?.let { err ->
                QuietLedgerText(err, token = TypeTokens.caption2, color = colors.red, tabular = false)
            }

            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin)
                        .clip(RoundedCornerShape(Dimens.radiusCard)).background(embedBg)
                        .clickable(role = Role.Button, onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    QuietLedgerText("取消", token = TypeTokens.buttonLarge, color = colors.labelSecondary, tabular = false)
                }
                Box(
                    Modifier.weight(1.4f).heightIn(min = Dimens.touchTargetMin)
                        .clip(RoundedCornerShape(Dimens.radiusCard))
                        .background(pinePrimary.copy(alpha = if (canSubmit) 1f else 0.4f))
                        .clickable(enabled = canSubmit, role = Role.Button) {
                            onConfirm(nameDraft, bankDraft, last4Draft) { err -> errorMsg = err }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    QuietLedgerText("确认添加", token = TypeTokens.buttonLarge, color = Color.White, tabular = false)
                }
            }
        }
    }
}
