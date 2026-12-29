package com.quietledger.app.feature.ledger

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.backup.BackupCodec
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.SeedData
import com.quietledger.app.core.database.entity.AaReceivableEntity
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.budget.BudgetCalculator
import com.quietledger.app.core.engine.ledger.TransferRules
import com.quietledger.app.core.engine.manual.ManualEntry
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.payment.PaymentText
import com.quietledger.app.core.engine.wechat.WeChatBillRow
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.BudgetConfig
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.SingleSourceLedger
import com.quietledger.app.feature.capture.accessibility.WalletSyncCoordinator
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator
import com.quietledger.app.feature.ledger.home.HomePresenter
import com.quietledger.app.feature.ledger.ledger.LedgerFilter
import com.quietledger.app.feature.ledger.ledger.LedgerPresenter
import com.quietledger.app.feature.ledger.ledger.LedgerViewModel
import com.quietledger.app.feature.widget.LedgerWidgetSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.YearMonth

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Iteration6FeatureAndGuardTest {

    private lateinit var ctx: Context
    private lateinit var db: AppDatabase
    private val zone = LedgerZone.current

    private fun ts(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute, second).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        runBlocking {
            db.accountDao().upsertAccount(
                com.quietledger.app.core.database.entity.AccountEntity(
                    name = "招商银行卡",
                    type = com.quietledger.app.core.model.AccountType.BANK_CARD,
                    kind = com.quietledger.app.core.model.AccountKind.ASSET,
                    accountKey = "CMB_4601",
                    bankName = "招商银行",
                    cardLast4 = "4601",
                ),
            )
            listOf("ALIPAY_BALANCE", "NEU_CAMPUS", "ALIPAY_HUABEI").forEach { key ->
                db.accountDao().findByAccountKey(key)?.let { db.accountDao().setEnabled(it.id, true) }
            }
        }
        val rulesJson = ctx.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
        LedgerCaptureBridge.installRules(rulesJson)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun migration3To4AndLegacyBackupDefaultExcludeFromBudgetToFalse() = runBlocking {
        // 1. 验证 MIGRATION_3_4 无损迁移
        val dbName = "migration_3_4_test.db"
        ctx.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS transactions (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                type TEXT NOT NULL,
                                amount_cents INTEGER NOT NULL,
                                effective_amount_cents INTEGER NOT NULL,
                                account_id INTEGER NOT NULL,
                                target_account_id INTEGER,
                                order_id TEXT,
                                merchant_raw TEXT NOT NULL,
                                merchant_normalized TEXT NOT NULL,
                                item_title TEXT NOT NULL,
                                category_id TEXT NOT NULL,
                                classify_tier TEXT NOT NULL,
                                is_first_seen INTEGER NOT NULL,
                                review_status TEXT NOT NULL,
                                enrichment_state TEXT NOT NULL,
                                refund_of_tx_id INTEGER,
                                aa_receivable_id INTEGER,
                                dedup_hash TEXT NOT NULL,
                                occurred_at INTEGER NOT NULL,
                                created_at INTEGER NOT NULL,
                                merged_roles_mask INTEGER NOT NULL DEFAULT 0
                            )
                            """.trimIndent(),
                        )
                        db.execSQL(
                            "INSERT INTO transactions (type, amount_cents, effective_amount_cents, account_id, merchant_raw, merchant_normalized, item_title, category_id, classify_tier, is_first_seen, review_status, enrichment_state, dedup_hash, occurred_at, created_at) " +
                                "VALUES ('EXPENSE', 1500, 1500, 1, '咖啡', '咖啡', '咖啡', 'dining', 'TIER2_RULE', 0, 'AUTO_CONFIRMED', 'RAW', 'h_v3', 1700000000000, 1700000000000)",
                        )
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        val v3Db = helper.writableDatabase
        AppDatabase.MIGRATION_3_4.migrate(v3Db)
        v3Db.query("SELECT exclude_from_budget FROM transactions WHERE dedup_hash = 'h_v3'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
        }
        helper.close()
        ctx.deleteDatabase(dbName)

        // 2. 验证旧版备份 JSON（不含 exclude_from_budget）反序列化默认 false
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 2_000L, effectiveAmountCents = 2_000L,
                accountId = wx.id, merchantRaw = "旧备份", merchantNormalized = "旧备份",
                itemTitle = "旧备份", categoryId = "dining", dedupHash = "h_backup_legacy",
                occurredAt = ts(2026, 11, 20, 12, 0), createdAt = ts(2026, 11, 20, 12, 0),
                excludeFromBudget = true,
            ),
        )
        val repo = BackupRepository(db, ctx.contentResolver)
        val exported = repo.exportText(ts(2026, 11, 30, 10, 0))
        // 剥离 exclude_from_budget 模拟旧版备份
        val stripped = exported.replace(Regex(",?\"exclude_from_budget\":(0|1)"), "")
        assertFalse(stripped.contains("exclude_from_budget"))
        val res = repo.restoreText(stripped)
        assertTrue(res is RestoreResult.Restored)
        val restored = db.transactionDao().findByDedupHash("h_backup_legacy")!!
        assertFalse(restored.excludeFromBudget)
    }

    @Test
    fun excludeFromBudgetStripsFromBudgetButKeepsInLedgerStatsAndBalances() = runBlocking {
        val now = ts(2026, 11, 20, 14, 0)
        val accounts = listOf(
            Account(1L, "招行", AccountType.BANK_CARD, AccountKind.ASSET, "CMB_4601", balanceCents = 500_000L),
        )
        val budgets = listOf(BudgetConfig("2026-11", monthlyLimitCents = 300_000L, fixedReserveCents = 0L, updatedAt = now))
        val txs = listOf(
            Transaction(
                id = 1L, type = TxType.EXPENSE, amountCents = 10_000L, effectiveAmountCents = 10_000L,
                accountId = 1L, categoryId = "dining", reviewStatus = ReviewStatus.AUTO_CONFIRMED,
                occurredAt = ts(2026, 11, 19, 12, 0), excludeFromBudget = false,
            ),
            Transaction(
                id = 2L, type = TxType.EXPENSE, amountCents = 50_000L, effectiveAmountCents = 50_000L,
                accountId = 1L, categoryId = "shopping", reviewStatus = ReviewStatus.AUTO_CONFIRMED,
                occurredAt = ts(2026, 11, 19, 15, 0), excludeFromBudget = true,
            ),
        )

        val homeState = HomePresenter.present(accounts, mapOf("dining" to "餐饮", "shopping" to "网购"), txs, budgets, now, zone)
        val quota = homeState.quota as BudgetCalculator.Outcome.Ready
        assertEquals(10_000L, quota.spentBeforeTodayCents)
        assertEquals(500_000L, homeState.netWorthCents)

        val snap = LedgerWidgetSnapshot.compute(accounts, budgets, txs, pendingCount = 0, nowMillis = now, zone = zone)
        assertEquals(3, snap.usedPercent) // 10_000 / 300_000 = 3%

        val ledgerState = LedgerPresenter.present(
            accounts, mapOf("dining" to "餐饮", "shopping" to "网购"), txs,
            YearMonth.of(2026, 11), LedgerFilter(), now, zone,
        )
        assertEquals(60_000L, ledgerState.summary.netExpenseCents)
        assertEquals(50_000L, ledgerState.summary.excludedBudgetExpenseCents)
        assertEquals(60_000L, ledgerState.categoryBreakdown.sumOf { it.amountCents })
    }

    @Test
    fun wechatAuthoritativeReconciliationUpgradesMerchantCleansDuplicatesAndRespectsGuards() = runBlocking {
        // 1. PaymentText 过滤脏商户词
        assertEquals("", PaymentText.merchant("微信支付: 向商户支付 ¥2.80"))
        assertEquals("", PaymentText.merchant("微信支付: 已向商户支付¥2.80"))
        assertEquals("", PaymentText.merchant("付款给：付款成功 ¥5.00"))

        // 2. 通知先记「支付 -¥2.80」(11:53:27)，账单抓到「风铃连锁折扣超市 -¥2.80」(11:53:00) -> 原地升级
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val ali = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        db.accountDao().updateBalance(wx.id, 100_000L, ts(2026, 11, 29, 0, 0))
        db.accountDao().updateBalance(ali.id, 50_000L, ts(2026, 11, 29, 0, 0))

        val notifAt = ts(2026, 11, 29, 11, 53, 27)
        val billAt = ts(2026, 11, 29, 11, 53, 0)
        val notifTx = SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.WECHAT, PaymentKind.PAYMENT, 280L, "支付", "零钱", notifAt, PackageWhitelist.WECHAT, CaptureSource.WECHAT_NOTIF),
        )!!
        assertEquals(99_720L, db.accountDao().findById(wx.id)!!.balanceCents)

        val billRows = listOf(
            WeChatBillRow(
                title = "风铃连锁折扣超市",
                kind = PaymentKind.PAYMENT,
                amountCents = 280L,
                occurredAt = billAt,
                dedupHash = DedupHash.txHashWithSeq(billAt, 280L, "风铃连锁折扣超市", 0),
            ),
        )
        WeChatAccessibilityCoordinator.handleBillRows(db, billRows, ts(2026, 11, 29, 12, 0))
        assertEquals(1, db.transactionDao().count())
        assertEquals(99_720L, db.accountDao().findById(wx.id)!!.balanceCents)
        val upgraded = db.transactionDao().findById(notifTx.id)!!
        assertEquals("风铃连锁折扣超市", upgraded.merchantRaw)
        assertEquals(EnrichmentState.ENRICHED, upgraded.enrichmentState)
        assertEquals("daily", upgraded.categoryId)

        // 3. 同分钟误记 2 笔 RAW -¥6.00，账单完整内部区间仅有 1 笔 -> 清理多余 1 笔并回滚 ¥6.00；同时验证同分钟支付宝不干扰、手记/已确认/AA 不被删
        val tHead = ts(2026, 11, 29, 10, 0, 0)
        val tMid = ts(2026, 11, 29, 10, 5, 0)
        val tTail = ts(2026, 11, 29, 10, 10, 0)
        // 支付宝同分钟 -¥6.00
        SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, 600L, "支付宝消费", "余额", tMid, PackageWhitelist.ALIPAY, CaptureSource.ALIPAY_NOTIF),
        )!!
        // 微信误记 2 笔 RAW -¥6.00
        db.accountDao().applyBalanceDelta(wx.id, -1_200L, tMid)
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 600L, effectiveAmountCents = 600L, accountId = wx.id,
                merchantRaw = "微信支付", merchantNormalized = "微信支付", itemTitle = "微信支付",
                categoryId = "uncategorized", reviewStatus = ReviewStatus.PENDING, enrichmentState = EnrichmentState.RAW,
                dedupHash = "dup_wx_1", occurredAt = tMid + 5_000L, createdAt = tMid + 5_000L,
            ),
        )
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 600L, effectiveAmountCents = 600L, accountId = wx.id,
                merchantRaw = "微信支付", merchantNormalized = "微信支付", itemTitle = "微信支付",
                categoryId = "uncategorized", reviewStatus = ReviewStatus.PENDING, enrichmentState = EnrichmentState.RAW,
                dedupHash = "dup_wx_2", occurredAt = tMid + 15_000L, createdAt = tMid + 15_000L,
            ),
        )
        // 已确认记录与手记记录（同分钟同金额）绝不被删
        val confirmedId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 600L, effectiveAmountCents = 600L, accountId = wx.id,
                merchantRaw = "已确认", merchantNormalized = "已确认", itemTitle = "已确认",
                categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED, enrichmentState = EnrichmentState.RAW,
                dedupHash = "guard_confirmed", occurredAt = tMid + 20_000L, createdAt = tMid + 20_000L,
            ),
        )
        val manualId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 600L, effectiveAmountCents = 600L, accountId = wx.id,
                merchantRaw = "手动补记", merchantNormalized = "手动补记", itemTitle = "手动补记",
                categoryId = "dining", reviewStatus = ReviewStatus.AUTO_CONFIRMED, enrichmentState = EnrichmentState.RAW,
                dedupHash = ManualEntry.dedupHashOf(tMid + 25_000L, 600L, "手动补记"),
                occurredAt = tMid + 25_000L, createdAt = tMid + 25_000L,
            ),
        )
        val wxBalBeforeCleanup = db.accountDao().findById(wx.id)!!.balanceCents!!

        val scanRows = listOf(
            WeChatBillRow("首边界", PaymentKind.PAYMENT, 100L, tHead, dedupHash = DedupHash.txHashWithSeq(tHead, 100L, "首边界", 0)),
            WeChatBillRow("真实消费6元", PaymentKind.PAYMENT, 600L, tMid, dedupHash = DedupHash.txHashWithSeq(tMid, 600L, "真实消费6元", 0)),
            WeChatBillRow("尾边界", PaymentKind.PAYMENT, 100L, tTail, dedupHash = DedupHash.txHashWithSeq(tTail, 100L, "尾边界", 0)),
        )
        WeChatAccessibilityCoordinator.handleBillRows(db, scanRows, tTail + 1_000L)
        // 首尾边界各新增 100 分（共 -200 分），中间多余 1 笔 600 分被删并回滚 +600 分 => 净变动 +400 分
        assertEquals(wxBalBeforeCleanup + 400L, db.accountDao().findById(wx.id)!!.balanceCents)
        assertNotNull(db.transactionDao().findById(confirmedId))
        assertNotNull(db.transactionDao().findById(manualId))

        // 4. 财付通-零钱通 判内部转账
        assertEquals(TxType.TRANSFER, TransferRules.classifyType("财付通-零钱通", false))
    }

    @Test
    fun walletSyncTimeoutsPreserveSingleAndBatchLimits() {
        assertEquals(22_000L, WalletSyncCoordinator.SINGLE_STEP_TIMEOUT_MS)
        assertEquals(32_000L, WalletSyncCoordinator.ONE_TAP_STEP_TIMEOUT_MS)
        assertEquals(2, WalletSyncCoordinator.ONE_TAP_TARGETS.size)
    }

    @Test
    fun wechatSyncCleansCrossMinutePlaceholderDuplicateAndRollsBackBalance() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        db.accountDao().updateBalance(wx.id, 50_000L, ts(2026, 11, 30, 0, 0))

        // 11:53:00 已存在权威账单「风铃连锁折扣超市 -¥2.80」
        val billAt = ts(2026, 11, 30, 11, 53, 0)
        val billRow = WeChatBillRow(
            title = "风铃连锁折扣超市",
            kind = PaymentKind.PAYMENT,
            amountCents = 280L,
            occurredAt = billAt,
            dedupHash = DedupHash.txHashWithSeq(billAt, 280L, "风铃连锁折扣超市", 0),
        )
        WeChatAccessibilityCoordinator.handleBillRows(db, listOf(billRow), billAt + 1_000L)
        assertEquals(49_720L, db.accountDao().findById(wx.id)!!.balanceCents)

        // 11:54:01（跨分钟但在 ±2 分钟内）通知误记「支付 -¥2.80」
        val notifAt = ts(2026, 11, 30, 11, 54, 1)
        val dupTx = SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.WECHAT, PaymentKind.PAYMENT, 280L, "支付", "零钱", notifAt, PackageWhitelist.WECHAT, CaptureSource.WECHAT_NOTIF),
        )!!
        assertEquals(49_440L, db.accountDao().findById(wx.id)!!.balanceCents)

        // 再次同步单条账单「风铃连锁折扣超市 -¥2.80」（11:53:00）：放宽占位词边界，自动删掉「支付 -¥2.80」并回滚 ¥2.80
        WeChatAccessibilityCoordinator.handleBillRows(db, listOf(billRow), notifAt + 5_000L)
        assertEquals(null, db.transactionDao().findById(dupTx.id))
        assertEquals(49_720L, db.accountDao().findById(wx.id)!!.balanceCents)
    }

    @Test
    fun aaHeadcountToOneCancelsAaUnlessRepaymentExists() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val vm = LedgerViewModel(db, zone)
        val origin = SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.WECHAT, PaymentKind.PAYMENT, 10_000L, "聚餐", "零钱", ts(2026, 11, 30, 12, 0), PackageWhitelist.WECHAT, CaptureSource.WECHAT_NOTIF),
        )!!
        assertTrue(vm.splitAaByHeadcountInTx(origin.id, 2, ts(2026, 11, 30, 12, 1)))
        val afterSplit = db.transactionDao().findById(origin.id)!!
        val aaId = afterSplit.aaReceivableId!!
        assertEquals(5_000L, afterSplit.effectiveAmountCents)
        assertNotNull(db.ledgerExtrasDao().findAaReceivable(aaId))

        // 调至 headcount = 1 取消 AA
        assertTrue(vm.splitAaByHeadcountInTx(origin.id, 1, ts(2026, 11, 30, 12, 2)))
        val afterCancel = db.transactionDao().findById(origin.id)!!
        assertEquals(null, afterCancel.aaReceivableId)
        assertEquals(10_000L, afterCancel.effectiveAmountCents)
        assertEquals(null, db.ledgerExtrasDao().findAaReceivable(aaId))

        // 重新拆 2 人并绑定一笔已核销回款，再调 headcount = 1 应拒绝取消
        assertTrue(vm.splitAaByHeadcountInTx(origin.id, 2, ts(2026, 11, 30, 12, 3)))
        val aaId2 = db.transactionDao().findById(origin.id)!!.aaReceivableId!!
        val repay = SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.WECHAT, PaymentKind.RECEIPT_IN, 5_000L, "群收款", "零钱", ts(2026, 11, 30, 12, 5), PackageWhitelist.WECHAT, CaptureSource.WECHAT_NOTIF),
        )!!
        assertTrue(vm.linkAaRepaymentInTx(repay.id, aaId2))

        assertFalse(vm.splitAaByHeadcountInTx(origin.id, 1, ts(2026, 11, 30, 12, 6)))
        assertEquals(aaId2, db.transactionDao().findById(origin.id)!!.aaReceivableId)
        assertNotNull(db.ledgerExtrasDao().findAaReceivable(aaId2))
    }

    @Test
    fun updateTxRecordsDualKeyMemoryForFutureWithoutBatchUpdatingHistory() = runBlocking {
        val vm = LedgerViewModel(db, zone)
        val rawMerchant = "扫二维码付款 给闻枫"
        val t1 = SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.WECHAT, PaymentKind.PAYMENT, 1_200L, rawMerchant, "零钱", ts(2026, 11, 28, 9, 0), PackageWhitelist.WECHAT, CaptureSource.WECHAT_NOTIF),
        )!!
        val t2 = SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.WECHAT, PaymentKind.PAYMENT, 1_500L, rawMerchant, "零钱", ts(2026, 11, 29, 9, 0), PackageWhitelist.WECHAT, CaptureSource.WECHAT_NOTIF),
        )!!
        val t3 = SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.WECHAT, PaymentKind.PAYMENT, 1_800L, rawMerchant, "零钱", ts(2026, 11, 30, 9, 0), PackageWhitelist.WECHAT, CaptureSource.WECHAT_NOTIF),
        )!!

        // 编辑 t3：改名为「楼下小卖部」并归为 daily，默认勾选仅记住并同步以后同名新账单，绝不回改历史 t1/t2
        val outcome = vm.updateTxWithFutureInTx(t3.id, "daily", "楼下小卖部", applyToFuture = true, ts(2026, 11, 30, 9, 5))!!
        assertTrue(outcome.memoryUpdated)
        assertEquals(0, outcome.historyUpdatedCount)

        val stored3 = db.transactionDao().findById(t3.id)!!
        assertEquals(rawMerchant, stored3.merchantRaw)
        assertEquals("楼下小卖部", stored3.itemTitle)
        assertEquals("daily", stored3.categoryId)
        assertEquals(com.quietledger.app.core.model.ClassifyTier.TIER1_MEMORY, stored3.classifyTier)
        assertEquals(com.quietledger.app.core.model.ReviewStatus.USER_CONFIRMED, stored3.reviewStatus)

        for (hist in listOf(t1, t2)) {
            val row = db.transactionDao().findById(hist.id)!!
            assertEquals(rawMerchant, row.merchantRaw)
            assertEquals(hist.itemTitle, row.itemTitle)
            assertEquals(hist.categoryId, row.categoryId)
        }

        // 以原 merchantNormalized 为主键记录 alias + rawSample
        val normOld = com.quietledger.app.core.engine.classify.MerchantNormalizer.normalize(rawMerchant)
        val mem = db.ledgerExtrasDao().findMerchantMemory(normOld)!!
        assertEquals("daily", mem.categoryId)
        assertEquals("楼下小卖部", mem.displayAlias)
        assertEquals(rawMerchant, mem.rawSample)

        // 后续新入账「扫二维码付款 给闻枫」自动命中 daily 并使用别名，且不判新商户
        val t4 = SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.WECHAT, PaymentKind.PAYMENT, 900L, rawMerchant, "零钱", ts(2026, 11, 30, 10, 0), PackageWhitelist.WECHAT, CaptureSource.WECHAT_NOTIF),
        )!!
        assertEquals(rawMerchant, t4.merchantRaw)
        assertEquals("楼下小卖部", t4.itemTitle)
        assertEquals("daily", t4.categoryId)
        assertEquals(com.quietledger.app.core.model.ClassifyTier.TIER1_MEMORY, t4.classifyTier)
        assertFalse(t4.isFirstSeen)
    }
}
