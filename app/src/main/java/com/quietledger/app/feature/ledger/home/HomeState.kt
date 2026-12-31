package com.quietledger.app.feature.ledger.home
import com.quietledger.app.feature.ledger.common.RefundFolding
import androidx.lifecycle.ViewModel; import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.budget.BudgetCalculator
import com.quietledger.app.core.engine.budget.BudgetPeriod; import com.quietledger.app.core.engine.budget.NetWorth
import com.quietledger.app.core.model.Account; import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType; import com.quietledger.app.core.model.BudgetConfig
import com.quietledger.app.core.model.LedgerZone; import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction; import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.accessibility.WalletSyncCoordinator
import com.quietledger.app.feature.capture.accessibility.WalletSyncTarget
import com.quietledger.app.feature.ledger.common.LiabilityWallet
import com.quietledger.app.feature.ledger.common.QuietToastController
import com.quietledger.app.feature.ledger.common.ToastTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant; import java.time.YearMonth; import java.time.ZoneId
import java.time.format.DateTimeFormatter; import java.util.Locale
/** 钱包卡：只放图标 + 名称 + 余额，不承载任何统计口径。 */
data class WalletCardModel(
    val accountId: Long, val name: String, val balanceCents: Long?,
    val typeName: String, val subtitle: String, val isCampus: Boolean,
    /** 负债卡（花呗）：标签改「待还」、数值用 red，`balanceCents` 仍存正数。 */
    val isLiability: Boolean = false,
    /** 「管理账户」弹层用：关闭的花呗也要列出来，才能被用户开启。 */
    val isEnabled: Boolean = true,
    /** 首页「银行卡汇总」聚合卡：当本地启用多张银行卡时，首页合为一张入口卡，点入弹窗看各卡尾号与筛选。 */
    val isBankSummary: Boolean = false,
    /** 非空时在卡片右上角显示「同步」入口并对应触发该端自动巡检。 */
    val syncTarget: WalletSyncTarget? = null,
    /** 是否为「存款基金」虚拟信封卡：仅该卡点击弹出双输入框，且不计入总净资产。 */
    val isSavingsFund: Boolean = false,
)
/** 今日流水行：符号只由 [TxType] 决定，已忽略行仍展示但置灰。 */
data class TodayRowModel(
    val txId: Long, val title: String, val subtitle: String, val amountCents: Long,
    val type: TxType, val categoryId: String, val isIgnored: Boolean,
    val fullyRefunded: Boolean = false, val partialRefundText: String? = null,
)
data class WeChatBalanceMismatchPrompt(
    val accountId: Long,
    val observedBalanceCents: Long,
    val recordedBalanceCents: Long?,
)

data class HomeUiState(
    val loading: Boolean = true, val dateLabel: String = "", val pendingCount: Int = 0,
    val quota: BudgetCalculator.Outcome = BudgetCalculator.Outcome.NotConfigured,
    val netWorthCents: Long = 0L, val connectedWallets: Int = 0,
    val wallets: List<WalletCardModel> = emptyList(), val todayRows: List<TodayRowModel> = emptyList(),
    /** 花呗负债卡：未启用时恒为 null，不进 2×2 网格（收进「管理账户」）。 */
    val liability: WalletCardModel? = null,
    /** 「管理账户」弹层数据源：含未启用的花呗，`isEnabled` 表达开关状态。 */
    val accounts: List<WalletCardModel> = emptyList(),
    /** 消费一次后清空的钱包同步提示。 */
    val syncHint: String? = null,
    /** 微信钱包余额与账本现有余额不一致时的核对提醒弹窗数据；null 表示无差异或未抓到。 */
    val wechatBalanceMismatchPrompt: WeChatBalanceMismatchPrompt? = null,
    /** 「记一笔」弹层的分类选项（id → 展示名），顺序与 `categories.sort_order` 一致。 */
    val categoryOptions: List<Pair<String, String>> = emptyList(),
    /** 已启用的银行卡明细列表（仅 0~1 张时为空或单项；多张时供首页汇总卡弹层按尾号展示/跳转）。 */
    val bankCards: List<WalletCardModel> = emptyList(),
    /** 「存款基金」历史结余已废弃，固定 0L（总额完全由手动流水管理）。 */
    val savingsSettledCents: Long = 0L,
    /** 「存款基金」当前手动管理总额。 */
    val savingsAdjustmentCents: Long = 0L,
    /** 「存款基金」手动流水记录列表（时间倒序）。 */
    val savingsFundRecords: List<SavingsFundRecord> = emptyList(),
    val savingsProblem: String? = null,
    /** 本月已从预算池扣除的支出金额（与 BudgetCalculator 的 spentBeforeTodayCents + spreadTodayCents 同口径）。 */
    val budgetPoolSpentCents: Long = 0L,
)
/** 首页纯映射：口径全部复用阶段 8 的日预算与净资产函数，此处不重算。 */
object HomePresenter {
    const val WALLET_LIMIT = 5
    const val SAVINGS_FUND_ID = -1L
    /** 原型 `#home-date` 与令牌示例均为「周日」（`EEE`），不用「星期日」。 */
    private val DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy年M月d日 · EEE", Locale.SIMPLIFIED_CHINESE)
    fun present(
        accounts: List<Account>, categoryNames: Map<String, String>, transactions: List<Transaction>,
        budget: BudgetConfig?, nowMillis: Long, zone: ZoneId = LedgerZone.current,
        savingsAdjustmentCents: Long = 0L,
        bankCardOrder: List<Long> = emptyList(),
        savingsRecords: List<SavingsFundRecord> = emptyList(),
    ): HomeUiState = present(
        accounts = accounts,
        categoryNames = categoryNames,
        transactions = transactions,
        budgets = listOfNotNull(budget),
        nowMillis = nowMillis,
        zone = zone,
        savingsAdjustmentCents = savingsAdjustmentCents,
        bankCardOrder = bankCardOrder,
        savingsRecords = savingsRecords,
    )

