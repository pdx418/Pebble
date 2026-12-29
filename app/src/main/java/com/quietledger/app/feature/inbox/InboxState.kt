package com.quietledger.app.feature.inbox
import androidx.lifecycle.ViewModel; import androidx.lifecycle.viewModelScope; import androidx.room.withTransaction
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.feature.capture.accessibility.CmbBillWriter
import com.quietledger.app.feature.capture.BankNotificationLedger
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement
import com.quietledger.app.feature.capture.accessibility.AlipayBillReview
import com.quietledger.app.feature.capture.CmbNotificationGuard
import com.quietledger.app.feature.capture.AccountRefundLedger
import com.quietledger.app.feature.ledger.ledger.RefundOption
import com.quietledger.app.feature.capture.WalletNotificationGuard
import com.quietledger.app.feature.capture.WeChatCmbMatcher
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.feature.capture.accessibility.SyncTrace
import com.quietledger.app.core.database.entity.*
import com.quietledger.app.core.engine.classify.MemoryWriter; import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.ledger.AaRules
import com.quietledger.app.core.engine.ledger.AccountRefundRules
import com.quietledger.app.core.engine.wechat.WeChatTransferRules
import com.quietledger.app.feature.ledger.ledger.LedgerReconciler
import com.quietledger.app.feature.ledger.ledger.TxRemovalLedger
import com.quietledger.app.core.model.*
import kotlinx.coroutines.Dispatchers; import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow; import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine; import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch; import kotlinx.coroutines.withContext
import java.time.Instant; import java.time.ZoneId; import java.time.format.DateTimeFormatter; import java.util.Locale
/** 收件箱卡片：三枚 11sp chip（待分类 / 建议分类 / 来源）+ 可选 AA 回款预选条 + 四按钮。 */
data class InboxCardModel(
    val txId: Long, val title: String, val meta: String, val amountCents: Long, val type: TxType,
    val categoryId: String, val categoryName: String, val categorySuggested: Boolean,
    val pendingLabel: String, val sourceLabel: String,
    val aaAlert: String? = null, val aaReceivableId: Long? = null, val isIgnored: Boolean = false,
    val reviewRefund: Boolean = false,
    val syncLabel: String? = null,
    val syncNote: String? = null,
    val aaRefund: AccountRefundLedger.AaRefundPlan? = null,
) {
    /** 主按钮：已忽略行可恢复；命中 AA 回款预选时是「核销回款」，但**必须用户点下去才写库**。 */
    val primaryLabel: String get() = when (isIgnored) {
        true -> "恢复"
        false -> when {
            reviewRefund -> "核对退款"
            aaReceivableId != null -> "核销回款"
            else -> "确认"
        }
    }
}
data class InboxCategory(val id: String, val name: String)
data class OpenAaOption(
    val aaId: Long,
    val originTxId: Long,
    val occurredLabel: String,
    val title: String,
    val totalPaidCents: Long,
    val repaidCents: Long,
    val remainingCents: Long,
    val headcount: Int,
)
data class DuplicateCard(
    val hash: String, val title: String, val meta: String, val amount: String,
    val matches: List<Pair<Long, String>>,
    val bankQuery: Boolean = false,
    val refund: Boolean = false,
    val refundCents: Long = 0L,
    val alipay: Boolean = false,
    val fundingAccounts: List<Pair<Long, String>> = emptyList(),
    val accountReview: Boolean = alipay,
    val wechatFunding: Boolean = false,
    val refundRequiresOrigin: Boolean = false,
)

data class InboxUiState(
    val loading: Boolean = true, val pendingCount: Int = 0, val cards: List<InboxCardModel> = emptyList(),
    val categories: List<InboxCategory> = emptyList(),
    val openAaPools: List<OpenAaOption> = emptyList(),
    val duplicates: List<DuplicateCard> = emptyList(),
) {
    val items: List<InboxCardModel> get() = cards
}
/** AA 拆分步进：令牌 `components.stepper.step = 500`（分），自付恒被钳在 `0..amountCents`。 */
object AaSplit {
    const val STEP_CENTS = 500L
    /** 原型 `openAa`：自带付取实付 40% 并就近取整到 500 分，最低一档、最高不超全额。 */
    fun initial(totalCents: Long): Long {
        if (totalCents <= 0L) return 0L
        val rounded = ((totalCents * 4L + 2500L) / 5000L) * STEP_CENTS
        return rounded.coerceAtLeast(STEP_CENTS).coerceAtMost(totalCents)
    }
    fun clamp(self: Long, total: Long): Long = self.coerceIn(0L, total.coerceAtLeast(0L))
    fun step(self: Long, delta: Long, total: Long): Long = clamp(self + delta, total)
    fun remaining(total: Long, self: Long): Long = (total - self).coerceAtLeast(0L)
    fun canDecrease(self: Long): Boolean = self > 0L
    fun canIncrease(self: Long, total: Long): Boolean = self < total
}
/**
 * 收件箱纯映射：只读快照 + 纯函数预选，**不写任何表**。
 * AA 回款预选复用阶段 13 的 [WeChatTransferRules.preselectAa]（金额完全相等 + 7 天内未结清）。
 */
