package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.engine.notify.CmbParser
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.engine.payment.PaymentRouter
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 第 1 步核心接线修复回归测试：
 * 1. [QuietLedgerApp] 进程级共享库装配到 [LedgerCaptureBridge]，通知监听不连坐断库；
 * 2. [CrossSourceMerger] 规则 A（±60s 同金额跨源合并）双向不双记，招行裸扣款后到或先到均能合并；
 * 3. [SingleSourceLedger] 接入四级分类器 [com.quietledger.app.core.engine.classify.Classifier]（含商户记忆与红包兜底）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Step1CaptureWiringTest {

    private val t0 = 1_766_500_000_000L
    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        rulesJson = context.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
        LedgerCaptureBridge.install(db)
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
            db.accountDao().findByAccountKey("ALIPAY_BALANCE")?.let { db.accountDao().setEnabled(it.id, true) }
        }
    }

    @After
    fun tearDown() {
        LedgerCaptureBridge.uninstall(db)
        db.close()
    }

    private fun cmbEvent(text: String, postTime: Long = t0) =
        CmbParser.parse(NotificationPayload(PackageWhitelist.CMB, text = text, postTime = postTime)).first()

    private fun wechatIntent(text: String, postTime: Long = t0) =
        (PaymentRouter.route(NotificationPayload(PackageWhitelist.WECHAT, "微信支付", text, emptyList(), postTime))
            as CaptureDecision.DirectRecord).intent

    private suspend fun seedBalance(accountKey: String, cents: Long) {
        val id = db.accountDao().findByAccountKey(accountKey)!!.id
        db.accountDao().updateBalance(id, cents, t0 - 10_000L)
    }

    private suspend fun balanceOf(accountKey: String): Long? =
        db.accountDao().findByAccountKey(accountKey)!!.balanceCents

    @Test
    fun testQuietLedgerAppProvidesSharedDatabase() {
        val shared = QuietLedgerApp.sharedDatabase(context)
        assertNotNull(shared)
    }

    @Test
    fun testCrossSourceMergeCmbFirstThenWechatFillsMerchantWithoutDoubleCount() = runBlocking {
        seedBalance("CMB_4601", 100_00L)
        seedBalance("WECHAT_BALANCE", 50_00L)

        // 1) 招行裸扣款先到：商户名为空、待分类、扣招行余额。
        val cmbOut = CmbCaptureCoordinator.record(db, cmbEvent("您尾号4601的账户扣款人民币32.50元", t0), rulesJson, t0)
        assertTrue(cmbOut.inserted)
        assertEquals(1, db.transactionDao().count())
        assertEquals(67_50L, balanceOf("CMB_4601"))

        // 2) 8 秒后微信侧同金额支出到达：应命中规则 A 合并到招行行，补全商户并重分类为 dining，不插第二行、不扣微信零钱。
        val wechatOut = SingleSourceLedger.recordIntent(
            db,
            wechatIntent("支付成功 ¥32.50 商户名称：瑞幸咖啡 支付方式：零钱", t0 + 8_000L),
            rulesJson,
        )
        assertNull("跨源合并命中后不应新增第二笔流水", wechatOut)
        assertEquals("全表仍应只有 1 笔流水", 1, db.transactionDao().count())
        assertEquals("微信零钱不得被重复扣减", 50_00L, balanceOf("WECHAT_BALANCE"))

        val merged = db.transactionDao().findById(cmbOut.transactionId!!)!!
        assertEquals("瑞幸咖啡", merged.merchantRaw)
        assertEquals(EnrichmentState.CONTEXT_LINKED, merged.enrichmentState)
        assertEquals("dining", merged.categoryId)
        assertEquals(ClassifyTier.TIER2_RULE, merged.classifyTier)
        assertEquals(ReviewStatus.AUTO_CONFIRMED, merged.reviewStatus)
    }

    @Test
    fun testCrossSourceMergeWechatFirstThenCmbDoesNotDoubleCount() = runBlocking {
        seedBalance("CMB_4601", 100_00L)
        seedBalance("WECHAT_BALANCE", 50_00L)

        // 1) 微信侧先到。
        val wxTx = SingleSourceLedger.recordIntent(
            db,
            wechatIntent("支付成功 ¥28.00 商户名称：瑞幸咖啡 支付方式：零钱", t0),
            rulesJson,
        )
        assertNotNull(wxTx)

        // 2) 10 秒后招行扣款到达，仍不插第二行。先把扣款转到招行，后续以微信订单详情核实。
        val cmbOut = CmbCaptureCoordinator.record(db, cmbEvent("您尾号4601的账户扣款人民币28.00元", t0 + 10_000L), rulesJson, t0 + 10_000L)
        assertFalse("跨源合并命中不得记为新插入", cmbOut.inserted)
        assertTrue(cmbOut.deduplicated)
        assertEquals(wxTx!!.id, cmbOut.transactionId)
        assertEquals(1, db.transactionDao().count())
        assertEquals("招行只扣一次", 72_00L, balanceOf("CMB_4601"))
        assertEquals("微信先记的扣款必须退回", 50_00L, balanceOf("WECHAT_BALANCE"))

        val merged = db.transactionDao().findById(wxTx.id)!!
        assertEquals(db.accountDao().findByAccountKey("CMB_4601")!!.id, merged.accountId)
        assertEquals("瑞幸咖啡", merged.merchantRaw)
        assertEquals(EnrichmentState.ENRICHED, merged.enrichmentState)
    }

    @Test
    fun testCrossSourceOutside60sWindowRemainsIndependent() = runBlocking {
        val cmbOut = CmbCaptureCoordinator.record(db, cmbEvent("您尾号4601的账户扣款人民币15.00元", t0), rulesJson, t0)
        assertTrue(cmbOut.inserted)

        val wxTx = SingleSourceLedger.recordIntent(
            db,
            wechatIntent("支付成功 ¥15.00 商户名称：瑞幸咖啡 支付方式：零钱", t0 + 65_000L),
            rulesJson,
        )
        assertNotNull("超过 60 秒窗口应作为独立支出入库", wxTx)
        assertEquals(2, db.transactionDao().count())
    }

    @Test
    fun testSingleSourceLedgerClassifiesByMemoryRulesAndSocialFallback() = runBlocking {
        // 1) 命中内置 JSON 规则（瑞幸 → dining / TIER2_RULE / AUTO_CONFIRMED）
        val ruleTx = SingleSourceLedger.recordIntent(
            db,
            wechatIntent("支付成功 ¥12.00 商户名称：瑞幸咖啡 支付方式：零钱", t0),
            rulesJson,
        )!!
        assertEquals("dining", ruleTx.categoryId)
        assertEquals(ClassifyTier.TIER2_RULE, ruleTx.classifyTier)
        assertEquals(ReviewStatus.AUTO_CONFIRMED, ruleTx.reviewStatus)

        // 2) 命中商户记忆（TIER1_MEMORY / AUTO_CONFIRMED）
        db.ledgerExtrasDao().upsertMerchantMemory(
            MerchantMemoryEntity("楼下打印店", "shopping", 2, t0),
        )
        val memTx = SingleSourceLedger.recordIntent(
            db,
            wechatIntent("支付成功 ¥5.00 商户名称：楼下打印店 支付方式：零钱", t0 + 1_000L),
            rulesJson,
        )!!
        assertEquals("shopping", memTx.categoryId)
        assertEquals(ClassifyTier.TIER1_MEMORY, memTx.classifyTier)
        assertEquals(ReviewStatus.AUTO_CONFIRMED, memTx.reviewStatus)

        // 3) 未知商户保持未分类 + PENDING
        val unknownTx = SingleSourceLedger.recordIntent(
            db,
            wechatIntent("支付成功 ¥19.90 商户名称：某个陌生小店 支付方式：零钱", t0 + 2_000L),
            rulesJson,
        )!!
        assertEquals("uncategorized", unknownTx.categoryId)
        assertEquals(ClassifyTier.UNCLASSIFIED, unknownTx.classifyTier)
        assertEquals(ReviewStatus.PENDING, unknownTx.reviewStatus)

        // 4) 微信红包/转账个人昵称未命中规则时保留 social_transfer 并自动确认直落账单（不再进收件箱）
        val socialTx = SingleSourceLedger.recordIntent(
            db,
            wechatIntent("微信红包 发出 ¥6.66 收款人：张三", t0 + 3_000L),
            rulesJson,
        )!!
        assertEquals("social_transfer", socialTx.categoryId)
        assertEquals(ReviewStatus.AUTO_CONFIRMED, socialTx.reviewStatus)
    }
}
