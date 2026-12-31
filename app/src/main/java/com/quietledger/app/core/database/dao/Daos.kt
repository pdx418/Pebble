package com.quietledger.app.core.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import com.quietledger.app.core.database.entity.AaReceivableEntity
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import com.quietledger.app.core.database.entity.CategoryEntity
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.database.entity.PendingSignalEntity
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.database.entity.MerchantBudgetEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import kotlinx.coroutines.flow.Flow

/** SPEC §6 `accounts` / `categories` 的读写入口。 */
@Dao
interface AccountDao {
    @Query("SELECT * FROM accounts ORDER BY id ASC")
    suspend fun getAll(): List<AccountEntity>

    @Query("SELECT * FROM accounts ORDER BY id ASC")
    fun observeAccounts(): Flow<List<AccountEntity>>

    // 老版本为所有用户创建过停用的空卡。只隐藏未使用的空行，不能根据本月流水判断是否有历史。
    @Query(VISIBLE_ACCOUNTS)
    fun observeVisibleAccounts(): Flow<List<AccountEntity>>

    @Query(VISIBLE_ACCOUNTS)
    suspend fun visibleAccounts(): List<AccountEntity>

    companion object {
        private const val VISIBLE_ACCOUNTS = """SELECT * FROM accounts AS a
            WHERE a.type != 'CAMPUS_CARD' OR a.is_enabled = 1 OR a.balance_cents IS NOT NULL
                OR a.updated_at > 0
                OR EXISTS (SELECT 1 FROM transactions t WHERE t.account_id=a.id OR t.target_account_id=a.id)
                OR EXISTS (SELECT 1 FROM sync_reviews r WHERE r.account_id=a.id)
            ORDER BY a.id ASC"""
    }

    @Query("SELECT * FROM accounts WHERE is_enabled = 1 ORDER BY id ASC")
    suspend fun getEnabled(): List<AccountEntity>

    @Query("SELECT * FROM accounts WHERE is_enabled = 1 ORDER BY id ASC")
    fun observeEnabled(): Flow<List<AccountEntity>>

    @Query("SELECT * FROM accounts WHERE account_key = :accountKey LIMIT 1")
    suspend fun findByAccountKey(accountKey: String): AccountEntity?

    @Query("SELECT * FROM accounts WHERE type = :type AND account_key = :accountKey LIMIT 1")
    suspend fun findByTypeAndKey(type: AccountType, accountKey: String): AccountEntity?