object InboxPresenter {
    const val IGNORED_LIMIT = 5
    private val META = DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.SIMPLIFIED_CHINESE)
    private val ALERT_DATE = DateTimeFormatter.ofPattern("M月d日", Locale.SIMPLIFIED_CHINESE)
    /** 来源 chip：按补全状态取名，不暴露包名。 */
    private val SOURCES = mapOf(EnrichmentState.RAW to "通知原文", EnrichmentState.CONTEXT_LINKED to "信号补全",
        EnrichmentState.ENRICHED to "账单补全")
    data class Preselection(val id: Long? = null, val alert: String? = null)
    /** @param origins 非待核对（已确认）的原支出快照，只用于 AA 回款预选的 7 天关联，本身不渲染成卡片。 */
    fun present(
        accounts: List<Account>, categories: List<Category>, transactions: List<Transaction>,
        receivables: List<AaReceivable>, origins: Map<Long, Transaction> = emptyMap(),
        zone: ZoneId = LedgerZone.current,
    ): InboxUiState {
        val byId = accounts.associateBy { it.id }
        val byTx = origins + transactions.associateBy { it.id }
        val names = categories.associate { it.id to it.name }.toMutableMap().apply { putIfAbsent("uncategorized", "待分类") }
        val pending = transactions.filter { it.reviewStatus == ReviewStatus.PENDING }.sortedByDescending { it.occurredAt }
        val openPools = receivables.filter { it.status == AaStatus.OPEN }.map { pool ->
            val origin = byTx[pool.originTxId]
            val whenLabel = origin?.let { ALERT_DATE.format(Instant.ofEpochMilli(it.occurredAt).atZone(zone)) }.orEmpty()
            val title = origin?.let { it.itemTitle.ifBlank { it.merchantRaw }.ifBlank { it.merchantNormalized } }.orEmpty().ifBlank { "AA 垫付" }
            val receivableTotal = (pool.totalPaidCents - pool.selfShareCents).coerceAtLeast(0L)
            val repaid = (receivableTotal - pool.remainingCents).coerceAtLeast(0L)
            OpenAaOption(
                aaId = pool.id,
                originTxId = pool.originTxId,
                occurredLabel = whenLabel,
                title = title,
                totalPaidCents = pool.totalPaidCents,
                repaidCents = repaid,
                remainingCents = pool.remainingCents,
                headcount = pool.headcount,
            )
        }
        return InboxUiState(
            loading = false, pendingCount = pending.size,
            cards = pending.map { cardOf(it, byId, names, receivables, byTx, zone) },
            categories = categories.map { InboxCategory(it.id, it.name) },
            openAaPools = openPools,
        )
    }
    /** 多候选或区间命中只提示人工点「分类 → AA回款」核销，绝不自动绑定。 */
    fun preselection(
        tx: Transaction, receivables: List<AaReceivable>, byTx: Map<Long, Transaction>,
        zone: ZoneId = LedgerZone.current,
    ): Preselection {
        if (tx.type != TxType.INCOME || tx.refundOfTxId != null || tx.aaReceivableId != null ||
            AccountRefundRules.isExplicitRefund(tx.merchantRaw)
        ) return Preselection()
        // 预选和点击确认时都排除收款之后才发生的支出，避免另一笔同额 AA 抢走回款。
        val eligible = receivables.filter { pool ->
            val origin = byTx[pool.originTxId] ?: return@filter false
            origin.occurredAt <= tx.occurredAt && origin.reviewStatus != ReviewStatus.IGNORED
        }
        val hit = WeChatTransferRules.preselectAa(tx, eligible, byTx) as? WeChatTransferRules.AaPreselect.Preselected
        if (hit != null) {
            val candidates = hit.receivableIds.mapNotNull { id -> receivables.firstOrNull { it.id == id } }
            if (candidates.isNotEmpty()) {
                val amount = "¥" + Money.format(hit.amountCents)
                val only = candidates.singleOrNull()
                    ?: return Preselection(alert = "有 ${candidates.size} 笔待收回金额都是 $amount，请点分类选择「AA回款」核销。")
                val origin = byTx[only.originTxId]
                val whenLabel = origin?.let { ALERT_DATE.format(Instant.ofEpochMilli(it.occurredAt).atZone(zone)) }.orEmpty()
                val title = origin?.let { it.merchantRaw.ifBlank { it.itemTitle } }.orEmpty()
                return Preselection(only.id, "疑似 $whenLabel「$title」的 AA 回款（$amount），请点分类选择「AA回款」核销。")
            }
        }
        val rangeHits = eligible.filter { AaRules.matchesRepaymentRange(tx.amountCents, it) }
        if (rangeHits.isNotEmpty()) {
            val only = rangeHits.singleOrNull()
            if (only != null) {
                val origin = byTx[only.originTxId]
                val title = origin?.let { it.merchantRaw.ifBlank { it.itemTitle } }.orEmpty().ifBlank { "AA 垫付" }
                return Preselection(only.id, "疑似「$title」的 AA 回款，请点分类选择「AA回款」核销。")
            }
            return Preselection(alert = "疑似 AA 回款（命中 ${rangeHits.size} 笔未结清 AA），请点分类选择「AA回款」核销。")
        }
        return Preselection()
    }
    private fun cardOf(
        tx: Transaction, byId: Map<Long, Account>, names: Map<String, String>,
        receivables: List<AaReceivable>, byTx: Map<Long, Transaction>, zone: ZoneId,
    ): InboxCardModel {
        val preset = preselection(tx, receivables, byTx, zone)
        val reviewRefund = tx.type == TxType.INCOME && tx.refundOfTxId == null &&
            tx.aaReceivableId == null && AccountRefundRules.isExplicitRefund(tx.merchantRaw)
        return InboxCardModel(
            txId = tx.id,
            title = tx.itemTitle.ifBlank { tx.merchantRaw }.ifBlank { tx.merchantNormalized }.ifBlank { "未知商户" },
            meta = META.format(Instant.ofEpochMilli(tx.occurredAt).atZone(zone)) + " · " +
                (byId[tx.accountId]?.name ?: "未知账户"),
            amountCents = tx.amountCents, type = tx.type, categoryId = tx.categoryId,
            categoryName = names[tx.categoryId] ?: "待分类",
            categorySuggested = tx.categoryId == "uncategorized" || tx.classifyTier == ClassifyTier.TIER3_HEURISTIC,
            reviewRefund = reviewRefund,
            pendingLabel = if (reviewRefund) "待关联退款" else if (preset.id != null) "AA 回款" else "待分类",
            sourceLabel = SOURCES[tx.enrichmentState] ?: "通知原文",
            aaAlert = preset.alert, aaReceivableId = preset.id,
            isIgnored = tx.reviewStatus == ReviewStatus.IGNORED,
        )
    }
}
/** 收件箱动作装配：确认 / 改分类 / 拆 AA / 忽略，全部落库后重算快照。 */
class InboxViewModel(
    private val db: AppDatabase, private val zone: ZoneId = LedgerZone.current,
    private val merchantGroups: com.quietledger.app.feature.ledger.ledger.MerchantGroups =
        com.quietledger.app.feature.ledger.ledger.MerchantGroups(null),
) : ViewModel() {
    private val _state = MutableStateFlow(InboxUiState())
    val state: StateFlow<InboxUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                db.transactionDao().observeByReviewStatus(ReviewStatus.PENDING),
                db.accountDao().observeAccounts(),
                db.accountDao().observeCategories(),
                db.ledgerExtrasDao().observeAllAaReceivables(),
            db.transactionDao().observeReviews(),
        ) { pendingEntities, accountEntities, categoryEntities, aaEntities, reviews ->
            buildUiState(pendingEntities, accountEntities, categoryEntities, aaEntities, reviews)
            }.flowOn(Dispatchers.IO).collect { _state.value = it }
        }
    }

    fun refresh() { viewModelScope.launch { _state.value = withContext(Dispatchers.IO) { load() } } }
    fun confirm(txId: Long) = mutate {
        confirmInTx(txId)
        SyncTrace("manual").event("inbox_confirm", "tx" to txId)
    }
    fun ignoreBankReview(hash: String, onFailure: (String) -> Unit) {
        viewModelScope.launch {
            val saved = try {
                withContext(Dispatchers.IO) {
                    if (AccountRefundLedger.isRefundReview(hash)) AccountRefundLedger.dismissReview(db, hash)
                    else if (BankNotificationLedger.owns(hash)) BankNotificationLedger.ignore(db, hash)
                    else if (AlipayBillReview.owns(hash)) AlipayBillReview.ignore(db, hash)
                    else CmbBillWriter.ignoreBankReview(db, hash)
                }
            } catch (_: android.database.SQLException) {
                onFailure("写入失败，核对记录已保留")
                return@launch
            }
            SyncTrace("manual").event(if (AccountRefundLedger.isRefundReview(hash)) "ignore_refund" else "ignore_bank_review", "fingerprint" to hash.take(20), "saved" to saved)
            if (saved) QuietLedgerApp.notifyLedgerChanged() else onFailure("核对记录已变化")
            refresh()
        }
    }
    suspend fun refundOptions(hash: String): List<RefundOption> = withContext(Dispatchers.IO) {
        val review = db.transactionDao().review(hash)?.takeIf { !it.resolved && AccountRefundLedger.isRefundReview(hash) }
            ?: return@withContext emptyList()
        AccountRefundLedger.reviewOptions(db, review, merchantGroups.read())
    }

    fun resolveDuplicate(hash: String, mergeId: Long?, onFailure: (String) -> Unit) =
        resolveDuplicate(hash, mergeId, null, onFailure)

    fun resolveDuplicate(hash: String, mergeId: Long?, preview: RefundOption?, onFailure: (String) -> Unit) =
        saveReview(hash, mergeId, preview, null, onFailure)

    fun confirmAlipayAccount(hash: String, accountId: Long, onFailure: (String) -> Unit) =
        saveReview(hash, null, null, accountId, onFailure)

    private fun saveReview(hash: String, mergeId: Long?, preview: RefundOption?, accountId: Long?, onFailure: (String) -> Unit) {
        viewModelScope.launch {
            val saved = try {
                withContext(Dispatchers.IO) {
                    if (AlipayBillReview.owns(hash)) AlipayBillReview.resolve(db, hash, mergeId, accountId)
                    else if (BankNotificationLedger.owns(hash)) BankNotificationLedger.resolve(db, hash, mergeId, accountId)
                    else if (accountId != null) false
                    else if (AccountRefundLedger.isRefundReview(hash)) AccountRefundLedger.resolveReview(db, hash, mergeId, preview, merchantGroups.read())
                    else if (WalletNotificationGuard.owns(hash)) WalletNotificationGuard.resolve(db, hash, mergeId)
                    else CmbBillWriter.resolveDuplicate(db, hash, mergeId)
                }
            } catch (_: android.database.SQLException) {
                onFailure("写入失败，核对记录已保留")
                return@launch
            }
            SyncTrace("manual").event(if (AccountRefundLedger.isRefundReview(hash)) "refund_review" else "duplicate", "fingerprint" to hash.take(20), "mergeId" to mergeId, "saved" to saved)
            if (saved) QuietLedgerApp.notifyLedgerChanged() else onFailure("原账单或账户已变化，请重新核对")
            refresh()
        }
    }
    fun confirmAaRefund(plan: AccountRefundLedger.AaRefundPlan, keepOpen: Boolean, onFailure: (String) -> Unit) {
        viewModelScope.launch {
            val saved = try {
                withContext(Dispatchers.IO) {
                    db.withTransaction { AccountRefundLedger.confirmAaInTx(db, plan, keepOpen) }
                }
            } catch (_: android.database.SQLException) {
                onFailure("退款写入失败，核对记录已保留")
                return@launch
            }
            if (saved) QuietLedgerApp.notifyLedgerChanged() else onFailure("AA 金额已变化，请重新核对")
            refresh()
        }
    }
    fun delete(txId: Long) = mutate { TxRemovalLedger.remove(db, txId) }
    fun linkAaRepayment(txId: Long, aaId: Long, onDone: ((Boolean, String) -> Unit)? = null) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val linked = linkAaRepaymentInTx(txId, aaId)
                _state.value = load()
                linked
            }
            if (ok) {
                QuietLedgerApp.notifyLedgerChanged()
                onDone?.invoke(true, "已关联 AA 回款并重算待收")
            } else {
                onDone?.invoke(false, "该 AA 订单已结清或已删除，请重新选择")
            }
        }
    }

    /** 人工选择「AA回款」关联指定 AA 池：置 USER_CONFIRMED、不写入 merchant_memory，并全量重算新旧 AA 池。 */
    suspend fun linkAaRepaymentInTx(txId: Long, aaId: Long): Boolean = db.withTransaction {
        val tx = db.transactionDao().findById(txId) ?: return@withTransaction false
        if (tx.type != TxType.INCOME || tx.reviewStatus == ReviewStatus.IGNORED || tx.refundOfTxId != null) {
            return@withTransaction false
        }
        val oldAaId = tx.aaReceivableId
        val pool = db.ledgerExtrasDao().findAaReceivable(aaId)
        if (pool == null || (pool.status != AaStatus.OPEN && oldAaId != aaId)) {
            return@withTransaction false
        }
        db.transactionDao().confirmAaRepayment(txId, ReviewStatus.USER_CONFIRMED, aaId)
        LedgerReconciler.recalculateAaPoolInTx(db, aaId)
        if (oldAaId != null && oldAaId != aaId) {
            LedgerReconciler.recalculateAaPoolInTx(db, oldAaId)
        }
        true
    }

    /** 改分类：写 `merchant_memory` 后同商户下次直接 `TIER1_MEMORY`（SPEC §5 记忆反哺），保留已有别名与原摘要。 */
    fun setCategory(txId: Long, categoryId: String, nowMillis: Long = System.currentTimeMillis()) = mutate {
        setCategoryInTx(txId, categoryId, nowMillis)
        SyncTrace("manual").event("inbox_category", "tx" to txId)
    }

    internal suspend fun setCategoryInTx(txId: Long, categoryId: String, nowMillis: Long = System.currentTimeMillis()) {
        db.withTransaction {
            val tx = db.transactionDao().findById(txId) ?: return@withTransaction
            val merchant = tx.merchantRaw.ifBlank { tx.itemTitle }
            val normKey = tx.merchantNormalized.ifBlank { MerchantNormalizer.normalize(merchant) }
            val isEligibleRefund = com.quietledger.app.feature.ledger.ledger.ReceivedRefund.eligible(tx)
            db.transactionDao().updateClassification(
                id = txId,
                categoryId = categoryId,
                tier = ClassifyTier.TIER1_MEMORY,
                status = ReviewStatus.USER_CONFIRMED,
                isFirstSeen = false,
            )
            if (isEligibleRefund) {
                // 待关联退款通过改分类直接入账时同步清除 excludeFromStats，且避免把退款商户写进商户记忆。
                if (tx.excludeFromStats) {
                    db.transactionDao().updateExcludeFromStats(txId, false)
                }
            } else {
                runCatching {
                    com.quietledger.app.feature.capture.LedgerCaptureBridge.upsertMemoryWithAlias(
                        db = db,
                        rawMerchant = merchant,
                        categoryId = categoryId,
                        nowMillis = nowMillis,
                        normalizedKey = normKey,
                        accountId = tx.accountId,
                        txType = tx.type.name,
                    )
                }
            }
        }
    }
    /** 拆 AA：原交易 `amountCents` 不变、净额降为自付额；二次拆分原地更新 `aa_receivables` 保留已回款（SPEC §4.2）。 */
    fun splitAa(txId: Long, selfShareCents: Long, nowMillis: Long = System.currentTimeMillis()) = mutate {
        db.withTransaction {
            val row = db.transactionDao().findById(txId) ?: return@withTransaction
            val domain = row.toDomain()
            val existingAaId = row.aaReceivableId
            val alreadyRepaid = if (existingAaId != null) db.transactionDao().sumAaRepaid(existingAaId) else 0L
            val outcome = AaRules.split(
                tx = domain,
                selfShareCents = AaSplit.clamp(selfShareCents, domain.amountCents),
                alreadyRepaidCents = alreadyRepaid,
            )
            if (outcome !is AaRules.SplitOutcome.Split) return@withTransaction
            val aaId = if (existingAaId != null) {
                db.ledgerExtrasDao().updateAaReceivable(
                    id = existingAaId,
                    totalPaidCents = outcome.receivable.totalPaidCents,
                    selfShareCents = outcome.receivable.selfShareCents,
                    remainingCents = outcome.receivable.remainingCents,
                    headcount = outcome.receivable.headcount,
                    status = outcome.receivable.status,
                )
                existingAaId
            } else {
                db.ledgerExtrasDao().insertAaReceivable(
                    AaReceivableEntity(
                        originTxId = txId,
                        totalPaidCents = outcome.receivable.totalPaidCents,
                        selfShareCents = outcome.receivable.selfShareCents,
                        remainingCents = outcome.receivable.remainingCents,
                        status = outcome.receivable.status,
                        createdAt = nowMillis,
                    ),
                )
            }
            db.transactionDao().applyAaSplit(
                id = txId,
                effectiveCents = outcome.tx.effectiveAmountCents,
                aaId = aaId,
                status = ReviewStatus.USER_CONFIRMED,
            )
            LedgerReconciler.recalculateOriginEffectiveInTx(db, txId)
            LedgerReconciler.revisitAaTransfersInTx(db, outcome.receivable, row.occurredAt, nowMillis)
        }
    }
    /** 确认 = 置 `USER_CONFIRMED`；若命中唯一 AA 回款预选，同一事务内绑定并递减待收回。 */
    internal suspend fun confirmInTx(txId: Long) {
        db.withTransaction {
            val row = db.transactionDao().findById(txId) ?: return@withTransaction
            if (row.reviewStatus != ReviewStatus.PENDING) return@withTransaction
            if (row.syncKind == "AA_REFUND") {
                val plan = AccountRefundLedger.aaPlan(db, row) ?: return@withTransaction
                if (plan.cancel) AccountRefundLedger.confirmAaInTx(db, plan, keepOpen = false)
                return@withTransaction
            }
            val pools = openReceivables()
            val origins = db.transactionDao().findByIds(pools.map { it.originTxId }).associate { it.id to it.toDomain() }
            val hit = InboxPresenter.preselection(row.toDomain(), pools, origins, zone).id
            if (hit == null) {
                db.transactionDao().updateReviewStatus(txId, ReviewStatus.USER_CONFIRMED)
            } else {
                db.transactionDao().confirmAaRepayment(txId, ReviewStatus.USER_CONFIRMED, hit)
                LedgerReconciler.recalculateAaPoolInTx(db, hit)
            }
        }
    }
    private fun mutate(block: suspend () -> Unit) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { block(); _state.value = load() }
            QuietLedgerApp.notifyLedgerChanged()
        }
    }
    private suspend fun load(): InboxUiState {
        val accounts = db.accountDao().getAll()
        val categories = db.accountDao().getCategories()
        val pending = db.transactionDao().findByReviewStatus(ReviewStatus.PENDING)
        val receivables = db.ledgerExtrasDao().findAaByStatus(AaStatus.OPEN)
        return buildUiState(pending, accounts, categories, receivables, db.transactionDao().reviews())
    }

    private suspend fun buildUiState(
        pendingEntities: List<TransactionEntity>,
        accountEntities: List<AccountEntity>,
        categoryEntities: List<CategoryEntity>,
        aaEntities: List<AaReceivableEntity>,
        reviews: List<SyncReviewEntity>,
    ): InboxUiState {
        val accounts = accountEntities.map { it.toAccount() }
        val categories = categoryEntities.map { Category(it.id, it.name, it.icon, it.sortOrder, it.isBuiltIn) }
        val pending = pendingEntities.map { it.toDomain() }
        val receivables = aaEntities
            .filter { it.status == AaStatus.OPEN }
            .map {
                AaReceivable(it.id, it.originTxId, it.totalPaidCents, it.selfShareCents, it.remainingCents, it.headcount, it.note, it.status, it.createdAt)
            }
        // AA 回款预选要能查到「已确认」的原支出，但它本身不进卡片列表。
        val origins = receivables.mapNotNull { db.transactionDao().findById(it.originTxId)?.toDomain() }
            .associateBy { it.id }
        val base = InboxPresenter.present(accounts, categories, pending, receivables, origins, zone)
        val byId = pendingEntities.associateBy { it.id }
        val cards = base.cards.map { card ->
            val entity = byId.getValue(card.txId)
            AccountRefundLedger.aaPlan(db, entity)?.let { plan ->
                val summary = buildString {
                    append("实付 ${Money.formatYuan(plan.paid)} · 含本笔共退款 ${Money.formatYuan(plan.refunded)}")
                    append(" · 已收回 ${Money.formatYuan(plan.received)} · 待收 ${Money.formatYuan(plan.remaining)}")
                    if (plan.outstandingReturn > 0L) append("。需另行退还 ${Money.formatYuan(plan.outstandingReturn)}，不会自动转账")
                    else if (!plan.cancel) append("。按实收结清将停止待收，保留已有回款")
                }
                return@map card.copy(aaRefund = plan, pendingLabel = "AA 退款待核对", syncNote = summary)
            }
            val accountType = accountEntities.firstOrNull { it.id == entity.accountId }?.type
            val syncSource = when {
                entity.alipayBillKey != null || accountType == AccountType.ALIPAY_BALANCE -> "支付宝同步"
                entity.wechatBillKey != null || accountType == AccountType.WECHAT_BALANCE -> "微信同步"
                entity.cmbBillKey != null || entity.dedupHash.startsWith("cmbq:") -> "历史银行账单"
                else -> "银行卡通知"
            }
            when (entity.syncKind) {
                "NEW", "DATE" -> card.copy(syncLabel = "新增账单", sourceLabel = syncSource,
                    syncNote = if (entity.syncKind == "DATE") "日期由上下文推断，请核对交易日期" else null)
                "NEAR_TRANSFER" -> card.copy(syncLabel = "疑似重复", sourceLabel = "招行通知",
                    syncNote = "此笔已入账。5 秒内有同额转账「${entity.syncPrevious}」，请核对是否重复扣记。")
                "MERCHANT" -> card.copy(syncLabel = "商户更新", sourceLabel = syncSource,
                    syncNote = "原名称 ${entity.syncPrevious} → ${card.title} · 已有账单，未重复扣款")
                else -> card
            }
        }
        val fmt = DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.SIMPLIFIED_CHINESE)
        val conflicts = reviews.map { review ->
            val account = accountEntities.find { it.id == review.accountId }
            if (AccountRefundLedger.isRefundReview(review.dedupHash)) {
                val needsOrigin = AccountRefundLedger.requiresRefundOrigin(review)
                val label = if (needsOrigin) "微信 · 待确认退款账户" else account?.name.orEmpty()
                return@map DuplicateCard(review.dedupHash, review.merchantRaw,
                    "$label · ${fmt.format(Instant.ofEpochMilli(review.occurredAt).atZone(zone))}",
                    Money.formatSigned(review.amountCents, TxType.INCOME), emptyList(), refund = true,
                    refundCents = review.amountCents, refundRequiresOrigin = needsOrigin)
            }
            val wallet = WalletNotificationGuard.owns(review.dedupHash)
            val wechatFunding = review.fundingHint == WeChatCmbMatcher.BILL_REVIEW ||
                review.fundingHint == WeChatCmbMatcher.CARD_REVIEW
            val bank = BankNotificationLedger.owns(review.dedupHash)
            val notice = bank || wallet || CmbNotificationGuard.isNotice(review)
            val format = if (notice || wechatFunding) DateTimeFormatter.ofPattern("M月d日 HH:mm:ss", Locale.SIMPLIFIED_CHINESE) else fmt
            fun stamp(at: Long) = format.format(Instant.ofEpochMilli(at).atZone(zone))
            if (AlipayBillReview.owns(review.dedupHash)) {
                fun name(a: AccountEntity) = listOfNotNull(a.name, a.cardLast4?.takeUnless(a.name::contains)).joinToString(" ")
                val targets = AlipayBillReview.matches(db, review, accountEntities).map { tx ->
                    val from = accountEntities.find { it.id == tx.accountId }?.let(::name).orEmpty()
                    tx.id to "$from · " + stamp(tx.occurredAt) + " · " + tx.itemTitle.ifBlank { tx.merchantRaw }
                }
                val choices = AlipayBillReview.choices(review, accountEntities).map { it.id to name(it) }
                return@map DuplicateCard(review.dedupHash, review.merchantRaw,
                    "支付宝 · " + stamp(review.occurredAt) + " · " + review.fundingHint,
                    Money.formatSigned(review.amountCents, if (review.isCredit) TxType.INCOME else TxType.EXPENSE),
                    targets, alipay = true, fundingAccounts = choices)
            }
            val candidates = when {
                bank -> BankNotificationLedger.matches(db, review)
                wallet -> WalletNotificationGuard.matches(db, review)
                else -> CmbBillWriter.adjacentMatches(db, review)
            }
            val matches = candidates.map { original ->
                val name = original.itemTitle.ifBlank { original.merchantRaw }.ifBlank { "待分类" }
                val accountLabel = if ((bank || wallet || wechatFunding) && review.accountId != original.accountId)
                    accountEntities.find { it.id == original.accountId }?.name?.plus(" · ").orEmpty() else ""
                original.id to accountLabel + stamp(original.occurredAt) + " · $name"
            }
            val label = when {
                wechatFunding && wallet -> "微信账单"
                wechatFunding -> "微信支付"
                WalletNotificationGuard.isPage(review.dedupHash) -> "付款成功页"
                notice -> "通知"
                matches.isEmpty() -> "推测"
                else -> "识别"
            }
            if (bank && review.accountId == 0L) {
                val event = BankNotificationLedger.movement(review)
                val choices = BankNotificationLedger.choices(event, accountEntities).map { card ->
                    card.id to listOfNotNull(card.name, card.cardLast4?.takeUnless(card.name::contains)).joinToString(" ")
                }
                val action = when (event.kind) {
                    BankMovement.Kind.REFUND -> "退款"
                    BankMovement.Kind.CREDIT -> "入账"
                    BankMovement.Kind.DEBIT -> "扣款"
                }
                val reason = if (event.cardLast4 == null) "未显示尾号" else "尾号 ${event.cardLast4} 对应多张卡"
                return@map DuplicateCard(review.dedupHash, event.merchantRaw.ifBlank { event.bank.label } + action,
                    "${event.bank.label} · $reason · ${stamp(review.occurredAt)}",
                    Money.formatSigned(review.amountCents, if (review.isCredit) TxType.INCOME else TxType.EXPENSE),
                    matches, fundingAccounts = choices, accountReview = true)
            }
            val source = if (wallet || bank) account?.name.orEmpty() else "招行"
            val title = review.merchantRaw.ifBlank { source + if (review.isCredit) "入账" else "扣款" }
            DuplicateCard(review.dedupHash, title,
                "${account?.name.orEmpty()} ${account?.cardLast4.orEmpty()} · $label ${stamp(review.occurredAt)}",
                Money.formatSigned(review.amountCents, if (review.isCredit) TxType.INCOME else TxType.EXPENSE), matches,
                bankQuery = !notice, wechatFunding = wechatFunding)
        }
        return base.copy(cards = cards, duplicates = conflicts, pendingCount = cards.size + conflicts.size)
    }
    private suspend fun openReceivables(): List<AaReceivable> =
        db.ledgerExtrasDao().findAaByStatus(AaStatus.OPEN).map {
            AaReceivable(it.id, it.originTxId, it.totalPaidCents, it.selfShareCents, it.remainingCents, it.headcount, it.note, it.status, it.createdAt)
        }
}
private fun AccountEntity.toAccount(): Account = Account(
    id, name, type, kind, accountKey, bankName, cardLast4, balanceCents, isIncludedInNetWorth, isEnabled, updatedAt,
)
private fun TransactionEntity.toDomain(): Transaction {
    // 脏数据防御：TRANSFER 但无 targetAccountId 时降级 EXPENSE，防 Transaction init 校验崩溃。
    val safeType = if (type == TxType.TRANSFER && targetAccountId == null) TxType.EXPENSE else type
    return Transaction(
        id = id, type = safeType, amountCents = amountCents, effectiveAmountCents = effectiveAmountCents,
        accountId = accountId,
        targetAccountId = if (safeType == TxType.TRANSFER) targetAccountId else null,
        orderId = orderId, merchantRaw = merchantRaw,
        merchantNormalized = merchantNormalized, itemTitle = itemTitle, categoryId = categoryId,
        classifyTier = classifyTier, isFirstSeen = isFirstSeen, reviewStatus = reviewStatus,
        enrichmentState = enrichmentState, refundOfTxId = refundOfTxId, aaReceivableId = aaReceivableId,
        dedupHash = dedupHash, occurredAt = occurredAt, createdAt = createdAt,
        excludeFromBudget = excludeFromBudget, excludeFromStats = excludeFromStats,
        balanceApplied = balanceApplied,
    )
}
