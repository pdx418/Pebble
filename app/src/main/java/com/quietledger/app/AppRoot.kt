package com.quietledger.app
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background; import androidx.compose.foundation.border; import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*; import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons; import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List; import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person; import androidx.compose.material3.AlertDialog; import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold; import androidx.compose.material3.Text; import androidx.compose.material3.TextButton
import androidx.compose.runtime.*; import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment; import androidx.compose.ui.Modifier; import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind; import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color; import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext; import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role; import androidx.compose.ui.text.TextStyle; import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp; import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.ui.theme.ColorTokens
import com.quietledger.app.core.ui.theme.Dimens; import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme; import com.quietledger.app.core.ui.theme.TABULAR_NUMBERS_FEATURE
import com.quietledger.app.core.ui.theme.TypeTokens; import com.quietledger.app.core.ui.theme.ThemeMode
import com.quietledger.app.feature.ledger.common.QuietToastController
import com.quietledger.app.feature.ledger.common.QuietToastHost
import com.quietledger.app.feature.ledger.common.pressScale
import com.quietledger.app.feature.inbox.InboxContent; import com.quietledger.app.feature.inbox.InboxViewModel
import com.quietledger.app.feature.ledger.home.HomeContent; import com.quietledger.app.feature.ledger.home.HomeViewModel
import com.quietledger.app.feature.ledger.ledger.LedgerContent; import com.quietledger.app.feature.ledger.ledger.LedgerDetailHost
import com.quietledger.app.feature.ledger.ledger.LedgerFilter
import com.quietledger.app.feature.ledger.ledger.LedgerSearchScreen
import com.quietledger.app.feature.ledger.ledger.LedgerSubTab
import com.quietledger.app.feature.ledger.ledger.merchantTabInsets
import com.quietledger.app.feature.ledger.ledger.LedgerViewModel
import com.quietledger.app.feature.settings.AutoBackupSheet
import com.quietledger.app.feature.settings.CapturePermissions
import com.quietledger.app.feature.settings.CapturePermissionsContent
import com.quietledger.app.feature.settings.CsvImportSheet
import com.quietledger.app.feature.settings.MerchantMemoryScreen
import com.quietledger.app.feature.settings.SettingsContent; import com.quietledger.app.feature.settings.SettingsViewModel
import com.quietledger.app.feature.settings.readRulesJson; import com.quietledger.app.feature.settings.rememberSettingsActions
/** 四个主 Tab，顺序与冻结原型 `components.tabBar.items` 一致。 */
enum class AppTab(val labelRes: Int, val icon: ImageVector) {
    HOME(R.string.tab_home, Icons.Filled.Home), LEDGER(R.string.tab_ledger, Icons.Filled.List),
    INBOX(R.string.tab_inbox, Icons.Filled.Notifications), ME(R.string.tab_me, Icons.Filled.Person),
}
/**
 * 应用外壳：Scaffold + 自绘 Tab 栏（94% 不透明底 + 0.5dp 顶线，绝不做实时模糊）。
 *
 * @param themeMode 当前外观档位，由 [MainActivity] 按 `ThemeModeStore` 初始化并透传下来。
 *   主题包裹必须留在 Activity 层（`QuietLedgerTheme` 要在 `Surface` 之外），
 *   所以在首页点选新档位后，通过 [onSelectThemeMode] 回到 Activity 改状态，整棵树随之重组变色。
 */