    @Query("SELECT * FROM accounts WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): AccountEntity?

    @Query("SELECT COUNT(*) FROM accounts")
    suspend fun count(): Int

    /** ABORT：违反 (type, account_key) 唯一索引时抛异常，禁止静默覆盖已有账户。 */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun upsertAccount(account: AccountEntity): Long

    @Query("UPDATE accounts SET name = :name, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateName(id: Long, name: String, updatedAt: Long)

    @Query("DELETE FROM merchant_budgets WHERE account_id = :id")
    suspend fun clearBudgetsForAccount(id: Long)

    @Query("DELETE FROM sync_reviews WHERE account_id = :id")
    suspend fun clearReviewsForAccount(id: Long)

    @Query("DELETE FROM accounts WHERE id = :id")
    suspend fun deleteEmptyAccount(id: Long)

    @androidx.room.Transaction
    suspend fun deleteById(id: Long) {
        deleteEmptyAccount(id)
        clearBudgetsForAccount(id)
        clearReviewsForAccount(id)
    }

    @Query("UPDATE accounts SET is_enabled = 0, is_included_in_net_worth = 0, updated_at = :updatedAt WHERE id = :id")
    suspend fun disableAndExclude(id: Long, updatedAt: Long)

    @Query("UPDATE accounts SET balance_cents = :balanceCents, updated_at = :updatedAt WHERE id = :id")
    suspend fun setBalanceValue(id: Long, balanceCents: Long?, updatedAt: Long)

    // 用户用实际零钱重新校准后，后到的银行卡凭据不能再把此前的暂扣加回零钱。
    @Query("""UPDATE transactions SET payment_channel='WECHAT_CALIBRATED'
        WHERE account_id=:id AND type='EXPENSE' AND balance_applied=1
        AND (payment_channel='' OR (payment_channel='WECHAT_BALANCE' AND wechat_bill_key IS NULL AND enrichment_state='RAW'))
        AND occurred_at<=:updatedAt AND (wechat_bill_key IS NOT NULL OR (merged_roles_mask & :paymentRoles) != 0)
        AND (merged_roles_mask & :excludedRoles)=0 AND cmb_bill_key IS NULL AND alipay_bill_key IS NULL
        AND review_status NOT IN ('IGNORED','USER_CONFIRMED') AND category_id!='social_transfer'
        AND aa_receivable_id IS NULL AND refund_of_tx_id IS NULL AND effective_amount_cents=amount_cents
        AND id NOT IN (SELECT refund_of_tx_id FROM transactions WHERE refund_of_tx_id IS NOT NULL)""")
    suspend fun markCalibratedWechatBills(id: Long, updatedAt: Long, paymentRoles: Int, excludedRoles: Int)

    // 付款方式还没确定的支付宝通知可能先扣了余额。校准后不能在改记银行卡时再加回。
    @Query("""UPDATE transactions SET payment_channel='ALIPAY_CALIBRATED'
        WHERE account_id=:id AND type='EXPENSE' AND payment_channel='' AND alipay_bill_key IS NULL
        AND enrichment_state='RAW' AND (merged_roles_mask & :notificationRole) != 0
        AND occurred_at<=:updatedAt AND review_status NOT IN ('IGNORED','USER_CONFIRMED') AND balance_applied=1
        AND aa_receivable_id IS NULL AND refund_of_tx_id IS NULL AND category_id!='social_transfer'""")
    suspend fun markCalibratedAlipayNotices(id: Long, updatedAt: Long, notificationRole: Int)

    @androidx.room.Transaction
    suspend fun updateBalance(id: Long, balanceCents: Long?, updatedAt: Long) {
        when (findById(id)?.accountKey) {
            "WECHAT_BALANCE" -> markCalibratedWechatBills(id, updatedAt,
                CaptureRole.PAYMENT_NOTIFY.bit or CaptureRole.PAYMENT_PAGE.bit,
                CaptureRole.MANUAL.bit or CaptureRole.BANK_NOTIFY.bit)
            "ALIPAY_BALANCE" -> markCalibratedAlipayNotices(id, updatedAt, CaptureRole.PAYMENT_NOTIFY.bit)
        }
        setBalanceValue(id, balanceCents, updatedAt)
    }

    /** 原子加减余额；允许存储真实负余额以保证扣减与删除严格互逆（`balance_cents IS NULL` 不命中）。 */
    @Query("UPDATE accounts SET balance_cents = balance_cents + :deltaCents, updated_at = :updatedAt WHERE id = :id AND balance_cents IS NOT NULL")
    suspend fun applyBalanceDelta(id: Long, deltaCents: Long, updatedAt: Long): Int

    @Query("""UPDATE accounts SET is_enabled = :enabled,
        is_included_in_net_worth = CASE WHEN :enabled AND is_enabled = 0 AND type = 'BANK_CARD'
            THEN 1 ELSE is_included_in_net_worth END WHERE id = :id""")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    @Query("UPDATE accounts SET updated_at = :updatedAt WHERE id = :id AND updated_at < :updatedAt")
    suspend fun touchUpdatedAt(id: Long, updatedAt: Long)

    @Query("SELECT * FROM categories ORDER BY sort_order ASC")
    suspend fun getCategories(): List<CategoryEntity>

    @Query("SELECT * FROM categories ORDER BY sort_order ASC")
    fun observeCategories(): Flow<List<CategoryEntity>>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCategory(category: CategoryEntity)

    @Upsert
    suspend fun upsertCategory(category: CategoryEntity)

    @Query("SELECT COUNT(*) FROM categories")
    suspend fun countCategories(): Int
}

private const val AUTO_HINTS = "('${SyncReviewEntity.AUTO_WECHAT}', '${SyncReviewEntity.AUTO_ALIPAY}')"
private const val INBOX_REVIEWS = "SELECT * FROM sync_reviews WHERE resolved=0 AND funding_hint NOT IN $AUTO_HINTS ORDER BY occurred_at DESC"

/** SPEC §6 `transactions`。`dedupHash` 唯一索引是幂等的最后一道闸。 */
@Dao
interface TransactionDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRaw(tx: TransactionEntity): Long

    @androidx.room.Transaction
    suspend fun insert(tx: TransactionEntity): Long {
        if (tx.type != TxType.EXPENSE || tx.budgetLocked || tx.excludeFromBudget || tx.monthlySpread ||
            tx.merchantNormalized.isBlank()) return insertRaw(tx)
        val policy = merchantBudget(tx.accountId, tx.merchantNormalized)
        return insertRaw(tx.copy(monthlySpread = policy == "SPREAD", excludeFromBudget = policy == "EXCLUDED"))
    }

    @Query("SELECT mode FROM merchant_budgets WHERE account_id=:account AND merchant_normalized=:merchant")
    suspend fun merchantBudget(account: Long, merchant: String): String?

    @Upsert
    suspend fun saveMerchantBudget(rule: MerchantBudgetEntity)

    @Query("DELETE FROM merchant_budgets WHERE account_id=:account AND merchant_normalized=:merchant")
    suspend fun clearMerchantBudget(account: Long, merchant: String)

    @Query("UPDATE transactions SET monthly_spread=:spread, exclude_from_budget=:excluded, budget_locked=:locked WHERE id=:id AND type='EXPENSE'")
    suspend fun setBudget(id: Long, spread: Boolean, excluded: Boolean, locked: Boolean)

    @Query("UPDATE transactions SET sync_kind=:kind, sync_previous=:previous WHERE id=:id")
    suspend fun markSync(id: Long, kind: String, previous: String = "")

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addReview(review: SyncReviewEntity): Long

    @Query("SELECT * FROM sync_reviews WHERE dedup_hash=:hash")
    suspend fun review(hash: String): SyncReviewEntity?

    @Query(INBOX_REVIEWS)
    fun observeReviews(): Flow<List<SyncReviewEntity>>

    @Query(INBOX_REVIEWS)
    suspend fun reviews(): List<SyncReviewEntity>

    @Query("SELECT * FROM sync_reviews WHERE resolved=0 ORDER BY occurred_at DESC")
    suspend fun unresolvedIncludingAutomatic(): List<SyncReviewEntity>

    @Query("UPDATE sync_reviews SET funding_hint=:hint WHERE dedup_hash=:hash AND resolved=0 AND funding_hint IN $AUTO_HINTS")
    suspend fun requireManualReview(hash: String, hint: String)

    @Query("""SELECT * FROM sync_reviews WHERE account_id=:account AND amount_cents=:amount
        AND is_credit=:credit AND occurred_at BETWEEN :start AND :end""")
    suspend fun bankReviewsAt(account: Long, amount: Long, credit: Boolean, start: Long, end: Long): List<SyncReviewEntity>

    @Query("UPDATE sync_reviews SET resolved=1, origin_tx_id=COALESCE(:originId,origin_tx_id) WHERE dedup_hash=:hash")
    suspend fun resolveReview(hash: String, originId: Long? = null)

    @Query("""UPDATE sync_reviews SET resolved=0, origin_tx_id=0
        WHERE dedup_hash=:hash AND account_id=:accountId AND resolved=1 AND origin_tx_id>0
        AND NOT EXISTS (SELECT 1 FROM transactions WHERE id=sync_reviews.origin_tx_id)""")
    suspend fun reopenOrphanedReview(hash: String, accountId: Long): Int

    // 保留已删除的原单 ID，避免把从未核实的候选、用户已忽略的账单当成可恢复的旧关联。
    @Query("""UPDATE sync_reviews SET resolved=0, funding_hint=:hint
        WHERE dedup_hash=:hash AND account_id=:wallet AND resolved=1 AND origin_tx_id>0
        AND NOT EXISTS (SELECT 1 FROM transactions WHERE id=sync_reviews.origin_tx_id)""")
    suspend fun reopenDeletedWechatPayment(hash: String, wallet: Long, hint: String): Int

    @Query("DELETE FROM sync_reviews WHERE resolved = 1 AND occurred_at < :beforeMillis")
    suspend fun purgeResolvedReviews(beforeMillis: Long): Int

    @Query("DELETE FROM sync_reviews WHERE dedup_hash=:hash")
    suspend fun removeReview(hash: String)

    @Query("SELECT * FROM transactions WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): TransactionEntity?

    @Query("SELECT * FROM transactions WHERE occurred_at BETWEEN :fromMillis AND :toMillis ORDER BY occurred_at DESC")
    suspend fun findBetween(fromMillis: Long, toMillis: Long): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE occurred_at BETWEEN :fromMillis AND :toMillis ORDER BY occurred_at DESC")
    fun observeBetween(fromMillis: Long, toMillis: Long): Flow<List<TransactionEntity>>

    /** 搜索页按时间范围观察非 IGNORED 流水，避免已忽略流水混入结果与统计。 */
    @Query("SELECT * FROM transactions WHERE review_status != 'IGNORED' AND occurred_at BETWEEN :fromMillis AND :toMillis ORDER BY occurred_at DESC")
    fun observeNonIgnoredBetween(fromMillis: Long, toMillis: Long): Flow<List<TransactionEntity>>

    /** 搜索页年月选择器标记「有流水月份」小绿点：仅查询时间戳列，避免全表读取大字段。 */
    @Query("SELECT occurred_at FROM transactions WHERE review_status != 'IGNORED'")
    fun observeNonIgnoredOccurredAt(): Flow<List<Long>>

    @Query("SELECT * FROM transactions WHERE review_status = :status ORDER BY occurred_at DESC")
    suspend fun findByReviewStatus(status: ReviewStatus): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE review_status = :status ORDER BY occurred_at DESC")
    fun observeByReviewStatus(status: ReviewStatus): Flow<List<TransactionEntity>>

    @Query("SELECT * FROM transactions WHERE dedup_hash = :dedupHash LIMIT 1")
    suspend fun findByDedupHash(dedupHash: String): TransactionEntity?

    @Query("SELECT * FROM transactions WHERE wechat_bill_key = :key")
    suspend fun findByWechatBill(key: String): TransactionEntity?

    @Query("SELECT * FROM transactions WHERE cmb_bill_key = :key")
    suspend fun findByCmbBill(key: String): TransactionEntity?

    @Query("""UPDATE transactions SET payment_channel=:channel,
        wechat_bill_key=COALESCE(:wechatKey, wechat_bill_key), cmb_bill_key=COALESCE(:bankKey, cmb_bill_key)
        WHERE id=:id AND (:wechatKey IS NULL OR wechat_bill_key IS NULL OR wechat_bill_key=:wechatKey)
        AND (:bankKey IS NULL OR cmb_bill_key IS NULL OR cmb_bill_key=:bankKey)""")
    suspend fun linkPayment(id: Long, channel: String, wechatKey: String? = null, bankKey: String? = null): Int

    /** 仅在同一入账事务将微信原单暂归到银行卡通知时调用。保留成功页、通知等独立来源的指纹。 */
    @Query("""UPDATE transactions SET wechat_bill_key=NULL,
        dedup_hash=CASE WHEN dedup_hash=:key THEN :bankHash ELSE dedup_hash END
        WHERE id=:id AND cmb_bill_key IS NULL AND
        (wechat_bill_key=:key OR (wechat_bill_key IS NULL AND dedup_hash=:key))""")
    suspend fun deferWechatBill(id: Long, key: String, bankHash: String): Int

    @Query("SELECT * FROM transactions WHERE alipay_bill_key = :key")
    suspend fun findByAlipayBill(key: String): TransactionEntity?

    @Query("""UPDATE transactions SET alipay_bill_key = :key WHERE id = :id AND
        (alipay_bill_key IS NULL OR alipay_bill_key = :key OR alipay_bill_key LIKE 'ali-notice:%')""")
    suspend fun linkAlipayBill(id: Long, key: String): Int

    @Query("UPDATE transactions SET merged_roles_mask = merged_roles_mask | :role WHERE id = :id")
    suspend fun addCaptureRole(id: Long, role: Int): Int

    @Query("UPDATE transactions SET alipay_bill_key=:orderKey WHERE id=:id AND alipay_bill_key=:listKey")
    suspend fun identifyAlipayOrder(id: Long, listKey: String, orderKey: String): Int

    @Query("""UPDATE sync_reviews SET dedup_hash=:orderKey, funding_hint=:hint, occurred_at=:paidAt
        WHERE dedup_hash=:listKey AND resolved=0""")
    suspend fun identifyAlipayReview(listKey: String, orderKey: String, hint: String, paidAt: Long): Int

    @Query("SELECT * FROM transactions WHERE amount_cents = :amountCents AND occurred_at BETWEEN :fromMillis AND :toMillis ORDER BY occurred_at ASC")
    suspend fun findByAmountWithin(amountCents: Long, fromMillis: Long, toMillis: Long): List<TransactionEntity>

    @Query("SELECT COUNT(*) FROM transactions")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM transactions")
    fun observeCount(): Flow<Int>

    @Query("DELETE FROM transactions WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("SELECT COUNT(*) FROM transactions WHERE account_id = :accountId OR target_account_id = :accountId")
    suspend fun countByAccount(accountId: Long): Int

    /** 退款冲销：把原支出的净额归零（退款行本身不计净收入，SPEC §4.2）。 */
    @Query("UPDATE transactions SET effective_amount_cents = :effectiveCents WHERE id = :id")
    suspend fun updateEffectiveAmount(id: Long, effectiveCents: Long)

    @Query("""UPDATE transactions SET review_status='USER_CONFIRMED', balance_applied=:applied,
        exclude_from_stats=0, sync_kind='' WHERE id=:id AND review_status='PENDING'
        AND sync_kind='AA_REFUND' AND refund_of_tx_id IS NOT NULL""")
    suspend fun confirmAaRefund(id: Long, applied: Boolean): Int

    /** 关联已经到账的退款，保留原始金额、余额标记和去重指纹。 */
    @Query("""UPDATE transactions SET refund_of_tx_id = :originId, effective_amount_cents = :netIncome,
        review_status = 'USER_CONFIRMED', exclude_from_stats = 0, category_id = :category
        WHERE id = :id AND type = 'INCOME' AND refund_of_tx_id IS NULL AND aa_receivable_id IS NULL
        AND review_status != 'IGNORED'""")
    suspend fun linkReceivedRefund(id: Long, originId: Long, netIncome: Long, category: String): Int

    /** 待关联退款无原支出时按普通收入入账：置 USER_CONFIRMED 且清除 stats 排除标记，不改金额/余额标记。 */
    @Query("""UPDATE transactions SET review_status = 'USER_CONFIRMED', exclude_from_stats = 0
        WHERE id = :id AND type = 'INCOME' AND refund_of_tx_id IS NULL AND aa_receivable_id IS NULL
        AND review_status != 'IGNORED'""")
    suspend fun confirmRefundAsOrdinaryIncome(id: Long): Int

    @Query("UPDATE transactions SET review_status = :status WHERE id = :id")
    suspend fun updateReviewStatus(id: Long, status: ReviewStatus)

    @Query("UPDATE transactions SET exclude_from_budget = :excluded, monthly_spread = 0 WHERE id = :id")
    suspend fun updateExcludeFromBudget(id: Long, excluded: Boolean)

    @Query("UPDATE transactions SET exclude_from_stats = :exclude WHERE id = :id")
    suspend fun updateExcludeFromStats(id: Long, exclude: Boolean)

    @Query("UPDATE transactions SET occurred_at = :occurredAt WHERE id = :id")
    suspend fun updateOccurredAt(id: Long, occurredAt: Long)

    @Query("UPDATE transactions SET review_status = :status, aa_receivable_id = :aaId WHERE id = :id")
    suspend fun confirmAaRepayment(id: Long, status: ReviewStatus, aaId: Long)

    @Query("UPDATE transactions SET category_id = :categoryId, classify_tier = :tier, review_status = :status, is_first_seen = :isFirstSeen WHERE id = :id")
    suspend fun updateClassification(
        id: Long,
        categoryId: String,
        tier: ClassifyTier,
        status: ReviewStatus,
        isFirstSeen: Boolean,
    )

    @Query("UPDATE transactions SET merchant_raw = :merchantRaw, merchant_normalized = :merchantNormalized, item_title = :itemTitle, order_id = COALESCE(order_id, :orderId), enrichment_state = :enrichmentState WHERE id = :id")
    suspend fun updateMerchantAndEnrichment(
        id: Long,
        merchantRaw: String,
        merchantNormalized: String,
        itemTitle: String,
        orderId: String?,
        enrichmentState: EnrichmentState,
    )

    @Query(
        "UPDATE transactions SET type = :type, effective_amount_cents = :effectiveAmountCents, " +
            "account_id = :accountId, target_account_id = :targetAccountId, " +
            "merchant_raw = :merchantRaw, merchant_normalized = :merchantNormalized, item_title = :itemTitle, " +
            "order_id = COALESCE(order_id, :orderId), enrichment_state = :enrichmentState, " +
            "merged_roles_mask = :mergedRolesMask WHERE id = :id",
    )
    suspend fun updateCrossSourceMerge(
        id: Long,
        type: TxType,
        effectiveAmountCents: Long,
        accountId: Long,
        targetAccountId: Long?,
        merchantRaw: String,
        merchantNormalized: String,
        itemTitle: String,
        orderId: String?,
        enrichmentState: EnrichmentState,
        mergedRolesMask: Int,
    )

    @Query("UPDATE transactions SET merchant_raw = :merchantRaw, merchant_normalized = :merchantNormalized, item_title = :itemTitle, category_id = :categoryId, classify_tier = :tier, review_status = :status WHERE id = :id")
    suspend fun updateMerchantAndCategory(
        id: Long,
        merchantRaw: String,
        merchantNormalized: String,
        itemTitle: String,
        categoryId: String,
        tier: ClassifyTier,
        status: ReviewStatus,
    )

    @Query("UPDATE transactions SET item_title = :itemTitle, category_id = :categoryId, classify_tier = :tier, review_status = :status WHERE id = :id")
    suspend fun updateAliasAndCategory(
        id: Long,
        itemTitle: String,
        categoryId: String,
        tier: ClassifyTier,
        status: ReviewStatus,
    )

    @Query(
        "UPDATE transactions SET item_title = :alias " +
            "WHERE merchant_normalized = :merchantNormalized " +
            "AND account_id = :accountId AND type = :txType " +
            "AND review_status != 'IGNORED'",
    )
    suspend fun batchUpdateAliasByScope(
        merchantNormalized: String,
        accountId: Long,
        txType: TxType,
        alias: String,
    ): Int

    @Query(
        "UPDATE transactions SET item_title = :alias " +
            "WHERE merchant_normalized = :merchantNormalized " +
            "AND review_status != 'IGNORED'",
    )
    suspend fun batchUpdateAliasByLegacyFallback(
        merchantNormalized: String,
        alias: String,
    ): Int

    @Query(
        "UPDATE transactions SET category_id = :categoryId, classify_tier = :tier, review_status = :status " +
            "WHERE merchant_normalized = :merchantNormalized " +
            "AND account_id = :accountId AND type = :txType " +
            "AND review_status != 'IGNORED'",
    )
    suspend fun batchUpdateCategoryByScope(
        merchantNormalized: String,
        accountId: Long,
        txType: TxType,
        categoryId: String,
        tier: ClassifyTier,
        status: ReviewStatus,
    ): Int

    @Query(
        "UPDATE transactions SET category_id = :categoryId, classify_tier = :tier, review_status = :status " +
            "WHERE merchant_normalized = :merchantNormalized " +
            "AND review_status != 'IGNORED'",
    )
    suspend fun batchUpdateCategoryByLegacyFallback(
        merchantNormalized: String,
        categoryId: String,
        tier: ClassifyTier,
        status: ReviewStatus,
    ): Int

    @Query("UPDATE transactions SET effective_amount_cents = :effectiveCents, aa_receivable_id = :aaId, review_status = :status WHERE id = :id")
    suspend fun applyAaSplit(id: Long, effectiveCents: Long, aaId: Long, status: ReviewStatus)

    @Query("UPDATE transactions SET aa_receivable_id = NULL WHERE id = :id")
    suspend fun clearAaReceivable(id: Long)

    @Query("SELECT id FROM transactions WHERE refund_of_tx_id = :originId")
    suspend fun findRefundIds(originId: Long): List<Long>

    @Query("SELECT * FROM transactions WHERE id IN (:ids)")
    suspend fun findByIds(ids: List<Long>): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE order_id = :orderId ORDER BY occurred_at ASC")
    suspend fun findByOrderId(orderId: String): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE refund_of_tx_id = :originId AND review_status != 'IGNORED'")
    suspend fun findRefundsOf(originId: Long): List<TransactionEntity>

    @Query("""SELECT * FROM transactions WHERE review_status != 'IGNORED' AND refund_of_tx_id IN
        (SELECT id FROM transactions WHERE account_id=:accountId AND type='EXPENSE'
         AND occurred_at BETWEEN :start AND :end)""")
    suspend fun refundsForWindow(accountId: Long, start: Long, end: Long): List<TransactionEntity>

    @Query("SELECT COALESCE(SUM(amount_cents), 0) FROM transactions WHERE aa_receivable_id = :aaId AND type = 'INCOME' AND review_status != 'IGNORED'")
    suspend fun sumAaRepaid(aaId: Long): Long

    /**
     * 数据自愈：历史版本可能写入「TRANSFER 但 target_account_id 为空」的脏行（Transaction 领域模型的
     * init 校验要求 TRANSFER 必须有 target），把它降级为 EXPENSE 并恢复净额，避免后续读取时崩溃。
     * 返回受影响行数。
     */
    @Query(
        "UPDATE transactions SET type = 'EXPENSE', effective_amount_cents = amount_cents, " +
            "target_account_id = NULL " +
            "WHERE type = 'TRANSFER' AND target_account_id IS NULL AND review_status != 'IGNORED'",
    )
    suspend fun healOrphanTransfers(): Int

    /**
     * 数据自愈：把历史遗留的「朝朝宝/招银理财等卡内理财形式转换」行统一置 IGNORED（不改变银行卡余额、
     * 不进净收支），与 [com.quietledger.app.core.engine.ledger.TransferRules.isMoneyFundMovement] 同口径。
     * 返回受影响行数。
     */
    @Query(
        "UPDATE transactions SET review_status = 'IGNORED', exclude_from_budget = 1, effective_amount_cents = 0 " +
            "WHERE review_status != 'IGNORED' AND (" +
            "merchant_raw LIKE '%朝朝宝%' OR merchant_raw LIKE '%招银理财%' OR " +
            "merchant_raw LIKE '%代销理财快赎%' OR " +
            "merchant_raw LIKE '%朝朝盈%' OR merchant_raw LIKE '%日日欣%' OR merchant_raw LIKE '%现金宝%'" +
            ")",
    )
    suspend fun healMoneyFundRows(): Int

    /**
     * 数据自愈：把历史校园卡同步写入的泛化摘要 `'餐费支出'` 恢复为真实终端摘要 `merchant_raw`
     * （若 `merchant_memory` 中已存在对应 `display_alias`，则优先回填别名）。
     */
    @Query(
        "UPDATE transactions SET item_title = COALESCE(" +
            "(SELECT NULLIF(TRIM(m.display_alias), '') FROM merchant_memory m " +
            "WHERE m.merchant_normalized = transactions.merchant_normalized " +
            "AND m.account_id = transactions.account_id AND m.tx_type = transactions.type LIMIT 1), " +
            "(SELECT NULLIF(TRIM(m.display_alias), '') FROM merchant_memory m " +
            "WHERE m.merchant_normalized = transactions.merchant_normalized " +
            "AND m.account_id = 0 AND m.tx_type = '' LIMIT 1), " +
            "merchant_raw" +
            ") WHERE item_title = '餐费支出' AND merchant_raw != '' AND merchant_raw != '餐费支出'",
    )
    suspend fun healCampusMealTitles(): Int
}
/**
 * SPEC §6 `pending_signals`：±15s 双向关联 + 过期物理清理。
 *
 * `findMatchable` 返回 List 而非单条：调用方必须 size == 1 才绑定，多候选属于 Ambiguous，
 * 交由收件箱人工确认（SPEC §4.2「不猜」，阶段 5 规则 B 直接消费此契约）。
 */
@Dao
interface PendingSignalDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(signal: PendingSignalEntity): Long

    @Query("SELECT * FROM pending_signals WHERE consumed = 0 AND merchant_hint NOT LIKE '待核对退款：%' AND captured_at BETWEEN :fromMillis AND :toMillis AND expires_at >= :nowMillis ORDER BY captured_at ASC")
    suspend fun findMatchable(fromMillis: Long, toMillis: Long, nowMillis: Long): List<PendingSignalEntity>

    @Query("UPDATE pending_signals SET consumed = 1 WHERE id = :id")
    suspend fun markConsumed(id: Long)

    @Query("DELETE FROM pending_signals WHERE expires_at < :nowMillis")
    suspend fun purgeExpired(nowMillis: Long): Int

    @Query("SELECT COUNT(*) FROM pending_signals")
    suspend fun count(): Int
}
/** SPEC §6 `raw_capture_events`：30 天裁剪。 */
@Dao
interface RawCaptureEventDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(event: RawCaptureEventEntity): Long

    @Query("UPDATE raw_capture_events SET linked_transaction_id=:txId, raw_text_sanitized=raw_text_sanitized || :suffix WHERE id=:id")
    suspend fun finishNotification(id: Long, txId: Long?, suffix: String)

    @Query("SELECT * FROM raw_capture_events WHERE captured_at BETWEEN :start AND :end AND parsed_amount_cents=:amount AND event_kind=:kind")
    suspend fun recentNotifications(start: Long, end: Long, amount: Long, kind: String): List<RawCaptureEventEntity>

    @Query("UPDATE raw_capture_events SET linked_transaction_id=:txId, raw_text_sanitized=raw_text_sanitized || :decision " +
        "WHERE captured_at=:at AND instr(raw_text_sanitized, :marker)>0")
    suspend fun confirmNotification(at: Long, marker: String, txId: Long, decision: String)

    @Query("SELECT COUNT(*) FROM raw_capture_events")
    suspend fun count(): Int

    @Query(
        "SELECT COUNT(*) FROM raw_capture_events " +
            "WHERE event_kind = :eventKind AND parsed_amount_cents = :amountCents " +
            "AND captured_at = :capturedAt AND raw_text_sanitized = :rawTextSanitized LIMIT 1",
    )
    suspend fun existsTrace(
        eventKind: String,
        amountCents: Long,
        capturedAt: Long,
        rawTextSanitized: String,
    ): Int

    @Query("DELETE FROM raw_capture_events WHERE captured_at < :beforeMillis")
    suspend fun purgeOlderThan(beforeMillis: Long): Int

    @Query("SELECT COUNT(*) FROM raw_capture_events WHERE linked_transaction_id = :txId AND package_name = :packageName")
    suspend fun countForTxAndPackage(txId: Long, packageName: String): Int

    @Query("SELECT COUNT(*) FROM raw_capture_events WHERE linked_transaction_id = :txId AND event_kind IN (:eventKinds)")
    suspend fun countForTxAndKinds(txId: Long, eventKinds: List<String>): Int
}
/** SPEC §6 `merchant_memory` / `aa_receivables` / `budget_configs`。 */
@Dao
interface LedgerExtrasDao {
    @Query(
        "SELECT * FROM merchant_memory WHERE merchant_normalized = :merchantNormalized " +
            "ORDER BY CASE WHEN account_id = 0 AND tx_type = '' THEN 1 ELSE 0 END ASC, last_used_at DESC LIMIT 1",
    )
    suspend fun findMerchantMemory(merchantNormalized: String): MerchantMemoryEntity?

