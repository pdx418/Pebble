package com.quietledger.app.feature.capture

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotificationRouter
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.engine.payment.AlipayPayment
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.payment.PaymentRouter
import com.quietledger.app.core.engine.wechat.WeChatBillRow
import com.quietledger.app.core.engine.wechat.WeChatPaymentDetail
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.BankNotificationLedger.Outcome
import com.quietledger.app.feature.capture.accessibility.AlipayBillWriter
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator
import com.quietledger.app.feature.widget.LedgerWidgetSnapshot
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 模拟 05 秒首发或晚到 7 分 47 秒。重推保留交易正文，替换系统编号、标题和 when。 */
internal class TimedBankDebit(
    private val bank: String, private val minute: Long, tail: String, payment: String, val bankFirst: Boolean,
) {
    private val time = Instant.ofEpochMilli(minute).atZone(ZoneId.of("Asia/Shanghai"))
        .format(DateTimeFormatter.ofPattern("MM月dd日HH:mm", Locale.ROOT))
    private val body = (if (payment.startsWith("支付宝")) "【银行卡通知】" else "") + "您账户${tail}于${time}在$payment"
    val expectedAt = if (bankFirst) minute + 5_000L else minute

    suspend fun send(db: AppDatabase, inbox: BankNotificationCapture, replayOf: Long? = null) {
        val replay = replayOf != null
        val firstPost = minute + if (bankFirst) 5_000L else 472_000L
        val postedAt = if (replay) firstPost + 467_000L else firstPost
        val key = "bank-$postedAt"
        val title = if (replay) bank else "动账通知"
        if (bank == "招商银行") {
            val payload = NotificationPayload(PackageWhitelist.CMB, title, body, postTime = postedAt)
            val event = NotificationRouter.routeAll(payload).single() as NotifyEvent.CmbDebit
            val digest = NotificationIdentityCache.digestOf(payload.packageName, key, postedAt, payload.combinedText)
            val trace = CmbNotificationGuard.Trace(LedgerCaptureBridge.persistInto(db, event), "$digest/0")
            val result = CmbCaptureCoordinator.record(db, event, LedgerCaptureBridge.rulesJson, postedAt, trace)
            assertNotNull(result.skippedReason, result.transactionId)
            if (replay) {
                assertTrue(result.deduplicated)
                assertEquals(replayOf, result.transactionId)
            }
        } else {
            val issuer = requireNotNull(BankApp.forName(bank))
            val result = inbox.receive(db, issuer, key, postedAt) {
                NotificationPayload(issuer.packageName, title, body, postTime = postedAt)
            }.single()
            assertEquals(when {
                replay -> Outcome.REPLAY
                bankFirst -> Outcome.INSERTED
                else -> Outcome.MERGED
            }, result)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BankNotificationLedgerTest {
    private lateinit var db: AppDatabase
    private val capture = BankNotificationCapture()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val at = LocalDateTime.of(2026, 12, 27, 11, 10).atZone(zone).toInstant().toEpochMilli()
    private val accounts get() = db.accountDao()
    private val dao get() = db.transactionDao()
    private val debit = "尾号1234消费12.00元，商户：青竹书店，余额9,999.00元"
    private val credit = "尾号1234工资入账12.00元，余额8,888.00元"
    private var bank = 0L

    @Before fun prepare() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        CategoryRulesSource.resetForTest()
        LedgerCaptureBridge.installRules(context.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() })
        runBlocking {
            bank = card("中国工商银行")
            PayChannel.entries.forEach {
                accounts.setEnabled(wallet(it), true)
                accounts.updateBalance(wallet(it), 10_000L, at)
            }
        }
    }

    @After fun close() {
        db.close()
        CategoryRulesSource.resetForTest()
    }

    private suspend fun card(name: String, tail: String = "1234", enabled: Boolean = true) =
        accounts.upsertAccount(AccountEntity(name = name + tail, type = AccountType.BANK_CARD,
            kind = AccountKind.ASSET, accountKey = "card-$name-$tail", bankName = name, cardLast4 = tail,
            balanceCents = 10_000L, isEnabled = enabled))
    private suspend fun balance(id: Long) = accounts.findById(id)!!.balanceCents!!
    private suspend fun wallet(channel: PayChannel) = accounts.findByAccountKey(channel.accountKey)!!.id
    private suspend fun rows() = dao.findBetween(0L, at + 86_400_000L)
    private suspend fun post(
        body: String = debit, key: String = "a", time: Long = at, stamp: Long = time,
        issuer: BankApp = BankApp.ICBC, lines: List<String> = emptyList(),
        inbox: BankNotificationCapture = capture,
    ) = inbox.receive(db, issuer, key, stamp) {
        NotificationPayload(issuer.packageName, issuer.label, body, lines, time)
    }

    private suspend fun pay(
        channel: PayChannel, time: Long, method: String = "", identity: String = "order-$time",
        merchant: String = "青竹书店",
    ) = LedgerCaptureBridge.persistPaymentInto(db, PaymentIntent(
        channel, PaymentKind.PAYMENT, 1200L, merchant, method, time,
        if (channel == PayChannel.ALIPAY) PackageWhitelist.ALIPAY else PackageWhitelist.WECHAT,
    ), identity)

    private fun wechatRow(minute: Long = at, shop: String = "青竹书店") =
        WeChatBillRow(shop, PaymentKind.PAYMENT, 1200L, minute)

    private suspend fun sync(vararg rows: WeChatBillRow) =
        WeChatAccessibilityCoordinator.handleBillRows(db, rows.toList(), at + 86_400_000L)

    private fun proof(row: WeChatBillRow, method: String, second: Int = 15) =
        WeChatPaymentDetail.parse(listOf(row.title, "-12.00", "目前状态", "支付成功",
            "支付时间", Instant.ofEpochMilli(row.occurredAt).atZone(zone).toLocalDateTime()
                .withSecond(second).toString().replace('T', ' '),
            "支付方式", method, "交易单号", "9000000000000000" + row.dedupHash.hashCode().toUInt()),
            row, zone)

    private suspend fun verify(row: WeChatBillRow, method: String, second: Int = 15) =
        WeChatCmbMatcher.confirmDetail(db, row, requireNotNull(proof(row, method, second)) { method })

    private suspend fun assertSilent(label: String) {
        assertTrue("$label 待分类", dao.findByReviewStatus(ReviewStatus.PENDING).isEmpty())
        assertTrue("$label 核对卡片", dao.reviews().isEmpty())
        assertTrue("$label 收件箱提醒", dao.observeReviews().first().isEmpty())
    }

    @Test fun timedTenpayDebitPairsWithWeChatInEitherOrderAndSurvivesReissueAndDetail() = runBlocking {
        val wx = wallet(PayChannel.WECHAT)
        for ((i, name) in listOf("招商银行", BankApp.ICBC.label).withIndex()) {
            val id = if (i == 0) card(name) else bank
            repeat(2) { n ->
                val minute = at + (i * 2 + n) * 1_200_000L
                val debit = TimedBankDebit(name, minute, "1234", "财付通快捷支付12.00元", bankFirst = n == 0)
                val row = wechatRow(minute)
                val payload = NotificationPayload(PackageWhitelist.WECHAT, "微信支付",
                    "支付成功 ¥12.00 商户名称：${row.title}", postTime = minute + 15_000L)
                val payment = PaymentCaptureCoordinator.decide(payload).single() as CaptureDecision.DirectRecord
                val walletBefore = balance(wx)
                val count = dao.count()
                if (debit.bankFirst) debit.send(db, capture)
                LedgerCaptureBridge.persistPaymentInto(db, payment.intent, "wx-$minute")
                if (!debit.bankFirst) {
                    assertEquals(walletBefore - 1200L, balance(wx))
                    debit.send(db, capture)
                }
                val original = dao.findBetween(minute, minute + 59_999L).single()
                assertEquals(name, id, original.accountId)
                assertEquals(name, debit.expectedAt, original.occurredAt)
                assertFalse("财付通" in original.merchantRaw)
                debit.send(db, capture, replayOf = original.id)
                assertEquals(name, count + 1, dao.count())
                assertEquals(name, walletBefore, balance(wx))
                assertEquals(name, 10_000L - (n + 1) * 1200L, balance(id))
                assertSilent("$name 财付通重发")

                sync(row)
                assertEquals(listOf(row), WeChatCmbMatcher.pendingRows(db, listOf(row)))
                val independent = i != n
                assertEquals(if (independent) 1 else 0, verify(row, if (independent) "零钱" else "${name}储蓄卡(1234)"))
                sync(row)
                assertEquals(id, dao.findById(original.id)!!.accountId)
                assertEquals(if (independent) wx else id, dao.findByWechatBill(row.dedupHash)!!.accountId)
                assertEquals(if (independent) count + 2 else count + 1, dao.count())
                assertEquals(if (independent) walletBefore - 1200L else walletBefore, balance(wx))
                assertEquals(10_000L - (n + 1) * 1200L, balance(id))
                assertTrue(dao.unresolvedIncludingAutomatic().isEmpty())
                assertSilent("$name 微信主动同步")
            }
        }
    }

    @Test fun unbracketedTenpayMatchesOnlyWeChatWhenAlipayHasTheSameAmount() = runBlocking {
        val cmb = card("招商银行")
        val ali = wallet(PayChannel.ALIPAY)
        val debit = TimedBankDebit("招商银行", at, "1234", "财付通快捷支付12.00元", bankFirst = false)
        val aliId = pay(PayChannel.ALIPAY, at + 1_000L, merchant = "南街水果店")
        val wxId = pay(PayChannel.WECHAT, at + 15_000L)
        debit.send(db, capture)
        debit.send(db, capture, replayOf = wxId)
        assertEquals(2, dao.count())
        assertEquals(ali, dao.findById(aliId)!!.accountId)
        assertEquals(cmb, dao.findById(wxId)!!.accountId)
        assertEquals(8800L, balance(ali))
        assertEquals(8800L, balance(cmb))
        assertEquals(10_000L, balance(wallet(PayChannel.WECHAT)))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun allBankAppsCheckWeChatCardInBothOrdersAndAfterBillSync() = runBlocking {
        val wx = wallet(PayChannel.WECHAT)
        BankApp.entries.forEachIndexed { index, app ->
            val id = if (app == BankApp.ICBC) bank else card(app.label)
            repeat(3) { order ->
                val time = at + (index * 3 + order) * 300_000L
                val row = wechatRow(time)
                val text = "尾号1234消费12.00元，商户：测试商贸公司"
                val label = "${app.label} 顺序$order"
                if (order == 1) pay(PayChannel.WECHAT, time + 1_000)
                if (order == 2) sync(row)
                if (order != 0) {
                    assertEquals(label, 8800L, balance(wx))
                    assertTrue(WeChatCmbMatcher.pendingRows(db, listOf(row)).isEmpty())
                }
                assertEquals(label, if (order == 0) Outcome.INSERTED else Outcome.MERGED,
                    post(text, time = time + 59_000, issuer = app).single())
                if (order == 0) pay(PayChannel.WECHAT, time + 1_000)
                assertEquals(label, 10_000L, balance(wx))
                assertSilent("$label 仅双端匹配")
                repeat(2) { sync(row) }
                assertEquals(label, listOf(row), WeChatCmbMatcher.pendingRows(db, listOf(row)))
                assertSilent("$label 等待详情")
                assertEquals(label, 0, verify(row, "${app.label}储蓄卡(1234)"))
                assertEquals(label, id, dao.findByWechatBill(row.dedupHash)!!.accountId)
                assertEquals(label, Outcome.REPLAY, post(text, time = time + 59_000, issuer = app).single())
                sync(row)
                assertTrue(label, WeChatCmbMatcher.pendingRows(db, listOf(row)).isEmpty())
                assertEquals(label, 10_000L, balance(wx))
                assertEquals(label, 10_000L - 1200L * (order + 1), balance(id))
                assertEquals(label, index * 3 + order + 1, dao.count())
                assertTrue(label, dao.reviews().isEmpty())
                assertTrue(label, dao.findByReviewStatus(ReviewStatus.PENDING).isEmpty())
                assertTrue(label, dao.unresolvedIncludingAutomatic().isEmpty())
            }
        }
    }

    @Test fun changeAfterProvisionalPairIsPostedSilentlyOnceForEveryIssuerInBothOrders() = runBlocking {
        val wx = wallet(PayChannel.WECHAT)
        accounts.updateBalance(wx, 100_000L, at)
        val issuers = listOf("招商银行") + BankApp.entries.map { it.label }
        for ((i, name) in issuers.withIndex()) {
            val issuer = BankApp.forName(name)
            val id = if (issuer == BankApp.ICBC) bank else card(name)
            repeat(2) { n ->
                val ordinal = 2 * i + n
                val minute = at + ordinal * 300_000L
                val row = wechatRow(minute, "青禾号$ordinal")
                val whenBank = minute + if (n == 0) 18_654L else 18_671L
                val whenWx = minute + if (n == 0) 18_671L else 18_654L
                val label = "$name 微信零钱，顺序$n"
                suspend fun alert() {
                    if (issuer == null) {
                        assertEquals("招商银行", name)
                        CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit("1234", 1200L, "",
                            whenBank, PackageWhitelist.CMB), LedgerCaptureBridge.rulesJson)
                    } else post("尾号1234消费12.00元", key = "bank-$ordinal", time = whenBank, issuer = issuer)
                }
                if (n == 0) alert()
                pay(PayChannel.WECHAT, whenWx, merchant = row.title)
                if (n == 1) alert()
                val original = dao.findBetween(minute, minute + 59_999L).single()
                assertEquals(label, id, original.accountId)
                assertSilent(label)
                sync(row)
                assertEquals(label, 0, LedgerWidgetSnapshot.load(db, minute, zone).pendingCount)
                assertEquals(label, listOf(row), WeChatCmbMatcher.pendingRows(db, listOf(row)))
                assertEquals(label, 1, verify(row, "零钱"))
                repeat(2) {
                    sync(row)
                    alert()
                    pay(PayChannel.WECHAT, whenWx, merchant = row.title)
                }
                assertEquals(label, id, dao.findById(original.id)!!.accountId)
                assertEquals(label, wx, dao.findByWechatBill(row.dedupHash)!!.accountId)
                assertEquals(label, 10_000L - (n + 1) * 1200L, balance(id))
                assertEquals(label, 100_000L - (ordinal + 1) * 1200L, balance(wx))
                assertEquals(label, (ordinal + 1) * 2, dao.count())
                assertTrue(label, dao.unresolvedIncludingAutomatic().isEmpty())
                assertSilent(label)
            }
        }
    }

    @Test fun sameTailOnCmbAndTwoOtherBanksRequiresBothBankAndTail() = runBlocking {
        val cmb = card("招商银行")
        val ccb = card("建设银行")
        val row = wechatRow()
        post(time = at + 15_000L)
        post(time = at + 25_000L, issuer = BankApp.CCB)
        CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit("1234", 1200L, "", at + 15_000L,
            PackageWhitelist.CMB), LedgerCaptureBridge.rulesJson)
        sync(row)
        for (invalid in listOf("中国农业银行信用卡(1234)", "建行储蓄卡(4321)")) {
            assertEquals(0, verify(row, invalid))
            assertNull(dao.findByWechatBill(row.dedupHash))
        }
        assertEquals(0, verify(row, "中國建設銀行借記卡（尾號1234）"))
        assertEquals(ccb, dao.findByWechatBill(row.dedupHash)!!.accountId)
        assertEquals(3, dao.count())
        for (id in listOf(cmb, bank, ccb)) assertEquals(8800L, balance(id))
        assertEquals(10_000L, balance(wallet(PayChannel.WECHAT)))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun twoWechatBillsBeforeBankAreSeparatedByMethodAndReplayIsSafe() = runBlocking {
        val one = wechatRow()
        val two = wechatRow(shop = "另一家店")
        sync(one, two)
        assertEquals(Outcome.HELD, post("尾号1234消费12.00元", time = at + 45_000).single())
        assertEquals(listOf(one, two), WeChatCmbMatcher.pendingRows(db, listOf(one, two)))
        verify(one, "零钱")
        verify(two, "工行信用卡(1234)")
        repeat(2) { sync(one, two) }
        assertEquals(wallet(PayChannel.WECHAT), dao.findByWechatBill(one.dedupHash)!!.accountId)
        assertEquals(bank, dao.findByWechatBill(two.dedupHash)!!.accountId)
        assertEquals(8800L, balance(bank))
        assertEquals(8800L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(2, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun twoConfirmedWalletBillsDoNotLoseIndependentBankDebit() = runBlocking {
        val one = wechatRow()
        val two = wechatRow(shop = "另一家店")
        sync(one, two)
        assertEquals(Outcome.HELD, post(time = at + 45_000).single())
        verify(one, "零钱通")
        assertEquals(1, verify(two, "微信余额"))
        repeat(2) { sync(one, two) }
        assertEquals(Outcome.REPLAY, post(time = at + 45_000).single())
        assertEquals(8800L, balance(bank))
        assertEquals(7600L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(3, dao.count())
        assertTrue(dao.reviews().isEmpty())
        assertEquals(BankApp.ICBC.packageName, db.rawCaptureEventDao()
            .recentNotifications(at, at + 60_000, 1200L, "BANK_DEBIT").single { it.linkedTransactionId != null }.packageName)
    }

    @Test fun blankMerchantNotificationIsSilentAndStillChecksOneWechatBill() = runBlocking {
        val row = wechatRow()
        post("尾号1234消费12.00元")
        pay(PayChannel.WECHAT, at + 10_000L)
        assertSilent("无商户的银行通知")
        sync(row)
        assertSilent("微信账单列表")
        assertEquals(listOf(row), WeChatCmbMatcher.pendingRows(db, listOf(row)))
        assertEquals(0, verify(row, "工商银行（1234）"))
        pay(PayChannel.WECHAT, at + 10_000L)
        sync(row)
        assertEquals(bank, dao.findByWechatBill(row.dedupHash)!!.accountId)
        assertTrue(dao.findByReviewStatus(ReviewStatus.PENDING).isEmpty())
        assertEquals(8800L, balance(bank))
        assertEquals(10_000L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(1, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun bankBeforeAndAfterWechatCannotCrossMinuteEvenOneSecondApart() = runBlocking {
        post(time = at + 59_000L)
        pay(PayChannel.WECHAT, at + 60_000L)
        val first = wechatRow(at + 60_000L)
        sync(first)
        pay(PayChannel.WECHAT, at + 359_000L)
        assertEquals(Outcome.INSERTED, post(time = at + 360_000L).single())
        val second = wechatRow(at + 300_000L)
        sync(second)
        assertTrue(WeChatCmbMatcher.pendingRows(db, listOf(first, second)).isEmpty())
        assertEquals(4, dao.count())
        assertEquals(7600L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(7600L, balance(bank))
    }

    @Test fun knownAlipayCardCannotBeClaimedByWeChatInEitherOrder() = runBlocking {
        val ali = "尾号1234消费12元，商户：支付宝-青竹书店"
        post(ali)
        pay(PayChannel.WECHAT, at + 8_000L)
        sync(wechatRow())
        val second = wechatRow(at + 300_000L)
        sync(second)
        assertEquals(Outcome.INSERTED, post(ali, time = at + 310_000L).single())
        sync(second)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(4, dao.count())
        assertEquals(7600L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(7600L, balance(bank))
    }

    @Test fun aliasAndTraditionalBankNamesDoNotWeakenAccountValidation() = runBlocking {
        val row = wechatRow()
        val names = mapOf("中國農業銀行" to BankApp.ABC, "廣發銀行" to BankApp.CGB, "中行" to BankApp.BOC,
            "上海浦東發展銀行" to BankApp.SPDB, "興業銀行" to BankApp.CIB, "郵儲銀行" to BankApp.PSBC)
        for ((issuer, expected) in names)
            assertEquals(expected.label, proof(row, "${issuer}借記卡（****1234）")?.bankName)
        for (invalid in listOf("银行卡(1234)", "其他银行储蓄卡(1234)", "工商银行(123)", "工行(1234)+零钱",
            "工行(1234)建行(1234)", "尾号1234", "零钱不足", "信用卡(1234)")) assertNull(invalid, proof(row, invalid))
        post()
        sync(row)
        val duplicate = card("工行")
        verify(row, "工商银行储蓄卡(1234)")
        assertNull(dao.findByWechatBill(row.dedupHash))
        accounts.setEnabled(duplicate, false)
        accounts.setEnabled(bank, false)
        verify(row, "工行信用卡(1234)")
        assertNull(dao.findByWechatBill(row.dedupHash))
        assertEquals(listOf(row), WeChatCmbMatcher.pendingRows(db, listOf(row)))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
    }

    @Test fun confirmedPaymentRefundOnlyCreditsItsOwnBank() = runBlocking {
        val row = wechatRow()
        post()
        sync(row)
        verify(row, "工商银行储蓄卡（1234）")
        val refund = WeChatBillRow("青竹书店-退款", PaymentKind.REFUND, 300L, at + 300_000L)
        repeat(2) { sync(refund, row) }
        assertEquals(9100L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        val paid = dao.findByWechatBill(row.dedupHash)!!
        assertEquals(900L, paid.effectiveAmountCents)
        assertEquals(bank, dao.findRefundsOf(paid.id).single().accountId)
    }

    @Test fun notificationChannelSurvivesBackupWithoutDiagnosticEvents() = runBlocking {
        post("尾号1234消费12.00元")
        post("尾号1234通过支付宝快捷支付12.00元", time = at + 300_000L)
        db.rawCaptureEventDao().purgeOlderThan(at + 86400_000L)
        val backup = BackupRepository(db, ApplicationProvider.getApplicationContext<Context>().contentResolver)
        assertTrue(backup.restoreText(backup.exportText()) is RestoreResult.Restored)
        val cardPayment = wechatRow()
        val changePayment = wechatRow(at + 300_000L)
        val page = listOf(cardPayment, changePayment)
        sync(cardPayment, changePayment)
        assertEquals(listOf(cardPayment), WeChatCmbMatcher.pendingRows(db, page))
        assertEquals(0, verify(cardPayment, "工商银行信用卡（1234）"))
        sync(cardPayment, changePayment)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(bank, dao.findByWechatBill(cardPayment.dedupHash)!!.accountId)
        assertEquals(wallet(PayChannel.WECHAT), dao.findByWechatBill(changePayment.dedupHash)!!.accountId)
        assertEquals(7600L, balance(bank))
        assertEquals(8800L, balance(wallet(PayChannel.WECHAT)))
    }

    @Test fun oldBankReceiptsUseTheirOriginalChannelWhenAvailable() = runBlocking {
        post("尾号1234消费12元，商户：财付通-青竹书店")
        post("尾号1234消费12元，商户：支付宝-青竹书店", time = at + 300_000L)
        for (tx in rows()) dao.linkPayment(tx.id, "")
        val row = wechatRow()
        val other = wechatRow(at + 300_000L)
        sync(row, other)
        assertEquals(listOf(row), WeChatCmbMatcher.pendingRows(db, listOf(row, other)))
        assertEquals(0, verify(row, "工行储蓄卡（1234）"))
        assertEquals(bank, dao.findByWechatBill(row.dedupHash)!!.accountId)
        assertEquals(wallet(PayChannel.WECHAT), dao.findByWechatBill(other.dedupHash)!!.accountId)
        assertEquals(8800L, balance(wallet(PayChannel.WECHAT)))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun thirteenBanksSameSuffixIndependentAndReplaySafe() = runBlocking {
        BankApp.entries.forEach { app ->
            val cardId = if (app == BankApp.ICBC) bank else card(app.label)
            assertEquals(Outcome.INSERTED, post(issuer = app).single())
            assertEquals(Outcome.REPLAY, post(issuer = app, inbox = BankNotificationCapture()).single())
            assertEquals(8800L, balance(cardId))
            assertEquals(Outcome.INSERTED, post(credit, issuer = app).single())
            assertEquals(10000L, balance(cardId))
        }
        assertEquals(BankApp.entries.size * 2, dao.count())
        assertTrue(dao.reviews().isEmpty())
        val traces = db.rawCaptureEventDao().recentNotifications(at, at, 1200, "BANK_DEBIT")
        assertEquals(BankApp.entries.map { it.packageName }.toSet(), traces.map { it.packageName }.toSet())
        assertTrue(traces.none { "青竹" in it.rawTextSanitized || "余额" in it.rawTextSanitized })
    }

    @Test fun platformListenerAcceptsThirteenIssuersAndIgnoresRemovedApp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = Robolectric.buildService(LedgerNotificationListener::class.java)
        val listener = controller.get()
        LedgerCaptureBridge.install(db)
        try {
            fun send(pkg: String, id: Int, builder: Notification.Builder) {
                val notification = builder.setWhen(at).build()
                listener.onNotificationPosted(StatusBarNotification(pkg, pkg, id, null, 1000, 0, 0,
                    notification, android.os.Process.myUserHandle(), at))
            }
            fun builder() = Notification.Builder(context, "test").setContentTitle("动账提醒").setContentText(debit)
            card("招商银行")
            send("com.cmbchina.ccd.pluto.cmbActivity", 99, builder())
            for ((i, app) in BankApp.entries.withIndex()) {
                if (app != BankApp.ICBC) card(app.label)
                send(app.packageName, i, builder())
            }
            withTimeout(10_000L) { while (dao.count() < BankApp.entries.size) delay(10) }
            assertEquals(BankApp.entries.size, dao.count())
            val grouped = Notification.Builder(context, "test").setContentTitle("变动通知").setContentText("新增两条")
                .setStyle(Notification.InboxStyle().addLine("尾号1234消费9元").addLine("尾号1234消费9元"))
            send(BankApp.ICBC.packageName, 88, grouped)
            withTimeout(10_000L) { while (dao.reviews().isEmpty()) delay(10) }
            assertEquals(7900L, balance(bank))
            assertEquals(900L, dao.reviews().single().amountCents)
            assertEquals(14, dao.count())
        } finally {
            controller.destroy()
            LedgerCaptureBridge.uninstall(db)
        }
    }

    @Test fun differentTailAndAmountNeverHitFiveSecondGuard() = runBlocking {
        val second = card("工商银行", "4321")
        post()
        post(debit.replace("1234", "4321"), time = at + 1000L)
        post(debit.replace("12.00元", "9.00元"), time = at + 1800L)
        assertEquals(7900L, balance(bank))
        assertEquals(8800L, balance(second))
        assertEquals(3, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun disabledIssuerNeverReadsTextAndOtherTailCannotFallBack() = runBlocking {
        accounts.setEnabled(bank, false)
        card("中国银行")
        assertTrue(capture.receive(db, BankApp.ICBC, "a", at) { error("不应读取通知") }.isEmpty())
        card("工行", "4321")
        assertEquals(Outcome.SKIPPED, post().single())
        assertTrue(rows().isEmpty())
        assertTrue(dao.reviews().isEmpty())
        assertEquals(0, db.rawCaptureEventDao().count())
    }

    @Test fun missingTailNeedsAccountDecisionAndDisabledChoiceIsRejected() = runBlocking {
        val other = card("建行")
        val second = card("工行", "4321")
        assertEquals(Outcome.HELD, post("消费12.00元").single())
        val review = dao.reviews().single()
        assertEquals(0L, review.accountId)
        val event = BankNotificationLedger.movement(review)
        assertEquals(listOf(bank, second), BankNotificationLedger.choices(event, accounts.getAll()).map { it.id })
        assertFalse(BankNotificationLedger.resolve(db, review.dedupHash, null, other))
        accounts.setEnabled(second, false)
        assertFalse(BankNotificationLedger.resolve(db, review.dedupHash, null, second))
        assertEquals(0, dao.count())
        assertTrue(BankNotificationLedger.resolve(db, review.dedupHash, null, bank))
        assertEquals(8800L, balance(bank))
        assertEquals(Outcome.REPLAY, post("消费12.00元").single())
        assertEquals(Outcome.HELD, post("转入5元", "new").single())
        assertTrue(BankNotificationLedger.ignore(db, dao.reviews().single().dedupHash))
        assertEquals(Outcome.REPLAY, post("转入5元", "new").single())
        assertEquals(1, dao.count())
    }

    @Test fun fiveSecondsHoldsUntilMergeOrNewWithBothDirections() = runBlocking {
        assertEquals(Outcome.INSERTED, post().single())
        val original = rows().single()
        assertEquals(Outcome.REPLAY, post(debit.replace("青竹书店", "青竹书店一店"), time = at + 60_000L, stamp = at).single())
        assertEquals(Outcome.HELD, post(key = "b", time = at + 5000).single())
        val review = dao.reviews().single()
        assertEquals(original.id, BankNotificationLedger.matches(db, review).single().id)
        assertEquals(8800L, balance(bank))
        assertFalse(BankNotificationLedger.resolve(db, review.dedupHash, original.id + 999L))
        assertTrue(BankNotificationLedger.resolve(db, review.dedupHash, original.id))
        assertEquals(Outcome.REPLAY, post(key = "b", time = at + 5000).single())
        assertEquals(Outcome.HELD, post(key = "c", time = at + 1000).single())
        val key = dao.reviews().single().dedupHash
        assertTrue(BankNotificationLedger.resolve(db, key, null))
        assertFalse(BankNotificationLedger.resolve(db, key, null))
        assertEquals(7600L, balance(bank))
        assertEquals(Outcome.INSERTED, post(credit).single())
        assertEquals(Outcome.HELD, post(credit, key = "d", time = at + 2).single())
        assertEquals(8800L, balance(bank))
        assertEquals(Outcome.INSERTED, post(key = "e", time = at + 10001).single())
        assertEquals(4, dao.count())
    }

    @Test fun foldedLinesRepostedAndConcurrentCallbacksDoNotDoubleDebit() = runBlocking {
        val results = List(6) {
            async(Dispatchers.IO) { post(inbox = BankNotificationCapture()).single() }
        }.awaitAll()
        assertEquals(1, results.count { it == Outcome.INSERTED })
        assertEquals(5, results.count { it == Outcome.REPLAY })
        assertEquals(Outcome.REPLAY, post().single())
        assertEquals(listOf(Outcome.HELD, Outcome.INSERTED),
            post(time = at + 999, lines = listOf(debit, debit, credit)))
        assertTrue(post(time = at + 1300, lines = listOf(debit, debit, credit)).isEmpty())
        assertEquals(1, dao.reviews().size)
        assertEquals(2, dao.count())
        assertEquals(10000L, balance(bank))
    }

    @Test fun refundOnlyOffsetsMatchingCardAndUncertainRefundStaysInInbox() = runBlocking {
        post()
        val original = rows().single()
        val refund = "尾号1234消费退款12元，商户：青竹书店"
        assertEquals(Outcome.INSERTED, post(refund, "refund", at + 30_000).single())
        assertEquals(Outcome.REPLAY, post(refund, "refund", at + 30_000).single())
        assertEquals(original.id, rows().single { it.type == TxType.INCOME }.refundOfTxId)
        assertEquals(0L, dao.findById(original.id)!!.effectiveAmountCents)
        assertEquals(10000L, balance(bank))
        assertEquals(Outcome.HELD, post("尾号1234退款50.00元", "extra", at + 40_000).single())
        assertEquals(2, dao.count())
        assertTrue(AccountRefundLedger.isRefundReview(dao.reviews().single().dedupHash))
        assertEquals(10000L, balance(bank))
    }

    @Test fun bankFirstThenWechatOrAlipayOnlyFillsOnce() = runBlocking {
        for ((index, channel) in PayChannel.entries.withIndex()) {
            val time = at + index * 200_000L
            val body = "尾号1234通过${channel.label}快捷支付12.00元"
            assertEquals(Outcome.INSERTED, post(body, time = time).single())
            val tx = rows().single { it.occurredAt == time }
            assertEquals(tx.id, pay(channel, time + 2000))
            pay(channel, time + 2000)
            assertEquals("青竹书店", dao.findById(tx.id)!!.merchantRaw)
            assertEquals(10_000L, balance(wallet(channel)))
        }
        assertEquals(7600L, balance(bank))
        assertEquals(2, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun walletFirstReassignsOriginalWithoutSecondDebitInBothChannels() = runBlocking {
        for ((index, channel) in PayChannel.entries.withIndex()) {
            val time = at + index * 200_000L
            val id = pay(channel, time)
            assertEquals(8800L, balance(wallet(channel)))
            dao.updateExcludeFromBudget(id, true)
            val text = "尾号1234消费12元，商户：${channel.label}-青竹书店"
            assertEquals(Outcome.MERGED, post(text, time = time + 4500L).single())
            assertEquals(Outcome.REPLAY, post(text, time = time + 4500L).single())
            pay(channel, time)
            val original = dao.findById(id)!!
            assertEquals(bank, original.accountId)
            assertTrue(original.excludeFromBudget)
            assertEquals(10000L, balance(wallet(channel)))
        }
        assertEquals(7600L, balance(bank))
        assertEquals(2, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun explicitWalletPaymentsStaySeparateInEitherOrder() = runBlocking {
        var time = at
        for (channel in PayChannel.entries) {
            val method = if (channel == PayChannel.WECHAT) "零钱" else "余额"
            pay(channel, time, method)
            post(time = time + 500L)
            if (channel == PayChannel.WECHAT) {
                // 实时提示不等于订单详情，核实为零钱后必须与银行卡分开，重扫也只补回一次。
                assertEquals(10000L, balance(wallet(channel)))
                val row = wechatRow(time)
                sync(row)
                assertEquals(1, verify(row, method))
                sync(row)
            }
            time += 200_000L
            post(time = time)
            pay(channel, time + 500L, method)
            if (channel == PayChannel.WECHAT) {
                assertEquals(8800L, balance(wallet(channel)))
                val row = wechatRow(time / 60_000 * 60_000)
                sync(row)
                assertEquals(1, verify(row, method))
                sync(row)
            }
            assertEquals(7600L, balance(wallet(channel)))
            time += 200_000L
        }
        assertEquals(5200L, balance(bank))
        assertEquals(8, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun noBlindMergingAcrossShopsChannelsOrCmb() = runBlocking {
        val cmb = card("招商银行")
        val debitWx = "尾号1234消费12元，商户：财付通-青竹书店"
        post(debitWx)
        pay(PayChannel.ALIPAY, at + 2000L)
        assertEquals(8800L, balance(wallet(PayChannel.ALIPAY)))
        post(time = at + 180_000L)
        pay(PayChannel.WECHAT, at + 181_000L, merchant = "月光餐厅")
        val row = wechatRow(at + 180_000L, "月光餐厅")
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        sync(row)
        assertEquals(1, verify(row, "零钱"))
        assertEquals("青竹书店", rows().single { it.accountId == bank && it.occurredAt == at + 180_000L }.merchantRaw)
        assertEquals(8800L, balance(wallet(PayChannel.WECHAT)))
        val notify = NotificationRouter.routeAll(NotificationPayload(PackageWhitelist.CMB, "招商银行",
            "您尾号1234的账户扣款人民币12.00元", postTime = at + 400_000)).single() as NotifyEvent.CmbDebit
        CmbCaptureCoordinator.record(db, notify, LedgerCaptureBridge.rulesJson, notify.occurredAt)
        post(time = at + 400_001)
        assertEquals(8800L, balance(cmb))
        assertEquals(6400L, balance(bank))
        assertEquals(6, dao.count())
    }

    @Test fun ambiguousPaymentHeldAndUserCanMergeOrConfirmNew() = runBlocking {
        post("尾号1234消费12.00元")
        pay(PayChannel.WECHAT, at + 1000L)
        assertSilent("唯一通知已配对")
        pay(PayChannel.WECHAT, at + 2000L)
        val pending = dao.reviews().single()
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(rows().single().id, WalletNotificationGuard.matches(db, pending).single().id)
        assertTrue(WalletNotificationGuard.resolve(db, pending.dedupHash, rows().single().id))
        assertEquals(1, dao.count())
        post("尾号1234消费12.00元", time = at + 200_000L)
        pay(PayChannel.WECHAT, at + 201_000L)
        assertSilent("下一分钟唯一通知已配对")
        pay(PayChannel.WECHAT, at + 202_000L)
        assertTrue(WalletNotificationGuard.resolve(db, dao.reviews().single().dedupHash, null))
        assertEquals(3, dao.count())
        assertEquals(8800L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(7600L, balance(bank))
    }

    @Test fun delayedDifferentShopLabelsKeepBothPaymentsSilentUntilVerified() = runBlocking {
        val bankText = "尾号1234消费12元，商户：财付通-青竹商贸有限公司"
        post(bankText)
        pay(PayChannel.WECHAT, at + 15_000L)
        assertSilent("微信不同商户简称")
        val wx = wechatRow()
        sync(wx)
        assertEquals(listOf(wx), WeChatCmbMatcher.pendingRows(db, listOf(wx)))
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        pay(PayChannel.ALIPAY, at + 300_000L)
        assertEquals(Outcome.MERGED, post(bankText.replace("财付通", "支付宝"), time = at + 315_000L).single())
        assertSilent("支付宝与微信不相互占用")
        assertEquals(2, dao.count())
        assertEquals(7600L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
        val listed = aliRow().copy(occurredAt = at + 300_000L)
        val verified = listed.copy(payment = listed.payment!!.copy(paidAt = at + 301_000L))
        assertEquals(1, AlipayBillWriter.write(db, listOf(verified)).linked)
        assertEquals(bank, dao.findByAlipayBill(verified.billKey)!!.accountId)
        assertEquals(listOf(wx), WeChatCmbMatcher.pendingRows(db, listOf(wx)))
        assertEquals(0, verify(wx, "工商银行储蓄卡(1234)"))
        assertEquals(bank, dao.findByWechatBill(wx.dedupHash)!!.accountId)
        assertSilent("两个订单分别关联")
        assertTrue(dao.unresolvedIncludingAutomatic().isEmpty())
        assertEquals(7600L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
    }

    @Test fun cannotPickBetweenTwoWalletsOrMoveAnEditedRecord() = runBlocking {
        val wx = pay(PayChannel.WECHAT, at)
        val ali = pay(PayChannel.ALIPAY, at + 1)
        assertEquals(Outcome.HELD, post(time = at + 500L).single())
        val held = dao.reviews().single()
        assertEquals(setOf(wx, ali), BankNotificationLedger.matches(db, held).map { it.id }.toSet())
        assertEquals(10000L, balance(bank))
        assertTrue(BankNotificationLedger.resolve(db, held.dedupHash, ali))
        assertEquals(8800L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
        assertEquals(8800L, balance(bank))
        val edited = pay(PayChannel.WECHAT, at + 240_000L)
        dao.updateReviewStatus(edited, ReviewStatus.USER_CONFIRMED)
        val snapshot = dao.findById(edited)
        post(time = at + 241_000L)
        assertEquals(snapshot, dao.findById(edited))
        assertEquals(8800L, balance(bank))
        assertEquals(edited, dao.reviews().single().originTxId)
    }

    @Test fun sameTimeExpandedRowCannotHideAnotherMerchantOrConfuseRefreshOrder() = runBlocking {
        val other = debit.replace("青竹书店", "晨光超市")
        post()
        assertEquals(listOf(Outcome.HELD), post(lines = listOf(other, debit)))
        assertTrue(post(lines = listOf(debit, other)).isEmpty())
        assertEquals("晨光超市", dao.reviews().single().merchantRaw)
        assertEquals(8800L, balance(bank))
    }

    @Test fun crossWalletReceiptStaysOnTheFirstChannelInEitherOrder() = runBlocking {
        post()
        pay(PayChannel.WECHAT, at + 2000)
        pay(PayChannel.ALIPAY, at + 2200)
        assertEquals(2, dao.count())
        assertEquals(8800L, balance(wallet(PayChannel.ALIPAY)))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        val second = at + 300_000L
        pay(PayChannel.ALIPAY, second)
        post(time = second + 2000)
        pay(PayChannel.WECHAT, second + 2200)
        assertEquals(4, dao.count())
        assertEquals(8800L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(8800L, balance(wallet(PayChannel.ALIPAY)))
        assertEquals(7600L, balance(bank))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun refundFromBothChannelsBelongsToOriginalCardInEitherOrder() = runBlocking {
        for ((i, channel) in PayChannel.entries.withIndex()) {
            val time = at + i * 900000L
            val store = "山中书店$i"
            post("尾号1234消费12元，商户：${channel.label}-$store", time = time)
            val refund = "尾号1234退款12元，商户：${channel.label}-$store"
            val intent = PaymentIntent(channel, PaymentKind.REFUND, 1200L, store, capturedAt = time + 30_000L,
                packageName = if (channel == PayChannel.WECHAT) PackageWhitelist.WECHAT else PackageWhitelist.ALIPAY)
            if (i == 0) LedgerCaptureBridge.persistPaymentInto(db, intent, "refund-$i")
            post(refund, "refund-$i", time + 32_000L)
            LedgerCaptureBridge.persistPaymentInto(db, intent, "refund-$i")
            assertEquals(10000L, balance(wallet(channel)))
            assertEquals(10000L, balance(bank))
            assertTrue(dao.reviews().isEmpty())
        }
        assertEquals(4, dao.count())
        assertEquals(2, rows().count { it.refundOfTxId != null && it.accountId == bank })
    }

    @Test fun sameBankReceiptCannotAbsorbTwoDistinctWalletNotices() = runBlocking {
        post()
        val first = pay(PayChannel.WECHAT, at + 200)
        pay(PayChannel.WECHAT, at + 1000)
        assertEquals(1, dao.count())
        assertEquals(first, dao.reviews().single().originTxId)
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(8800L, balance(bank))
    }

    @Test fun wechatBillRescanDoesNotTurnBankPaymentIntoAnotherWalletEntry() = runBlocking {
        post("尾号1234消费12元，商户：微信支付-青竹书店", time = at + 24000L)
        val row = WeChatBillRow("青竹书店", PaymentKind.PAYMENT, 1200L, at)
        repeat(2) { WeChatAccessibilityCoordinator.handleBillRows(db, listOf(row), at + 60_000L) }
        assertEquals(listOf(row), WeChatCmbMatcher.pendingRows(db, listOf(row)))
        assertEquals(0, verify(row, "中国工商银行储蓄卡（1234）"))
        sync(row)
        assertEquals(bank, dao.findByWechatBill(row.dedupHash)!!.accountId)
        assertEquals(1, dao.count())
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        assertTrue(dao.reviews().isEmpty())
    }

    private fun aliRow(
        method: String = "中国工商银行储蓄卡（1234）", number: Int = 1, seconds: Long = 12,
    ): AlipayBillPageParser.Row {
        val row = AlipayBillPageParser.parse(
            listOf("2026年12月", "青竹书店，-12.00元，购物，，12-27 11:10"), at + 3600_000L, zone,
        ).rows.single()
        val payment = AlipayPayment.parse(row, at + seconds * 1000, "-12.00", method, number.toString().padStart(28, '0'),
            "青竹书店", row.merchantRaw, success = true, refunded = false)
        assertNotNull(payment)
        return row.copy(payment = payment)
    }

    @Test fun alipayVerifiedBillBeforeBankResolvesOnlyMatchingAccount() = runBlocking {
        val row = aliRow()
        assertEquals(1, AlipayBillWriter.write(db, listOf(row), LedgerCaptureBridge.rulesJson).inserted)
        assertEquals(1, dao.count())
        val original = dao.findByAlipayBill(row.billKey)!!
        assertEquals(bank, original.accountId)
        assertEquals(at + 12_000L, original.occurredAt)
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
        assertTrue(dao.reviews().isEmpty())
        val ccb = card("建设银行")
        assertEquals(Outcome.INSERTED, post(issuer = BankApp.CCB, time = at + 12_000L).single())
        assertTrue(dao.reviews().isEmpty())
        assertEquals(Outcome.MERGED, post(time = at + 13_000L).single())
        assertEquals(Outcome.REPLAY, post(time = at + 13_000L, inbox = BankNotificationCapture()).single())
        assertEquals(original.id, dao.findByAlipayBill(row.billKey)!!.id)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(bank, dao.findByAlipayBill(row.billKey)!!.accountId)
        assertEquals(2, dao.count())
        assertEquals(8800L, balance(ccb))
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
    }

    @Test fun bankThenVerifiedAliBillChecksChannelAndNeverRecharges() = runBlocking {
        val row = aliRow("工商银行储蓄卡（1234）")
        post("尾号1234通过支付宝快捷支付12.00元", time = at + 13000L)
        repeat(2) { AlipayBillWriter.write(db, listOf(row), LedgerCaptureBridge.rulesJson) }
        assertEquals(bank, dao.findByAlipayBill(row.billKey)!!.accountId)
        assertEquals("青竹书店", dao.findByAlipayBill(row.billKey)!!.merchantRaw)
        assertEquals(1, dao.count())
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
        assertTrue(dao.reviews().isEmpty())
    }

    private suspend fun writeBills(vararg rows: AlipayBillPageParser.Row) =
        AlipayBillWriter.write(db, rows.toList(), LedgerCaptureBridge.rulesJson)

    @Test fun verifiedOrderForEverySupportedIssuerAndCustomCardUsesItsOwnBalance() = runBlocking {
        BankApp.entries.forEachIndexed { index, issuer ->
            val id = if (issuer == BankApp.ICBC) bank else card(issuer.label)
            val row = aliRow(issuer.label + "储蓄卡尾号1234", index + 1)
            assertEquals(issuer.label, 1, writeBills(row).inserted)
            assertEquals(id, dao.findByAlipayBill(row.billKey)!!.accountId)
            assertEquals(Outcome.MERGED, post(issuer = issuer, time = at + 23_000L).single())
            assertEquals(8800L, balance(id))
        }
        val custom = card("松林银行", "5678")
        val order = aliRow("松林银行借记卡(5678)", 101)
        assertEquals(1, writeBills(order).inserted)
        assertEquals(custom, dao.findByAlipayBill(order.billKey)!!.accountId)
        assertEquals(8800L, balance(custom))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
        assertTrue(dao.reviews().isEmpty())
        assertEquals(BankApp.entries.size + 1, dao.count())
    }

    @Test fun unknownCardDisabledCardAmbiguousAliasAndMixedPaymentStayInInbox() = runBlocking {
        val disabled = card("建设银行", enabled = false)
        val alias = card("工行")
        val methods = listOf("中国工商银行(1234)", "建设银行(1234)", "交通银行(1234)", "储蓄卡(1234)",
            "中国工商银行储蓄卡", "中国工商银行(4321)", "组合支付 余额+建设银行(1234)")
        val orders = methods.mapIndexed { i, method -> aliRow(method, i + 1) }
        repeat(2) { assertEquals(methods.size, writeBills(*orders.toTypedArray()).held) }
        assertEquals(methods.size, dao.reviews().size)
        assertEquals(0, dao.count())
        for (id in listOf(bank, disabled, alias, wallet(PayChannel.ALIPAY))) assertEquals(10000L, balance(id))
        accounts.setEnabled(alias, false)
        assertEquals(1, writeBills(orders.first()).inserted)
        assertEquals(8800L, balance(bank))
        assertEquals(methods.size - 1, dao.reviews().size)
    }

    @Test fun separateBankOrdersInOneMinuteSurviveReplayAndAmbiguousLateNotice() = runBlocking {
        val one = aliRow(number = 1)
        val two = aliRow(number = 2, seconds = 33L)
        assertEquals(2, writeBills(one, two, one).inserted)
        assertEquals(0, writeBills(two, one).inserted)
        assertEquals(Outcome.HELD, post(time = at + 25_000L).single())
        assertEquals(2, dao.count())
        assertEquals(1, dao.reviews().size)
        assertEquals(7600L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
    }

    @Test fun competingVerifiedOrdersNeverStealTheSameBankNotification() = runBlocking {
        post(time = at + 11_000L)
        val one = aliRow(number = 1)
        val two = aliRow(number = 2, seconds = 13L)
        assertEquals(2, writeBills(one, two).held)
        assertEquals(2, writeBills(two, one).held)
        assertEquals(1, dao.count())
        assertEquals(2, dao.reviews().size)
        assertEquals(null, rows().single().alipayBillKey)
        assertEquals(8800L, balance(bank))
    }

    @Test fun provisionalWalletDebitMovesToCardExactlyOncePreservingTransactionId() = runBlocking {
        pay(PayChannel.ALIPAY, at + 10_000L)
        val id = rows().single().id
        assertEquals(8800L, balance(wallet(PayChannel.ALIPAY)))
        val row = aliRow()
        assertEquals(1, writeBills(row).linked)
        assertEquals(0, writeBills(row).inserted)
        assertEquals(Outcome.MERGED, post(time = at + 17_000L).single())
        val tx = rows().single()
        assertEquals(id, tx.id)
        assertEquals(row.billKey, tx.alipayBillKey)
        assertEquals(bank, tx.accountId)
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun delayedTenpayDebitAfterWechatCalibrationNeverCreditsTheWalletAgain() = runBlocking {
        val wx = wallet(PayChannel.WECHAT)
        val original = pay(PayChannel.WECHAT, at + 15_000L)
        assertEquals(8_800L, balance(wx))
        accounts.updateBalance(wx, 72_300L, at + 120_000L)
        val notice = "您账户1234于12月27日11:10在财付通快捷支付12.00元"
        assertEquals(Outcome.MERGED, post(notice, time = at + 472_000L).single())
        assertEquals(original, rows().single().id)
        assertEquals(bank, dao.findById(original)!!.accountId)
        assertEquals(8_800L, balance(bank))
        assertEquals(72_300L, balance(wx))
    }

    @Test fun independentWechatProofAfterCalibrationRestoresExpenseWithoutAnotherDebit() = runBlocking {
        val wx = wallet(PayChannel.WECHAT)
        val original = pay(PayChannel.WECHAT, at + 15_000L)
        accounts.updateBalance(wx, 72_300L, at + 120_000L)
        val notice = "您账户1234于12月27日11:10在财付通快捷支付12.00元"
        assertEquals(Outcome.MERGED, post(notice, time = at + 472_000L).single())
        assertEquals(72_300L, balance(wx))
        val row = wechatRow()
        sync(row)
        assertEquals(1, verify(row, "零钱"))
        sync(row)
        assertEquals(2, dao.count())
        assertEquals(bank, dao.findById(original)!!.accountId)
        val restored = dao.findByWechatBill(row.dedupHash)!!
        assertEquals(wx, restored.accountId)
        assertFalse(restored.balanceApplied)
        assertEquals(ReviewStatus.AUTO_CONFIRMED, restored.reviewStatus)
        assertEquals(8_800L, balance(bank))
        assertEquals(72_300L, balance(wx))
        assertNull(CalibratedWallet.match(db, wx, PayChannel.WECHAT, 1200L, at + 15_000L, row.title, original))
    }

    @Test fun calibratedWechatListRestoresTheExactBillWithNonzeroPaymentSeconds() = runBlocking {
        val wx = wallet(PayChannel.WECHAT)
        val row = wechatRow()
        sync(row)
        val original = dao.findByWechatBill(row.dedupHash)!!
        assertEquals(8_800L, balance(wx))
        accounts.updateBalance(wx, 72_300L, at + 120_000L)
        val notice = "您账户1234于12月27日11:10在财付通快捷支付12.00元"
        assertEquals(Outcome.MERGED, post(notice, time = at + 472_000L).single())
        assertNull(CalibratedWallet.match(db, wx, PayChannel.WECHAT, 1200L, at + 15_000L, row.title,
            original.id, billKey = row.dedupHash + "#2"))
        sync(row)
        assertEquals(1, verify(row, "零钱", 15))
        sync(row)
        assertEquals(2, dao.count())
        assertEquals(bank, dao.findById(original.id)!!.accountId)
        assertFalse(dao.findByWechatBill(row.dedupHash)!!.balanceApplied)
        assertEquals(72_300L, balance(wx))
        assertEquals(8_800L, balance(bank))
    }

    @Test fun calibratedWechatPageRejectsWrongTailAndKeepsTheNextPaymentIndependent() = runBlocking {
        val wx = wallet(PayChannel.WECHAT)
        val page = wechatRow().toIntent().copy(capturedAt = at + 15_000L)
        val original = requireNotNull(SingleSourceLedger.recordIntent(db, page))
        accounts.updateBalance(wx, 72_300L, at + 120_000L)
        val notice = "您账户1234于12月27日11:10在财付通快捷支付12.00元"
        assertEquals(Outcome.SKIPPED, post(notice.replace("1234", "4321"), "other", at + 471_000L).single())
        assertEquals(wx, dao.findById(original.id)!!.accountId)
        assertEquals(10_000L, balance(bank))
        assertEquals(Outcome.MERGED, post(notice, time = at + 472_000L).single())
        assertEquals(72_300L, balance(wx))
        assertEquals(bank, dao.findById(original.id)!!.accountId)
        sync(wechatRow())
        assertEquals(0, verify(wechatRow(), "工行储蓄卡(1234)"))
        val later = pay(PayChannel.WECHAT, at + 600_000L)
        assertEquals(71_100L, balance(wx))
        assertEquals(Outcome.MERGED, post(notice.replace("11:10", "11:20"), "later", at + 610_000L).single())
        assertEquals(bank, dao.findById(later)!!.accountId)
        assertEquals(72_300L, balance(wx))
        assertEquals(7_600L, balance(bank))
    }

    @Test fun wechatCalibrationSkipsManualIgnoredRefundedAndFuturePayments() = runBlocking {
        val wx = wallet(PayChannel.WECHAT)
        val edited = pay(PayChannel.WECHAT, at + 15_000L)
        dao.updateReviewStatus(edited, ReviewStatus.USER_CONFIRMED)
        val ignored = pay(PayChannel.WECHAT, at + 195_000L)
        dao.updateReviewStatus(ignored, ReviewStatus.IGNORED)
        val refunded = pay(PayChannel.WECHAT, at + 375_000L)
        dao.updateEffectiveAmount(refunded, 800L)
        pay(PayChannel.WECHAT, at + 555_000L)
        val before = rows()
        assertEquals(4, before.size)
        accounts.updateBalance(wx, 72_300L, at + 554_999L)
        assertEquals(before, rows())
        val notice = "您账户1234于12月27日11:10在财付通快捷支付12.00元"
        assertEquals(Outcome.HELD, post(notice, time = at + 610_000L).single())
        assertEquals(before, rows())
        assertEquals(72_300L, balance(wx))
        assertEquals(10_000L, balance(bank))
    }

    @Test fun liveWechatBalanceHintBeforeCalibrationMustNotCreditTheWalletOnLateDebit() = runBlocking {
        val wx = wallet(PayChannel.WECHAT)
        val original = pay(PayChannel.WECHAT, at + 15_000L, method = "零钱")
        assertEquals(8_800L, balance(wx))
        assertEquals(WeChatCmbMatcher.BALANCE, dao.findById(original)!!.paymentChannel)
        accounts.updateBalance(wx, 72_300L, at + 120_000L)
        val notice = "您账户1234于12月27日11:10在财付通快捷支付12.00元"
        assertEquals(Outcome.MERGED, post(notice, time = at + 472_000L).single())
        assertEquals(bank, dao.findById(original)!!.accountId)
        assertEquals(8_800L, balance(bank))
        assertEquals(72_300L, balance(wx))
        val row = wechatRow()
        sync(row)
        assertEquals(1, verify(row, "零钱"))
        assertEquals(72_300L, balance(wx))
        assertEquals(2, dao.count())
    }

    @Test fun calibratedAlipayIsNotCreditedAgainWhenDetailsOrNotificationRevealTheCard() = runBlocking {
        val wallet = wallet(PayChannel.ALIPAY)
        val first = pay(PayChannel.ALIPAY, at + 9000L)
        accounts.updateBalance(wallet, 7777L, at + 10_000L)
        assertEquals(1, writeBills(aliRow()).linked)
        assertEquals(bank, dao.findById(first)!!.accountId)
        assertEquals(7777L, balance(wallet))
        assertEquals(8800L, balance(bank))
        val second = pay(PayChannel.ALIPAY, at + 300_000L)
        assertEquals(6577L, balance(wallet))
        accounts.updateBalance(wallet, 7350L, at + 310_000L)
        assertEquals(Outcome.MERGED, post("尾号1234消费12元，商户：支付宝-青竹书店", time = at + 320_000L).single())
        assertEquals(bank, dao.findById(second)!!.accountId)
        assertEquals(7350L, balance(wallet))
        assertEquals(7600L, balance(bank))
        assertEquals(2, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun simultaneousOrderAndBankNoticeAreAtomic() = runBlocking {
        val row = aliRow()
        val bill = async(Dispatchers.IO) { writeBills(row) }
        val notice = async(Dispatchers.IO) { post(time = at + 13_000L) }
        bill.await()
        notice.await()
        assertEquals(row.billKey, rows().single().alipayBillKey)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
    }
    @Test fun verifiedCardOrderWithoutBankNoticeCanReceiveItsAlipayRefund() = runBlocking {
        val row = aliRow()
        writeBills(row)
        val original = dao.findByAlipayBill(row.billKey)!!
        val intent = PaymentIntent(PayChannel.ALIPAY, PaymentKind.REFUND, 1200L, "青竹书店",
            capturedAt = at + 120_000L, packageName = PackageWhitelist.ALIPAY)
        repeat(2) { LedgerCaptureBridge.persistPaymentInto(db, intent, "refund-bill") }
        assertEquals(2, dao.count())
        assertEquals(bank, dao.findRefundsOf(original.id).single().accountId)
        assertEquals(10000L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
        assertTrue(dao.reviews().isEmpty())
        post("尾号1234退款12元，商户：支付宝-青竹书店", "bank-refund", at + 123_000L)
        assertEquals(2, dao.count())
        assertEquals(10000L, balance(bank))
    }

    @Test fun alipayReceiptDoesNotMoveManuallyConfirmedWalletDebit() = runBlocking {
        pay(PayChannel.ALIPAY, at + 9000L)
        val before = rows().single()
        dao.updateClassification(before.id, before.categoryId, before.classifyTier, ReviewStatus.USER_CONFIRMED, false)
        val edited = dao.findById(before.id)
        assertEquals(1, writeBills(aliRow()).held)
        assertEquals(edited, rows().single())
        assertEquals(8800L, balance(wallet(PayChannel.ALIPAY)))
        assertEquals(10000L, balance(bank))
    }
    @Test fun wechatAndAliExplicitBankMethodNeverChargeWallet() {
        for (pkg in listOf(PackageWhitelist.WECHAT, PackageWhitelist.ALIPAY)) {
            for (method in listOf("工商银行(1234)", "农业银行借记卡", "中国银行储蓄卡", "中国銀行(1234)")) {
                val payload = NotificationPayload(pkg, "付款成功", "消费12元，付款成功，付款方式：$method", postTime = at)
                assertTrue(method, PaymentRouter.routeAll(payload).isEmpty())
            }
        }
    }

    private suspend fun wxBill(row: WeChatBillRow) =
        WeChatAccessibilityCoordinator.handleBillRows(db, listOf(row), at + 600_000L)

    @Test fun genericBankBeforeWechatSavesBillKeyAndCannotBeClaimedTwice() = runBlocking {
        val notice = "尾号1234消费12元，交易备注：财付通-微信支付-青竹书店"
        post(notice, time = at + 34_000L)
        val row = WeChatBillRow("青竹书店", PaymentKind.PAYMENT, 1200L, at)
        val next = row.copy(dedupHash = row.dedupHash + "#2")
        repeat(2) { wxBill(row) }
        assertNull(dao.findByWechatBill(row.dedupHash))
        assertEquals(0, verify(row, "工行储蓄卡(1234)"))
        val paid = dao.findByWechatBill(row.dedupHash)!!
        assertEquals(bank, paid.accountId)
        assertEquals("青竹书店", paid.merchantRaw)
        assertEquals("WECHAT", paid.paymentChannel)
        repeat(2) { wxBill(next); wxBill(row) }
        assertEquals(2, dao.count())
        assertEquals(wallet(PayChannel.WECHAT), dao.findByWechatBill(next.dedupHash)!!.accountId)
        assertEquals(8800L, balance(bank))
        assertEquals(8800L, balance(wallet(PayChannel.WECHAT)))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun genericBankAfterWechatKeepsKeyAndRefundOnOriginalCard() = runBlocking {
        val row = WeChatBillRow("青竹书店", PaymentKind.PAYMENT, 1200L, at)
        wxBill(row)
        val paid = dao.findByWechatBill(row.dedupHash)!!
        val notice = "尾号1234通过微信支付快捷支付12元"
        assertEquals(Outcome.MERGED, post(notice, time = at + 52_000L).single())
        repeat(2) { wxBill(row) }
        assertNull(dao.findByWechatBill(row.dedupHash))
        assertEquals(0, verify(row, "工行储蓄卡(1234)"))
        assertEquals(paid.id, rows().single().id)
        assertEquals(bank, rows().single().accountId)
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        val refund = WeChatBillRow("青竹书店", PaymentKind.REFUND, 1200L, at + 180_000L)
        repeat(2) { wxBill(refund) }
        assertEquals(bank, dao.findRefundsOf(paid.id).single().accountId)
        assertEquals(10000L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun separateMinutesAndDifferentChannelsCannotTakeOneAnotherOrders() = runBlocking {
        val ali = aliRow()
        writeBills(ali)
        val notice = "尾号1234消费12元，商户：微信支付-青竹书店"
        assertEquals(Outcome.INSERTED, post(notice, time = at + 13_000L).single())
        val nextMinute = WeChatBillRow("青竹书店", PaymentKind.PAYMENT, 1200L, at + 60_000L)
        repeat(2) { wxBill(nextMinute) }
        assertEquals(3, dao.count())
        assertEquals(wallet(PayChannel.WECHAT), dao.findByWechatBill(nextMinute.dedupHash)!!.accountId)
        assertEquals(7600L, balance(bank))
        assertEquals(8800L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
    }

    @Test fun twoCardsWithMatchingWechatReceiptsCannotSilentlyClaimOneWechatBill() = runBlocking {
        val other = card("建设银行")
        val body = "尾号1234消费12元，商户：微信支付-青竹书店"
        post(body, time = at + 24_000L)
        post(body, time = at + 41_000L, issuer = BankApp.CCB)
        val row = WeChatBillRow("青竹书店", PaymentKind.PAYMENT, 1200L, at)
        repeat(2) { wxBill(row) }
        assertEquals(2, dao.count())
        assertEquals(null, dao.findByWechatBill(row.dedupHash))
        val review = dao.reviews().single()
        assertEquals(2, WalletNotificationGuard.matches(db, review).size)
        val id = rows().single { it.accountId == other }.id
        assertTrue(WalletNotificationGuard.resolve(db, review.dedupHash, id))
        wxBill(row)
        assertEquals(id, dao.findByWechatBill(row.dedupHash)!!.id)
        assertEquals(8800L, balance(other))
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        val refund = WeChatBillRow("青竹书店", PaymentKind.REFUND, 1200L, at + 180_000L)
        wxBill(refund)
        // 退款没有原单号，两张卡的同名同额交易依然需要核对，不能猜一张卡加钱。
        assertEquals(1, dao.reviews().size)
        assertEquals(2, dao.count())
        assertEquals(8800L, balance(other))
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        val pending = dao.reviews().single()
        assertTrue(AccountRefundLedger.requiresRefundOrigin(pending))
        assertFalse(AccountRefundLedger.resolveReview(db, pending.dedupHash, null))
        val options = AccountRefundLedger.reviewOptions(db, pending)
        assertEquals(2, options.size)
        val selected = options.single { it.originId == id }
        assertTrue(selected.merchant.contains("建设银行"))
        assertTrue(AccountRefundLedger.resolveReview(db, pending.dedupHash, id, selected))
        wxBill(refund)
        assertEquals(other, dao.findRefundsOf(id).single().accountId)
        assertEquals(10000L, balance(other))
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun genericBankOnlyTenpayWithoutShopNeverGuessesWeChatPayment() = runBlocking {
        post("尾号1234通过财付通扣款12元", time = at + 45_000L)
        val row = WeChatBillRow("青竹书店", PaymentKind.PAYMENT, 1200L, at)
        val status = rows().single().reviewStatus
        repeat(2) { wxBill(row) }
        assertEquals(1, dao.count())
        assertEquals(status, rows().single().reviewStatus)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(listOf(row), WeChatCmbMatcher.pendingRows(db, listOf(row)))
        assertNull(dao.findByWechatBill(row.dedupHash))
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
    }
}
