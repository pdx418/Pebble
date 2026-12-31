package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.SeedData
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.fusion.FusionEngine
import com.quietledger.app.core.engine.fusion.FusionTx
import com.quietledger.app.core.engine.fusion.MergeResult
import com.quietledger.app.core.engine.fusion.MergeSkipReason
import com.quietledger.app.core.engine.ledger.TransferRules
import com.quietledger.app.core.engine.notify.CmbParser
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.engine.payment.AlipayParser
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.engine.wechat.WeChatBillRowParser
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime

/**
 * Batch 3 核心回归测试：
 * - #6 跨源合并角色位掩码与低可信支付宝「交易提醒」原子余额迁移
 * - #9 招行真实通知模板（鼓励金入账、在【支付宝-东北大学】校园卡充值）、收紧 creditTransferKeywords、targetAccountId == null 扣减
 * - #2 账单页同分钟同金额同商户 #k 序号去重
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Batch3CaptureAndDedupTest {

    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String

    @Before
    fun setUp() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .addCallback(com.quietledger.app.core.database.LegacyAccountFixture)
            .build()
        rulesJson = ctx.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
        LedgerCaptureBridge.installRules(rulesJson)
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
            listOf("ALIPAY_BALANCE", "NEU_CAMPUS").forEach { key ->
                db.accountDao().findByAccountKey(key)?.let { db.accountDao().setEnabled(it.id, true) }
            }
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun setBalance(accountKey: String, balanceCents: Long) {
        val acc = db.accountDao().findByAccountKey(accountKey)!!
        db.accountDao().updateBalance(acc.id, balanceCents, 1_700_000_000_000L)
    }

    @Test
    fun cmbEncouragementCreditParsesAsIncomeAndUpdatesBalance() = runBlocking {
        setBalance("CMB_4601", 100_000L)
        val payload = NotificationPayload(
            packageName = PackageWhitelist.CMB,
            title = "",
            text = "招商银行支付鼓励金已于2026年11月28日12:00成功入账至您的招商银行储蓄卡4601，人民币5.00元。",
            postTime = 1_764_302_400_000L,
        )
        val credits = CmbParser.parseCredits(payload)
        assertEquals(1, credits.size)
        assertEquals("4601", credits[0].cardLast4)
        assertEquals(500L, credits[0].amountCents)
        assertEquals("招商银行支付鼓励金", credits[0].merchantRaw)

        val outcome = CmbCaptureCoordinator.recordCredit(db, credits[0], rulesJson)
        val txId = outcome.transactionId!!
        assertTrue(txId > 0L)
        val tx = db.transactionDao().findById(txId)!!
        assertEquals(TxType.INCOME, tx.type)
        assertEquals(500L, tx.amountCents)
        assertEquals(100_500L, db.accountDao().findByAccountKey("CMB_4601")!!.balanceCents)
    }

    @Test
    fun alipayNotifyFirstThenCmbCampusTransferAtomicallyMigratesBalance() = runBlocking {
        setBalance("ALIPAY_BALANCE", 50_000L)
        setBalance("CMB_4601", 100_000L)
        setBalance("NEU_CAMPUS", 20_000L)

        val t0 = 1_764_300_120_000L // 与通知正文的北京时间 11:22 对齐。
        val alipayDecision = AlipayParser.parse(
            NotificationPayload(
                packageName = PackageWhitelist.ALIPAY,
                title = "交易提醒",
                text = "你有一笔100.00元的支出，点击领取35个支付宝积分。",
                postTime = t0,
            ),
        ).single() as CaptureDecision.DirectRecord

        val alipayTxId = LedgerCaptureBridge.persistPaymentInto(db, alipayDecision.intent)
        assertTrue(alipayTxId > 0L)
        assertEquals(40_000L, db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!.balanceCents)

        val cmbEvent = CmbParser.parse(
            NotificationPayload(
                packageName = PackageWhitelist.CMB,
                title = "交易提醒",
                text = "您账户4601于11月28日11:22在【支付宝-东北大学】发生快捷支付扣款，人民币100.00",
                postTime = t0 + 1_000L,
            ),
        ).single()
        assertEquals("支付宝-东北大学", cmbEvent.merchantRaw)

        val cmbOutcome = CmbCaptureCoordinator.record(db, cmbEvent, rulesJson)
        assertEquals(alipayTxId, cmbOutcome.transactionId)

        val allTxs = db.transactionDao().findBetween(0L, Long.MAX_VALUE)
        assertEquals(1, allTxs.size)
        val merged = allTxs.single()
        assertEquals(TxType.TRANSFER, merged.type)
        assertEquals(db.accountDao().findByAccountKey("CMB_4601")!!.id, merged.accountId)
        assertEquals(db.accountDao().findByAccountKey("NEU_CAMPUS")!!.id, merged.targetAccountId)
        assertEquals("支付宝-东北大学", merged.merchantRaw)
        assertEquals("支付宝-东北大学", merged.itemTitle)
        assertEquals("social_transfer", merged.categoryId)
        assertEquals(CaptureRole.PAYMENT_NOTIFY.bit or CaptureRole.BANK_NOTIFY.bit, merged.mergedRolesMask)

        assertEquals(50_000L, db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!.balanceCents)
        assertEquals(90_000L, db.accountDao().findByAccountKey("CMB_4601")!!.balanceCents)
        assertEquals(30_000L, db.accountDao().findByAccountKey("NEU_CAMPUS")!!.balanceCents)
    }

    @Test
    fun cmbCampusTransferFirstThenAlipayNotifyMergesWithoutDoubleCharge() = runBlocking {
        setBalance("ALIPAY_BALANCE", 50_000L)
        setBalance("CMB_4601", 100_000L)
        setBalance("NEU_CAMPUS", 20_000L)

        val t0 = 1_764_300_120_000L // 与通知正文的北京时间 11:22 对齐。
        val cmbEvent = CmbParser.parse(
            NotificationPayload(
                packageName = PackageWhitelist.CMB,
                title = "交易提醒",
                text = "您账户4601于11月28日11:22在【支付宝-东北大学】发生快捷支付扣款，人民币100.00",
                postTime = t0,
            ),
        ).single()
        val cmbOutcome = CmbCaptureCoordinator.record(db, cmbEvent, rulesJson)
        val cmbTxId = cmbOutcome.transactionId!!
        assertTrue(cmbTxId > 0L)

        val alipayDecision = AlipayParser.parse(
            NotificationPayload(
                packageName = PackageWhitelist.ALIPAY,
                title = "交易提醒",
                text = "你有一笔100.00元的支出，点击领取35个支付宝积分。",
                postTime = t0 + 2_000L,
            ),
        ).single() as CaptureDecision.DirectRecord

        LedgerCaptureBridge.persistPaymentInto(db, alipayDecision.intent)
        val rows = db.transactionDao().findBetween(0L, Long.MAX_VALUE)
        assertEquals(1, rows.size)
        assertEquals(cmbTxId, rows.single().id)
        assertEquals(CaptureRole.BANK_NOTIFY.bit or CaptureRole.PAYMENT_NOTIFY.bit, rows.single().mergedRolesMask)
        assertEquals(50_000L, db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!.balanceCents)
        assertEquals(90_000L, db.accountDao().findByAccountKey("CMB_4601")!!.balanceCents)
        assertEquals(30_000L, db.accountDao().findByAccountKey("NEU_CAMPUS")!!.balanceCents)
    }

    @Test
    fun campusDebitDoesNotAbsorbAnUnrelatedAlipayPaymentAtDeliveryTime() = runBlocking {
        setBalance("ALIPAY_BALANCE", 50_000L)
        setBalance("CMB_4601", 100_000L)
        setBalance("NEU_CAMPUS", 20_000L)
        val delivered = 1_764_304_440_000L // 北京时间 12:34，晚于充值 72 分钟。
        val payment = AlipayParser.parse(NotificationPayload(PackageWhitelist.ALIPAY,
            "交易提醒", "你有一笔100.00元的支出，点击领取35个支付宝积分。", postTime = delivered))
            .single() as CaptureDecision.DirectRecord
        LedgerCaptureBridge.persistPaymentInto(db, payment.intent)
        val event = CmbParser.parse(NotificationPayload(PackageWhitelist.CMB, "交易提醒",
            "您账户4601于11月28日11:22在【支付宝-东北大学】发生快捷支付扣款，人民币100.00",
            postTime = delivered + 1_000)).single()
        assertEquals(1_764_300_120_000L, event.occurredAt)
        assertTrue(CmbCaptureCoordinator.record(db, event, rulesJson).inserted)
        assertEquals(2, db.transactionDao().count())
        assertEquals(40_000L, db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!.balanceCents)
        assertEquals(90_000L, db.accountDao().findByAccountKey("CMB_4601")!!.balanceCents)
        assertEquals(30_000L, db.accountDao().findByAccountKey("NEU_CAMPUS")!!.balanceCents)
    }

    @Test
    fun creditTransferKeywordsStayTightAndBalanceMovesWorks() {
        assertEquals(TxType.INCOME, TransferRules.classifyType("工资转入", isCredit = true))
        assertEquals(TxType.INCOME, TransferRules.classifyType("朋友汇入", isCredit = true))
        assertEquals(TxType.INCOME, TransferRules.classifyType("微信支付商户结算", isCredit = true))
        assertEquals(TxType.TRANSFER, TransferRules.classifyType("支付宝提现", isCredit = true))
        assertEquals(TxType.TRANSFER, TransferRules.classifyType("网银在线钱包", isCredit = true))

        val tx = Transaction(
            id = 1L,
            type = TxType.TRANSFER,
            amountCents = 2_000L,
            effectiveAmountCents = 2_000L,
            accountId = 10L,
            targetAccountId = 20L,
            merchantRaw = "支付宝提现",
            merchantNormalized = "支付宝提现",
            itemTitle = "支付宝提现",
            categoryId = SeedData.CATEGORY_UNCATEGORIZED,
            classifyTier = ClassifyTier.TIER2_RULE,
            reviewStatus = ReviewStatus.AUTO_CONFIRMED,
            enrichmentState = EnrichmentState.RAW,
            dedupHash = "h",
            occurredAt = 1_700_000_000_000L,
            createdAt = 1_700_000_000_000L,
        )
        val moves = TransferRules.balanceMoves(tx)
        assertEquals(
            listOf(TransferRules.BalanceMove(10L, -2_000L), TransferRules.BalanceMove(20L, 2_000L)),
            moves,
        )
    }

    @Test
    fun roleBitmaskBlocksDuplicateRoleAndAllowsComplementaryEcommerce() {
        val base = FusionTx(
            id = 1L,
            amountCents = 3_500L,
            occurredAt = 1_700_000_000_000L,
            source = CaptureSource.CMB_APP_NOTIF,
            merchantRaw = "支付宝-商户",
            mergedRolesMask = CaptureRole.BANK_NOTIFY.bit or CaptureRole.PAYMENT_PAGE.bit,
        )
        val secondPayPage = FusionTx(
            id = 0L,
            amountCents = 3_500L,
            occurredAt = 1_700_000_010_000L,
            source = CaptureSource.ALIPAY_A11Y,
            merchantRaw = "瑞幸咖啡",
            mergedRolesMask = CaptureRole.PAYMENT_PAGE.bit,
        )
        val blocked = FusionEngine.tryMergeCrossSource(secondPayPage, listOf(base))
        assertTrue(blocked is MergeResult.Independent)
        assertEquals(MergeSkipReason.SOURCE_NOT_COMPLEMENTARY, (blocked as MergeResult.Independent).reason)

        val ecommerce = FusionTx(
            id = 0L,
            amountCents = 3_500L,
            occurredAt = 1_700_000_015_000L,
            source = CaptureSource.PDD_NOTIF,
            merchantRaw = "拼多多订单",
            mergedRolesMask = CaptureRole.ECOMMERCE.bit,
        )
        val allowed = FusionEngine.tryMergeCrossSource(ecommerce, listOf(base))
        assertTrue(allowed is MergeResult.Merged)
        assertEquals(
            CaptureRole.BANK_NOTIFY.bit or CaptureRole.PAYMENT_PAGE.bit or CaptureRole.ECOMMERCE.bit,
            (allowed as MergeResult.Merged).tx.mergedRolesMask,
        )
    }

    @Test
    fun sameMinuteSameAmountSameMerchantGetsSeqDedupAcrossBillParsers() {
        val pageAt = LocalDateTime.of(2026, 11, 28, 15, 0)
            .atZone(LedgerZone.current).toInstant().toEpochMilli()

        val wechatLabels = listOf(
            "支出￥30.00",
            "瑞幸咖啡,11月28日10点0分,支出15.00元,按钮。",
            "瑞幸咖啡,11月28日10点0分,支出15.00元,已全額退款,按钮。",
        )
        val wechatPage1 = WeChatBillRowParser.parse(wechatLabels, pageAt, LedgerZone.current)
        val wechatPage2 = WeChatBillRowParser.parse(wechatLabels, pageAt, LedgerZone.current)
        assertEquals(2, wechatPage1.rows.size)
        assertNotEquals(wechatPage1.rows[0].dedupHash, wechatPage1.rows[1].dedupHash)
        assertTrue(wechatPage1.rows[1].dedupHash.endsWith("#1"))
        assertEquals(wechatPage1.rows.map { it.dedupHash }, wechatPage2.rows.map { it.dedupHash })
        assertEquals(
            DedupHash.txHash(wechatPage1.rows[0].occurredAt, 1500L, "瑞幸咖啡"),
            wechatPage1.rows[0].dedupHash,
        )

        val alipayLabels = listOf(
            "2026年11月",
            "全部",
            "瑞幸咖啡，-15.00元，付款成功，餐饮美食，支付宝余额，11-28 10:00",
            "瑞幸咖啡，-15.00元，自動扣款成功，餐饮美食，支付宝余额，11-28 10:00",
        )
        val alipayPage = AlipayBillPageParser.parse(alipayLabels, pageAt, LedgerZone.current)
        assertEquals(2, alipayPage.rows.size)
        assertTrue(alipayPage.rows[1].dedupHash.endsWith("#1"))
    }

    @Test
    fun selfAppHomeScreenIsNeverParsedAsWeChatBillPage() {
        val homeTexts = listOf(
            "总净资产", "3,456.78",
            "余额本地维护", "2,800.00",
            "微信零钱", "105.23",
            "支付宝余额", "0.01",
            "首页", "账单", "收件箱", "我的",
        )
        assertTrue(
            !com.quietledger.app.core.engine.wechat.WeChatBillParser.looksLikeBillPage(homeTexts),
        )
        assertEquals(
            0,
            com.quietledger.app.core.engine.wechat.WeChatBillParser.parseNodes(homeTexts, 1_764_304_440_000L).size,
        )
    }

    @Test
    fun weChatNavNavigatorWalksMeServicesWalletBillInOrder() {
        val now = 1_764_304_440_000L
        assertEquals(
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.Target.ME_TAB,
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.nextTarget(
                listOf("微信", "通讯录", "发现", "我"), now,
            ),
        )
        assertEquals(
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.Target.SERVICES,
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.nextTarget(
                listOf("微信号", "服务", "收藏", "朋友圈", "卡包", "设置", "我"), now,
            ),
        )
        assertEquals(
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.Target.WALLET,
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.nextTarget(
                listOf("服务", "收付款", "钱包", "腾讯服务"), now,
            ),
        )
        assertEquals(
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.Target.BILL,
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.nextTarget(
                listOf("钱包", "账单", "零钱", "零钱通", "银行卡"), now,
            ),
        )
        assertEquals(
            null,
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.nextTarget(
                listOf("账单", "支出￥312.45", "瑞幸咖啡,11月28日10点0分,支出15.00元,按钮。"), now,
            ),
        )
        assertEquals(
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.Target.SERVICES,
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.nextTarget(
                listOf("服務", "收藏", "相簿", "小店與卡包", "貼圖市集", "設定", "微信", "通訊錄", "發現", "我"), now,
            ),
        )
        assertEquals(
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.Target.WALLET,
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.nextTarget(
                listOf("服務", "收付款", "錢包", "騰訊服務"), now,
            ),
        )
        assertEquals(
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.Target.BILL,
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.nextTarget(
                listOf("錢包", "賬單", "零錢", "零錢通", "銀行卡"), now,
            ),
        )
        assertEquals(
            null,
            com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.nextTarget(
                listOf("群聊", "你好", "在吗"), now,
            ),
        )
    }

    @Test
    fun sameMinuteSameAmountTwoTxsPersistBothViaAlipayAndWeChatWritersAndIdempotentOnRescan() = runBlocking {
        setBalance("ALIPAY_BALANCE", 50_000L)
        setBalance("WECHAT_BALANCE", 50_000L)
        val pageAt = LocalDateTime.of(2026, 11, 28, 15, 0)
            .atZone(LedgerZone.current).toInstant().toEpochMilli()

        // 1) 支付宝同分钟同金额同商户 2 笔：必须落库 2 条，重扫幂等跳过 2 条
        val alipayLabels = listOf(
            "2026年11月",
            "全部",
            "瑞幸咖啡，-15.00元，付款成功，餐饮美食，支付宝余额，11-28 10:00",
            "瑞幸咖啡，-15.00元，自動扣款成功，餐饮美食，支付宝余额，11-28 10:00",
        )
        val aliRows = AlipayBillPageParser.parse(alipayLabels, pageAt, LedgerZone.current).rows
        val aliFirst = com.quietledger.app.feature.capture.accessibility.AlipayBillWriter.write(db, aliRows, rulesJson, pageAt)
        assertEquals(2, aliFirst.inserted)
        val aliRescan = com.quietledger.app.feature.capture.accessibility.AlipayBillWriter.write(db, aliRows, rulesJson, pageAt)
        assertEquals(0, aliRescan.inserted)
        assertEquals(2, aliRescan.skipped)

        // 2) 微信同分钟同金额同商户 2 笔：必须落库 2 条且扣两次零钱，重扫幂等跳过
        val occurredAt = LocalDateTime.of(2026, 11, 28, 10, 5)
            .atZone(LedgerZone.current).toInstant().toEpochMilli()
        val wxRows = listOf(
            com.quietledger.app.core.engine.wechat.WeChatBillRow(
                title = "蜜雪冰城",
                kind = com.quietledger.app.core.engine.payment.PaymentKind.PAYMENT,
                amountCents = 800L,
                occurredAt = occurredAt,
                dedupHash = DedupHash.txHashWithSeq(occurredAt, 800L, "蜜雪冰城", 0),
            ),
            com.quietledger.app.core.engine.wechat.WeChatBillRow(
                title = "蜜雪冰城",
                kind = com.quietledger.app.core.engine.payment.PaymentKind.PAYMENT,
                amountCents = 800L,
                occurredAt = occurredAt,
                dedupHash = DedupHash.txHashWithSeq(occurredAt, 800L, "蜜雪冰城", 1),
            ),
        )
        val wxFirst = com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator.handleBillRows(db, wxRows, pageAt)
        assertEquals(2, wxFirst.count { it.created })
        assertEquals(48_400L, db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.balanceCents)

        val wxRescan = com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator.handleBillRows(db, wxRows, pageAt)
        assertEquals(0, wxRescan.count { it.created })
        assertEquals(48_400L, db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.balanceCents)
    }

    @Test
    fun convertCampusTransferToExpenseRollsBackTargetAndUpdatesNetExpense() = runBlocking {
        setBalance("CMB_4601", 100_000L)
        setBalance("NEU_CAMPUS", 20_000L)
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!

        val cmbEvent = CmbParser.parse(
            NotificationPayload(
                packageName = PackageWhitelist.CMB,
                title = "交易提醒",
                text = "您账户4601于11月28日11:22在【支付宝-东北大学】发生快捷支付扣款，人民币100.00",
                postTime = 1_764_304_440_000L,
            ),
        ).single()
        val txId = CmbCaptureCoordinator.record(db, cmbEvent, rulesJson).transactionId!!
        assertEquals(90_000L, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals(30_000L, db.accountDao().findById(campus.id)!!.balanceCents)

        val vm = com.quietledger.app.feature.ledger.ledger.LedgerViewModel(db, LedgerZone.current)
        assertTrue(vm.convertTransferToExpenseInTx(txId, 1_764_304_441_000L))
        val converted = db.transactionDao().findById(txId)!!
        assertEquals(TxType.EXPENSE, converted.type)
        assertEquals(null, converted.targetAccountId)
        assertEquals(10_000L, converted.effectiveAmountCents)
        assertEquals(ReviewStatus.USER_CONFIRMED, converted.reviewStatus)
        assertEquals(90_000L, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals(20_000L, db.accountDao().findById(campus.id)!!.balanceCents)
    }
}