    @Query(
        "SELECT * FROM merchant_memory " +
            "WHERE merchant_normalized = :merchantNormalized " +
            "AND account_id = :accountId AND tx_type = :txType LIMIT 1",
    )
    suspend fun findExactMerchantMemory(
        merchantNormalized: String,
        accountId: Long,
        txType: String,
    ): MerchantMemoryEntity?

    @Query(
        "SELECT * FROM merchant_memory " +
            "WHERE merchant_normalized = :merchantNormalized " +
            "AND ((account_id = :accountId AND tx_type = :txType) OR (account_id = 0 AND tx_type = '')) " +
            "ORDER BY CASE WHEN account_id = :accountId AND tx_type = :txType THEN 0 ELSE 1 END ASC " +
            "LIMIT 1",
    )
    suspend fun findMerchantMemoryForScope(
        merchantNormalized: String,
        accountId: Long,
        txType: String,
    ): MerchantMemoryEntity?

    @Upsert
    suspend fun upsertMerchantMemory(memory: MerchantMemoryEntity)

    @Query("SELECT * FROM merchant_memory")
    suspend fun getAllMerchantMemories(): List<MerchantMemoryEntity>

    @Query("SELECT * FROM merchant_memory ORDER BY last_used_at DESC")
    fun observeAllMerchantMemories(): Flow<List<MerchantMemoryEntity>>

