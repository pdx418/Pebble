package com.quietledger.app.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TxType

// SPEC §6 八张表的 Room 实体。枚举列以 name() 文本落库（见 Converters），列名统一 snake_case，
// 便于后续手写 Migration SQL 与 schema JSON 比对。

/** SPEC §6 `categories`：首启预置内置分类，`uncategorized` 为兜底。 */
@Entity(tableName = "categories")
data class CategoryEntity(
    @PrimaryKey val id: String,
    val name: String,
    val icon: String,
    @ColumnInfo(name = "sort_order") val sortOrder: Int,
    @ColumnInfo(name = "is_built_in") val isBuiltIn: Boolean
)
/** SPEC §6 `accounts`：唯一键取 (type, account_key)，规避 SQLite NULL 唯一索引漏洞。 */
@Entity(tableName = "accounts", indices = [Index(value = ["type", "account_key"], unique = true)])
data class AccountEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val type: AccountType,
    val kind: AccountKind,
    @ColumnInfo(name = "account_key") val accountKey: String,
    @ColumnInfo(name = "bank_name") val bankName: String? = null,
    @ColumnInfo(name = "card_last4") val cardLast4: String? = null,
    @ColumnInfo(name = "balance_cents") val balanceCents: Long? = null,
    @ColumnInfo(name = "is_included_in_net_worth") val isIncludedInNetWorth: Boolean = true,
    @ColumnInfo(name = "is_enabled") val isEnabled: Boolean = true,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = 0L
)
/** SPEC §6 `transactions`：实付全额与统计净额双字段；退款自引用外键按 RESTRICT 拒绝删原支出。 */
@Entity(
    tableName = "transactions",
    foreignKeys = [
        ForeignKey(AccountEntity::class, ["id"], ["account_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(CategoryEntity::class, ["id"], ["category_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(TransactionEntity::class, ["id"], ["refund_of_tx_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(AaReceivableEntity::class, ["id"], ["aa_receivable_id"], onDelete = ForeignKey.SET_NULL)
    ],
    indices = [
        Index(value = ["occurred_at"]),
        Index(value = ["review_status"]),
        Index(value = ["amount_cents", "occurred_at"]),
        Index(value = ["order_id"]),
        Index(value = ["refund_of_tx_id"]),
        Index(value = ["aa_receivable_id"]),
        // 外键子列必须有索引，否则父表删除会退化为全表扫描（Room 也会告警）。
        Index(value = ["account_id"]),
        Index(value = ["category_id"]),
        Index(value = ["dedup_hash"], unique = true),
        Index(value = ["alipay_bill_key"], unique = true),
        Index(value = ["wechat_bill_key"], unique = true),
        Index(value = ["cmb_bill_key"], unique = true)
    ]
)
data class TransactionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val type: TxType,
    @ColumnInfo(name = "amount_cents") val amountCents: Long,
    @ColumnInfo(name = "effective_amount_cents") val effectiveAmountCents: Long,
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "target_account_id") val targetAccountId: Long? = null,
    @ColumnInfo(name = "order_id") val orderId: String? = null,
    @ColumnInfo(name = "merchant_raw") val merchantRaw: String = "",
    @ColumnInfo(name = "merchant_normalized") val merchantNormalized: String = "",
    @ColumnInfo(name = "item_title") val itemTitle: String = "",
    @ColumnInfo(name = "category_id") val categoryId: String,
    @ColumnInfo(name = "classify_tier") val classifyTier: ClassifyTier = ClassifyTier.UNCLASSIFIED,
    @ColumnInfo(name = "is_first_seen") val isFirstSeen: Boolean = false,
    @ColumnInfo(name = "review_status") val reviewStatus: ReviewStatus = ReviewStatus.PENDING,
    @ColumnInfo(name = "enrichment_state") val enrichmentState: EnrichmentState = EnrichmentState.RAW,
    @ColumnInfo(name = "refund_of_tx_id") val refundOfTxId: Long? = null,
    @ColumnInfo(name = "aa_receivable_id") val aaReceivableId: Long? = null,
    @ColumnInfo(name = "dedup_hash") val dedupHash: String,
    @ColumnInfo(name = "occurred_at") val occurredAt: Long,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "merged_roles_mask", defaultValue = "0") val mergedRolesMask: Int = 0,
    @ColumnInfo(name = "exclude_from_budget", defaultValue = "0") val excludeFromBudget: Boolean = false,
    @ColumnInfo(name = "exclude_from_stats", defaultValue = "0") val excludeFromStats: Boolean = false,
    /**
     * 入库时是否真的改过账户余额（v8）。删除 / 转账改支出等回滚操作只在为 `true` 时才反向加减余额。
     * 为 `false` 的典型来源：CSV 导入未勾「同步余额」、云闪付账单页采集、WebVPN 校园卡（余额按 `balanceAfter` 绝对校准）。
     */
    @ColumnInfo(name = "balance_applied", defaultValue = "1") val balanceApplied: Boolean = true,
    @ColumnInfo(name = "monthly_spread", defaultValue = "0") val monthlySpread: Boolean = false,
    @ColumnInfo(name = "budget_locked", defaultValue = "0") val budgetLocked: Boolean = false,
    @ColumnInfo(name = "sync_kind", defaultValue = "''") val syncKind: String = "",
    @ColumnInfo(name = "sync_previous", defaultValue = "''") val syncPrevious: String = "",
    /** 支付宝侧的稳定标识。原始通知或银行卡指纹保留，删掉原单后允许重扫。 */
    @ColumnInfo(name = "alipay_bill_key") val alipayBillKey: String? = null,
    /** 渠道与商户分开保存。两个来源的指纹跟随原单，不能随诊断记录过期。 */
    @ColumnInfo(name = "payment_channel", defaultValue = "''") val paymentChannel: String = "",
    @ColumnInfo(name = "wechat_bill_key") val wechatBillKey: String? = null,
    @ColumnInfo(name = "cmb_bill_key") val cmbBillKey: String? = null,
)

/** 只对指定账户以后的支出应用，独立于分类记忆。 */
@Entity(tableName = "merchant_budgets", primaryKeys = ["account_id", "merchant_normalized"])
data class MerchantBudgetEntity(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "merchant_normalized") val merchantNormalized: String,
    val mode: String,
)