@Composable
fun AppRoot(
    themeMode: ThemeMode,
    onSelectThemeMode: (ThemeMode) -> Unit,
    pendingRoute: String? = null,
    onConsumedRoute: () -> Unit = {},
) {
    var current by rememberSaveable { mutableIntStateOf(AppTab.HOME.ordinal) }
    var openManualTrigger by remember { mutableIntStateOf(0) }
    val colors = QuietLedgerTheme.colors; val context = LocalContext.current
    val container = remember(context) { QuietLedgerApp.containerOf(context) }
    val viewModel: HomeViewModel = viewModel(factory = container.homeViewModelFactory)
    val state by viewModel.state.collectAsState()
    val inboxViewModel: InboxViewModel = viewModel(factory = container.inboxViewModelFactory)
    val inboxState by inboxViewModel.state.collectAsState()
    val ledgerViewModel: LedgerViewModel = viewModel(factory = container.ledgerViewModelFactory)
    val ledgerDetail by ledgerViewModel.detail.collectAsState()
    val settingsViewModel: SettingsViewModel = viewModel(factory = container.settingsViewModelFactory)
    val settingsState by settingsViewModel.state.collectAsState()
    val merchantMemories by settingsViewModel.merchantMemories.collectAsState()
    val categories by settingsViewModel.categories.collectAsState()
    val accounts by settingsViewModel.accounts.collectAsState()
    val rulesJson by produceState("") { value = readRulesJson(context) }
    val onSettingsAction = rememberSettingsActions(settingsViewModel, rulesJson)
    // 二级页面返回到进入前的 Tab。
    var showCapturePermissions by rememberSaveable { mutableStateOf(false) }
    var showMerchantMemory by rememberSaveable { mutableStateOf(false) }
    var showCsvImportSheet by rememberSaveable { mutableStateOf(false) }
    var showAutoBackupSheet by rememberSaveable { mutableStateOf(false) }
    var showLedgerSearch by rememberSaveable { mutableStateOf(false) }
    val pickAutoBackupFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) settingsViewModel.onAutoBackupFolderPicked(uri)
    }
    var ledgerSubTab by rememberSaveable { mutableStateOf(LedgerSubTab.DETAILS) }
    val openCapture: () -> Unit = {
        showMerchantMemory = false
        showCapturePermissions = true
    }
    val openMerchantMemory: () -> Unit = {
        showCapturePermissions = false
        showMerchantMemory = true
    }
    var captureWarning by remember { mutableStateOf(captureWarningText(context)) }
    var lastHomeBackAtMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(current) {
        if (current != AppTab.HOME.ordinal) {
            lastHomeBackAtMs = 0L
        }
    }
    // 系统返回键/手势：二级页 → 非首页主 Tab 回首页 → 首页 2 秒内连按两次退出 App。
    val noSecondaryOpen = !showCapturePermissions && !showMerchantMemory && !showLedgerSearch
    BackHandler(enabled = showCapturePermissions) { showCapturePermissions = false }
    BackHandler(enabled = showMerchantMemory && !showCapturePermissions) {
        showMerchantMemory = false
    }
    BackHandler(enabled = noSecondaryOpen && current != AppTab.HOME.ordinal) {
        ledgerSubTab = LedgerSubTab.DETAILS
        current = AppTab.HOME.ordinal
    }
    BackHandler(enabled = noSecondaryOpen && current == AppTab.HOME.ordinal) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        when (
            val action = resolveRootBackAction(
                showCapturePermissions = showCapturePermissions,
                showMerchantMemory = showMerchantMemory,
                currentTab = AppTab.entries[current],
                lastHomeBackAtMs = lastHomeBackAtMs,
                nowMs = nowMs,
            )
        ) {
            MainBackAction.ExitApp -> (context as? android.app.Activity)?.finish()
            is MainBackAction.PromptExitAgain -> {
                lastHomeBackAtMs = action.recordedAtMs
                QuietToastController.show("再按一次退出静账")
            }
            else -> Unit
        }
    }
    // 冷启动 20 秒宽限期结束后重测一次：避免刚进首页系统还在绑定时误弹，超时仍未连上则自动浮出提示。
    LaunchedEffect(Unit) {
        val waitMs = CapturePermissions.coldStartRemainingMs()
        if (waitMs > 0L) {
            kotlinx.coroutines.delay(waitMs + 150L)
            captureWarning = captureWarningText(context)
        }
    }
    // 账单页删除/修改流水的结果提示（成功要说清变化，失败要说清为什么）。
    var ledgerHint by remember { mutableStateOf<String?>(null) }
    // 桌面小组件和晚间提醒直达目标 Tab。
    LaunchedEffect(pendingRoute) {
        when (pendingRoute) {
            MainActivity.ROUTE_INBOX -> {
                showCapturePermissions = false
                showMerchantMemory = false
                showLedgerSearch = false
                current = AppTab.INBOX.ordinal
                onConsumedRoute()
            }
            MainActivity.ROUTE_LEDGER -> {
                showCapturePermissions = false
                showMerchantMemory = false
                showLedgerSearch = false
                ledgerSubTab = LedgerSubTab.DETAILS
                current = AppTab.LEDGER.ordinal
                onConsumedRoute()
            }
            MainActivity.ROUTE_MANUAL -> {
                showCapturePermissions = false
                showMerchantMemory = false
                showLedgerSearch = false
                ledgerSubTab = LedgerSubTab.DETAILS
                current = AppTab.LEDGER.ordinal
                openManualTrigger++
                onConsumedRoute()
            }
            MainActivity.ROUTE_HOME -> {
                showCapturePermissions = false
                showMerchantMemory = false
                showLedgerSearch = false
                current = AppTab.HOME.ordinal
                onConsumedRoute()
            }
            else -> if (pendingRoute != null) onConsumedRoute()
        }
    }
    // 回到前台时刷新账本与权限体检：保证通知/无障碍入账与设置改动立即反映在当前页。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, current) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                captureWarning = captureWarningText(context)
                QuietToastController.consumePendingOnResume()
                settingsViewModel.checkAutoBackupOverdue()
                if (AppTab.entries[current] == AppTab.INBOX) {
                    inboxViewModel.refresh()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    Box(Modifier.fillMaxSize()) {
        Scaffold(Modifier.fillMaxSize(), containerColor = colors.bgGrouped,
            bottomBar = {
                QuietLedgerTabBar(AppTab.entries[current], inboxState.pendingCount) { tab ->
                    showCapturePermissions = false
                    showMerchantMemory = false
                    showLedgerSearch = false
                    ledgerSubTab = nextLedgerSubTabForTabSelection(tab, ledgerSubTab)
                    current = tab.ordinal
                }
            },
        ) { inner ->
            Box(Modifier.fillMaxSize().padding(inner)) {
                if (showCapturePermissions) {
                    CapturePermissionsContent(onBack = {
                        showCapturePermissions = false
                        captureWarning = captureWarningText(context)
                    })
                } else if (showMerchantMemory) {
                    MerchantMemoryScreen(
                        memories = merchantMemories,
                        categories = categories,
                        onUpdateCategory = settingsViewModel::updateMerchantMemoryCategory,
                        onUpdateAlias = settingsViewModel::updateMerchantMemoryAlias,
                        onDelete = settingsViewModel::deleteMerchantMemory,
                        onDeleteBatch = settingsViewModel::deleteMerchantMemories,
                        onBack = { showMerchantMemory = false },
                        accounts = accounts,
                    )
                } else when (AppTab.entries[current]) {
                    AppTab.HOME -> HomeContent(state, { current = AppTab.INBOX.ordinal },
                        { ledgerSubTab = LedgerSubTab.DETAILS; current = AppTab.LEDGER.ordinal },
                        { current = AppTab.ME.ordinal },
                        themeMode = themeMode, onSelectThemeMode = onSelectThemeMode,
                        onOpenCapturePermissions = openCapture, captureWarning = captureWarning,
                        onOpenLedgerAccount = { accountId ->
                            ledgerViewModel.selectFilter(LedgerFilter.account(accountId).id)
                            ledgerSubTab = LedgerSubTab.DETAILS
                            current = AppTab.LEDGER.ordinal
                        },
                        onOpenSavingsInLedger = {
                            ledgerSubTab = LedgerSubTab.SAVINGS
                            current = AppTab.LEDGER.ordinal
                        })
                    AppTab.INBOX -> InboxContent(
                        inboxState,
                        onConfirm = { id ->
                            if (inboxState.cards.any { it.txId == id && it.reviewRefund }) {
                                ledgerSubTab = LedgerSubTab.DETAILS
                                current = AppTab.LEDGER.ordinal
                                ledgerViewModel.openTx(id, startInLinkRefund = true)
                            } else inboxViewModel.confirm(id)
                        },
                        onChangeCategory = inboxViewModel::setCategory,
                        onLinkAaRepayment = { txId, aaId ->
                            inboxViewModel.linkAaRepayment(txId, aaId) { ok, hint ->
                                if (!ok) ledgerHint = hint
                            }
                        },
                        onDelete = inboxViewModel::delete,
                        onAaRefund = { plan, keep ->
                            inboxViewModel.confirmAaRefund(plan, keep) { QuietToastController.show(it) }
                        },
                        onAlipayAccount = { hash, id ->
                            inboxViewModel.confirmAlipayAccount(hash, id) { QuietToastController.show(it) }
                        },
                        onIgnoreBankReview = { hash ->
                            inboxViewModel.ignoreBankReview(hash) { QuietToastController.show(it) }
                        },
                        loadRefunds = inboxViewModel::refundOptions,
                        onPickRefund = { hash, option ->
                            inboxViewModel.resolveDuplicate(hash, option.originId, option) { QuietToastController.show(it) }
                        },
                        onResolve = { hash, id ->
                            inboxViewModel.resolveDuplicate(hash, id) { QuietToastController.show(it) }
                        },
                    )
                    AppTab.LEDGER -> {
                        val ledgerState by ledgerViewModel.state.collectAsState()
                        LedgerContent(
                            ledgerState, ledgerViewModel::shiftMonthPrev, ledgerViewModel::shiftMonthNext,
                            ledgerViewModel::selectFilter, ledgerViewModel::openTx, { current = AppTab.ME.ordinal },
                            onOpenCapturePermissions = openCapture,
                            onDeleteTxs = { ids -> ledgerViewModel.removeTxs(ids) { hint -> ledgerHint = hint } },
                            onSelectMonth = ledgerViewModel::selectMonth,
                            modifier = merchantTabInsets(ledgerSubTab, inner),
                            selectedSubTab = ledgerSubTab,
                            merchantViewModel = ledgerViewModel,
                            onSelectSubTab = { ledgerSubTab = it },
                            onApplySavingsTransfer = { delta, note ->
                                ledgerViewModel.applySavingsTransfer(context, delta, note) { hint ->
                                    QuietToastController.show(hint)
                                }
                            },
                            onCalibrateSavingsBalance = { target ->
                                ledgerViewModel.calibrateSavingsBalance(context, target) { hint ->
                                    QuietToastController.show(hint)
                                }
                            },
                            onDeleteSavingsRecord = { recId ->
                                ledgerViewModel.deleteSavingsRecord(context, recId) { hint ->
                                    QuietToastController.show(hint)
                                }
                            },
                            onSelectExpenseRange = ledgerViewModel::setExpenseChartRange,
                            onResetExpenseRange = ledgerViewModel::resetExpenseChartRange,
                            onSelectSavingsRange = ledgerViewModel::setSavingsChartRange,
                            onResetSavingsRange = ledgerViewModel::resetSavingsChartRange,
                            manualAccounts = state.accounts,
                            manualCategories = state.categoryOptions,
                            onRecordManual = viewModel::recordManual,
                            openManualTrigger = openManualTrigger,
                            onConsumedManualTrigger = { openManualTrigger = 0 },
                            onOpenSearch = { showLedgerSearch = true },
                        )
                        // 删除/编辑流水：ViewModel 内部做事务，结果通过即时胶囊 HUD 回报。
                        LedgerDetailHost(
                            ledgerDetail, ledgerViewModel::openTx, ledgerViewModel::calibrateBalance, ledgerViewModel::closeDetail,
                            onDeleteTx = { txId -> ledgerViewModel.removeTx(txId) { hint -> ledgerHint = hint } },
                            onDeleteTxWithRefunds = { txId ->
                                ledgerViewModel.removeTxWithRefunds(txId) { hint -> ledgerHint = hint }
                            },
                            onDeleteRelatedRefund = { originTxId, refundTxId ->
                                ledgerViewModel.removeRelatedRefund(originTxId, refundTxId) { hint -> ledgerHint = hint }
                            },
                            onUpdateTx = { txId, catId, merchant, applyToFuture ->
                                ledgerViewModel.updateTx(txId, catId, merchant, applyToFuture) { hint -> ledgerHint = hint }
                            },
                            onConvertTransferToExpense = { txId ->
                                ledgerViewModel.convertTransferToExpense(txId) { hint -> ledgerHint = hint }
                            },
                            onConvertExpenseToTransfer = { txId, targetAccountId ->
                                ledgerViewModel.convertExpenseToTransfer(txId, targetAccountId) { hint -> ledgerHint = hint }
                            },
                            onSplitAa = { txId, headcount ->
                                ledgerViewModel.splitAaByHeadcount(txId, headcount) { hint -> ledgerHint = hint }
                            },
                            onMarkAaSettled = { txId ->
                                ledgerViewModel.markAaSettled(txId) { hint -> ledgerHint = hint }
                            },
                            onLinkAaRepayment = { txId, aaId ->
                                ledgerViewModel.linkAaRepayment(txId, aaId) { hint -> ledgerHint = hint }
                            },
                            onLinkRefund = { txId, option ->
                                ledgerViewModel.linkRefund(txId, option) { hint -> ledgerHint = hint }
                            },
                            onConfirmRefundAsOrdinaryIncome = { txId ->
                                ledgerViewModel.confirmRefundAsOrdinaryIncome(txId) { hint -> ledgerHint = hint }
                            },
                            onBudgetMode = { txId, mode, remember ->
                                ledgerViewModel.setBudgetMode(txId, mode, remember) { hint -> ledgerHint = hint }
                            },
                            onToggleExcludeFromStats = { txId ->
                                ledgerViewModel.toggleExcludeFromStats(txId) { hint -> ledgerHint = hint }
                            },
                        )
                    }
                    AppTab.ME -> {
                        SettingsContent(settingsState.copy(toast = null), onSettingsAction, settingsViewModel::dismissToast,
                            onOpenCapturePermissions = openCapture,
                            onOpenMerchantMemory = openMerchantMemory,
                            merchantMemoryCount = merchantMemories.size,
                            onOpenCsvImport = { showCsvImportSheet = true },
                            onOpenAutoBackup = { showAutoBackupSheet = true })
                        if (showCsvImportSheet) {
                            CsvImportSheet(
                                onPreview = settingsViewModel::previewCsvImport,
                                onConfirmImport = { csvText, updateBalance ->
                                    settingsViewModel.importCsv(csvText, updateBalance) {
                                        showCsvImportSheet = false
                                    }
                                },
                                onShowHint = settingsViewModel::showToast,
                                onDismiss = { showCsvImportSheet = false },
                            )
                        }
                        if (showAutoBackupSheet) {
                            AutoBackupSheet(
                                config = settingsState.autoBackup,
                                isRunning = settingsState.autoBackupRunning,
                                onPickFolder = { pickAutoBackupFolder.launch(null) },
                                onRunNow = settingsViewModel::runAutoBackupNow,
                                onSave = { enabled, interval, customDays, hour, minute, retentionCount ->
                                    settingsViewModel.saveAutoBackupConfig(
                                        enabled = enabled,
                                        interval = interval,
                                        customDays = customDays,
                                        hour = hour,
                                        minute = minute,
                                        retentionCount = retentionCount,
                                    )
                                    showAutoBackupSheet = false
                                },
                                onDismiss = { showAutoBackupSheet = false },
                            )
                        }
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = showLedgerSearch &&
                AppTab.entries[current] == AppTab.LEDGER &&
                !showCapturePermissions && !showMerchantMemory,
            enter = slideInHorizontally(
                initialOffsetX = { it / 4 },
                animationSpec = tween(260, easing = FastOutSlowInEasing),
            ) + fadeIn(tween(220)),
            exit = slideOutHorizontally(
                targetOffsetX = { it / 4 },
                animationSpec = tween(220, easing = FastOutSlowInEasing),
            ) + fadeOut(tween(180)),
        ) {
            LedgerSearchScreen(
                db = container.database,
                onDismiss = { showLedgerSearch = false },
                onOpenTx = { txId -> ledgerViewModel.openTx(txId) },
            )
        }
        QuietToastHost()
    }
    // 切 Tab 时刷新收件箱（首页与账单页已改由 Room Flow 自动推送，无需手动 refresh）。
    LaunchedEffect(current) {
        if (AppTab.entries[current] == AppTab.INBOX) {
            inboxViewModel.refresh()
        }
    }
    // 钱包同步结果使用应用内提示。
    LaunchedEffect(state.syncHint) {
        state.syncHint?.let {
            QuietToastController.show(it)
            viewModel.clearSyncHint()
        }
    }
    // 删除/编辑流水的结果提示，同样即时顶替消费。
    LaunchedEffect(ledgerHint) {
        ledgerHint?.let {
            QuietToastController.show(it)
            ledgerHint = null
        }
    }
    LaunchedEffect(settingsState.toast) {
        settingsState.toast?.let {
            QuietToastController.show(it)
            settingsViewModel.dismissToast()
        }
    }
    state.wechatBalanceMismatchPrompt?.let { prompt ->
        val observedText = Money.formatYuan(prompt.observedBalanceCents)
        val recordedText = prompt.recordedBalanceCents?.let(Money::formatYuan) ?: "尚未设置"
        val diffLine = prompt.recordedBalanceCents?.let { recorded ->
            val diff = prompt.observedBalanceCents - recorded
            when {
                diff > 0L -> "\n差额：微信比账本多 ${Money.formatYuan(diff)}"
                diff < 0L -> "\n差额：微信比账本少 ${Money.formatYuan(-diff)}"
                else -> ""
            }
        }.orEmpty()
        AlertDialog(
            onDismissRequest = viewModel::dismissWeChatBalanceMismatch,
            containerColor = if (QuietLedgerTheme.isDark) colors.bgSecondary else Color(0xFFF6F4EE),
            title = {
                QuietLedgerText("微信钱包余额不一致", token = TypeTokens.sheetTitle, color = colors.label, tabular = false)
            },
            text = {
                QuietLedgerText(
                    "微信实读钱包余额：$observedText\nPebble 账本当前余额：$recordedText$diffLine\n\n可能存在未同步的红包、零钱通收益或手动误差，是否将账本微信余额同步校准为 $observedText？",
                    token = TypeTokens.footnote,
                    color = colors.labelSecondary,
                    tabular = false,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.updateWalletBalance(prompt.accountId, prompt.observedBalanceCents)
                    viewModel.dismissWeChatBalanceMismatch()
                }) {
                    QuietLedgerText(
                        "校准为 $observedText",
                        token = TypeTokens.button,
                        color = if (QuietLedgerTheme.isDark) colors.green else Color(0xFF194336),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissWeChatBalanceMismatch) {
                    QuietLedgerText("暂不调整", token = TypeTokens.button, color = colors.labelSecondary)
                }
            },
        )
    }
}
/** 悬浮胶囊 Tab 栏：距底与左右各 12dp、圆角 24dp、1dp 细描边、选中态墨松绿弹簧滑块。 */
@Composable
private fun QuietLedgerTabBar(current: AppTab, pendingCount: Int, onSelect: (AppTab) -> Unit) {
    val colors = QuietLedgerTheme.colors
    val borderColor = if (QuietLedgerTheme.isDark) {
        Color.White.copy(alpha = ColorTokens.CARD_BORDER_ALPHA_DARK)
    } else {
        Color(ColorTokens.CARD_BORDER_LIGHT)
    }
    Box(
        Modifier.fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
            .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
    ) {
        BoxWithConstraints(
            Modifier.fillMaxWidth()
                .height(64.dp)
                .clip(Dimens.tabCapsuleShape)
                .background(colors.bgSecondary.copy(alpha = TAB_BAR_BG_ALPHA))
                .border(Dimens.cardBorderWidth, borderColor, Dimens.tabCapsuleShape)
                .padding(4.dp),
        ) {
            val tabWidth = maxWidth / AppTab.entries.size
            val indicatorOffset by animateDpAsState(
                targetValue = tabWidth * current.ordinal,
                animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
                label = "tab_capsule_indicator",
            )
            Box(
                Modifier.offset(x = indicatorOffset)
                    .width(tabWidth)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(18.dp))
                    .background(colors.green.copy(alpha = 0.11f)),
            )
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                AppTab.entries.forEach { tab ->
                    TabItem(tab, tab == current, if (tab == AppTab.INBOX) pendingCount else 0) { onSelect(tab) }
                }
            }
        }
    }
}
@Composable
private fun RowScope.TabItem(tab: AppTab, selected: Boolean, badgeCount: Int, onClick: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    val tint = if (selected) colors.green else colors.labelTertiary
    val interaction = remember { MutableInteractionSource() }
    Column(
        Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(18.dp))
            .pressScale(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Tab, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
    ) {
        Box {
            Icon(tab.icon, stringResource(tab.labelRes), tint = tint, modifier = Modifier.size(22.dp))
            if (badgeCount > 0) InboxBadge(badgeCount)
        }
        QuietLedgerText(stringResource(tab.labelRes), token = TypeTokens.caption2, color = tint, tabular = false)
    }
}
/**
 * 收件箱角标：紧凑微信 / iOS 风格微胶囊（高 15dp、最小宽 15dp、左右 4dp 内边距、9.5sp 粗体、`> 99` 显示 `99+`，
 * `#D64B45` 底色 + `1.5dp` 白色描边），紧凑贴合在铃铛图标右上角，count == 0 时隐藏。
 */
@Composable
private fun InboxBadge(count: Int) {
    if (count <= 0) return
    val text = if (count > 99) "99+" else count.toString()
    val badgeShape = CircleShape
    Box(
        Modifier
            .offset(x = 11.dp, y = (-4).dp)
            .height(15.dp)
            .widthIn(min = 15.dp)
            .clip(badgeShape)
            .background(Color(0xFFD64B45))
            .border(1.5.dp, Color.White, badgeShape)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = TextStyle(
                color = Color.White,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                lineHeight = 11.sp,
                fontFeatureSettings = TABULAR_NUMBERS_FEATURE,
            ),
            maxLines = 1,
        )
    }
}
private fun captureWarningText(context: android.content.Context): String? =
    CapturePermissions.warningText(context)

