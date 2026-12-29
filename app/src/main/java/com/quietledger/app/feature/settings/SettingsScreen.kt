package com.quietledger.app.feature.settings

import com.quietledger.app.feature.capture.IngestFailures
import android.content.Context; import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background; import androidx.compose.foundation.border; import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*; import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape; import androidx.compose.foundation.text.BasicText; import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog; import androidx.compose.material3.ExperimentalMaterial3Api; import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch; import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text; import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.*; import androidx.compose.ui.Alignment; import androidx.compose.ui.Modifier
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip; import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription; import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow; import androidx.compose.ui.unit.dp; import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel; import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.quietledger.app.core.backup.BackupRepository; import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase; import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.CategoryEntity; import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.model.ClassifyTier; import com.quietledger.app.core.model.ReviewStatus; import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.theme.*
import com.quietledger.app.feature.ledger.common.*
import kotlinx.coroutines.CancellationException; import kotlinx.coroutines.Dispatchers; import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow; import kotlinx.coroutines.flow.SharingStarted; import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow; import kotlinx.coroutines.flow.stateIn; import kotlinx.coroutines.launch; import kotlinx.coroutines.withContext
/** 令牌 `components.listGroup`：12dp 圆角卡、54dp 行高、0.5dp 分隔线、11sp 副标题、chevron 15dp。 */
object SettingsSpec {
    val ROW_HEIGHT = 54.dp; val ROW_GAP = 11.dp; val ROW_PADDING_X = 13.dp
    val ICON = 28.dp; val ICON_RADIUS = 8.dp; val GLYPH = 15.dp; val CHEVRON = 15.dp
    /** listGroup.title：16sp / 400；subtitle：11sp / 500 / labelTertiary。 */
    val TITLE = TypeTokens.buttonLarge.copy(sizeSp = 16, weight = 400, letterSpacingSp = -0.2f)
    val SUBTITLE = TypeTokens.caption2.copy(weight = 500, letterSpacingSp = 0f)
    val GROUP_TITLE = TypeTokens.labelSmall.copy(weight = 650, letterSpacingSp = 0.6f)
    val CHIP_RADIUS = 5.dp
}
/** 设置页可触发动作；UI 只把用户意图翻译为 SAF 请求。 */
enum class SettingsAction { BACKUP, RESTORE, AUTO_BACKUP, EXPORT_CSV, IMPORT_CSV, ABOUT, OPEN_CAPTURE, OPEN_MERCHANT_MEMORY, RELEASE_NOTES }
/** 一行设置项：图标 + 标题/11sp 副标题 + 尾部（chip 或 chevron）。 */
data class SettingsRow(
    val title: String, val subtitle: String, val glyph: GlyphKind, val tint: LedgerTint,
    val action: SettingsAction, val chip: String? = null,
)
/** 设置页一次性反馈：原型 `.toast` 只承载不需决策的信息。 */
data class SettingsUiState(
    val name: String = "Pebble", val subtitle: String = "本地账本 · 无联网权限",
    val badge: String = "隐私优先", val toast: String? = null,
    val autoBackup: com.quietledger.app.core.work.AutoBackupConfig = com.quietledger.app.core.work.AutoBackupConfig(),
    val autoBackupRunning: Boolean = false,
)
/** 「我的」页动作：SAF 选择 URI 由 Compose launcher 负责，这里只做真实读写与回放。 */
class SettingsViewModel(
    private val repo: BackupRepository,
    private val db: AppDatabase,
    private val appContext: Context? = null,
) : ViewModel() {
    private val _state = MutableStateFlow(
        SettingsUiState(
            autoBackup = appContext?.let { com.quietledger.app.core.work.AutoBackupStore.load(it) }
                ?: com.quietledger.app.core.work.AutoBackupConfig(),
        ),
    )
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()
    val merchantMemories: StateFlow<List<MerchantMemoryEntity>> = db.ledgerExtrasDao()
        .observeAllMerchantMemories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val categories: StateFlow<List<CategoryEntity>> = db.accountDao()
        .observeCategories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val accounts: StateFlow<List<AccountEntity>> = db.accountDao()
        .observeVisibleAccounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    fun backupJson(uri: Uri) = run("备份") { repo.exportTo(uri) }
    fun exportCsv(uri: Uri) = run("导出 CSV") { repo.exportCsvTo(uri) }
    fun restore(uri: Uri) = run("恢复") { repo.restoreFrom(uri) }
    suspend fun previewCsvImport(csvText: String): com.quietledger.app.core.backup.CsvImportPreview =
        withContext(Dispatchers.IO) {
            com.quietledger.app.core.backup.CsvBillImporter.preview(db, csvText)
        }
    fun importCsv(csvText: String, updateBalance: Boolean, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    com.quietledger.app.core.backup.CsvBillImporter.import(db, csvText, updateBalance)
                }
            }
            result.onSuccess { out ->
                _state.value = _state.value.copy(
                    toast = "增量导入完成：新增 ${out.insertedCount} 条，跳过重复 ${out.skippedDuplicateCount} 条" +
                        (if (out.invalidCount > 0) "，格式异常 ${out.invalidCount} 条" else "") +
                        (if (out.failedCount > 0) "，写入失败 ${out.failedCount} 条，详见我的" else ""),
                )
                onDone(true)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                _state.value = _state.value.copy(toast = "增量导入失败：${err.message ?: "未知错误"}")
                onDone(false)
            }
        }
    }
    fun showToast(message: String) { _state.value = _state.value.copy(toast = message) }
    fun dismissToast() { _state.value = _state.value.copy(toast = null) }

    init {
        if (appContext != null) {
            viewModelScope.launch {
                com.quietledger.app.core.work.AutoBackupStore.revision.collect {
                    _state.value = _state.value.copy(
                        autoBackup = com.quietledger.app.core.work.AutoBackupStore.load(appContext),
                    )
                }
            }
        }
    }

    fun onAutoBackupFolderPicked(treeUri: Uri) {
        val ctx = appContext ?: return
        val (uriString, folderName) = com.quietledger.app.core.work.AutoBackupRunner.persistTreePermission(ctx, treeUri)
        val now = System.currentTimeMillis()
        val updated = com.quietledger.app.core.work.AutoBackupStore.update(ctx) { prev ->
            val withDir = prev.copy(
                treeUri = uriString,
                folderName = folderName ?: prev.folderName,
                lastError = null,
            )
            val nextAt = if (withDir.enabled) {
                com.quietledger.app.core.work.AutoBackupPolicy.computeNextTriggerAt(
                    now,
                    withDir,
                    afterBackupSuccess = false,
                )
            } else {
                0L
            }
            withDir.copy(nextScheduledAt = nextAt)
        }
        if (updated.enabled) {
            com.quietledger.app.core.work.AutoBackupWorker.syncSchedule(ctx, nowMillis = now)
        }
        _state.value = _state.value.copy(
            autoBackup = updated,
            toast = "已选定自动备份目录：${updated.folderName ?: "已选目录"}",
        )
    }

    fun saveAutoBackupConfig(
        enabled: Boolean,
        interval: com.quietledger.app.core.work.AutoBackupInterval,
        customDays: Int,
        hour: Int,
        minute: Int,
        retentionCount: Int,
    ) {
        val ctx = appContext ?: return
        val now = System.currentTimeMillis()
        val updated = com.quietledger.app.core.work.AutoBackupStore.update(ctx) { prev ->
            val draft = prev.copy(
                enabled = enabled,
                interval = interval,
                customDays = customDays,
                hour = hour,
                minute = minute,
                retentionCount = retentionCount,
            ).sanitized()
            val nextAt = if (draft.enabled && !draft.treeUri.isNullOrBlank()) {
                com.quietledger.app.core.work.AutoBackupPolicy.computeNextTriggerAt(
                    now,
                    draft,
                    afterBackupSuccess = false,
                )
            } else {
                0L
            }
            draft.copy(nextScheduledAt = nextAt)
        }
        com.quietledger.app.core.work.AutoBackupWorker.syncSchedule(ctx, nowMillis = now)
        val toastText = if (updated.enabled) {
            "已开启自动备份 · ${updated.cadenceSummary()} %02d:%02d".format(updated.hour, updated.minute)
        } else {
            "已关闭自动备份"
        }
        _state.value = _state.value.copy(autoBackup = updated, toast = toastText)
    }

    fun runAutoBackupNow() {
        val ctx = appContext ?: return
        if (_state.value.autoBackupRunning) return
        _state.value = _state.value.copy(autoBackupRunning = true)
        viewModelScope.launch {
            val result = try {
                com.quietledger.app.core.work.AutoBackupRunner.runNow(ctx, db)
            } finally {
                _state.value = _state.value.copy(autoBackupRunning = false)
            }
            val latest = com.quietledger.app.core.work.AutoBackupStore.load(ctx)
            val toastText = when (result) {
                is com.quietledger.app.core.work.AutoBackupRunResult.Success -> "主账本已备份至 ${result.fileName}"
                is com.quietledger.app.core.work.AutoBackupRunResult.Failure -> "自动备份失败：${result.reason}"
                com.quietledger.app.core.work.AutoBackupRunResult.Skipped -> null
            }
            _state.value = _state.value.copy(autoBackup = latest, toast = toastText)
        }
    }

    fun checkAutoBackupOverdue() {
        val ctx = appContext ?: return
        if (!com.quietledger.app.core.work.AutoBackupPolicy.isOverdue(
                com.quietledger.app.core.work.AutoBackupStore.load(ctx),
                System.currentTimeMillis(),
            )
        ) {
            return
        }
        viewModelScope.launch {
            runCatching { com.quietledger.app.core.work.AutoBackupRunner.runIfOverdue(ctx, db) }
        }
    }

    fun updateMerchantMemoryCategory(memory: MerchantMemoryEntity, categoryId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            updateMerchantMemoryCategoryInTx(memory, categoryId)
            QuietLedgerApp.notifyLedgerChanged()
        }
    }
    suspend fun updateMerchantMemoryCategoryInTx(
        memory: MerchantMemoryEntity,
        categoryId: String,
        nowMillis: Long = System.currentTimeMillis(),
    ) = db.withTransaction {
        db.ledgerExtrasDao().upsertMerchantMemory(
            memory.copy(categoryId = categoryId, lastUsedAt = nowMillis),
        )
        val txType = TxType.entries.firstOrNull { it.name == memory.txType }
        if (memory.accountId == 0L || txType == null) {
            db.transactionDao().batchUpdateCategoryByLegacyFallback(
                merchantNormalized = memory.merchantNormalized,
                categoryId = categoryId,
                tier = ClassifyTier.TIER1_MEMORY,
                status = ReviewStatus.USER_CONFIRMED,
            )
        } else {
            db.transactionDao().batchUpdateCategoryByScope(
                merchantNormalized = memory.merchantNormalized,
                accountId = memory.accountId,
                txType = txType,
                categoryId = categoryId,
                tier = ClassifyTier.TIER1_MEMORY,
                status = ReviewStatus.USER_CONFIRMED,
            )
        }
    }
    fun updateMerchantMemoryAlias(memory: MerchantMemoryEntity, newAlias: String) {
        viewModelScope.launch(Dispatchers.IO) {
            updateMerchantMemoryAliasInTx(memory, newAlias)
            QuietLedgerApp.notifyLedgerChanged()
        }
    }
    suspend fun updateMerchantMemoryAliasInTx(
        memory: MerchantMemoryEntity,
        newAlias: String,
        nowMillis: Long = System.currentTimeMillis(),
    ) = db.withTransaction {
        val rawSample = memory.rawSample.ifBlank { memory.merchantNormalized }
        val trimmed = newAlias.trim()
        val cleanAlias = if (trimmed.isBlank() || trimmed == rawSample) "" else trimmed
        val batchTitle = if (cleanAlias.isNotBlank()) cleanAlias else rawSample
        db.ledgerExtrasDao().upsertMerchantMemory(
            memory.copy(
                displayAlias = cleanAlias,
                rawSample = rawSample,
                lastUsedAt = nowMillis,
            ),
        )
        val txType = TxType.entries.firstOrNull { it.name == memory.txType }
        if (memory.accountId == 0L || txType == null) {
            db.transactionDao().batchUpdateAliasByLegacyFallback(memory.merchantNormalized, batchTitle)
        } else {
            db.transactionDao().batchUpdateAliasByScope(
                merchantNormalized = memory.merchantNormalized,
                accountId = memory.accountId,
                txType = txType,
                alias = batchTitle,
            )
        }
    }
    fun deleteMerchantMemory(memory: MerchantMemoryEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            db.ledgerExtrasDao().deleteMerchantMemory(
                memory.merchantNormalized,
                memory.accountId,
                memory.txType,
            )
            QuietLedgerApp.notifyLedgerChanged()
        }
    }
    fun deleteMerchantMemories(memories: List<MerchantMemoryEntity>) {
        if (memories.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            db.withTransaction {
                db.ledgerExtrasDao().deleteMerchantMemoryEntities(memories)
            }
            QuietLedgerApp.notifyLedgerChanged()
        }
    }
    /** 结果如实回显：失败也写进 toast，不静默吞异常；`block()` 抛出的任何异常同样转成 Failed 文案。 */
    private fun run(label: String, block: suspend () -> RestoreResult) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try { block() }
                catch (c: CancellationException) { throw c } // 协程取消必须透传，不能伪装成业务失败
                catch (t: Throwable) { RestoreResult.Failed(t.message ?: "未知错误") }
            }
            when (result) {
                is RestoreResult.Failed -> _state.value = _state.value.copy(toast = "${label}失败：${result.reason}")
                is RestoreResult.Restored -> if (_state.value.toast == null) {
                    _state.value = _state.value.copy(toast = "${label}完成 · 共 ${result.rowCount} 行")
                }
            }
        }
    }
}/** 「我的」页：账户卡 + 分组卡（备份 / 恢复 / 导出 CSV / 演示回放 / 关于），全程零存储权限。 */
@Composable
fun SettingsContent(
    state: SettingsUiState, onAction: (SettingsAction) -> Unit, onDismissToast: () -> Unit,
    modifier: Modifier = Modifier,
    /** 打开「采集与权限」二级页。null 时该行不显示（保持既有测试与调用点可用）。 */
    onOpenCapturePermissions: (() -> Unit)? = null,
    /** 打开「商户记忆」二级页。null 时该行不显示。 */
    onOpenMerchantMemory: (() -> Unit)? = null,
    merchantMemoryCount: Int = 0,
    /** 打开「增量导入账单（CSV）」回调：传入 null 时不显示，传给真实 App 时打开导入面板。 */
    onOpenCsvImport: (() -> Unit)? = null,
    /** 打开「自动备份」配置弹窗：null 时隐藏入口（保持既有用例兼容）。 */
    onOpenAutoBackup: (() -> Unit)? = null,
) {
    val colors = QuietLedgerTheme.colors
    var showPrivacySheet by remember { mutableStateOf(false) }
    var showReleaseNotes by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val versionBadge = remember(context) { readAppVersionBadge(context) }
    val handleAction: (SettingsAction) -> Unit = { action ->
        when (action) {
            SettingsAction.ABOUT -> showPrivacySheet = true
            SettingsAction.RELEASE_NOTES -> showReleaseNotes = true
            else -> onAction(action)
        }
    }
    // 令牌 `components.toast.position = "底部 104dp，水平居中"`：toast 必须叠加在内容之上（原型 `.toast{position:absolute}`），
    // 放进滚动 Column 会随内容漂移、滚动后甚至移出视口。
    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Dimens.screenPaddingX,
            Dimens.pageHeadTop, Dimens.screenPaddingX, Dimens.screenPaddingBottom)) {
            QuietPageHead(eyebrow = "本地优先", title = "我的")
            ProfileCard(state)
            // 「采集」分组：采集入口的授权状态此前在 App 里完全看不到，
            // 而每次覆盖安装都会清空无障碍授权，用户装完新版打开 App 其实采集是断的却不自知。
            val captureRows = buildList {
                if (onOpenCapturePermissions != null) {
                    add(
                        SettingsRow(
                            "采集与权限",
                            "查看权限与服务状态",
                            GlyphKind.RADAR,
                            LedgerTint.BLUE,
                            SettingsAction.OPEN_CAPTURE,
                        ),
                    )
                }
            }
            if (captureRows.isNotEmpty()) {
                SettingsGroup("采集", captureRows) { action ->
                    when (action) {
                        SettingsAction.OPEN_CAPTURE -> onOpenCapturePermissions?.invoke()
                        else -> Unit
                    }
                }
            }
            IngestFailureHistory()
            EveningReminderToggleGroup()
            if (onOpenMerchantMemory != null) {
                SettingsGroup(
                    "智能分类",
                    listOf(
                        SettingsRow(
                            "商户记忆",
                            "别名映射、修改分类或清除误记记忆",
                            GlyphKind.TAG,
                            LedgerTint.PURPLE,
                            SettingsAction.OPEN_MERCHANT_MEMORY,
                            chip = "已学习 $merchantMemoryCount 条",
                        ),
                    ),
                ) { action ->
                    if (action == SettingsAction.OPEN_MERCHANT_MEMORY) onOpenMerchantMemory()
                }
            }
            SettingsGroup("账本与备份", buildList {
                add(SettingsRow("备份账本", "不含存款基金 · 存款请在账单页单独导出", GlyphKind.BACKUP_RESTORE, LedgerTint.BLUE, SettingsAction.BACKUP))
                add(SettingsRow("恢复账本", "事务内清空再写入，失败整体回滚", GlyphKind.BACKUP_RESTORE, LedgerTint.GREEN, SettingsAction.RESTORE))
                if (onOpenAutoBackup != null) {
                    val (autoSub, autoChip) = autoBackupRowSummary(state.autoBackup)
                    val autoTint = if (autoChip == "异常") LedgerTint.RED else LedgerTint.TEAL
                    add(SettingsRow("自动备份", autoSub, GlyphKind.BACKUP_RESTORE, autoTint, SettingsAction.AUTO_BACKUP, chip = autoChip))
                }
                add(SettingsRow("导出 CSV", "表头固定 · RFC 4180 转义", GlyphKind.CSV_TABLE, LedgerTint.TEAL, SettingsAction.EXPORT_CSV))
                if (onOpenCsvImport != null) {
                    add(SettingsRow("增量导入账单（CSV）", "支持 AI 整理标准 CSV · 不清空现有账本", GlyphKind.CSV_TABLE, LedgerTint.GREEN, SettingsAction.IMPORT_CSV))
                }
            }) { action ->
                when (action) {
                    SettingsAction.AUTO_BACKUP -> onOpenAutoBackup?.invoke()
                    SettingsAction.IMPORT_CSV -> onOpenCsvImport?.invoke()
                    else -> handleAction(action)
                }
            }
            SettingsGroup("关于", listOf(
                SettingsRow("更新说明", "查看历次新增功能、优化和修复", GlyphKind.GIFT, LedgerTint.GREEN, SettingsAction.RELEASE_NOTES),
                SettingsRow("隐私说明", "本地记账 · 无联网权限", GlyphKind.PRIVACY, LedgerTint.GRAY, SettingsAction.ABOUT, "本地"),
            ), handleAction)
            QuietLedgerText("所有数据保存在本机 Room 数据库\nJSON / CSV 备份仅写入你选择的目录",
                token = TypeTokens.labelSmall, color = colors.labelTertiary, tabular = false,
                modifier = Modifier.fillMaxWidth().padding(top = Dimens.sectionGapTop))
            versionBadge?.let { badge ->
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.fill)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    QuietLedgerText(
                        badge.formattedLabel(),
                        token = TypeTokens.caption2.copy(weight = 550),
                        color = colors.labelSecondary,
                        modifier = Modifier.tabularNumbers(),
                    )
                }
            }
        }
        // toast 与滚动 Column 平级（都是 Box 子项），不得挪进 Column。
        state.toast?.let { SettingsToast(it, onDismissToast) }
    }
    if (showPrivacySheet) {
        PrivacyAboutSheet(onDismiss = { showPrivacySheet = false })
    }
    if (showReleaseNotes) {
        ReleaseNotesSheet(startWithHistory = true) {
            showReleaseNotes = false
            versionBadge?.let { ReleaseNotesReminder.acknowledge(context, it) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PrivacyAboutSheet(onDismiss: () -> Unit) {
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
                start = Dimens.sheetPaddingX, end = Dimens.sheetPaddingX,
                top = 8.dp, bottom = Dimens.sheetPaddingBottom,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier.padding(top = 5.dp, bottom = 6.dp).width(36.dp).height(5.dp)
                    .clip(RoundedCornerShape(3.dp)).background(colors.separator)
                    .align(Alignment.CenterHorizontally),
            )
            QuietLedgerText("Pebble · 隐私说明", token = TypeTokens.sheetTitle, color = colors.label, tabular = false)
            QuietLedgerText(
                "账本与同步诊断记录保存在本机。同步诊断只记录流程、耗时和统计结果，不写入金额、交易时间、商户或账号。备份和导出文件由你选择保存位置，请妥善保管。\n\n" +
                    "通知使用权用于识别支付和银行卡动账通知。无障碍服务只用于微信、支付宝，可在同步时翻页并核对支付宝付款方式，不会打开银行应用。两项授权都可在系统设置中关闭。\n\n" +
                    "Pebble 没有联网或查看网络状态的权限。支付应用仍可能需要联网。选择云盘作为备份或导出位置时，文件可由对应的存储服务同步。",
                token = TypeTokens.footnote,
                color = colors.labelSecondary,
                tabular = false,
            )
            Box(
                Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(min = Dimens.touchTargetMin)
                    .clip(RoundedCornerShape(Dimens.radiusCard)).background(colors.fill)
                    .clickable(role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                QuietLedgerText("我知道了", token = TypeTokens.buttonLarge, color = colors.label, tabular = false)
            }
        }
    }
}
internal data class AppVersionBadge(
    val versionName: String,
    val versionCode: Long,
    val isUpgrade: Boolean = false,
) {
    fun formattedLabel(): String = "Pebble 静账  v$versionName ($versionCode)"
}

@Suppress("DEPRECATION")
internal fun readAppVersionBadge(context: Context): AppVersionBadge? = runCatching {
    val info = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
        context.packageManager.getPackageInfo(
            context.packageName,
            android.content.pm.PackageManager.PackageInfoFlags.of(0L),
        )
    } else {
        context.packageManager.getPackageInfo(context.packageName, 0)
    }
    val name = info.versionName?.trim()?.takeIf { it.isNotEmpty() } ?: return@runCatching null
    val code = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
        info.longVersionCode
    } else {
        info.versionCode.toLong()
    }
    AppVersionBadge(versionName = name, versionCode = code, isUpgrade = info.lastUpdateTime > info.firstInstallTime)
}.getOrNull()