    fun present(
        accounts: List<Account>, categoryNames: Map<String, String>, transactions: List<Transaction>,
        budgets: List<BudgetConfig>, nowMillis: Long, zone: ZoneId = LedgerZone.current,
        savingsAdjustmentCents: Long = 0L,
        bankCardOrder: List<Long> = emptyList(),
        savingsRecords: List<SavingsFundRecord> = emptyList(),
        savingsProblem: String? = null,
    ): HomeUiState {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val currentMonth = YearMonth.from(today)
        val dayStart = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEnd = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val expenses = transactions.filter {
            it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED && !it.excludeFromBudget
        }
        // 预算口径与冻结原型 quota() 一致：只累计「当月且早于今日」的支出，上月不进今日可花。
        val monthStart = today.withDayOfMonth(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val before = expenses.filter { it.occurredAt in monthStart until dayStart }.sumOf { it.effectiveAmountCents }
        val inDay = expenses.filter { it.occurredAt in dayStart until dayEnd }.sumOf { it.effectiveAmountCents }
        val period = BudgetPeriod.of(currentMonth.toString(), today.dayOfMonth)
        val byId = accounts.associateBy { it.id }
        val enabledAssets = accounts.filter { it.isEnabled && it.kind == AccountKind.ASSET }.sortedBy { it.id }
        val rawBankCardModels = enabledAssets.filter { it.type == AccountType.BANK_CARD }.map {
            WalletCardModel(it.id, it.name, it.balanceCents, it.type.name, subtitleOf(it), isCampus = false)
        }
        val bankCardModels = BankCardOrderStore.sortCards(rawBankCardModels, bankCardOrder)
        val otherWalletModels = enabledAssets.filter { it.type != AccountType.BANK_CARD }.map {
            val target = when (it.type) {
                AccountType.WECHAT_BALANCE -> WalletSyncTarget.WECHAT
                AccountType.ALIPAY_BALANCE -> WalletSyncTarget.ALIPAY
                else -> null
            }
            val name = if (it.type == AccountType.CAMPUS_CARD && it.name == "智慧东大校园卡") "校园卡" else it.name
            WalletCardModel(it.id, name, it.balanceCents, it.type.name, subtitleOf(it),
                it.type == AccountType.CAMPUS_CARD, syncTarget = target)
        }
        val savingsSubtitle = if (savingsRecords.isNotEmpty()) {
            "纯手动管理 · 共 ${savingsRecords.size} 笔记录"
        } else {
            "手动转入转出管理"
        }
        val savingsCard = WalletCardModel(
            accountId = SAVINGS_FUND_ID,
            name = "存款基金",
            balanceCents = savingsAdjustmentCents.takeIf { savingsProblem == null },
            typeName = "SAVINGS_FUND",
            subtitle = if (savingsProblem == null) savingsSubtitle else "记录异常 · 点击恢复",
            isCampus = false,
            syncTarget = null,
            isSavingsFund = true,
        )
        val walletModels = buildList {
            if (bankCardModels.size > 1) {
                val sumBalance = if (bankCardModels.any { it.balanceCents != null }) {
                    bankCardModels.mapNotNull { it.balanceCents }.sum()
                } else {
                    null
                }
                add(
                    WalletCardModel(
                        accountId = bankCardModels.first().accountId,
                        name = "银行卡汇总",
                        balanceCents = sumBalance,
                        typeName = AccountType.BANK_CARD.name,
                        subtitle = bankSummarySubtitle(
                            bankCardModels.mapNotNull { card -> byId[card.accountId]?.bankName },
                            bankCardModels.size,
                        ),
                        isCampus = false,
                        isBankSummary = true,
                    ),
                )
            } else {
                addAll(bankCardModels)
            }
            addAll(otherWalletModels)
            add(savingsCard)
        }.take(WALLET_LIMIT)
        // 花呗负债卡只在用户主动启用后出现，作为网格第 6 张；未启用时留在「管理账户」。
        val liability = LiabilityWallet.visible(accounts).firstOrNull()
        val spreadToday = expenses.filter { it.monthlySpread && it.occurredAt in dayStart until dayEnd }
            .sumOf { it.effectiveAmountCents }
        return HomeUiState(
            loading = false,
            dateLabel = DATE_FORMAT.format(today),
            pendingCount = transactions.count { it.reviewStatus == ReviewStatus.PENDING },
            quota = BudgetCalculator.calculate(period, budgets, before, inDay, spreadToday),
            netWorthCents = NetWorth.compute(accounts).netCents,
            connectedWallets = enabledAssets.size,
            wallets = walletModels,
            liability = liability?.let {
                WalletCardModel(it.id, it.name, it.balanceCents, it.type.name,
                    LiabilityWallet.subtitle(it), false, isLiability = true, isEnabled = it.isEnabled)
            },
            accounts = accounts.filter {
                it.accountKey != com.quietledger.app.core.model.AccountKeys.EXTERNAL_TRANSFER
            }.sortedBy { it.id }.map {
                WalletCardModel(it.id, it.name, it.balanceCents, it.type.name, subtitleOf(it), false,
                    isLiability = it.kind == AccountKind.LIABILITY, isEnabled = it.isEnabled)
            },
            todayRows = RefundFolding.visible(transactions.filter { it.occurredAt in dayStart until dayEnd })
                .sortedByDescending { it.occurredAt }
                .map { rowOf(it, byId, categoryNames, RefundFolding.refundedByOrigin(transactions)) },
            // 分类选项透传给「记一笔」弹层：用它自己的顺序（调用方已按 sort_order 排好）。
            categoryOptions = categoryNames.entries.map { it.key to it.value },
            bankCards = bankCardModels,
            savingsSettledCents = 0L,
            savingsAdjustmentCents = savingsAdjustmentCents,
            savingsFundRecords = savingsRecords,
            savingsProblem = savingsProblem,
            budgetPoolSpentCents = before + spreadToday,
        )
    }
    /**
     * 「银行卡汇总」副标题：按卡片顺序列出真实开户行（去重），不再写死某一家银行。
     * 1 家 → `共 2 张 · 招商银行`；2 家 → `共 3 张 · 招商银行 / 建设银行`；3 家及以上 → `共 4 张 · 3 家银行`；
     * 全部未知开户行 → `共 2 张 · 储蓄卡`。
     */
    fun bankSummarySubtitle(bankNames: List<String>, cardCount: Int): String {
        val banks = bankNames.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val bankLabel = when {
            banks.isEmpty() -> "储蓄卡"
            banks.size <= 2 -> banks.joinToString(" / ")
            else -> "${banks.size} 家银行"
        }
        return "共 $cardCount 张 · $bankLabel"
    }

    /** 副标题示例取自冻结令牌：储蓄卡 · 尾号 4601 / 含零钱通 / 含余额宝。 */
    fun subtitleOf(account: Account): String = when (account.type) {
        AccountType.BANK_CARD -> listOfNotNull(account.bankName ?: "储蓄卡",
            account.cardLast4?.let { "尾号 $it" }).joinToString(" · ")
        AccountType.WECHAT_BALANCE -> "含零钱通"
        AccountType.ALIPAY_BALANCE -> "含余额宝"
        AccountType.CAMPUS_CARD -> "历史账户 · 手动维护"
        AccountType.ALIPAY_HUABEI -> LiabilityWallet.MANUAL_HINT
    }
    private fun accountWithLast4(account: Account?): String {
        if (account == null) return "未知账户"
        val last4 = account.cardLast4?.trim()?.takeIf { it.isNotEmpty() }
        return if (last4 != null && !account.name.contains(last4)) {
            "${account.name} · 尾号$last4"
        } else {
            account.name
        }
    }

    /** 副标题口径：分类 · 账户（退款行带退款标记，内部转账追加 → 目标账户，银行卡自动附带尾号）。 */
    private fun rowOf(
        tx: Transaction, byId: Map<Long, Account>, names: Map<String, String>, refundedByOrigin: Map<Long, Long>,
    ): TodayRowModel {
        val refundMark = RefundFolding.markOf(tx, refundedByOrigin)
        val category = names[tx.categoryId] ?: names["uncategorized"] ?: "待分类"
        val target = tx.targetAccountId?.let { accountWithLast4(byId[it]) }
        val refundTag = if (tx.isRefund) "退款" else null
        return TodayRowModel(
            txId = tx.id,
            title = tx.itemTitle.ifBlank { tx.merchantRaw }.ifBlank { tx.merchantNormalized }.ifBlank { category },
            subtitle = listOfNotNull(refundTag, category, accountWithLast4(byId[tx.accountId]), target?.let { "→ $it" })
                .joinToString(" · "),
            amountCents = tx.amountCents, type = tx.type, categoryId = tx.categoryId,
            isIgnored = tx.reviewStatus == ReviewStatus.IGNORED,
            fullyRefunded = refundMark?.fullyRefunded == true,
            partialRefundText = refundMark?.partialText,
        )
    }
}
/** 首页数据装配：全量独立钱包表 + 按月时间窗 Room Flow，UI 层不碰 SQL、无需手动 refresh。 */
class HomeViewModel(
    private val db: AppDatabase,
    private val zone: ZoneId = LedgerZone.current,
    private val appContext: android.content.Context? = null,
) : ViewModel() {
    private val selectedMonth = MutableStateFlow(YearMonth.now(zone))
    private val syncHintFlow = MutableStateFlow<String?>(null)
    private val wechatBalanceMismatchFlow = MutableStateFlow<WeChatBalanceMismatchPrompt?>(null)
    private val savingsSnapshotFlow: StateFlow<SavingsFundStore.Snapshot> =
        if (appContext != null) {
            kotlinx.coroutines.flow.flow {
                emit(SavingsFundStore.snapshot(appContext))
                SavingsFundStore.revision.collect {
                    emit(SavingsFundStore.snapshot(appContext))
                }
            }.flowOn(Dispatchers.IO)
                .stateIn(
                    scope = viewModelScope,
                    started = SharingStarted.WhileSubscribed(5_000),
                    initialValue = SavingsFundStore.Snapshot(0L, emptyList()),
                )
        } else {
            MutableStateFlow(SavingsFundStore.Snapshot(0L, emptyList()))
        }
    private val bankCardOrderFlow = MutableStateFlow(
        appContext?.let { BankCardOrderStore.loadOrder(it) } ?: emptyList(),
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private val txWindowFlow: Flow<List<TransactionEntity>> =
        combine(selectedMonth, db.ledgerExtrasDao().observeAllBudgetConfigs()) { month, budgets ->
            month to budgets
        }.flatMapLatest { (month, budgetEntities) ->
            val monthStart = month.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val monthEnd = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val earliestBudgetStart = budgetEntities.mapNotNull {
                runCatching { YearMonth.parse(it.monthKey).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli() }.getOrNull()
            }.minOrNull() ?: monthStart
            val fetchFrom = minOf(monthStart - LOOKBACK_MS, earliestBudgetStart)
            db.transactionDao().observeBetween(fetchFrom, monthEnd + LOOKAHEAD_MS)
        }

    val state: StateFlow<HomeUiState> = combine(
        // 流水变化也会触发旧账户可见性查询。列表相同时避免重复计算整页预算。
        db.accountDao().observeVisibleAccounts().distinctUntilChanged(),
        db.accountDao().observeCategories(),
        db.ledgerExtrasDao().observeAllBudgetConfigs(),
        txWindowFlow,
        combine(savingsSnapshotFlow, bankCardOrderFlow) { snap, order -> snap to order },
    ) { accountEntities, categoryEntities, budgetEntities, txEntities, (savingsSnap, cardOrder) ->
        HomePresenter.present(
            accounts = accountEntities.map(::toAccount),
            categoryNames = categoryEntities.associate { it.id to it.name },
            transactions = txEntities.map(::toTransaction),
            budgets = budgetEntities.map(::toBudget),
            nowMillis = System.currentTimeMillis(),
            zone = zone,
            savingsAdjustmentCents = savingsSnap.balanceCents,
            bankCardOrder = cardOrder,
            savingsRecords = savingsSnap.records,
                savingsProblem = savingsSnap.problem,
        )
    }.combine(syncHintFlow) { ui, hint ->
        ui.copy(syncHint = hint)
    }.combine(wechatBalanceMismatchFlow) { ui, mismatch ->
        ui.copy(wechatBalanceMismatchPrompt = mismatch)
    }.flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = HomeUiState(),
        )

    fun dismissWeChatBalanceMismatch() {
        wechatBalanceMismatchFlow.value = null
    }

    private suspend fun checkWeChatBalanceMismatch(observedBalanceCents: Long?) {
        if (observedBalanceCents == null) return
        val wechatAccount = withContext(Dispatchers.IO) {
            db.accountDao().findByAccountKey("WECHAT_BALANCE")
                ?: db.accountDao().getEnabled().firstOrNull { it.type == AccountType.WECHAT_BALANCE }
        }
        wechatBalanceMismatchFlow.value = evaluateWeChatBalanceMismatch(wechatAccount, observedBalanceCents)
    }

    fun clearSyncHint() { syncHintFlow.value = null }

    /** 持久化银行卡明细拖拽排序结果，并立即刷新首页汇总弹层顺序。 */
    fun reorderBankCards(orderedIds: List<Long>) {
        val distinct = orderedIds.distinct()
        bankCardOrderFlow.value = distinct
        appContext?.let { BankCardOrderStore.saveOrder(it, distinct) }
    }

    private val syncBusy = java.util.concurrent.atomic.AtomicBoolean(false)

    fun syncWallet(context: android.content.Context, target: WalletSyncTarget, deepSync: Boolean = false) {
        if (!syncBusy.compareAndSet(false, true)) {
            syncHintFlow.value = SYNC_RUNNING
            return
        }
        viewModelScope.launch {
            try {
                if (deepSync) {
                    QuietToastController.show(if (target == WalletSyncTarget.ALIPAY) "正在深度核对支付宝账单…" else "正在深度补账，将完整翻页检查漏单…")
                } else {
                    syncHintFlow.value = when (target) {
                        WalletSyncTarget.WECHAT -> "正在自动同步微信账单…"
                        else -> "正在同步${target.label}…"
                    }
                }
                val appCtx = context.applicationContext
                val result = withContext(Dispatchers.IO) {
                    WalletSyncCoordinator.syncSingle(appCtx, db, target, deepSync = deepSync)
                }
                if (result.target == WalletSyncTarget.WECHAT) {
                    checkWeChatBalanceMismatch(result.observedBalanceCents)
                }
                if (result.abortedByUserLeave) {
                    QuietToastController.showOrQueueForResume(
                        isForeground = QuietLedgerApp.isForeground,
                        message = result.summary,
                        tone = ToastTone.WARNING,
                    )
                } else {
                    // 微信单次同步由无障碍服务在核对前台后返回，避免回调迟到时第二次抢前台。
                    if (result.started && result.target != WalletSyncTarget.WECHAT) {
                        WalletSyncCoordinator.bringAppToForeground(appCtx)
                    }
                    syncHintFlow.value = result.summary
                    QuietToastController.show(result.summary)
                }
            } finally {
                syncBusy.set(false)
            }
        }
    }

    fun syncAll(context: android.content.Context) {
        if (!syncBusy.compareAndSet(false, true)) {
            syncHintFlow.value = SYNC_RUNNING
            return
        }
        viewModelScope.launch {
            try {
                val appCtx = context.applicationContext
                val results = withContext(Dispatchers.IO) {
                    val targets = WalletSyncCoordinator.enabledTargets(db.accountDao().getEnabled())
                    if (targets.isEmpty()) return@withContext emptyList<WalletSyncCoordinator.StepResult>()
                    WalletSyncCoordinator.syncAllSequential(
                        targets = targets,
                        onStepStart = { target, idx, total ->
                            syncHintFlow.value = "正在顺序同步 ($idx/$total)：${target.label}…"
                        },
                    ) { target ->
                        WalletSyncCoordinator.syncSingle(appCtx, db, target, timeoutMs = WalletSyncCoordinator.batchTimeout(target))
                    }
                }
                if (results.isEmpty()) {
                    syncHintFlow.value = WalletSyncCoordinator.NO_TARGETS
                    QuietToastController.show(WalletSyncCoordinator.NO_TARGETS)
                    return@launch
                }
                results.firstOrNull { it.target == WalletSyncTarget.WECHAT }?.let { wechatRes ->
                    checkWeChatBalanceMismatch(wechatRes.observedBalanceCents)
                }
                val summary = WalletSyncCoordinator.summarizeAll(results)
                val userLeft = results.any { it.abortedByUserLeave }
                if (userLeft) {
                    QuietToastController.showOrQueueForResume(
                        isForeground = QuietLedgerApp.isForeground,
                        message = summary,
                        tone = ToastTone.WARNING,
                    )
                } else {
                    WalletSyncCoordinator.bringAppToForeground(appCtx)
                    syncHintFlow.value = summary
                    QuietToastController.show(summary)
                }
            } finally {
                syncBusy.set(false)
            }
        }
    }

    /**
     * 写入月度预算配置（`budget_configs`）。
     * `monthKey` 由调用方按当前月算好传入（形如 `2026-11`），`upsertBudgetConfig` 是 Upsert，
     * 同月重复保存即覆盖，不产生重复行。
     */
    fun saveBudget(monthKey: String, limitCents: Long, reserveCents: Long, nowMillis: Long = System.currentTimeMillis()) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                db.ledgerExtrasDao().upsertBudgetConfig(
                    BudgetConfigEntity(
                        monthKey = monthKey, monthlyLimitCents = limitCents,
                        fixedReserveCents = reserveCents, updatedAt = nowMillis,
                    ),
                )
            }
            QuietLedgerApp.notifyLedgerChanged()
            syncHintFlow.value = "预算与存款设置已保存"
        }
    }

    /** 手动修改任意钱包当前余额（允许负数），Room Flow 自动重算银行卡汇总与右上角总净资产。 */
    fun updateWalletBalance(accountId: Long, balanceCents: Long, nowMillis: Long = System.currentTimeMillis()) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                db.accountDao().updateBalance(accountId, balanceCents, nowMillis)
            }
            QuietLedgerApp.notifyLedgerChanged()
            syncHintFlow.value = "余额已更新 ${com.quietledger.app.core.model.Money.formatYuan(balanceCents)}"
        }
    }

    /** 自主修改账户名称（如「平安银行[5012]」→「平安工资卡」），实时刷新首页列表与账单显示。 */
    fun renameAccount(
        accountId: Long,
        newName: String,
        nowMillis: Long = System.currentTimeMillis(),
        onDone: (String) -> Unit = {},
    ) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { renameAccountInTx(accountId, newName, nowMillis) }
            val trimmed = newName.trim()
            val msg = if (ok) "已重命名为「$trimmed」" else "卡片名称不能为空"
            syncHintFlow.value = msg
            onDone(msg)
        }
    }

    suspend fun renameAccountInTx(
        accountId: Long,
        newName: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return false
        db.accountDao().findById(accountId) ?: return false
        db.accountDao().updateName(accountId, trimmed, nowMillis)
        QuietLedgerApp.notifyLedgerChanged()
        return true
    }

    /** 手动添加银行卡（同银行同尾号防重，默认余额 ¥0.00 并纳入净资产）。 */
    fun addManualBankCard(
        name: String,
        bankName: String,
        cardLast4: String,
        nowMillis: Long = System.currentTimeMillis(),
        onDone: (String) -> Unit = {},
    ) {
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) { addManualBankCardInTx(name, bankName, cardLast4, nowMillis) }
            syncHintFlow.value = outcome.message
            onDone(outcome.message)
        }
    }

    data class AddBankCardOutcome(val accountId: Long? = null, val message: String) {
        val success: Boolean get() = accountId != null
    }

    suspend fun addManualBankCardInTx(
        name: String,
        bankName: String,
        cardLast4: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): AddBankCardOutcome {
        val cleanBank = bankName.trim()
        val cleanLast4 = cardLast4.trim()
        if (cleanBank.isEmpty()) return AddBankCardOutcome(message = "请输入所属银行")
        if (!Regex("^\\d{4}$").matches(cleanLast4)) return AddBankCardOutcome(message = "请输入 4 位纯数字尾号")
        val existing = db.accountDao().getAll()
        val duplicated = existing.any {
            it.type == AccountType.BANK_CARD && it.bankName?.trim() == cleanBank && it.cardLast4 == cleanLast4
        }
        if (duplicated) return AddBankCardOutcome(message = "该银行尾号已存在")

        val finalName = name.trim().ifEmpty { "${cleanBank}[${cleanLast4}]" }
        var key = "MANUAL_BANK_${cleanLast4}_${nowMillis}"
        var seq = 1
        while (existing.any { it.accountKey == key }) {
            key = "MANUAL_BANK_${cleanLast4}_${nowMillis}_${seq++}"
        }
        val id = db.accountDao().upsertAccount(
            AccountEntity(
                name = finalName,
                type = AccountType.BANK_CARD,
                kind = AccountKind.ASSET,
                accountKey = key,
                bankName = cleanBank,
                cardLast4 = cleanLast4,
                balanceCents = 0L,
                isIncludedInNetWorth = true,
                isEnabled = true,
                updatedAt = nowMillis,
            ),
        )
        QuietLedgerApp.notifyLedgerChanged()
        return AddBankCardOutcome(accountId = id, message = "已添加银行卡「$finalName」")
    }

    data class DeleteBankCardOutcome(val removed: Boolean, val physicalDeleted: Boolean, val message: String)

    /** 安全移除银行卡：无关联流水时物理删除；存在历史流水时软停用并移出净资产，避免外键 RESTRICT 崩溃。 */
    fun deleteBankCard(
        accountId: Long,
        nowMillis: Long = System.currentTimeMillis(),
        onDone: (String) -> Unit = {},
    ) {
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) { deleteBankCardInTx(accountId, nowMillis) }
            syncHintFlow.value = outcome.message
            onDone(outcome.message)
        }
    }

    suspend fun deleteBankCardInTx(
        accountId: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): DeleteBankCardOutcome {
        val outcome = db.withTransaction {
            val account = db.accountDao().findById(accountId)
                ?: return@withTransaction DeleteBankCardOutcome(false, false, "未找到该银行卡")
            val linkedCount = db.transactionDao().countByAccount(accountId)
            if (linkedCount == 0) {
                db.accountDao().deleteById(accountId)
                DeleteBankCardOutcome(removed = true, physicalDeleted = true, message = "已删除「${account.name}」")
            } else {
                db.accountDao().disableAndExclude(accountId, nowMillis)
                DeleteBankCardOutcome(
                    removed = true,
                    physicalDeleted = false,
                    message = "已移出「${account.name}」（历史流水已保留）",
                )
            }
        }
        if (outcome.removed) {
            QuietLedgerApp.notifyLedgerChanged()
        }
        return outcome
    }

    /** 存款基金：手动转入/转出（正数转入、负数转出）。 */
    fun adjustSavingsFundByDelta(
        context: android.content.Context,
        deltaCents: Long,
        note: String = "",
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                SavingsFundStore.applyTransfer(context, deltaCents, note, nowMillis)
            }
            result.problem?.let { syncHintFlow.value = it; return@launch }
            val action = if (deltaCents >= 0L) "已转入" else "已转出"
            syncHintFlow.value = "存款基金$action ${com.quietledger.app.core.model.Money.formatYuan(deltaCents)}"
        }
    }

    /** 存款基金：直接修改当前数字为目标值（支持负数）。 */
    fun setSavingsFundTotal(
        context: android.content.Context,
        targetTotalCents: Long,
        note: String = "",
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                SavingsFundStore.calibrateBalance(context, targetTotalCents, note, nowMillis)
            }
            result.problem?.let { syncHintFlow.value = it; return@launch }
            syncHintFlow.value = "存款基金已修改为 ${com.quietledger.app.core.model.Money.formatYuan(targetTotalCents)}"
        }
    }

    /** 存款基金：删除单条手动记录并重算当前余额。 */
    fun deleteSavingsFundRecord(context: android.content.Context, recordId: String) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                SavingsFundStore.deleteRecord(context, recordId)
            }
            result.problem?.let { syncHintFlow.value = it; return@launch }
            syncHintFlow.value = "已删除该条存款基金记录"
        }
    }

    /** 当前月的 `monthKey`（`YYYY-MM`），供预算弹层预填。 */
    fun currentMonthKey(nowMillis: Long = System.currentTimeMillis()): String =
        YearMonth.from(Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()).toString()

    /** 读取某月已存在的预算配置；没有则返回 null（弹层据此区分首次设置与编辑）。 */
    suspend fun budgetOf(monthKey: String): BudgetConfigEntity? = withContext(Dispatchers.IO) {
        db.ledgerExtrasDao().findBudgetConfig(monthKey)
    }

    /**
     * 手动记一笔（首页「＋ 记一笔」）。
     *
     * 落库交给 [ManualLedger]，它负责事务、指纹去重与原子扣余额；Room Flow 自动推送更新到首页。
     */
    fun recordManual(draft: com.quietledger.app.core.engine.manual.ManualEntry.Draft, onDone: (String) -> Unit) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { ManualLedger.record(db, draft) }
            val hint = when (result) {
                is ManualLedger.Result.Inserted ->
                    "已记一笔 ${com.quietledger.app.core.model.Money.formatSigned(draft.amountCents, draft.type)}"
                is ManualLedger.Result.Duplicated -> "这一笔已经记过了（同一时刻、同一金额、同一商户）"
                is ManualLedger.Result.Rejected -> ManualEntryForm.rejectionText(result.reason)
            }
            onDone(hint)
        }
    }

    /** 账户开关（花呗启用/停用）：写库后 Room Flow 自动推送到首页。 */
    fun setAccountEnabled(id: Long, enabled: Boolean) {
        viewModelScope.launch { applyAccountEnabled(id, enabled) }
    }
    /** [setAccountEnabled] 的落库本体。 */
    suspend fun applyAccountEnabled(id: Long, enabled: Boolean) {
        withContext(Dispatchers.IO) {
            db.accountDao().setEnabled(id, enabled)
        }
    }
    /** 供单测直接校验一次快照计算。 */
    suspend fun snapshot(nowMillis: Long = System.currentTimeMillis()): HomeUiState =
        withContext(Dispatchers.IO) { load(nowMillis) }
    private suspend fun load(nowMillis: Long): HomeUiState {
        val extras = db.ledgerExtrasDao()
        val allBudgets = extras.getAllBudgetConfigs().map(::toBudget)
        val earliestBudgetStart = allBudgets.mapNotNull {
            runCatching { YearMonth.parse(it.monthKey).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli() }.getOrNull()
        }.minOrNull() ?: (nowMillis - LOOKBACK_MS)
        val fetchFrom = minOf(nowMillis - LOOKBACK_MS, earliestBudgetStart)
        // 取全量账户：「管理账户」需要列出未启用的花呗；网格与净资产口径各自在纯函数里过滤 isEnabled。
        val accounts = db.accountDao().visibleAccounts().map(::toAccount)
        val txs = db.transactionDao().findBetween(fetchFrom, nowMillis + LOOKAHEAD_MS)
            .map(::toTransaction)
        val names = db.accountDao().getCategories().associate { it.id to it.name }
        val fund = appContext?.let { SavingsFundStore.snapshot(it) }
        return HomePresenter.present(accounts, names, txs, allBudgets, nowMillis, zone,
            fund?.balanceCents ?: 0L, savingsRecords = fund?.records.orEmpty(), savingsProblem = fund?.problem)
    }
    companion object {
        /** 只看近 40 天：今日与当月支出足够，避免整库读入内存。 */
        private const val LOOKBACK_MS = 40L * 24L * 60L * 60L * 1000L
        private const val LOOKAHEAD_MS = 24L * 60L * 60L * 1000L
        const val SYNC_RUNNING = "同步已在进行中"
        fun toAccount(e: AccountEntity): Account = Account(
            id = e.id, name = e.name, type = e.type, kind = e.kind, accountKey = e.accountKey,
            bankName = e.bankName, cardLast4 = e.cardLast4, balanceCents = e.balanceCents,
            isIncludedInNetWorth = e.isIncludedInNetWorth, isEnabled = e.isEnabled, updatedAt = e.updatedAt,
        )
        fun toTransaction(e: TransactionEntity): Transaction {
            // 脏数据防御：历史版本可能写入「TRANSFER 但 targetAccountId 为空」的行，降级 EXPENSE 防 init 校验崩溃。
            val safeType = if (e.type == TxType.TRANSFER && e.targetAccountId == null) TxType.EXPENSE else e.type
            return Transaction(
                id = e.id, type = safeType, amountCents = e.amountCents, effectiveAmountCents = e.effectiveAmountCents,
                accountId = e.accountId,
                targetAccountId = if (safeType == TxType.TRANSFER) e.targetAccountId else null,
                orderId = e.orderId,
                merchantRaw = e.merchantRaw, merchantNormalized = e.merchantNormalized, itemTitle = e.itemTitle,
                categoryId = e.categoryId, classifyTier = e.classifyTier, isFirstSeen = e.isFirstSeen,
                reviewStatus = e.reviewStatus, enrichmentState = e.enrichmentState, refundOfTxId = e.refundOfTxId,
                aaReceivableId = e.aaReceivableId, dedupHash = e.dedupHash, occurredAt = e.occurredAt,
                createdAt = e.createdAt, excludeFromBudget = e.excludeFromBudget, monthlySpread = e.monthlySpread,
                excludeFromStats = e.excludeFromStats,
                balanceApplied = e.balanceApplied,
            )
        }
        fun toBudget(e: BudgetConfigEntity): BudgetConfig = BudgetConfig(
            monthKey = e.monthKey, monthlyLimitCents = e.monthlyLimitCents,
            fixedReserveCents = e.fixedReserveCents, updatedAt = e.updatedAt,
        )

        /** 对比微信实抓余额与账本现有余额：不一致（含账本尚未初始化）时产出弹窗数据，相等则返回 null。 */
        fun evaluateWeChatBalanceMismatch(
            wechatAccount: AccountEntity?,
            observedBalanceCents: Long?,
        ): WeChatBalanceMismatchPrompt? {
            if (wechatAccount == null || observedBalanceCents == null) return null
            if (wechatAccount.balanceCents == observedBalanceCents) return null
            return WeChatBalanceMismatchPrompt(
                accountId = wechatAccount.id,
                observedBalanceCents = observedBalanceCents,
                recordedBalanceCents = wechatAccount.balanceCents,
            )
        }
    }
}