internal fun nextLedgerSubTabForTabSelection(
    targetTab: AppTab,
    currentSubTab: LedgerSubTab,
): LedgerSubTab = if (targetTab == AppTab.LEDGER) LedgerSubTab.DETAILS else currentSubTab

internal sealed interface MainBackAction {
    data object CloseCapturePermissions : MainBackAction
    data object CloseMerchantMemory : MainBackAction
    data object BackToHome : MainBackAction
    data class PromptExitAgain(val recordedAtMs: Long) : MainBackAction
    data object ExitApp : MainBackAction
}

internal const val BACK_EXIT_WINDOW_MS: Long = 2_000L

internal fun resolveRootBackAction(
    showCapturePermissions: Boolean,
    showMerchantMemory: Boolean,
    currentTab: AppTab,
    lastHomeBackAtMs: Long,
    nowMs: Long,
): MainBackAction = when {
    showCapturePermissions -> MainBackAction.CloseCapturePermissions
    showMerchantMemory -> MainBackAction.CloseMerchantMemory
    currentTab != AppTab.HOME -> MainBackAction.BackToHome
    lastHomeBackAtMs > 0L && (nowMs - lastHomeBackAtMs) in 0L..BACK_EXIT_WINDOW_MS -> MainBackAction.ExitApp
    else -> MainBackAction.PromptExitAgain(nowMs)
}
/** `components.tabBar.background`：94% 不透明底替代实时模糊。 */
private const val TAB_BAR_BG_ALPHA = 0.94f
/** 供测试断言：Tab 栏高度与热区下限取自令牌。 */
val TAB_BAR_MIN_HEIGHT = Dimens.tabBarHeight
val TAB_TOUCH_TARGET = Dimens.touchTargetMin