/** 原型 `.profile`：52dp 蓝色圆角标记 + 名称 / 副标题 + 绿色 chip。 */
@Composable
private fun ProfileCard(state: SettingsUiState) {
    QuietLedgerCard(Modifier.fillMaxWidth().padding(bottom = Dimens.cardGap)) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(13.dp)) {
            Box(Modifier.size(52.dp).clip(RoundedCornerShape(15.dp))
                .background(QuietLedgerTheme.colors.green), contentAlignment = Alignment.Center) {
                LedgerGlyph(GlyphKind.PRIVACY, QuietLedgerTheme.colors.white, Modifier.size(28.dp))
            }
            Column(Modifier.weight(1f)) {
                QuietLedgerText(state.name, token = TypeTokens.netWorth.copy(weight = 700), maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                QuietLedgerText(state.subtitle, token = SettingsSpec.SUBTITLE,
                    color = QuietLedgerTheme.colors.labelSecondary, tabular = false, maxLines = 1,
                    modifier = Modifier.padding(top = 2.dp))
            }
            SettingsChip(state.badge, LedgerTint.GREEN)
        }
    }
}
@Composable
private fun EveningReminderToggleGroup() {
    val context = LocalContext.current
    val colors = QuietLedgerTheme.colors
    var enabled by remember { mutableStateOf(com.quietledger.app.core.work.EveningReviewReminderStore.isEnabled(context)) }
    var reminderTime by remember {
        mutableStateOf(com.quietledger.app.core.work.EveningReviewReminderStore.getReminderTime(context))
    }
    var showTimePicker by remember { mutableStateOf(false) }
    val timeLabel = "%02d:%02d".format(reminderTime.hour, reminderTime.minute)

    QuietLedgerText(
        "提醒",
        token = SettingsSpec.GROUP_TITLE,
        color = colors.labelSecondary,
        tabular = false,
        modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 8.dp),
    )
    QuietLedgerCard(Modifier.fillMaxWidth().padding(bottom = Dimens.cardGap)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = SettingsSpec.ROW_HEIGHT)
                .clickable(role = Role.Button) { showTimePicker = true }
                .padding(horizontal = SettingsSpec.ROW_PADDING_X, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SettingsSpec.ROW_GAP),
        ) {
            Box(
                Modifier.size(SettingsSpec.ICON).clip(RoundedCornerShape(SettingsSpec.ICON_RADIUS))
                    .background(tintOf(LedgerTint.GREEN)),
                contentAlignment = Alignment.Center,
            ) {
                LedgerGlyph(GlyphKind.CHECK, LedgerVisuals.foreground(LedgerTint.GREEN), Modifier.size(SettingsSpec.GLYPH))
            }
            Column(Modifier.weight(1f)) {
                QuietLedgerText("每晚核对提醒", token = SettingsSpec.TITLE, color = colors.label, tabular = false)
                QuietLedgerText(
                    "仅在有待核对账单时发送本地通知",
                    token = SettingsSpec.SUBTITLE,
                    color = colors.labelTertiary,
                    tabular = false,
                )
            }
            val isDark = QuietLedgerTheme.isDark
            val timePillFg = if (isDark) colors.green else Color(0xFF1E7E5E)
            val timePillBg = if (isDark) colors.green.copy(alpha = 0.14f) else Color(0xFFF5FAF7)
            val timePillBorder = timePillFg.copy(alpha = 0.45f)
            Row(
                Modifier.heightIn(min = 38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(timePillBg)
                    .border(1.5.dp, timePillBorder, RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button) { showTimePicker = true }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                BasicText(
                    text = timeLabel,
                    style = TypeTokens.buttonLarge.style.tabularNumbers().copy(
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = timePillFg,
                    ),
                    maxLines = 1,
                )
                LedgerGlyph(GlyphKind.EDIT, timePillFg, Modifier.size(13.dp))
            }
            Switch(
                checked = enabled,
                onCheckedChange = { next ->
                    enabled = next
                    com.quietledger.app.core.work.EveningReviewReminderStore.setEnabled(context, next)
                    com.quietledger.app.core.work.EveningReviewReminderWorker.syncSchedule(context)
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = colors.white,
                    checkedTrackColor = colors.green,
                ),
            )
        }
    }
    if (showTimePicker) {
        EveningReminderTimePickerDialog(
            initialHour = reminderTime.hour,
            initialMinute = reminderTime.minute,
            onConfirm = { hour, minute ->
                com.quietledger.app.core.work.EveningReviewReminderStore.setReminderTime(context, hour, minute)
                reminderTime = com.quietledger.app.core.work.EveningReviewReminderStore.getReminderTime(context)
                com.quietledger.app.core.work.EveningReviewReminderWorker.syncSchedule(context)
                showTimePicker = false
            },
            onDismiss = { showTimePicker = false },
        )
    }
}