/** 跨日疑似重复只存候选，不参与余额、统计或预算。合并后保留指纹防止重扫。 */
@Entity(tableName = "sync_reviews")
data class SyncReviewEntity(
    @PrimaryKey @ColumnInfo(name = "dedup_hash") val dedupHash: String,
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "amount_cents") val amountCents: Long,
    @ColumnInfo(name = "occurred_at") val occurredAt: Long,
    @ColumnInfo(name = "merchant_raw") val merchantRaw: String,
    @ColumnInfo(name = "is_credit") val isCredit: Boolean,
    @ColumnInfo(name = "exclude_from_budget") val excludeFromBudget: Boolean,
    @ColumnInfo(name = "origin_tx_id") val originTxId: Long,
    val resolved: Boolean = false,
    @ColumnInfo(name = "funding_hint", defaultValue = "''") val fundingHint: String = "",
) {
    // 已有唯一扣款，等待下次同步读取付款方式。沿用备份中的原字段，不占用人工收件箱。
    companion object {
        const val AUTO_WECHAT = "微信自动核实付款方式"
        const val AUTO_ALIPAY = "支付宝自动核实付款方式"
    }
}
/** SPEC §6 `pending_signals`：无金额上下文信号，过期后由 Worker 物理删除。 */
@Entity(
    tableName = "pending_signals",
    indices = [Index(value = ["captured_at", "consumed"]), Index(value = ["expires_at"])]
)
data class PendingSignalEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val source: SignalSource,
    @ColumnInfo(name = "merchant_hint") val merchantHint: String,
    @ColumnInfo(name = "package_name") val packageName: String,
    @ColumnInfo(name = "captured_at") val capturedAt: Long,
    @ColumnInfo(name = "expires_at") val expiresAt: Long,
    val consumed: Boolean = false
)
/** SPEC §6 `raw_capture_events`：脱敏原始事件，保留 30 天。 */
@Entity(
    tableName = "raw_capture_events",
    indices = [Index(value = ["linked_transaction_id"]), Index(value = ["captured_at"])]
)
data class RawCaptureEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "event_kind") val eventKind: String,
    val source: CaptureSource,
    @ColumnInfo(name = "package_name") val packageName: String,
    @ColumnInfo(name = "raw_text_sanitized") val rawTextSanitized: String,
    @ColumnInfo(name = "parsed_amount_cents") val parsedAmountCents: Long? = null,
    @ColumnInfo(name = "linked_transaction_id") val linkedTransactionId: Long? = null,
    @ColumnInfo(name = "captured_at") val capturedAt: Long
)
/** SPEC §6 `merchant_memory`：按「归一化商户 + 付款账户 + 交易类型」隔离记忆，下次精确命中 TIER1_MEMORY。 */
@Entity(
    tableName = "merchant_memory",
    primaryKeys = ["merchant_normalized", "account_id", "tx_type"],
    foreignKeys = [ForeignKey(CategoryEntity::class, ["id"], ["category_id"], onDelete = ForeignKey.RESTRICT)],
    indices = [Index(value = ["category_id"])],
)
data class MerchantMemoryEntity(
    @ColumnInfo(name = "merchant_normalized") val merchantNormalized: String,
    @ColumnInfo(name = "category_id") val categoryId: String,
    @ColumnInfo(name = "hit_count") val hitCount: Int = 1,
    @ColumnInfo(name = "last_used_at") val lastUsedAt: Long,
    @ColumnInfo(name = "display_alias", defaultValue = "") val displayAlias: String = "",
    @ColumnInfo(name = "raw_sample", defaultValue = "") val rawSample: String = "",
    @ColumnInfo(name = "account_id", defaultValue = "0") val accountId: Long = 0L,
    @ColumnInfo(name = "tx_type", defaultValue = "") val txType: String = "",
) {
    fun scopeKey(): String = "$merchantNormalized|$accountId|$txType"
}
/** SPEC §6 `aa_receivables`：回款通过 `transactions.aa_receivable_id` 反查。 */
@Entity(
    tableName = "aa_receivables",
    foreignKeys = [ForeignKey(TransactionEntity::class, ["id"], ["origin_tx_id"], onDelete = ForeignKey.RESTRICT)],
    indices = [Index(value = ["status"]), Index(value = ["origin_tx_id"])]
)
data class AaReceivableEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "origin_tx_id") val originTxId: Long,
    @ColumnInfo(name = "total_paid_cents") val totalPaidCents: Long,
    @ColumnInfo(name = "self_share_cents") val selfShareCents: Long,
    @ColumnInfo(name = "remaining_cents") val remainingCents: Long,
    @ColumnInfo(name = "headcount", defaultValue = "2") val headcount: Int = 2,
    val note: String = "",
    val status: AaStatus = AaStatus.OPEN,
    @ColumnInfo(name = "created_at") val createdAt: Long
)
/** SPEC §6 `budget_configs`：按月键 `YYYY-MM` 存预算配置。 */
@Entity(tableName = "budget_configs")
data class BudgetConfigEntity(
    @PrimaryKey @ColumnInfo(name = "month_key") val monthKey: String,
    @ColumnInfo(name = "monthly_limit_cents") val monthlyLimitCents: Long,
    @ColumnInfo(name = "fixed_reserve_cents") val fixedReserveCents: Long = 0L,
    @ColumnInfo(name = "updated_at") val updatedAt: Long
)