    @Query(
        "DELETE FROM merchant_memory " +
            "WHERE merchant_normalized = :merchantNormalized " +
            "AND account_id = :accountId AND tx_type = :txType",
    )
    suspend fun deleteMerchantMemory(
        merchantNormalized: String,
        accountId: Long = 0L,
        txType: String = "",
    ): Int

    @Query("DELETE FROM merchant_memory WHERE merchant_normalized IN (:keys) AND account_id = 0 AND tx_type = ''")
    suspend fun deleteMerchantMemories(keys: List<String>): Int

    @Delete
    suspend fun deleteMerchantMemoryEntities(memories: List<MerchantMemoryEntity>): Int

    @Query("DELETE FROM merchant_memory WHERE tx_type = 'TRANSFER' OR category_id = 'social_transfer'")
    suspend fun deleteTransferMerchantMemories(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAaReceivable(receivable: AaReceivableEntity): Long

    @Query("SELECT * FROM aa_receivables WHERE id = :id LIMIT 1")
    suspend fun findAaReceivable(id: Long): AaReceivableEntity?

    @Query("SELECT * FROM aa_receivables WHERE origin_tx_id = :originTxId LIMIT 1")
    suspend fun findAaByOriginTxId(originTxId: Long): AaReceivableEntity?

    @Query("SELECT * FROM aa_receivables WHERE status = :status ORDER BY id ASC")
    suspend fun findAaByStatus(status: AaStatus): List<AaReceivableEntity>

    @Query("SELECT * FROM aa_receivables")
    fun observeAllAaReceivables(): Flow<List<AaReceivableEntity>>

    @Query("UPDATE aa_receivables SET remaining_cents = :remainingCents, status = :status WHERE id = :id")
    suspend fun updateAaSettlement(id: Long, remainingCents: Long, status: AaStatus)

    @Query("UPDATE aa_receivables SET self_share_cents = :selfShareCents, remaining_cents = :remainingCents, status = :status WHERE id = :id")
    suspend fun settleAaPool(id: Long, selfShareCents: Long, remainingCents: Long, status: AaStatus)

    @Query("UPDATE aa_receivables SET total_paid_cents = :totalPaidCents, self_share_cents = :selfShareCents, remaining_cents = :remainingCents, headcount = :headcount, status = :status WHERE id = :id")
    suspend fun updateAaReceivable(
        id: Long,
        totalPaidCents: Long,
        selfShareCents: Long,
        remainingCents: Long,
        headcount: Int,
        status: AaStatus,
    )

    @Query("DELETE FROM aa_receivables WHERE id = :id")
    suspend fun deleteAaReceivable(id: Long)

    @Upsert
    suspend fun upsertBudgetConfig(config: BudgetConfigEntity)

    @Query("SELECT * FROM budget_configs WHERE month_key = :monthKey LIMIT 1")
    suspend fun findBudgetConfig(monthKey: String): BudgetConfigEntity?

    /** 缺月策略：取最近一个历史月配置（严格 `<`，不取当月，SPEC §7 日预算）。 */
    @Query("SELECT * FROM budget_configs WHERE month_key < :monthKey ORDER BY month_key DESC LIMIT 1")
    suspend fun findLatestBudgetBefore(monthKey: String): BudgetConfigEntity?

    @Query("SELECT * FROM budget_configs ORDER BY month_key ASC")
    suspend fun getAllBudgetConfigs(): List<BudgetConfigEntity>

    @Query("SELECT * FROM budget_configs ORDER BY month_key ASC")
    fun observeAllBudgetConfigs(): Flow<List<BudgetConfigEntity>>
}