@Composable
private fun EveningReminderTimePickerDialog(
    initialHour: Int,
    initialMinute: Int,
    onConfirm: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    var draftHour by remember(initialHour) { mutableIntStateOf(initialHour) }
    var draftMinute by remember(initialMinute) { mutableIntStateOf(initialMinute) }
    val presets = listOf(20 to 30, 21 to 0, 21 to 30, 22 to 0)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设置每晚提醒时间") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TimeNumberStepper(
                        label = "时",
                        value = draftHour,
                        onDecrement = { draftHour = (draftHour + 23) % 24 },
                        onIncrement = { draftHour = (draftHour + 1) % 24 },
                    )
                    QuietLedgerText(
                        ":",
                        token = TypeTokens.sheetTitle,
                        color = colors.label,
                        modifier = Modifier.padding(horizontal = 10.dp),
                    )
                    TimeNumberStepper(
                        label = "分",
                        value = draftMinute,
                        onDecrement = { draftMinute = (draftMinute + 55) % 60 },
                        onIncrement = { draftMinute = (draftMinute + 5) % 60 },
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    presets.forEach { (h, m) ->
                        val active = draftHour == h && draftMinute == m
                        Box(
                            Modifier.weight(1f).heightIn(min = 36.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) colors.green.copy(alpha = 0.14f) else colors.fill)
                                .border(
                                    1.dp,
                                    if (active) colors.green else colors.separatorSoft,
                                    RoundedCornerShape(8.dp),
                                )
                                .clickable(role = Role.Button) {
                                    draftHour = h
                                    draftMinute = m
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            QuietLedgerText(
                                "%02d:%02d".format(h, m),
                                token = TypeTokens.caption2.copy(weight = 600),
                                color = if (active) colors.green else colors.labelSecondary,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(draftHour, draftMinute) }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun TimeNumberStepper(
    label: String,
    value: Int,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            Modifier.size(width = 56.dp, height = 36.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(colors.fill)
                .clickable(role = Role.Button, onClick = onIncrement),
            contentAlignment = Alignment.Center,
        ) {
            QuietLedgerText("+", token = TypeTokens.buttonLarge, color = colors.label)
        }
        QuietLedgerText("%02d".format(value), token = TypeTokens.sheetTitle, color = colors.label)
        QuietLedgerText(label, token = TypeTokens.caption2, color = colors.labelTertiary, tabular = false)
        Box(
            Modifier.size(width = 56.dp, height = 36.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(colors.fill)
                .clickable(role = Role.Button, onClick = onDecrement),
            contentAlignment = Alignment.Center,
        ) {
            QuietLedgerText("-", token = TypeTokens.buttonLarge, color = colors.label)
        }
    }
}
/** 分组卡：标题 12sp/650 + 12dp 圆角卡 + 行间 0.5dp 分隔线（首行不画线）。 */
@Composable
private fun SettingsGroup(title: String, rows: List<SettingsRow>, onAction: (SettingsAction) -> Unit) {
    QuietLedgerText(title, token = SettingsSpec.GROUP_TITLE, color = QuietLedgerTheme.colors.labelSecondary,
        tabular = false, modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 8.dp))
    QuietLedgerCard(Modifier.fillMaxWidth().padding(bottom = Dimens.cardGap)) {
        Column(Modifier.fillMaxWidth()) {
            rows.forEachIndexed { index, row -> SettingsRowView(row, index > 0) { onAction(row.action) } }
        }
    }
}
@Composable
private fun SettingsRowView(row: SettingsRow, showSeparator: Boolean, onClick: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    Column(Modifier.fillMaxWidth()) {
        if (showSeparator) Box(Modifier.fillMaxWidth().height(Dimens.tabBarTopLine).background(colors.separatorSoft))
        Row(Modifier.fillMaxWidth().heightIn(min = SettingsSpec.ROW_HEIGHT)
            .semantics { contentDescription = row.title }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = SettingsSpec.ROW_PADDING_X, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SettingsSpec.ROW_GAP)) {
            Box(Modifier.size(SettingsSpec.ICON).clip(RoundedCornerShape(SettingsSpec.ICON_RADIUS))
                .background(tintOf(row.tint)), contentAlignment = Alignment.Center) {
                LedgerGlyph(row.glyph, LedgerVisuals.foreground(row.tint), Modifier.size(SettingsSpec.GLYPH))
            }
            Column(Modifier.weight(1f)) {
                QuietLedgerText(row.title, token = SettingsSpec.TITLE, color = colors.label, tabular = false,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                QuietLedgerText(row.subtitle, token = SettingsSpec.SUBTITLE, color = colors.labelTertiary,
                    tabular = false, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 1.dp))
            }
            // 令牌 `listGroup.trailing`：chevron 15dp / 状态 chip。
            if (row.chip != null) SettingsChip(row.chip, row.tint)
            else LedgerGlyph(GlyphKind.CHEVRON, colors.labelTertiary, Modifier.size(SettingsSpec.CHEVRON))
        }
    }
}
/** 令牌 `components.chip`：高 18、左右 6、圆角 5、11sp/650；语义由文字承载而非颜色。 */
@Composable
private fun SettingsChip(text: String, tint: LedgerTint) {
    Box(Modifier.height(18.dp).clip(RoundedCornerShape(SettingsSpec.CHIP_RADIUS))
        .background(tintOf(tint)).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
        QuietLedgerText(text, token = SettingsSpec.SUBTITLE.copy(weight = 650),
            color = LedgerVisuals.foreground(tint), tabular = false, maxLines = 1)
    }
}
@Composable private fun tintOf(tint: LedgerTint) = LedgerVisuals.foreground(tint).copy(alpha = 0.14f)
/** 令牌 `components.toast`：12dp 圆角、13sp 白字、2400ms 自动消失；底部 104dp 水平居中叠加在内容之上。 */
@Composable
private fun SettingsToast(message: String, onDismiss: () -> Unit) {
    val bg = if (QuietLedgerTheme.isDark) TOAST_BG_DARK else TOAST_BG_LIGHT
    LaunchedEffect(message) { delay(2_400L); onDismiss() }
    Box(Modifier.fillMaxSize().padding(bottom = TOAST_BOTTOM_INSET), contentAlignment = Alignment.BottomCenter) {
        // 令牌 `components.toast.maxWidth = "82%"`（原型 `.toast{max-width:82%}`）：外层限宽 82% 并居中，
        // 内层仍 wrap-content，短文案不会被迫拉满整行。
        Box(Modifier.fillMaxWidth(TOAST_MAX_WIDTH), contentAlignment = Alignment.Center) {
            // 原型 `.toast{pointer-events:none}`：纯反馈不可点，故不加 clickable/Role.Button（也无需 48dp 热区）。
            Box(Modifier.clip(RoundedCornerShape(Dimens.radiusCard)).background(bg)
                .padding(horizontal = 15.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
                QuietLedgerText(message, token = TypeTokens.footnote, color = Color.White, tabular = false)
            }
        }
    }
}
/** 令牌 `components.toast.maxWidth` 的 82%（原型 `.toast{max-width:82%}`）。 */
private const val TOAST_MAX_WIDTH = 0.82f
/** 令牌 `components.toast.position` 的底部内缩 104dp（原型 `.toast{bottom:104px}`）。 */
private val TOAST_BOTTOM_INSET = 104.dp
/** 令牌 `components.toast.bg` 的浅/深两套（`0xEF1C1C1E` / `0xFA3A3A3C`），与冻结令牌逐位一致。 */
private val TOAST_BG_LIGHT = Color(0xEF1C1C1E)
private val TOAST_BG_DARK = Color(0xFA3A3A3C)
/** SAF 宿主：备份/CSV 用 `ACTION_CREATE_DOCUMENT`、恢复用 `ACTION_OPEN_DOCUMENT`，零存储权限。 */
@Composable
fun rememberSettingsActions(viewModel: SettingsViewModel, rulesJson: String): (SettingsAction) -> Unit {
    val backup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(JSON_MIME)) {
        if (it != null) viewModel.backupJson(it)
    }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) viewModel.restore(it)
    }
    val csv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(CSV_MIME)) {
        if (it != null) viewModel.exportCsv(it)
    }
    return remember(viewModel, rulesJson) {
        { action -> when (action) {
            SettingsAction.BACKUP -> backup.launch(BACKUP_FILE_NAME)
            SettingsAction.RESTORE -> restore.launch(arrayOf(JSON_MIME, "text/plain"))
            SettingsAction.EXPORT_CSV -> csv.launch(CSV_FILE_NAME)
            SettingsAction.RELEASE_NOTES -> Unit
            SettingsAction.ABOUT -> viewModel.dismissToast()
            // 「采集与权限」/「商户分类记忆」/「自动备份」/「增量导入账单」由外部导航或弹层回调接管。
            SettingsAction.OPEN_CAPTURE, SettingsAction.OPEN_MERCHANT_MEMORY, SettingsAction.AUTO_BACKUP, SettingsAction.IMPORT_CSV -> Unit
        } }
    }
}
/** assets 里的分类规则；读不到给空串，由调用方如实报错而不是伪造规则。 */
suspend fun readRulesJson(context: Context): String = withContext(Dispatchers.IO) {
    runCatching { context.assets.open(RULES_ASSET).use { it.readBytes().toString(Charsets.UTF_8) } }.getOrDefault("")
}
const val JSON_MIME: String = "application/json"
const val CSV_MIME: String = "text/csv"
const val BACKUP_FILE_NAME: String = "quietledger-backup.json"
const val CSV_FILE_NAME: String = "quietledger-transactions.csv"
/** 与 `assets/rules/categories_v1.json` 一致；设置页只读不改。 */
const val RULES_ASSET: String = "rules/categories_v1.json"

