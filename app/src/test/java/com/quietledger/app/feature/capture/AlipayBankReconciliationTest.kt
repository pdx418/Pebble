package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AaReceivableEntity
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.AlipayBillPageParser.Row
import com.quietledger.app.core.engine.payment.AlipayPayment
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.accessibility.AlipayBillWriter
import com.quietledger.app.feature.capture.accessibility.AlipayIncremental
import com.quietledger.app.feature.capture.accessibility.AlipaySyncReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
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
class AlipayBankReconciliationTest {
    private lateinit var db: AppDatabase
    private val accounts get() = db.accountDao()
    private val dao get() = db.transactionDao()
    private val at = LocalDateTime.of(2026, 12, 18, 9, 0).atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
    private val issuers = listOf("招商银行") + BankApp.entries.map { it.label }
    private val capture = BankNotificationCapture()
    private val rules get() = LedgerCaptureBridge.rulesJson
    private var wallet = 0L

    @Before fun prepare() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        CategoryRulesSource.resetForTest()
        LedgerCaptureBridge.installRules(context.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() })
        runBlocking {
            wallet = accounts.findByAccountKey(PayChannel.ALIPAY.accountKey)!!.id
            accounts.setEnabled(wallet, true)
            accounts.updateBalance(wallet, 100_000L, at)
        }
    }

    @After fun close() {
        db.close()
        CategoryRulesSource.resetForTest()
    }

    private suspend fun card(bank: String, tail: String = "1234") = accounts.upsertAccount(
        AccountEntity(name = bank + tail, bankName = bank, cardLast4 = tail, accountKey = "test-$bank-$tail",
            type = AccountType.BANK_CARD, kind = AccountKind.ASSET, balanceCents = 100_000L),
    )

    private suspend fun balance(id: Long) = accounts.findById(id)!!.balanceCents!!
    private suspend fun rows() = dao.findBetween(0L, at + 86_400_000L)

    private suspend fun debit(
        bank: String, time: Long, merchant: String = "星湖商业管理公司", tail: String = "1234", key: String = "$bank-$time",
    ) {
        if (bank == "招商银行") {
            val event = NotifyEvent.CmbDebit(tail, 5000L, merchant, time, PackageWhitelist.CMB)
            val trace = CmbNotificationGuard.Trace(LedgerCaptureBridge.persistInto(db, event), key)
            CmbCaptureCoordinator.record(db, event, rules, time, trace)
        } else {
            val issuer = requireNotNull(BankApp.forName(bank))
            capture.receive(db, issuer, key, time) {
                NotificationPayload(issuer.packageName, issuer.label,
                    "尾号" + tail + "消费50.00元，商户：" + merchant, postTime = time)
            }
        }
    }

    private suspend fun pay(time: Long, key: String = "ali-$time", method: String = "", merchant: String = "青禾文具店"): Long {
        val notice = NotificationPayload(PackageWhitelist.ALIPAY, "支付宝",
            "付款成功，实付金额50.00元，商户：$merchant" + if (method.isEmpty()) "" else "，付款方式：$method", postTime = time)
        val payment = PaymentCaptureCoordinator.decide(notice).single() as CaptureDecision.DirectRecord
        return LedgerCaptureBridge.persistPaymentInto(db, payment.intent, key)
    }

    private fun order(
        method: String, minute: Long = at, seconds: Int = 18, serial: Long = minute + seconds,
        merchant: String = "青禾文具店",
    ): Row {
        val row = Row(merchant, 5000L, false, "交易成功", "购物", minute, "row-$minute-$merchant")
        return row.copy(payment = requireNotNull(AlipayPayment.parse(row, minute + seconds * 1000L, "-50.00",
            method, serial.toString().padStart(28, '7'), "文具销售部", row.merchantRaw, true, false)))
    }

    private suspend fun sync(vararg rows: Row) = AlipayBillWriter.write(db, rows.toList(), rules)

    private suspend fun assertSilent(label: String) {
        assertTrue("$label 出现待分类", dao.findByReviewStatus(ReviewStatus.PENDING).isEmpty())
        assertTrue("$label 出现核对卡片", dao.reviews().isEmpty())
        assertTrue("$label 收件箱仍可观察到待办", dao.observeReviews().first().isEmpty())
    }

    private suspend fun checkAllBanks(bankFirst: Boolean) {
        for ((index, name) in issuers.withIndex()) {
            val id = card(name)
            val minute = at + index * 300_000L
            val paymentAt = minute + 18_671L
            val cardAt = minute + if (bankFirst) 18_654L else 57_000L
            if (bankFirst) debit(name, cardAt)
            val original = pay(paymentAt)
            if (!bankFirst) {
                assertEquals(name, 95_000L, balance(wallet))
                debit(name, cardAt)
            }
            val tx = rows().filter { it.occurredAt / 60_000 == minute / 60_000 }
            assertEquals(name, 1, tx.size)
            assertEquals(name, id, tx.single().accountId)
            if (!bankFirst) assertEquals(name, original, tx.single().id)
            assertEquals(name, 95_000L, balance(id))
            assertEquals(name, 100_000L, balance(wallet))
            assertSilent("$name 仅两条通知，银行先到=$bankFirst")
            val bill = order(name + "储蓄卡(1234)", minute)
            assertEquals(name, 1, sync(bill).linked)
            assertEquals(name, tx.single().id, dao.findByAlipayBill(bill.billKey)!!.id)
            assertNotEquals(name, ReviewStatus.PENDING, dao.findById(tx.single().id)!!.reviewStatus)
            assertTrue(name, dao.reviews().isEmpty())
            debit(name, cardAt)
            pay(paymentAt)
            assertEquals(name, 0, sync(bill).inserted)
            assertEquals(name, index + 1, dao.count())
            assertEquals(name, 95_000L, balance(id))
            assertEquals(name, 100_000L, balance(wallet))
        }
    }

    @Test fun everyIssuerBankFirstWithDifferentNames() = runBlocking { checkAllBanks(true) }
    @Test fun everyIssuerAlipayFirstWithDelayedBank() = runBlocking { checkAllBanks(false) }

    @Test fun timedDebitPairsWithPointsAlertInEitherOrderAndReissueAfterDetailIsSilent() = runBlocking {
        for ((i, name) in issuers.withIndex()) {
            val id = card(name)
            repeat(2) { n ->
                val minute = at + (i * 2 + n) * 1_200_000L
                val debit = TimedBankDebit(name, minute, "1234", "支付宝快捷支付50.00元", bankFirst = n == 0)
                val payload = NotificationPayload(PackageWhitelist.ALIPAY, "交易提醒",
                    "你有一笔50.00元的支出，点击领取10个支付宝积分。", postTime = minute + 18_000L)
                val payment = PaymentCaptureCoordinator.decide(payload).single() as CaptureDecision.DirectRecord
                val walletBefore = balance(wallet)
                val count = dao.count()
                if (debit.bankFirst) debit.send(db, capture)
                LedgerCaptureBridge.persistPaymentInto(db, payment.intent, "points-$minute")
                if (!debit.bankFirst) {
                    assertEquals(walletBefore - 5000L, balance(wallet))
                    debit.send(db, capture)
                }
                val original = dao.findBetween(minute, minute + 59_999L).single()
                assertEquals(name, id, original.accountId)
                assertEquals(name, debit.expectedAt, original.occurredAt)
                assertTrue(name, AlipayNoticeMatcher.isPaired(original))
                assertTrue(name, "支付宝" !in original.merchantRaw)
                assertEquals(name, count + 1, dao.count())
                assertEquals(name, walletBefore, balance(wallet))
                assertEquals(name, 100_000L - (n + 1) * 5000L, balance(id))
                assertSilent("$name 支付宝积分通知")

                val independent = i % 2 == n
                val bill = order(if (independent) "账户余额" else "${name}储蓄卡(1234)", minute)
                val result = sync(bill)
                assertEquals(1, if (independent) result.inserted else result.linked)
                debit.send(db, capture, replayOf = original.id)
                assertEquals(0, sync(bill).inserted)
                assertEquals(id, dao.findById(original.id)!!.accountId)
                assertEquals(if (independent) wallet else id, dao.findByAlipayBill(bill.billKey)!!.accountId)
                assertEquals(if (independent) count + 2 else count + 1, dao.count())
                assertEquals(if (independent) walletBefore - 5000L else walletBefore, balance(wallet))
                assertEquals(100_000L - (n + 1) * 5000L, balance(id))
                assertTrue(dao.unresolvedIncludingAutomatic().isEmpty())
                assertSilent("$name 支付宝主动同步后重发")
            }
        }
    }

    @Test fun balanceProofPostsOnceWithoutAnInboxItemAcrossAllBanksInBothOrders() = runBlocking {
        accounts.updateBalance(wallet, 200_000L, at)
        for ((i, bank) in issuers.withIndex()) {
            val card = card(bank)
            repeat(2) { n ->
                val ordinal = i * 2 + n
                val minute = at + ordinal * 300_000L
                val payAt = minute + if (n == 0) 18_671L else 18_654L
                val debitAt = minute + if (n == 0) 18_654L else 18_671L
                val label = "$bank 支付宝独立付款，顺序$n"
                if (n == 0) debit(bank, debitAt)
                pay(payAt)
                if (n == 1) debit(bank, debitAt)
                assertSilent(label)
                val original = dao.findBetween(minute, minute + 59_999L).single()
                assertEquals(label, card, original.accountId)
                val bill = order(if (n == 0) "余额宝" else "账户余额", minute, merchant = "青禾号$ordinal")
                assertEquals(label, 1, sync(bill).inserted)
                repeat(2) {
                    pay(payAt)
                    debit(bank, debitAt)
                    assertEquals(label, 0, sync(bill).inserted)
                }
                assertEquals(label, card, dao.findById(original.id)!!.accountId)
                assertEquals(label, wallet, dao.findByAlipayBill(bill.billKey)!!.accountId)
                assertEquals(label, 100_000L - (n + 1) * 5000L, balance(card))
                assertEquals(label, 200_000L - (ordinal + 1) * 5000L, balance(wallet))
                assertEquals(label, 2 * (ordinal + 1), dao.count())
                assertTrue(label, dao.unresolvedIncludingAutomatic().isEmpty())
                assertSilent(label)
            }
        }
    }

    @Test fun bareCmbDebitAndPointsAlert17msApartAreSilentBeforeAndAfterSync() = runBlocking {
        val bank = card("招商银行")
        repeat(2) { i ->
            val minute = at + i * 300_000L
            val whenPaid = minute + if (i == 0) 18_671L else 18_654L
            val whenDebited = minute + if (i == 0) 18_654L else 18_671L
            val payload = NotificationPayload(PackageWhitelist.ALIPAY, "交易提醒",
                "你有一笔50.00元的支出，点击领取35个支付宝积分。", postTime = whenPaid)
            val intent = (PaymentCaptureCoordinator.decide(payload).single() as CaptureDecision.DirectRecord).intent
            suspend fun alert() = LedgerCaptureBridge.persistPaymentInto(db, intent, "points-$i")
            if (i == 0) debit("招商银行", whenDebited, "")
            alert()
            if (i == 1) debit("招商银行", whenDebited, "")
            assertSilent("50 元双通知 #$i")
            val original = rows().single { it.occurredAt / 60_000L == minute / 60_000L }
            assertEquals(TxType.EXPENSE, original.type)
            assertEquals(bank, original.accountId)
            val bill = order("招商银行储蓄卡(1234)", minute, merchant = "星湖商行")
            repeat(2) {
                sync(bill)
                alert()
                debit("招商银行", whenDebited, "")
                assertSilent("50 元详情及重放 #$i")
            }
            val tx = dao.findByAlipayBill(bill.billKey)!!
            assertEquals(original.id, tx.id)
            // 公开版优先采用已核实详情中的收款方，列表上的店名允许是简称。
            assertEquals(requireNotNull(bill.payment).payee, tx.merchantRaw)
            assertEquals(i + 1, dao.count())
            assertEquals(100_000L, balance(wallet))
            assertEquals(100_000L - 5_000L * (i + 1), balance(bank))
        }
    }

    @Test fun verifiedBalanceAndBankRemainIndependentInBothOrders() = runBlocking {
        val bank = card("招商银行")
        for (index in 0..1) {
            val minute = at + index * 300_000L
            if (index == 0) debit("招商银行", minute + 1_000)
            pay(minute + 18_000)
            if (index == 1) debit("招商银行", minute + 52_000)
            assertEquals(100_000L - index * 5000L, balance(wallet))
            val bill = order("余额宝", minute)
            assertEquals(1, sync(bill).inserted)
            assertEquals(0, sync(bill).inserted)
            assertSilent("同额的另一笔余额宝付款 #$index")
            assertEquals(wallet, dao.findByAlipayBill(bill.billKey)!!.accountId)
            assertEquals(2 * (index + 1), dao.count())
            assertEquals(100_000L - (index + 1) * 5000L, balance(bank))
            assertEquals(balance(bank), balance(wallet))
        }
    }

    @Test fun markedChannelWrongTailDoesNotConsumeEitherOrderOrTouchWallet() = runBlocking {
        val id = card("招商银行")
        debit("招商银行", at + 28_000L, "支付宝-星湖商业管理公司")
        pay(at + 18_000L)
        val wrong = order("招商银行(4321)")
        val correct = order("招商银行(1234)", serial = 76)
        assertEquals(1, sync(wrong).held)
        assertNull(dao.findByAlipayBill(wrong.billKey))
        assertEquals(1, sync(correct).linked)
        assertEquals(id, dao.findByAlipayBill(correct.billKey)!!.accountId)
        assertEquals(wrong.billKey, dao.reviews().single().dedupHash)
        assertEquals(100_000L, balance(wallet))
        assertEquals(95_000L, balance(id))
    }

    @Test fun detailsReadBetweenTwoAlertsBindWhenCardArrivesForEveryIssuer() = runBlocking {
        for ((index, bank) in issuers.withIndex()) {
            val id = card(bank)
            val minute = at + index * 300_000L
            val payment = pay(minute + 10_000L)
            val bill = order(bank + "储蓄卡(1234)", minute)
            // 已有真实卡号的支付详情应当立即核实，不能等到银行消息才补扣。
            assertEquals(1, sync(bill).linked)
            assertEquals(id, dao.findById(payment)!!.accountId)
            assertEquals(95_000L, balance(id))
            assertEquals(100_000L, balance(wallet))
            debit(bank, minute + 55_000L)
            assertEquals(bank, id, dao.findById(payment)!!.accountId)
            assertEquals(bank, payment, dao.findByAlipayBill(bill.billKey)!!.id)
            assertTrue(bank, dao.reviews().isEmpty())
            assertEquals(100_000L, balance(wallet))
            assertEquals(95_000L, balance(id))
            assertEquals(0, sync(bill).inserted)
        }
    }

    @Test fun delayedAlipayAlertAfterVerifiedOrderCannotBecomeAnotherExpense() = runBlocking {
        for ((index, bank) in listOf("招商银行", "邮储银行").withIndex()) {
            val id = card(bank)
            val minute = at + index * 300_000L
            val bill = order(bank + "(1234)", minute)
            debit(bank, minute + 18_300L, "支付宝-青禾文具店")
            assertEquals(1, sync(bill).linked)
            pay(minute + 55_000, merchant = "另一种收款方名称")
            assertEquals(0, sync(bill).inserted)
            assertEquals(id, dao.findByAlipayBill(bill.billKey)!!.accountId)
            assertEquals(100_000L, balance(wallet))
            assertEquals(95_000L, balance(id))
            assertTrue(dao.reviews().isEmpty())
        }
        assertEquals(2, dao.count())
    }

    @Test fun twoDifferentIssuersWithSameTailCannotBeMatchedByTailAlone() = runBlocking {
        val cmb = card("招商银行")
        val other = card("光大银行")
        debit("招商银行", at + 12_000L)
        debit("光大银行", at + 55_000L)
        pay(at + 18_000L)
        assertEquals(2, dao.count())
        assertEquals(100_000L, balance(wallet))
        assertEquals(1, dao.reviews().size)
        val order = order("光大银行储蓄卡（1234）")
        assertEquals(1, sync(order).linked)
        assertEquals(other, dao.findByAlipayBill(order.billKey)!!.accountId)
        assertNull(rows().single { it.accountId == cmb }.alipayBillKey)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(95_000L, balance(cmb))
        assertEquals(95_000L, balance(other))
    }

    @Test fun confirmedBalanceAfterCalibrationDoesNotGetASecondRefund() = runBlocking {
        val id = card("招商银行")
        val tx = pay(at + 18_000L)
        accounts.updateBalance(wallet, 72_300L, at + 21_000L)
        debit("招商银行", at + 32_000L)
        sync(order("招商银行(1234)"))
        assertEquals(id, dao.findById(tx)!!.accountId)
        assertEquals(95_000L, balance(id))
        assertEquals(72_300L, balance(wallet))
    }

    @Test fun balanceProofAfterCalibrationRestoresExpenseWithoutAnotherDebit() = runBlocking {
        val bank = card("招商银行")
        val original = pay(at + 18_000L)
        accounts.updateBalance(wallet, 72_300L, at + 21_000L)
        debit("招商银行", at + 32_000L)
        assertEquals(72_300L, balance(wallet))
        val bill = order("账户余额")
        repeat(2) { sync(bill) }
        assertEquals(2, dao.count())
        assertEquals(bank, dao.findById(original)!!.accountId)
        assertEquals(wallet, dao.findByAlipayBill(bill.billKey)!!.accountId)
        assertEquals(95_000L, balance(bank))
        assertEquals(72_300L, balance(wallet))
        val restored = dao.findByAlipayBill(bill.billKey)!!
        assertFalse(restored.balanceApplied)
        assertSilent("校准后补记余额消费")
        val other = order("账户余额", seconds = 18, serial = at + 112)
        repeat(2) { sync(other) }
        assertEquals(3, dao.count())
        assertTrue(dao.findByAlipayBill(other.billKey)!!.balanceApplied)
        assertEquals(67_300L, balance(wallet))
    }

    @Test fun unrelatedBalancePurchasesNeverUseAnotherPaymentsCalibration() = runBlocking {
        val bank = card("中国工商银行")
        pay(at + 18_000L)
        accounts.updateBalance(wallet, 72_300L, at + 21_000L)
        debit("中国工商银行", at + 32_000L)
        val later = order("账户余额", seconds = 40)
        val other = order("账户余额", seconds = 18, merchant = "南街水果店")
        val original = order("账户余额", seconds = 18, serial = at + 1234)
        assertEquals(2, sync(later, other).inserted)
        assertEquals(62_300L, balance(wallet))
        assertEquals(1, sync(original).inserted)
        assertEquals(62_300L, balance(wallet))
        assertEquals(95_000L, balance(bank))
        assertEquals(4, dao.count())
    }

    @Test fun simultaneousEventsAndReplayChargeOneCardOnce() = runBlocking {
        for ((index, name) in listOf("招商银行", "兴业银行").withIndex()) {
            val id = card(name)
            val minute = at + index * 300_000L
            val tasks = List(8) { n ->
                async(Dispatchers.IO) {
                    if (n % 2 == 0) debit(name, minute + 18_654L) else pay(minute + 18_671L)
                }
            }
            tasks.awaitAll()
            assertSilent("$name 并发重放后")
            val detail = order(name + "(1234)", minute)
            repeat(2) { sync(detail) }
            assertEquals(name, id, dao.findByAlipayBill(detail.billKey)!!.accountId)
            assertEquals(name, 100_000L, balance(wallet))
            assertEquals(name, 95_000L, balance(id))
            assertEquals(name, index + 1, dao.count())
            assertTrue(name, dao.reviews().isEmpty())
        }
    }

    @Test fun alreadyConfirmedOrRefundedWalletPaymentsCannotBeSilentlyMoved() = runBlocking {
        val id = card("招商银行")
        val confirmed = pay(at + 12_000L)
        dao.updateReviewStatus(confirmed, ReviewStatus.USER_CONFIRMED)
        val before = dao.findById(confirmed)
        debit("招商银行", at + 16_000L)
        assertEquals(before, dao.findById(confirmed))
        assertEquals(100_000L, balance(id))
        assertEquals(1, dao.reviews().size)
        val t = at + 300_000L
        val tx = pay(t + 18_000L)
        val original = dao.findById(tx)!!
        dao.insert(original.copy(id = 0, type = TxType.INCOME, refundOfTxId = tx, dedupHash = "refund-$tx"))
        debit("招商银行", t + 49_000L)
        assertEquals(original, dao.findById(tx))
        assertEquals(100_000L, balance(id))
        assertEquals(2, dao.reviews().size)
    }

    @Test fun unrelatedSamePriceAcrossMinuteBoundaryDoesNotMoveEitherWallet() = runBlocking {
        for ((i, issuer) in listOf("招商银行", "建设银行").withIndex()) {
            val id = card(issuer)
            val t = at + i * 600_000L
            pay(t + 59_999L)
            debit(issuer, t + 60_000L)
            debit(issuer, t + 359_999L)
            pay(t + 360_000L)
            assertEquals(90_000L, balance(id))
        }
        assertEquals(80_000L, balance(wallet))
        assertEquals(8, dao.count())
    }

    @Test fun realBalanceNotificationAndWechatOrOtherBankPaymentsStaySeparate() = runBlocking {
        val card = card("招商银行")
        debit("招商银行", at + 9_000, "财付通-微信支付-青禾文具店")
        pay(at + 10_000)
        pay(at + 303_000)
        debit("招商银行", at + 308_000, "网银在线-京东商城")
        pay(at + 601_000, method = "支付宝余额")
        debit("招商银行", at + 609_000)
        assertEquals(85_000L, balance(wallet))
        assertEquals(85_000L, balance(card))
        assertEquals(6, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun identicalMerchantOneMillisecondAcrossTheMinuteNeedsMoreThanTwoAlerts() = runBlocking {
        for ((i, issuer) in listOf("招商银行", "建设银行").withIndex()) {
            val id = card(issuer)
            val t = at + i * 600_000L
            pay(t + 59_999L)
            debit(issuer, t + 60_000L, "青禾文具店")
            debit(issuer, t + 359_999L, "青禾文具店")
            pay(t + 360_000L)
            assertEquals(issuer, 90_000L, balance(id))
            assertEquals(issuer, 100_000L - (i + 1) * 10_000L, balance(wallet))
        }
        assertEquals(8, dao.count())
    }

    @Test fun realIncrementalScanVerifiesCardOnceAndRetriesAfterAnUnreadableDetail() = runBlocking {
        val id = card("招商银行")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("ali_card_scan", Context.MODE_PRIVATE)
        val labels = listOf("全部", "2026年12月", "青禾文具店", "-50.00", "支出50.00元", "购物", "12-18", "09:00")
        val now = at + 360_000L
        var clicks = 0
        pay(at + 18_671L)
        debit("招商银行", at + 18_654L)
        val bill = order("招商银行储蓄卡（1234）")
        repeat(3) { run ->
            val scan = AlipayIncremental(prefs, false)
            val page = scan.scan(db, labels, now, rules, true) { row ->
                clicks++
                assertEquals(at, row.occurredAt)
                if (run == 0) null else bill.payment
            }
            assertEquals(0, page.outcome.inserted)
            assertEquals(if (run == 1) 1 else 0, page.outcome.linked)
            scan.finish(AlipaySyncReport(), now)
            if (run == 0) assertNull(dao.findByAlipayBill(bill.billKey))
        }
        assertEquals(2, clicks)
        assertEquals(id, dao.findByAlipayBill(bill.billKey)!!.accountId)
        assertEquals(95_000L, balance(id))
        assertEquals(100_000L, balance(wallet))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun unknownListThenBalanceProofRestoresOnlyTheIndependentWalletOrder() = runBlocking {
        val id = card("工商银行")
        debit("工商银行", at + 6_000L)
        pay(at + 12_000L)
        val bill = order("账户余额")
        assertEquals(0, sync(bill.copy(payment = null)).held)
        assertSilent("只读到账单列表")
        assertNull(dao.findByAlipayBill(bill.listKey))
        assertEquals(100_000L, balance(wallet))
        assertEquals(1, sync(bill).inserted)
        assertEquals(0, sync(bill).inserted)
        assertSilent("补录账户余额付款")
        assertEquals(2, dao.count())
        assertEquals(wallet, dao.findByAlipayBill(bill.billKey)!!.accountId)
        assertEquals(95_000L, balance(id))
        assertEquals(95_000L, balance(wallet))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun aaSplitAndEditedAmountStayIntactWhenDelayedAlertArrives() = runBlocking {
        val bank = card("民生银行")
        val tx = pay(at + 5_000L)
        val aa = db.ledgerExtrasDao().insertAaReceivable(AaReceivableEntity(originTxId = tx,
            totalPaidCents = 5_000, selfShareCents = 2_500, remainingCents = 2_500, createdAt = at + 6_000L))
        dao.applyAaSplit(tx, 2_500L, aa, ReviewStatus.AUTO_CONFIRMED)
        val before = dao.findById(tx)
        debit("民生银行", at + 44_000L)
        assertEquals(before, dao.findById(tx))
        assertEquals(1, dao.reviews().size)
        assertEquals(100_000L, balance(bank))
        assertEquals(95_000L, balance(wallet))
    }

    @Test fun allThreeSignalsInAllSixOrdersFinishWithoutAnExtraSync() = runBlocking {
        // A 支付宝通知，B 银行通知，D 带订单号的详情。通知用不同商户简称，而且银行晚了半分钟。
        val sequences = listOf("ABD", "BAD", "ADB", "BDA", "DAB", "DBA")
        val unresolved = mutableListOf<String>()
        for ((index, bank) in issuers.withIndex()) {
            val id = card(bank)
            for ((n, sequence) in sequences.withIndex()) {
                val minute = at + (index * sequences.size + n) * 300_000L
                val detail = order(bank + "(1234)", minute)
                val label = "$bank $sequence"
                for (signal in sequence) when (signal) {
                    'A' -> pay(minute + 18_671L)
                    'B' -> debit(bank, minute + 55_000L)
                    'D' -> sync(detail)
                }
                val tx = dao.findByAlipayBill(detail.billKey)
                if (tx?.accountId != id || tx.reviewStatus == ReviewStatus.PENDING) unresolved += label
                assertEquals(label, 100_000L - (n + 1) * 5_000L, balance(id))
                assertEquals(label, 100_000L, balance(wallet))
                assertEquals(label, index * sequences.size + n + 1, dao.count())
            }
        }
        assertEquals(emptyList<String>(), unresolved)
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun listMinuteIsNotThePaymentMinuteAndBothBanksShareTheSuffix() = runBlocking {
        val id = card("招商银行")
        val other = card("农业银行")
        debit("农业银行", at + 59_000L)
        debit("招商银行", at + 106_000L)
        pay(at + 74_000L)
        val detail = order("招商銀行儲蓄卡（1234）", seconds = 74)
        assertEquals(1, sync(detail).linked)
        assertEquals(id, dao.findByAlipayBill(detail.billKey)!!.accountId)
        assertNull(rows().single { it.accountId == other }.alipayBillKey)
        assertEquals(2, dao.count())
        assertEquals(100_000L, balance(wallet))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun sameCardTwoDebitsInTheSameMinuteStaySeparateIfProofCannotChoose() = runBlocking {
        val id = card("建设银行")
        debit("建设银行", at + 2_000L)
        debit("建设银行", at + 47_000L)
        pay(at + 18_000L)
        val detail = order("建设银行(1234)")
        repeat(2) { assertEquals(1, sync(detail).held) }
        assertNull(dao.findByAlipayBill(detail.billKey))
        assertEquals(2, dao.count())
        assertEquals(detail.billKey, dao.reviews().single().dedupHash)
        assertEquals(90_000L, balance(id))
        assertEquals(100_000L, balance(wallet))
    }

    private suspend fun twoShops(bankFirst: Boolean) {
        for ((index, bank) in listOf("招商银行", "中信银行").withIndex()) {
            val id = card(bank)
            for (n in 0..1) {
                val minute = at + (index * 2 + n) * 300_000L
                if (bankFirst) debit(bank, minute + 20_000L)
                pay(minute + 18_000L)
                pay(minute + 43_000L, merchant = "南街水果店")
                if (!bankFirst) debit(bank, minute + 20_000L)
                val cardBill = order(bank + "(1234)", minute)
                val walletBill = order("账户余额", minute, 43, merchant = "南街水果店")
                val result = if (n == 0) sync(cardBill, walletBill) else sync(walletBill, cardBill)
                assertEquals(bank, 0, result.failed)
                assertEquals(bank, id, dao.findByAlipayBill(cardBill.billKey)?.accountId)
                assertEquals(bank, wallet, dao.findByAlipayBill(walletBill.billKey)?.accountId)
                assertTrue(bank, dao.reviews().isEmpty())
                assertSilent("$bank 两家商户分别用卡和余额")
                assertEquals(bank, 0, sync(cardBill, walletBill).inserted)
                assertEquals(bank, 100_000L - (n + 1) * 5000, balance(id))
                assertEquals(bank, 100_000L - (index * 2 + n + 1) * 5000, balance(wallet))
                assertEquals(bank, (index * 2 + n + 1) * 2, dao.count())
            }
        }
    }

    @Test fun twoRealOrdersBankFirstResolveBothMerchantsFromTheirOwnPaymentMethods() = runBlocking {
        twoShops(true)
    }

    @Test fun twoRealOrdersWalletFirstResolveBothMerchantsFromTheirOwnPaymentMethods() = runBlocking {
        twoShops(false)
    }

    @Test fun provisionalPairSurvivesBackupRestoreWithoutNotificationHistory() = runBlocking {
        val cmb = card("招商银行")
        val icbc = card("工商银行")
        debit("招商银行", at + 32_000L)
        pay(at + 10_000L)
        pay(at + 310_000L)
        debit("工商银行", at + 334_000L)
        db.rawCaptureEventDao().purgeOlderThan(at + 86_400_000L)
        val backup = BackupRepository(db, ApplicationProvider.getApplicationContext<Context>().contentResolver)
        assertTrue(backup.restoreText(backup.exportText()) is RestoreResult.Restored)
        val first = order("招商银行储蓄卡（1234）")
        val second = order("中国工商银行储蓄卡(1234)", at + 300_000L)
        assertEquals(2, sync(first, second).linked)
        assertEquals(0, sync(second, first).inserted)
        assertEquals(cmb, dao.findByAlipayBill(first.billKey)?.accountId)
        assertEquals(icbc, dao.findByAlipayBill(second.billKey)?.accountId)
        assertEquals(2, dao.count())
        assertEquals(95_000L, balance(cmb))
        assertEquals(95_000L, balance(icbc))
        assertEquals(100_000L, balance(wallet))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun matchingShopInAListWithoutMethodDoesNotPreemptActualBalanceProof() = runBlocking {
        val id = card("招商银行")
        debit("招商银行", at + 15_000, "青禾文具店")
        pay(at + 18_000)
        val bill = order("账户余额")
        sync(bill.copy(payment = null))
        assertEquals(1, sync(bill).inserted)
        assertEquals(0, sync(bill).inserted)
        assertEquals(wallet, dao.findByAlipayBill(bill.billKey)?.accountId)
        assertEquals(95_000L, balance(id))
        assertEquals(95_000L, balance(wallet))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun cachedHeadStillRechecksOnlyTheOrderWithMissingCardEvidence() = runBlocking {
        val id = card("招商银行")
        pay(at + 18_671L)
        debit("招商银行", at + 48_000L)
        val prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("ali_card_incomplete_method", Context.MODE_PRIVATE)
        val now = at + 900_000L
        val labels = listOf("全部", "2026年12月") + (3 downTo 0).flatMap {
            listOf(if (it == 0) "青禾文具店" else "其他商家$it", "-50.00", "支出50.00元", "购物", "12-18", "09:0$it")
        }
        val clicks = mutableListOf<Int>()
        repeat(3) { pass ->
            val session = AlipayIncremental(prefs, false)
            var count = 0
            val scan = session.scan(db, labels, now, rules, true) { row ->
                count++
                val method = when {
                    row.occurredAt != at -> "账户余额"
                    pass == 0 -> ""
                    else -> "招商银行储蓄卡(1234)"
                }
                order(method, row.occurredAt, merchant = row.merchantRaw).payment
            }
            assertEquals(0, scan.outcome.failed)
            assertTrue("详情暂缺时下次自动重试", dao.reviews().isEmpty())
            clicks += count
            session.finish(AlipaySyncReport(), now)
        }
        assertEquals(listOf(4, 1, 0), clicks)
        assertEquals(id, dao.findByAlipayBill(order("招商银行(1234)").billKey)?.accountId)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(95_000L, balance(id))
        assertEquals(85_000L, balance(wallet))
    }

    @Test fun cachedLegacyCardNeedsProofOnceAndNeverDismissesAnotherOrder() = runBlocking {
        val bank = card("招商银行")
        debit("招商银行", at + 18_654L)
        pay(at + 18_671L)
        val prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("ali_legacy_pending", Context.MODE_PRIVATE)
        val labels = listOf("全部", "2026年12月") + (3 downTo 0).flatMap {
            listOf("青禾号$it", "-50.00", "支出50.00元", "购物", "12-18", "09:0$it")
        }
        val now = at + 900_000L
        val id = rows().single().id
        val clicks = mutableListOf<Long>()
        suspend fun scan(method: String) {
            val session = AlipayIncremental(prefs, false)
            val page = session.scan(db, labels, now, rules, true) { listed ->
                clicks += listed.occurredAt
                order(if (listed.occurredAt == at) method else "账户余额", listed.occurredAt,
                    merchant = listed.merchantRaw).payment
            }
            assertEquals(0, page.outcome.failed)
            session.finish(AlipaySyncReport(), now)
        }
        scan("招商银行(1234)")
        assertEquals(4, clicks.size)
        clicks.clear()
        val otherId = dao.findByAlipayBill(order("账户余额", at + 60_000).billKey)!!.id
        dao.updateReviewStatus(id, ReviewStatus.PENDING)
        dao.updateReviewStatus(otherId, ReviewStatus.PENDING)
        val unrelated = dao.findById(otherId)
        scan("招商银行(4321)")
        assertEquals(ReviewStatus.PENDING, dao.findById(id)!!.reviewStatus)
        scan("招商银行(1234)")
        assertEquals(ReviewStatus.AUTO_CONFIRMED, dao.findById(id)!!.reviewStatus)
        scan("招商银行(1234)")
        assertEquals(listOf(at, at), clicks)
        assertEquals(unrelated, dao.findById(otherId))
        assertEquals(4, dao.count())
        assertEquals(95_000L, balance(bank))
        assertEquals(85_000L, balance(wallet))
    }

    @Test fun hiddenCheckSurvivesBackupButARealCardMismatchNeedsAttention() = runBlocking {
        val bank = card("中信银行")
        debit("中信银行", at + 15_000L)
        pay(at + 18_000L)
        val incomplete = order("")
        assertEquals(0, sync(incomplete.copy(payment = null)).held)
        assertSilent("只读到列表时等待详情")
        assertEquals(incomplete.listKey, dao.unresolvedIncludingAutomatic().single().dedupHash)
        assertEquals(0, sync(incomplete).held)
        assertSilent("详情暂时缺少付款方式")
        assertEquals(incomplete.billKey, dao.unresolvedIncludingAutomatic().single().dedupHash)
        val backup = BackupRepository(db, ApplicationProvider.getApplicationContext<Context>().contentResolver)
        assertTrue(backup.restoreText(backup.exportText()) is RestoreResult.Restored)
        assertSilent("恢复后可以继续核对")
        assertEquals(1, sync(order("中信银行(4321)")).held)
        assertEquals("中信银行 尾号4321", dao.reviews().single().fundingHint)
        assertNull(dao.findByAlipayBill(incomplete.billKey))
        assertEquals(1, sync(order("中信银行(1234)")).linked)
        assertTrue(dao.unresolvedIncludingAutomatic().isEmpty())
        assertEquals(1, dao.count())
        assertEquals(95_000L, balance(bank))
        assertEquals(100_000L, balance(wallet))
    }

    @Test fun traditionalIssuerNamesRequireBothTheIssuerAndTheExactSuffix() = runBlocking {
        val names = mapOf("兴业银行" to "興業銀行", "广发银行" to "廣發銀行",
            "浦发银行" to "上海浦東發展銀行", "邮储银行" to "中國郵政儲蓄銀行")
        for ((index, pair) in names.entries.withIndex()) {
            val id = card(pair.key)
            val minute = at + index * 300_000L
            debit(pair.key, minute + 19_000L)
            pay(minute + 21_000L)
            val detail = order(pair.value + "儲蓄卡（1234）", minute)
            assertEquals(pair.key, 1, sync(detail).linked)
            assertEquals(id, dao.findByAlipayBill(detail.billKey)?.accountId)
        }
        assertTrue(dao.reviews().isEmpty())
        assertEquals(100_000L, balance(wallet))
    }
}
