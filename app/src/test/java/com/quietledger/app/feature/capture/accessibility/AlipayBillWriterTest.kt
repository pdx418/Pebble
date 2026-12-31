package com.quietledger.app.feature.capture.accessibility

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.engine.payment.AlipayPayment
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.feature.capture.SingleSourceLedger
import com.quietledger.app.feature.ledger.ledger.TxRemovalLedger
import com.quietledger.app.feature.capture.LedgerCaptureBridge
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
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlipayBillWriterTest {

    private lateinit var appContext: Context
    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String
    private val zone = ZoneId.of("Asia/Shanghai")
    private val pageAt = LocalDateTime.of(2026, 11, 28, 18, 0).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        CategoryRulesSource.resetForTest()
        appContext = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(appContext, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .addCallback(com.quietledger.app.core.database.LegacyAccountFixture)
            .build()
        kotlinx.coroutines.runBlocking {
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
        rulesJson = appContext.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
        LedgerCaptureBridge.installRules(rulesJson)
    }

    @After
    fun tearDown() {
        CategoryRulesSource.resetForTest()
        db.close()
    }

    private fun bill(method: String = "", time: String = "13:15") = AlipayBillPageParser.parse(
        listOf("2026年11月", "青竹书店，-12.00元，$method，购物，，11-28 $time"), pageAt, zone,
    ).rows.single()

    private suspend fun prepareAccounts(): Pair<Long, Long> {
        val wallet = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!.id
        val bank = db.accountDao().findByAccountKey("CMB_4601")!!.id
        for (id in listOf(wallet, bank)) db.accountDao().updateBalance(id, 10_000L, pageAt)
        return wallet to bank
    }

    private suspend fun bankDebit(row: AlipayBillPageParser.Row, name: String) {
        com.quietledger.app.feature.capture.CmbCaptureCoordinator.record(
            db, com.quietledger.app.core.engine.notify.NotifyEvent.CmbDebit(
                cardLast4 = "4601", amountCents = row.amountCents, merchantRaw = name,
                occurredAt = row.occurredAt + 12_000L, packageName = "cmb.pb", isRepayment = false,
            ), rulesJson,
        )
    }

    private fun identified(
        row: AlipayBillPageParser.Row, number: Int = 1, name: String = "星河餐厅",
        method: String = "招商銀行儲蓄卡（4601）", seconds: Long = 63L,
    ) = row.copy(payment = requireNotNull(AlipayPayment.parse(
        row, row.occurredAt + seconds * 1000, "-12.00", method, number.toString().padStart(28, '1'),
        name, row.merchantRaw, success = true, refunded = false,
    )))

    @Test fun listWithoutPayeeCannotResolveCrossMinuteBankOrder() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val row = bill(time = "10:31")
        bankDebit(row.copy(occurredAt = row.occurredAt + 50_000L), "星河餐厅")
        repeat(2) { AlipayBillWriter.write(db, listOf(row), rulesJson) }
        assertEquals(row.billKey, db.transactionDao().reviews().single().dedupHash)
        val original = db.transactionDao().findBetween(0, pageAt).single()
        db.transactionDao().updateExcludeFromBudget(original.id, true)
        val manual = db.transactionDao().findById(original.id)!!
        val verified = identified(row)
        assertEquals(1, AlipayBillWriter.write(db, listOf(verified), rulesJson).linked)
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(manual.copy(alipayBillKey = verified.billKey,
            reviewStatus = ReviewStatus.AUTO_CONFIRMED), db.transactionDao().findById(original.id))
        db.transactionDao().purgeResolvedReviews(pageAt + 1)
        val renamed = verified.copy(merchantRaw = "新文案", dedupHash = "different-position")
        assertEquals(0, AlipayBillWriter.write(db, listOf(renamed), rulesJson).linked)
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(1, db.transactionDao().count())
        assertEquals(8_800L, db.accountDao().findById(bank)!!.balanceCents)
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
    }

    @Test fun differingNamesRequireRealLinkedReceiptAndExactCard() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val listed = bill()
        bankDebit(listed, "已编辑的商户")
        val tx = db.transactionDao().findBetween(0, pageAt).single()
        val wrong = identified(listed, 2, method = "平安银行(5012)", seconds = 12)
        val correct = identified(listed, 3, seconds = 13)
        val event = RawCaptureEventEntity(eventKind = "CMB_DEBIT", source = CaptureSource.CMB_APP_NOTIF,
            packageName = "cmb.pb", rawTextSanitized = "储蓄卡尾号4601", parsedAmountCents = 1200L,
            linkedTransactionId = tx.id, capturedAt = tx.occurredAt)
        db.rawCaptureEventDao().insert(event.copy(eventKind = "CSV_IMPORT"))
        assertEquals(2, AlipayBillWriter.write(db, listOf(wrong, correct), rulesJson).held)
        db.rawCaptureEventDao().insert(event)
        assertEquals(1, AlipayBillWriter.write(db, listOf(wrong, correct), rulesJson).linked)
        assertEquals(wrong.billKey, db.transactionDao().reviews().single().dedupHash)
        assertEquals(tx.copy(alipayBillKey = correct.billKey,
            reviewStatus = ReviewStatus.AUTO_CONFIRMED), db.transactionDao().findById(tx.id))
        assertEquals(8_800L, db.accountDao().findById(bank)!!.balanceCents)
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
    }

    @Test fun identicalListRowsUseDistinctOrdersAndReplayInAnyOrder() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val listed = bill()
        val a = identified(listed, 2, method = "餘額", seconds = 22)
        val b = identified(listed, 3, method = "余额", seconds = 25)
        assertEquals(2, AlipayBillWriter.write(db, listOf(a, b, a), rulesJson).inserted)
        assertEquals(0, AlipayBillWriter.write(db, listOf(b, a), rulesJson).inserted)
        assertEquals(2, db.transactionDao().count())
        assertEquals(7_600L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(10_000L, db.accountDao().findById(bank)!!.balanceCents)
    }

    @Test fun ambiguousBankPairAndWrongChannelDoNotRepost() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val row = bill()
        bankDebit(row, "星河餐厅")
        val tx = db.transactionDao().findBetween(0, pageAt).single()
        db.transactionDao().insert(tx.copy(id = 0L, occurredAt = tx.occurredAt + 3000, dedupHash = "twin"))
        val order = identified(row)
        repeat(2) { assertEquals(1, AlipayBillWriter.write(db, listOf(order), rulesJson).held) }
        assertEquals(1, db.transactionDao().reviews().size)
        assertEquals(2, db.transactionDao().count())
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(8_800L, db.accountDao().findById(bank)!!.balanceCents)
    }

    @Test fun firstMonthIncludesMidnightAndSurvivesInterruptedSyncAndNewYear() = runBlocking {
        prepareAccounts()
        val prefs = appContext.getSharedPreferences("range_regression", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val start = AlipayPayment.parseTime("2025-12-01 00:00:00")!!
        val january = AlipayPayment.parseTime("2026-01-03 06:00:00")!!
        fun entry(title: String, day: String, time: String) =
            listOf(title, "-12.00", "支出12.00元", day, time)
        val midnight = entry("月初书摊", "12-01", "00:00")
        val previous = entry("上月书摊", "11-30", "23:59")
        val header = listOf("全部", "2025年12月")
        val first = AlipayIncremental(prefs, false)
        val initial = first.scan(db, header + midnight, start + 60_000, rulesJson, false) {
            error("未读完列表时不可打开详情")
        }
        assertEquals(1, initial.fresh)
        assertFalse(initial.reachedBoundary)
        assertEquals(null, first.finish(AlipaySyncReport(partial = true), start + 60_000))
        assertFalse(prefs.contains("completeAt"))
        for (deep in listOf(false, true)) {
            val seen = mutableListOf<Long>()
            val retry = AlipayIncremental(prefs, deep)
            val scanned = retry.scan(db, header + midnight + previous, january, rulesJson, false) {
                seen += it.occurredAt
                identified(it, 7, method = "余额").payment
            }
            assertEquals(listOf(start), seen)
            assertEquals(1, scanned.fresh)
            assertTrue(scanned.reachedBoundary)
            assertEquals(null, retry.finish(AlipaySyncReport(), january))
            assertEquals(1, db.transactionDao().count())
        }
        val newPrefs = appContext.getSharedPreferences("first_use_january", Context.MODE_PRIVATE)
        newPrefs.edit().clear().commit()
        val fresh = AlipayIncremental(newPrefs, false)
        val older = fresh.scan(db, header + midnight, january, rulesJson, false) {
            error("新用户不得回查首次核对月份之前的流水")
        }
        assertEquals(0, older.fresh)
        assertTrue(older.reachedBoundary)
    }

    @Test fun incrementalOnlyRevisitsUnseenOrdersAndRespectsFirstMonth() = runBlocking {
        prepareAccounts()
        val prefs = appContext.getSharedPreferences("test_incremental", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val now = AlipayPayment.parseTime("2026-12-27 14:10:10")!!
        fun item(day: String, n: Int) = listOf("青竹书店$n", "-12.00", "支出12.00元", "购物", day, "10:31")
        val frame = listOf("全部", "2026年12月") + (1..4).flatMap { item("12-0" + (5 - it), it) }
        val older = item("11-30", 9)
        val clicks = mutableListOf<Int>()
        suspend fun run(labels: List<String>, deep: Boolean = false): Int {
            val session = AlipayIncremental(prefs, deep)
            val page = session.scan(db, labels, now, rulesJson, false) { row ->
                val n = row.merchantRaw.last().digitToInt()
                clicks += n
                identified(row, n + 2, method = "余额").payment
            }
            assertTrue(page.reachedBoundary)
            assertEquals(null, session.finish(AlipaySyncReport(), now))
            return page.outcome.inserted
        }
        assertEquals(4, run(frame + older))
        assertEquals(listOf(4, 3, 2, 1), clicks)
        clicks.clear()
        assertEquals(0, run(frame))
        assertTrue(clicks.isEmpty())
        val recent = listOf("全部", "2026年12月") + item("12-05", 5) + frame.drop(2)
        assertEquals(1, run(recent))
        assertEquals(listOf(5), clicks)
        clicks.clear()
        assertEquals(0, run(recent + older, deep = true))
        assertEquals(listOf(4, 3, 2, 1, 5), clicks)
        assertEquals(5, db.transactionDao().count())
        assertEquals(4_000L, db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!.balanceCents)
        clicks.clear()
        TxRemovalLedger.remove(db, db.transactionDao().findBetween(0, now).first().id)
        assertEquals(1, run(recent + older))
        assertTrue(5 in clicks)
        assertEquals(5, db.transactionDao().count())
    }

    @Test fun waitForFullListBeforeCheckingDetailsInReverse() = runBlocking {
        prepareAccounts()
        val prefs = appContext.getSharedPreferences("test_late_page", Context.MODE_PRIVATE)
        val now = AlipayPayment.parseTime("2026-12-27 14:10:10")!!
        val first = listOf("全部", "2026年12月", "书店", "-12.00", "支出12.00元", "12-02", "11:29")
        val session = AlipayIncremental(prefs, false)
        val patrol = AlipayPatrol(32).also { it.incremental = session }
        repeat(5) { i ->
            val page = session.scan(db, first + "加載中", now, rulesJson, false) {
                error("加载过程中不能打开详情")
            }
            assertFalse(page.reachedBoundary)
            assertEquals(if (i == 3) AlipayPatrol.Action.SCROLL else AlipayPatrol.Action.WAIT,
                patrol.page(page, false))
        }
        assertEquals(0, db.transactionDao().count())
        val last = first + listOf("超市", "-12.00", "支出12.00元", "12-01", "12:30",
            "旧账", "-12.00", "支出12.00元", "11-30", "17:22")
        val clicks = mutableListOf<String>()
        val page = session.scan(db, last, now, rulesJson, false) {
            clicks += it.merchantRaw
            identified(it, clicks.size + 4, method = "余额").payment
        }
        assertEquals(AlipayPatrol.Action.STOP, patrol.page(page, false))
        assertEquals(listOf("超市", "书店"), clicks)
        assertEquals(2, patrol.report.read)
        assertEquals(2, db.transactionDao().count())
        assertEquals(null, session.finish(patrol.report, now))
        assertTrue(prefs.contains("completeAt"))
    }

    @Test fun recheckMissedItemFromOppositeSideOnlyOnceAndResumeUnresolvedOrder() = runBlocking {
        prepareAccounts()
        val prefs = appContext.getSharedPreferences("test_detail_recheck", Context.MODE_PRIVATE)
        val now = AlipayPayment.parseTime("2026-12-27 14:10:10")!!
        val labels = listOf("全部", "2026年12月", "新订单", "-12.00", "支出12.00元", "12-11", "16:52",
            "原订单", "-12.00", "支出12.00元", "12-06", "17:47", "旧订单", "-12.00", "支出12.00元", "12-02", "22:46")
        val clicks = mutableListOf<String>()
        val session = AlipayIncremental(prefs, false)
        session.scan(db, labels, now, rulesJson, true) {
            clicks += it.merchantRaw
            if (it.merchantRaw == "原订单") null
            else identified(it, if (it.merchantRaw == "新订单") 5 else 6, method = "余额").payment
        }
        assertEquals(listOf("旧订单", "原订单", "新订单", "原订单"), clicks)
        assertNotNull(session.finish(AlipaySyncReport(), now))
        assertFalse(prefs.contains("completeAt"))
        assertEquals(2, db.transactionDao().count())
        clicks.clear()
        val resumed = AlipayIncremental(prefs, false)
        val result = resumed.scan(db, labels, now, rulesJson, true) {
            clicks += it.merchantRaw
            identified(it, 7, method = "余额").payment
        }
        assertEquals(listOf("原订单"), clicks)
        assertEquals(1, result.outcome.inserted)
        assertEquals(null, resumed.finish(AlipaySyncReport(), now))
        assertEquals(3, db.transactionDao().count())
        assertEquals(6_400L, db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!.balanceCents)
    }

    @Test fun clippedOrInterruptedPageCannotAdvanceIncrementalScan() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val prefs = appContext.getSharedPreferences("test_incomplete", Context.MODE_PRIVATE)
        val now = AlipayPayment.parseTime("2026-12-27 14:10:10")!!
        val labels = listOf("全部", "2026年12月", "书店", "-12.00", "支出12.00元", "12-01", "23:59")
        val run = AlipayIncremental(prefs, false)
        val missed = run.scan(db, labels, now, rulesJson, true) { null }
        assertEquals(1, missed.fresh)
        assertEquals(0, db.transactionDao().count())
        assertNotNull(run.finish(AlipaySyncReport(), now))
        assertFalse(prefs.contains("completeAt"))
        val retry = run.scan(db, labels, now, rulesJson, true) { identified(it).payment }
        assertEquals(0, retry.fresh)
        assertEquals(0, retry.outcome.held)
        assertEquals(1, retry.outcome.inserted)
        assertEquals(bank, db.transactionDao().findBetween(0, now).single().accountId)
        assertEquals(8800L, db.accountDao().findById(bank)!!.balanceCents)
        assertEquals(10000L, db.accountDao().findById(wallet)!!.balanceCents)
        run.finish(AlipaySyncReport(partial = true), now)
        assertFalse(prefs.contains("completeAt"))
    }

    @Test fun lateCmbAndAlipayNoticesAfterVerifiedCardOrderDoNotSpendTwice() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val row = bill()
        val order = identified(row, name = row.merchantRaw, seconds = 12)
        assertEquals(1, AlipayBillWriter.write(db, listOf(order), rulesJson).inserted)
        val dao = db.transactionDao()
        val original = dao.findByAlipayBill(order.billKey)!!
        assertEquals(bank, original.accountId)
        val intent = PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, row.amountCents, row.merchantRaw,
            "", row.occurredAt + 65_000L, PackageWhitelist.ALIPAY)
        repeat(2) { SingleSourceLedger.recordIntent(db, intent, rulesJson) }
        repeat(2) { bankDebit(row.copy(occurredAt = row.occurredAt + 22_000L), "支付宝-青竹书店") }
        assertEquals(0, AlipayBillWriter.write(db, listOf(order), rulesJson).inserted)
        assertEquals(original.id, dao.findBetween(0, pageAt).single().id)
        assertEquals(8800L, db.accountDao().findById(bank)!!.balanceCents)
        assertEquals(10000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun verifiedCmbOrderKeepsExplicitBalanceAndOtherChannelPurchasesSeparate() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val row = bill()
        val fromWallet = walletNotice(row)!!
        bankDebit(row, "财付通-微信支付-青竹书店")
        val order = identified(row, name = row.merchantRaw, seconds = 31)
        assertEquals(1, AlipayBillWriter.write(db, listOf(order), rulesJson).inserted)
        val dao = db.transactionDao()
        assertEquals(wallet, dao.findById(fromWallet.id)!!.accountId)
        assertEquals(bank, dao.findByAlipayBill(order.billKey)!!.accountId)
        assertEquals(3, dao.count())
        assertEquals(7600L, db.accountDao().findById(bank)!!.balanceCents)
        assertEquals(8800L, db.accountDao().findById(wallet)!!.balanceCents)
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun disabledCardIsRetriedOnReactivationWithoutReopeningBoundOrders() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        db.accountDao().setEnabled(bank, false)
        val prefs = appContext.getSharedPreferences("test_bank_refresh", Context.MODE_PRIVATE)
        val now = AlipayPayment.parseTime("2026-12-27 14:10:10")!!
        val labels = listOf("全部", "2026年12月") + (1..4).flatMap {
            listOf("青竹书店$it", "-12.00", "支出12.00元", "购物", "12-0" + (5 - it), "10:31")
        }
        val clicks = mutableListOf<Int>()
        suspend fun scan() {
            val sync = AlipayIncremental(prefs, false)
            sync.scan(db, labels, now, rulesJson, true) { row ->
                val n = row.merchantRaw.last().digitToInt()
                clicks += n
                identified(row, n + 2, method = if (n == 2) "招商银行(4601)" else "余额").payment
            }
            assertEquals(null, sync.finish(AlipaySyncReport(), now))
        }
        scan()
        assertEquals(1, db.transactionDao().reviews().size)
        clicks.clear()
        scan()
        assertTrue(clicks.isEmpty())
        db.accountDao().setEnabled(bank, true)
        scan()
        assertEquals(listOf(2), clicks)
        assertEquals(4, db.transactionDao().count())
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(8800L, db.accountDao().findById(bank)!!.balanceCents)
        assertEquals(6400L, db.accountDao().findById(wallet)!!.balanceCents)
        clicks.clear()
        scan()
        assertTrue(clicks.isEmpty())
    }
    @Test fun mergedBankBillSurvivesDisableAndRescan() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val row = bill()
        bankDebit(row, row.merchantRaw)
        assertEquals(0, AlipayBillWriter.write(db, listOf(row), rulesJson).inserted)
        db.accountDao().setEnabled(bank, false)
        db.transactionDao().purgeResolvedReviews(pageAt + 1)
        assertEquals(0, AlipayBillWriter.write(db, listOf(row), rulesJson).inserted)
        assertEquals(1, db.transactionDao().count())
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(8_800L, db.accountDao().findById(bank)!!.balanceCents)
    }

    @Test fun differentMerchantAndExplicitBalanceMustNotHijackBank() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val row = bill("余额宝")
        bankDebit(row, "松林面馆")
        assertEquals(1, AlipayBillWriter.write(db, listOf(row), rulesJson).inserted)
        assertEquals("松林面馆", db.transactionDao().findBetween(0L, pageAt).single { it.accountId == bank }.merchantRaw)
        assertEquals(8_800L, db.accountDao().findById(wallet)!!.balanceCents)
    }

    @Test fun unrelatedPurchaseCannotReplaceNamedBankMerchant() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val row = bill()
        bankDebit(row, "松林面馆")
        AlipayBillWriter.write(db, listOf(row), rulesJson)
        assertEquals("松林面馆", db.transactionDao().findBetween(0L, pageAt).single { it.accountId == bank }.merchantRaw)
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(1, db.transactionDao().reviews().size)
    }

    @Test fun oneBankEntryCanOnlyExplainOneOfTwoAlipayRows() = runBlocking {
        val (wallet, _) = prepareAccounts()
        val row = bill()
        bankDebit(row, row.merchantRaw)
        val second = row.copy(dedupHash = row.dedupHash + "#1")
        repeat(2) { AlipayBillWriter.write(db, listOf(row, second), rulesJson) }
        assertEquals(2, db.transactionDao().count() + db.transactionDao().reviews().size)
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
    }

    @Test fun realSameMinuteRowsSurviveRepeatedScreens() = runBlocking {
        val (wallet, _) = prepareAccounts()
        val label = "青竹书店，-12.00元，支付宝余额，购物，，11-28 13:15"
        val labels = listOf("2026年11月", "全部", label, label)
        val handler = AlipayAccessibilityHandler()
        assertEquals(2, handler.handleScreen(db, labels, pageAt, rulesJson, zone = zone))
        handler.onWindowStateChanged()
        assertEquals(0, handler.handleScreen(db, labels, pageAt, rulesJson, zone = zone))
        assertEquals(2, db.transactionDao().count())
        assertEquals(7_600L, db.accountDao().findById(wallet)!!.balanceCents)
    }

    private val nativeHeader = listOf("全部", "支出 ￥123.00    收入 ￥1.00")
    private fun nativePurchase(minute: String) =
        listOf("测试书屋", "-4.00", "支出4.00元", "购物", "11-28", "11月28日", minute)

    @Test fun alipayDisjointScreensAreNotReportedAsACompleteScan() = runBlocking {
        prepareAccounts()
        val p = AlipayPatrol(6)
        suspend fun frame(time: String) = p.reader.scan(db, nativeHeader + nativePurchase(time), pageAt, rulesJson, zone)
        assertEquals(AlipayPatrol.Action.SCROLL, p.page(frame("13:15"), false))
        p.page(frame("09:12"), true)
        assertTrue(p.report.partial)
        assertTrue(p.report.summary().contains("仅核对"))
    }

    @Test fun alipayLoadingDoesNotConsumeScrollBudgetOrClaimTheEnd() = runBlocking {
        prepareAccounts()
        val p = AlipayPatrol(2)
        val first = nativeHeader + nativePurchase("13:15")
        repeat(2) {
            val pending = p.reader.scan(db, first + "加載中", pageAt, rulesJson, zone)
            assertEquals(AlipayPatrol.Action.WAIT, p.page(pending, false))
        }
        val more = p.reader.scan(db, first + nativePurchase("12:47"), pageAt, rulesJson, zone)
        assertEquals(AlipayPatrol.Action.SCROLL, p.page(more, false))
        assertEquals(2, p.report.read)
        assertEquals(2, p.report.held)
        assertEquals(2, db.transactionDao().reviews().size)
    }

    @Test fun alipayCanPassAnEntireScreenOfUnsignedReleaseRecords() = runBlocking {
        val (wallet, _) = prepareAccounts()
        val p = AlipayPatrol(6)
        fun hold(t: String) = listOf("测试免押", "0.00", "信用借還", "解冻成功", "11-28", "11月28日", t)
        val first = nativeHeader + nativePurchase("13:15") + hold("13:11")
        val middle = nativeHeader + hold("13:11") + hold("12:54") + hold("12:38")
        val last = nativeHeader + hold("12:38") + nativePurchase("12:22")
        for (labels in listOf(first, middle)) {
            assertEquals(AlipayPatrol.Action.SCROLL, p.page(p.reader.scan(db, labels, pageAt, rulesJson, zone), false))
        }
        assertEquals(AlipayPatrol.Action.STOP, p.page(p.reader.scan(db, last, pageAt, rulesJson, zone), true))
        assertTrue(!p.report.partial)
        assertEquals(2, p.report.read)
        assertEquals(2, db.transactionDao().reviews().size)
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
    }

    @Test fun adjacentScreensCannotConsumeTheSameWalletRow() = runBlocking {
        val (wallet, _) = prepareAccounts()
        val one = bill("支付宝余额")
        val two = bill("支付宝余额", "13:16")
        repeat(2) {
            AlipayBillWriter.write(db, listOf(one), rulesJson)
            AlipayBillWriter.write(db, listOf(two), rulesJson)
        }
        assertEquals(2, db.transactionDao().count())
        assertEquals(7_600L, db.accountDao().findById(wallet)!!.balanceCents)
    }

    @Test fun unboundCardCannotChargeBalance() = runBlocking {
        val (wallet, _) = prepareAccounts()
        val row = bill("建设银行储蓄卡(3456)")
        repeat(2) { AlipayBillWriter.write(db, listOf(row), rulesJson) }
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(0, db.transactionDao().count())
        assertEquals(1, db.transactionDao().reviews().size)
    }

    @Test fun huabeiDebitDoesNotSpendWallet() = runBlocking {
        val (wallet, _) = prepareAccounts()
        val row = bill("花呗")
        repeat(2) { AlipayBillWriter.write(db, listOf(row), rulesJson) }
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(1, db.transactionDao().count() + db.transactionDao().reviews().size)
    }

    private suspend fun walletNotice(row: AlipayBillPageParser.Row, offset: Long = 1_000, name: String = row.merchantRaw) =
        SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, row.amountCents,
            name, "支付宝余额", row.occurredAt + offset, PackageWhitelist.ALIPAY), rulesJson)

    @Test fun explicitWalletPaymentSurvivesBothArrivalOrders() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        for ((index, time) in listOf("13:15", "13:25").withIndex()) {
            val row = bill("支付宝余额", time)
            if (index == 0) bankDebit(row, row.merchantRaw)
            val tx = walletNotice(row)!!
            if (index == 1) bankDebit(row, row.merchantRaw)
            repeat(2) { AlipayBillWriter.write(db, listOf(row), rulesJson) }
            assertEquals(tx.id, db.transactionDao().findByAlipayBill(row.billKey)!!.id)
        }
        assertEquals(4, db.transactionDao().count())
        for (id in listOf(wallet, bank)) assertEquals(7_600L, db.accountDao().findById(id)!!.balanceCents)
    }

    @Test fun unknownSourceRequiresChoiceAndOnlyAppliesOnce() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val row = bill()
        repeat(2) { assertEquals(1, AlipayBillWriter.write(db, listOf(row), rulesJson).held) }
        assertEquals(0, db.transactionDao().count())
        assertEquals(1, db.transactionDao().reviews().size)
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertTrue(AlipayBillReview.resolve(db, row.billKey, accountId = bank))
        assertTrue(!AlipayBillReview.resolve(db, row.billKey, accountId = wallet))
        db.transactionDao().purgeResolvedReviews(pageAt)
        assertEquals(0, AlipayBillWriter.write(db, listOf(row), rulesJson).held)
        assertEquals(1, db.transactionDao().count())
        assertEquals(8_800L, db.accountDao().findById(bank)!!.balanceCents)
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
    }

    @Test fun manualMergeProtectsTitleAndDoesNotChargeAgain() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val row = bill()
        bankDebit(row, "松林文创商行")
        val original = db.transactionDao().findBetween(0, pageAt).single()
        AlipayBillWriter.write(db, listOf(row), rulesJson)
        assertTrue(!AlipayBillReview.resolve(db, row.billKey, mergeId = 9999L))
        assertTrue(AlipayBillReview.resolve(db, row.billKey, mergeId = original.id))
        repeat(2) { AlipayBillWriter.write(db, listOf(row), rulesJson) }
        assertEquals(original.copy(alipayBillKey = row.billKey), db.transactionDao().findById(original.id))
        assertEquals(8_800L, db.accountDao().findById(bank)!!.balanceCents)
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertTrue(db.transactionDao().reviews().isEmpty())
    }

    @Test fun wrongCardAndMixedPaymentsDoNotAllowWalletSelection() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val rows = listOf(bill("建设银行储蓄卡(4601)"), bill("余额宝+银行卡", "13:20"))
        bankDebit(rows.first(), rows.first().merchantRaw)
        assertEquals(2, AlipayBillWriter.write(db, rows, rulesJson).held)
        for (review in db.transactionDao().reviews()) {
            assertTrue(AlipayBillReview.choices(review, db.accountDao().getEnabled()).isEmpty())
            for (id in listOf(wallet, bank)) assertTrue(!AlipayBillReview.resolve(db, review.dedupHash, accountId = id))
            assertTrue(AlipayBillReview.ignore(db, review.dedupHash))
        }
        assertEquals(0, AlipayBillWriter.write(db, rows, rulesJson).held)
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(1, db.transactionDao().count())
    }

    @Test fun confirmedHuabeiIncreasesDebtAndRemovalRestoresOnlyDebt() = runBlocking {
        val (wallet, _) = prepareAccounts()
        val debt = db.accountDao().findByAccountKey("ALIPAY_HUABEI")!!.id
        db.accountDao().updateBalance(debt, 3000L, pageAt)
        val row = bill("花呗")
        AlipayBillWriter.write(db, listOf(row), rulesJson)
        assertTrue(!AlipayBillReview.resolve(db, row.billKey, accountId = wallet))
        assertTrue(AlipayBillReview.resolve(db, row.billKey, accountId = debt))
        assertEquals(4200L, db.accountDao().findById(debt)!!.balanceCents)
        TxRemovalLedger.remove(db, db.transactionDao().findByAlipayBill(row.billKey)!!.id)
        assertEquals(3000L, db.accountDao().findById(debt)!!.balanceCents)
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(1, AlipayBillWriter.write(db, listOf(row), rulesJson).held)
    }

    @Test fun distinctDirectionDoesNotCollideAndRepeatDoesNotChangeBalance() = runBlocking {
        val (wallet, _) = prepareAccounts()
        val row = bill("余额")
        val both = listOf(row, row.copy(isCredit = true))
        assertEquals(2, AlipayBillWriter.write(db, both, rulesJson).inserted)
        assertEquals(0, AlipayBillWriter.write(db, both.reversed(), rulesJson).inserted)
        assertEquals(2, db.transactionDao().count())
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
    }

    @Test fun scanningOnePurchaseNeverDeletesOtherRawNotifications() = runBlocking {
        val (wallet, _) = prepareAccounts()
        val row = bill("余额")
        val other = walletNotice(row, 30_000L, "支付")!!
        val first = walletNotice(row)!!
        AlipayBillWriter.write(db, listOf(row), rulesJson)
        assertEquals(first.id, db.transactionDao().findByAlipayBill(row.billKey)!!.id)
        assertNotNull(db.transactionDao().findById(other.id))
        assertEquals(7600L, db.accountDao().findById(wallet)!!.balanceCents)
    }

    @Test fun noticeAfterScanCannotChargeWalletTwice() = runBlocking {
        val (wallet, _) = prepareAccounts()
        val row = bill("余额")
        AlipayBillWriter.write(db, listOf(row), rulesJson)
        walletNotice(row, 42_000L)
        assertEquals(8800L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(1, db.transactionDao().count())
    }

    @Test fun bareBankAlertWithNoPaymentMethodNeedsEvidenceBeforeChargingTwice() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val row = bill()
        bankDebit(row, "")
        val notice = PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, row.amountCents, row.merchantRaw,
            "", row.occurredAt + 15_000, PackageWhitelist.ALIPAY)
        repeat(2) { SingleSourceLedger.recordIntent(db, notice, rulesJson) }
        assertEquals(10000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(8800L, db.accountDao().findById(bank)!!.balanceCents)
        assertEquals(1, db.transactionDao().count())
        assertTrue(db.transactionDao().reviews().isEmpty())
        repeat(2) { AlipayBillWriter.write(db, listOf(row), rulesJson) }
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(row.billKey, db.transactionDao().unresolvedIncludingAutomatic().single().dedupHash)
        // 旧版遗留的人工核对卡仍可指定原单，重放不能再扣款。
        db.transactionDao().requireManualReview(row.billKey, "未显示付款方式")
        assertEquals(row.billKey, db.transactionDao().reviews().single().dedupHash)
        val original = db.transactionDao().findBetween(0, pageAt).single()
        assertTrue(AlipayBillReview.resolve(db, row.billKey, mergeId = original.id))
        SingleSourceLedger.recordIntent(db, notice, rulesJson)
        assertEquals(1, db.transactionDao().count())
        assertTrue(db.transactionDao().reviews().isEmpty())
    }

    @Test fun lateNoticeAfterMergingBankBillNeverDebitsWallet() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val row = bill()
        bankDebit(row, row.merchantRaw)
        AlipayBillWriter.write(db, listOf(row), rulesJson)
        val payment = PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, row.amountCents,
            row.merchantRaw, "", row.occurredAt + 39_000, PackageWhitelist.ALIPAY)
        repeat(2) { SingleSourceLedger.recordIntent(db, payment, rulesJson) }
        assertEquals(1, db.transactionDao().count())
        assertEquals(10000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(8800L, db.accountDao().findById(bank)!!.balanceCents)
    }

    @Test fun matchingTwoNoticesInTheSameMinuteDoesNotQueueTwoMorePurchases() = runBlocking {
        val (wallet, _) = prepareAccounts()
        val row = bill("余额")
        walletNotice(row, 8_000)
        walletNotice(row, 35_000)
        val both = listOf(row, row.copy(dedupHash = row.dedupHash + "#1"))
        repeat(2) {
            val report = AlipayBillWriter.write(db, both, rulesJson)
            assertEquals(0, report.inserted)
            assertEquals(0, report.held)
        }
        assertEquals(2, db.transactionDao().count())
        assertEquals(7600L, db.accountDao().findById(wallet)!!.balanceCents)
        assertTrue(db.transactionDao().reviews().isEmpty())
    }

    @Test fun threeIdenticalPurchasesPairOnceEachEvenAfterTheFirstIsLinked() = runBlocking {
        val (wallet, _) = prepareAccounts()
        val row = bill("余额")
        listOf(8_000L, 25_000L, 48_000L).forEach { walletNotice(row, it) }
        val three = listOf(row, row.copy(dedupHash = row.dedupHash + "#1"), row.copy(dedupHash = row.dedupHash + "#2"))
        repeat(2) {
            val report = AlipayBillWriter.write(db, three, rulesJson)
            assertEquals(0, report.inserted)
            assertEquals(0, report.held)
        }
        assertEquals(3, three.mapNotNull { db.transactionDao().findByAlipayBill(it.billKey)?.id }.distinct().size)
        assertEquals(6400L, db.accountDao().findById(wallet)!!.balanceCents)
        assertTrue(db.transactionDao().reviews().isEmpty())
    }

    @Test fun cardReviewResolvedAsHuabeiReversesDebtOnDeletion() = runBlocking {
        val (wallet, _) = prepareAccounts()
        val debt = db.accountDao().findByAccountKey("ALIPAY_HUABEI")!!.id
        db.accountDao().updateBalance(debt, 3000L, pageAt)
        val row = bill()
        bankDebit(row, "")
        val notice = PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, row.amountCents, row.merchantRaw,
            "", row.occurredAt + 15_000, PackageWhitelist.ALIPAY)
        SingleSourceLedger.recordIntent(db, notice, rulesJson)
        assertTrue(db.transactionDao().reviews().isEmpty())
        val huabei = identified(row, method = "花呗", seconds = 15)
        assertEquals(1, AlipayBillWriter.write(db, listOf(huabei), rulesJson).held)
        val key = db.transactionDao().reviews().single().dedupHash
        assertEquals(huabei.billKey, key)
        assertTrue(AlipayBillReview.resolve(db, key, accountId = debt))
        assertEquals(4200L, db.accountDao().findById(debt)!!.balanceCents)
        TxRemovalLedger.remove(db, db.transactionDao().findByAlipayBill(key)!!.id)
        assertEquals(3000L, db.accountDao().findById(debt)!!.balanceCents)
        assertEquals(10000L, db.accountDao().findById(wallet)!!.balanceCents)
    }

    @Test
    fun testWriteExpenseIncomeZeroAmountAndDedup() = runBlocking {
        val page = AlipayBillPageParser.parse(
            labels = listOf(
                "2026年11月",
                "支出 ￥15.01",
                "饮水机记账(支付宝无实际扣款)，-0.00元，自動扣款成功，生活服務自動扣款成功，，11-28 10:15",
                "拼多多平台商户，-15.00元，，网购消费，余额，11-28 11:20",
                "余额升级服务收益发放，+0.01元，，投資理財，，11-28 06:46",
            ),
            pageAt = pageAt,
            zone = zone,
        )
        assertEquals(3, page.rows.size)

        val out1 = AlipayBillWriter.write(db, page.rows, rulesJson)
        assertEquals(2, out1.inserted)
        assertEquals(1, out1.zeroAmount)
        assertEquals(0, out1.skipped)

        val txs = db.transactionDao().findBetween(0L, pageAt + 60_000L)
        assertEquals(2, txs.size)
        val expense = txs.first { it.type == TxType.EXPENSE }
        assertEquals(1500L, expense.amountCents)
        assertEquals("shopping", expense.categoryId)
        val income = txs.first { it.type == TxType.INCOME }
        assertEquals(1L, income.amountCents)

        // 0 元记录写留痕但不写 transactions（守住 amountCents > 0 约束）
        assertEquals(3, db.rawCaptureEventDao().count())
        val zeroKindPresent = db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM raw_capture_events WHERE event_kind = ?",
            arrayOf("${AlipayBillWriter.EVENT_BILL_SCAN}.ZERO"),
        ).use { c -> c.moveToFirst() && c.getInt(0) == 1 }
        assertTrue(zeroKindPresent)

        // 重复扫描幂等跳过：不仅流水不翻倍，0 元留痕也不得重复插入
        val out2 = AlipayBillWriter.write(db, page.rows, rulesJson)
        assertEquals(0, out2.inserted)
        assertEquals(0, out2.zeroAmount)
        assertEquals(3, out2.skipped)
        assertEquals(3, db.rawCaptureEventDao().count())
    }

    @Test
    fun testDisabledAlipayAccountSkipsAllAndBrokenRulesStillClassify() = runBlocking {
        CategoryRulesSource.resetForTest()
        val sample = AlipayBillPageParser.parse(
            labels = listOf("2026年11月", "麦当劳餐厅，-25.00元，，餐饮美食，余额，11-28 12:00"),
            pageAt = pageAt,
            zone = zone,
        ).rows
        // 规则 JSON 损坏 -> 仍能由内置 9 类兜底分类为 dining，并登记异常供设置页提示
        val outFallback = AlipayBillWriter.write(db, sample, "{broken rules")
        assertEquals(1, outFallback.inserted)
        assertNotNull(CategoryRulesSource.lastFailureMessage)
        val recorded = db.transactionDao().findBetween(0L, pageAt + 60_000L).single()
        assertEquals("dining", recorded.categoryId)

        // 停用支付宝余额账户后，不再入库
        val alipay = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        db.accountDao().setEnabled(alipay.id, false)
        val second = AlipayBillPageParser.parse(
            labels = listOf("2026年11月", "麦当劳餐厅，-26.00元，，餐饮美食，，11-28 12:05"),
            pageAt = pageAt,
            zone = zone,
        ).rows
        val skippedOut = AlipayBillWriter.write(db, second, rulesJson)
        assertEquals(0, skippedOut.inserted)
        assertEquals(1, skippedOut.skipped)
    }

    @Test
    fun testConvertedTransferAndConfirmedExpenseDedupWithoutClobbering() = runBlocking {
        val alipay = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val t1 = pageAt - 300_000L
        db.accountDao().updateBalance(alipay.id, 10_000L, t1)
        db.accountDao().updateBalance(campus.id, 5_000L, t1)
        db.accountDao().updateBalance(cmb.id, 50_000L, t1)

        // 场景 A：通知先记为 ALIPAY EXPENSE -> 用户转为 TRANSFER(ALIPAY -> CAMPUS) -> 支付宝账单重扫（EXPENSE 与 TRANSFER 两种文案）均去重不双记
        val notifyTxId = com.quietledger.app.feature.capture.SingleSourceLedger.recordIntent(
            db,
            com.quietledger.app.core.engine.payment.PaymentIntent(
                com.quietledger.app.core.engine.payment.PayChannel.ALIPAY,
                com.quietledger.app.core.engine.payment.PaymentKind.PAYMENT,
                3_000L,
                "东北大学",
                "余额",
                t1 + 18_000L,
                com.quietledger.app.core.engine.notify.PackageWhitelist.ALIPAY,
                com.quietledger.app.core.model.CaptureSource.ALIPAY_NOTIF,
            ),
            rulesJson,
        )!!.id
        val vm = com.quietledger.app.feature.ledger.ledger.LedgerViewModel(
            db,
            com.quietledger.app.core.model.LedgerZone.current,
        )
        assertTrue(
            vm.convertExpenseToTransferInTx(notifyTxId, campus.id, t1 + 25_000L)
                is com.quietledger.app.feature.ledger.ledger.LedgerViewModel.ConvertToTransferResult.Converted,
        )

        val billExpenseLike = AlipayBillPageParser.Row(
            merchantRaw = "扫二维码付款-东北大学",
            amountCents = 3_000L,
            isCredit = false,
            payStatus = "交易成功",
            categoryHint = "",
            occurredAt = t1,
            dedupHash = com.quietledger.app.core.model.DedupHash.txHashWithSeq(t1, 3_000L, "扫二维码付款-东北大学", 0),
        )
        val outA1 = AlipayBillWriter.write(db, listOf(billExpenseLike), rulesJson, t1 + 40_000L)
        assertEquals(0, outA1.inserted)
        assertEquals(1, outA1.skipped)

        val billTransferLike = AlipayBillPageParser.Row(
            merchantRaw = "东北大学校园卡充值",
            amountCents = 3_000L,
            isCredit = false,
            payStatus = "交易成功",
            categoryHint = "",
            occurredAt = t1,
            dedupHash = com.quietledger.app.core.model.DedupHash.txHashWithSeq(t1, 3_000L, "东北大学校园卡充值", 0),
        )
        val outA2 = AlipayBillWriter.write(db, listOf(billTransferLike), rulesJson, t1 + 50_000L)
        assertEquals(0, outA2.inserted)
        assertEquals(1, outA2.skipped)
        val storedA = db.transactionDao().findById(notifyTxId)!!
        assertEquals(TxType.TRANSFER, storedA.type)
        assertEquals(campus.id, storedA.targetAccountId)
        assertEquals(com.quietledger.app.core.model.ReviewStatus.USER_CONFIRMED, storedA.reviewStatus)
        assertEquals(7_000L, db.accountDao().findById(alipay.id)!!.balanceCents)
        assertEquals(8_000L, db.accountDao().findById(campus.id)!!.balanceCents)

        // 场景 B：用户把一笔 TRANSFER(ALIPAY -> CAMPUS) 改回 EXPENSE(USER_CONFIRMED) -> 再扫校园卡充值行不新建也不强转回 TRANSFER
        val t2 = pageAt - 120_000L
        assertTrue(vm.convertTransferToExpenseInTx(notifyTxId, t2))
        // 用一笔在 t2 的新 TRANSFER 改回 USER_CONFIRMED EXPENSE 再被同分钟充值扫到
        val transferId = db.transactionDao().insert(
            com.quietledger.app.core.database.entity.TransactionEntity(
                type = TxType.TRANSFER,
                amountCents = 2_000L,
                effectiveAmountCents = 0L,
                accountId = alipay.id,
                targetAccountId = campus.id,
                merchantRaw = "东北大学校园一卡通",
                merchantNormalized = "东北大学校园一卡通",
                itemTitle = "东北大学校园一卡通",
                categoryId = "social_transfer",
                classifyTier = com.quietledger.app.core.model.ClassifyTier.TIER1_MEMORY,
                reviewStatus = com.quietledger.app.core.model.ReviewStatus.AUTO_CONFIRMED,
                dedupHash = com.quietledger.app.core.model.DedupHash.txHash(t2 + 5_000L, 2_000L, "东北大学校园一卡通"),
                occurredAt = t2 + 5_000L,
                createdAt = t2 + 5_000L,
                balanceApplied = false,
            ),
        )
        assertTrue(vm.convertTransferToExpenseInTx(transferId, t2 + 10_000L))
        val campusScan = AlipayBillPageParser.Row(
            merchantRaw = "东北大学校园卡充值",
            amountCents = 2_000L,
            isCredit = false,
            payStatus = "交易成功",
            categoryHint = "",
            occurredAt = t2,
            dedupHash = com.quietledger.app.core.model.DedupHash.txHashWithSeq(t2, 2_000L, "东北大学校园卡充值", 0),
        )
        val outB = AlipayBillWriter.write(db, listOf(campusScan), rulesJson, t2 + 30_000L)
        assertEquals(0, outB.inserted)
        assertEquals(1, outB.skipped)
        val storedB = db.transactionDao().findById(transferId)!!
        assertEquals(TxType.EXPENSE, storedB.type)
        assertEquals(com.quietledger.app.core.model.ReviewStatus.USER_CONFIRMED, storedB.reviewStatus)

        // 场景 C：以 ALIPAY 为 targetAccountId 的转入内部转账，同分钟账单 + 收入行去重
        val t3 = pageAt
        db.transactionDao().insert(
            com.quietledger.app.core.database.entity.TransactionEntity(
                type = TxType.TRANSFER,
                amountCents = 4_000L,
                effectiveAmountCents = 0L,
                accountId = cmb.id,
                targetAccountId = alipay.id,
                merchantRaw = "银行卡转入",
                merchantNormalized = "银行卡转入",
                itemTitle = "银行卡转入",
                categoryId = "social_transfer",
                classifyTier = com.quietledger.app.core.model.ClassifyTier.TIER1_MEMORY,
                reviewStatus = com.quietledger.app.core.model.ReviewStatus.USER_CONFIRMED,
                dedupHash = com.quietledger.app.core.model.DedupHash.txHash(t3 + 12_000L, 4_000L, "银行卡转入"),
                occurredAt = t3 + 12_000L,
                createdAt = t3 + 12_000L,
                balanceApplied = true,
            ),
        )
        val alipayCredit = AlipayBillPageParser.Row(
            merchantRaw = "朋友转账入账",
            amountCents = 4_000L,
            isCredit = true,
            payStatus = "交易成功",
            categoryHint = "",
            occurredAt = t3,
            dedupHash = com.quietledger.app.core.model.DedupHash.txHashWithSeq(t3, 4_000L, "朋友转账入账#IN", 0),
        )
        val outC = AlipayBillWriter.write(db, listOf(alipayCredit), rulesJson, t3 + 20_000L)
        assertEquals(0, outC.inserted)
        assertEquals(1, outC.skipped)
    }

    @Test fun verifiedCardTopUpHonorsLegacyDestinationButAirtimeIsAnExpense() = runBlocking {
        checkCardTopUp(notificationsFirst = false)
    }

    @Test fun bankFirstUsesSameDestinationForTopUpAndAirtime() = runBlocking {
        checkCardTopUp(notificationsFirst = true)
    }

    private suspend fun checkCardTopUp(notificationsFirst: Boolean) {
        val (wallet, bank) = prepareAccounts()
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!.id
        db.accountDao().updateBalance(campus, 500L, pageAt)
        val topUp = identified(bill(time = "12:05").copy(merchantRaw = "校园卡充值"), 5, "校园卡充值", seconds = 12)
        val phone = identified(bill(time = "12:18").copy(merchantRaw = "手机话费充值"), 6, "手机话费充值", seconds = 30)
        suspend fun notices() {
            bankDebit(topUp, "支付宝-校园卡充值")
            bankDebit(phone, "支付宝-手机话费充值")
        }
        if (notificationsFirst) notices()
        val result = AlipayBillWriter.write(db, listOf(topUp, phone), rulesJson)
        assertEquals(if (notificationsFirst) 0 else 2, result.inserted)
        assertEquals(if (notificationsFirst) 2 else 0, result.linked)
        if (!notificationsFirst) notices()
        assertEquals(0, AlipayBillWriter.write(db, listOf(phone, topUp), rulesJson).inserted)
        assertEquals(2, db.transactionDao().count())
        assertTrue(db.transactionDao().reviews().isEmpty())
        val transfer = db.transactionDao().findByAlipayBill(topUp.billKey)!!
        assertEquals(TxType.TRANSFER, transfer.type)
        assertEquals(0L, transfer.effectiveAmountCents)
        assertEquals(campus, transfer.targetAccountId)
        val expense = db.transactionDao().findByAlipayBill(phone.billKey)!!
        assertEquals(TxType.EXPENSE, expense.type)
        assertEquals(1200L, expense.effectiveAmountCents)
        assertEquals(null, expense.targetAccountId)
        assertEquals(7600L, db.accountDao().findById(bank)!!.balanceCents)
        assertEquals(1700L, db.accountDao().findById(campus)!!.balanceCents)
        assertEquals(10000L, db.accountDao().findById(wallet)!!.balanceCents)
    }

    @Test fun cmbAfterCalibrationPreservesWalletAndCanStillBindAlipayOrder() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val row = bill()
        val intent = PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, row.amountCents, row.merchantRaw,
            "", row.occurredAt + 5_000L, PackageWhitelist.ALIPAY)
        val original = SingleSourceLedger.recordIntent(db, intent, rulesJson)!!
        assertEquals(8800L, db.accountDao().findById(wallet)!!.balanceCents)
        db.accountDao().updateBalance(wallet, 9100L, row.occurredAt + 8_000L)
        bankDebit(row, "支付宝-青竹书店")
        assertEquals(9100L, db.accountDao().findById(wallet)!!.balanceCents)
        val order = identified(row, name = row.merchantRaw, seconds = 12)
        assertEquals(1, AlipayBillWriter.write(db, listOf(order), rulesJson).linked)
        val linked = db.transactionDao().findByAlipayBill(order.billKey)!!
        assertEquals(original.id, linked.id)
        assertEquals(bank, linked.accountId)
        assertEquals(8800L, db.accountDao().findById(bank)!!.balanceCents)
        assertEquals(9100L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(1, db.transactionDao().count())
    }

    @Test fun cmbChannelPlaceholderGetsMerchantFromVerifiedAlipayAndKeepsBudget() = runBlocking {
        val (wallet, bank) = prepareAccounts()
        val row = bill()
        val dao = db.transactionDao()
        bankDebit(row, "支付宝-商户")
        val before = dao.findBetween(0, pageAt).single()
        dao.setBudget(before.id, before.monthlySpread, true, true)
        val order = identified(row, name = "青竹书店", seconds = 42)
        assertEquals(1, AlipayBillWriter.write(db, listOf(order), rulesJson).linked)
        val enriched = dao.findByAlipayBill(order.billKey)!!
        assertEquals(before.id, enriched.id)
        assertEquals("青竹书店", enriched.merchantRaw)
        assertTrue(enriched.excludeFromBudget && enriched.budgetLocked)
        assertEquals(8800L, db.accountDao().findById(bank)!!.balanceCents)
        assertEquals(10000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(1, dao.count())
    }
}