@Composable
private fun IngestFailureHistory() {
    val items by IngestFailures.history.collectAsState()
    var show by remember { mutableStateOf(false) }
    if (items.isEmpty()) return
    val colors = QuietLedgerTheme.colors
    QuietLedgerCard(Modifier.fillMaxWidth().clickable { show = true }) {
        Column(Modifier.padding(16.dp)) {
            QuietLedgerText("入账失败 · ${items.size} 笔", token = TypeTokens.subheadline, color = colors.red)
            QuietLedgerText("成功的已保留，点击查看失败记录", token = TypeTokens.footnote, color = colors.labelSecondary)
        }
    }
    if (show) {
        val fmt = remember { java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(com.quietledger.app.core.model.LedgerZone.current) }
        AlertDialog(
            onDismissRequest = { show = false },
            title = { QuietLedgerText("入账失败记录", token = TypeTokens.sheetTitle) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    QuietLedgerText("请重新同步或导入原文件。核对后可移除提示，不会删除账单。", color = colors.labelSecondary)
                    items.forEach { item ->
                        key(item.id) {
                            Spacer(Modifier.height(16.dp))
                            QuietLedgerText("${item.source} · ${com.quietledger.app.core.model.Money.formatYuan(item.cents)}",
                                token = TypeTokens.subheadline)
                            QuietLedgerText("${fmt.format(java.time.Instant.ofEpochMilli(item.at))} · ${item.reason}",
                                token = TypeTokens.footnote, color = colors.labelSecondary)
                            TextButton(onClick = {
                                IngestFailures.dismiss(item.id)
                                if (items.size == 1) show = false
                            }) { QuietLedgerText("已核对，移除提示", color = colors.green) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { show = false }) { QuietLedgerText("关闭", color = colors.green) } },
        )
    }
}
