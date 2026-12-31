package com.quietledger.app.feature.capture

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AaReceivableEntity
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.cmb.CmbQueryMatcher
import com.quietledger.app.core.engine.cmb.CmbQueryParser
import com.quietledger.app.core.engine.ledger.StatsRules
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.CmbParser
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.wechat.WeChatBillRowParser
import com.quietledger.app.core.engine.wechat.WeChatPaymentDetail
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.work.CleanupRunner
import com.quietledger.app.feature.capture.accessibility.AccessibilityNodes
import com.quietledger.app.feature.capture.accessibility.CmbBillWriter
import com.quietledger.app.feature.capture.accessibility.WalletSyncCoordinator
import com.quietledger.app.feature.capture.accessibility.WalletSyncTarget
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator
import com.quietledger.app.feature.capture.accessibility.WeChatDetailReader
import com.quietledger.app.feature.ledger.ledger.TxRemovalLedger
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 使用虚构卡号和样本，从两个真实解析入口到 Room，不依赖通知、网络或设备。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WeChatCmbReconciliationTest {
    private lateinit var db: AppDatabase
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val accounts get() = db.accountDao()
    private val dao get() = db.transactionDao()
    private val zone = LedgerZone.current
    private val at = LocalDateTime.of(2026, 6, 8, 12, 20).atZone(zone).toInstant().toEpochMilli()
    private val now = at + 3_600_000L
    private var card = 0L
    private var wx = 0L
    private var campus = 0L
    private val shop = "纸鸢小馆"
    private val prefix = "财付通-微信支付-"

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK)
            .addCallback(com.quietledger.app.core.database.LegacyAccountFixture).build()
        runBlocking {
            card = addCard("1234")
            wx = accounts.findByAccountKey("WECHAT_BALANCE")!!.id
            campus = accounts.findByAccountKey("NEU_CAMPUS")!!.id
            for (id in listOf(card, wx, campus)) {
                accounts.setEnabled(id, true)
                accounts.updateBalance(id, 10_000L, at - 60_000L)
            }
        }
    }

    @After fun tearDown() = db.close()

    private suspend fun addCard(tail: String): Long {
        val key = "CMB_$tail"
        accounts.upsertAccount(AccountEntity(name = "测试招行", accountKey = key, bankName = "招商银行",
            cardLast4 = tail, type = AccountType.BANK_CARD, kind = AccountKind.ASSET,
            balanceCents = 10_000L, isEnabled = true))
        return accounts.findByAccountKey(key)!!.id
    }

    private fun detail(name: String = prefix + shop, time: String = "12:20:15", tail: String = "1234"): CmbQueryMatcher.Verified {
        val labels = listOf("银行卡", "招商银行一卡通($tail)", "子账户", "人民币 活期结算户01", "交易查询",
            "网联协议支付", "余额:88.12", "-11.88", "2026-06-08")
        val row = CmbQueryParser.query(labels)!!.rows.single()
        val fields = listOf("交易详情", "-￥11.88", "余额 ￥88.12", "交易卡号", "**** $tail",
            "交易时间", "2026-06-08 $time", "交易币种", "人民币(￥)", "银行交易类型", "网联协议支付", "备注", name)
        return CmbQueryMatcher.Verified(row, CmbQueryParser.detail(fields, row)!!)
    }

    private suspend fun bank(vararg entries: CmbQueryMatcher.Verified) =
        CmbBillWriter.writeBankRows(db, CmbQueryMatcher.bills(entries.toList().ifEmpty { listOf(detail()) }, zone),
            rulesJson = "", nowMillis = now).also { assertEquals(0, it.failed) }

    private fun page(vararg names: String) = WeChatBillRowParser.parseNodeRows(
        names.toList().ifEmpty { listOf(shop) }.map { "$it,6月8日12点20分,支出11.88元,按钮。点按两次并按住可长按" },
        now, zone).rows.also { assertEquals(names.size.coerceAtLeast(1), it.size) }

    private suspend fun wallet(vararg names: String) = WeChatAccessibilityCoordinator.handleBillRows(db, page(*names), now)
    private suspend fun balance(id: Long) = accounts.findById(id)!!.balanceCents
    private suspend fun rows() = dao.findBetween(0, Long.MAX_VALUE)

    private suspend fun assertSingle() {
        val all = rows()
        assertEquals("只保留一笔支出", 1, all.size)
        val tx = all.single()
        assertEquals(card, tx.accountId)
        assertEquals(TxType.EXPENSE, tx.type)
        assertEquals(1188L, StatsRules.netExpenseCents(all.map { SingleSourceLedger.toDomain(it) }))
        assertEquals(8812L, balance(card))
        assertEquals(10000L, balance(wx))
        assertEquals(10000L, balance(campus))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun queryThenWalletRepeatedDoesNotCreateASecondExpense() = runBlocking {
        bank()
        val id = rows().single().id
        repeat(3) {
            wallet()
            bank()
            assertSingle()
            assertEquals(id, rows().single().id)
        }
    }

    @Test fun walletThenQueryMovesTheOriginalOnce() = runBlocking {
        wallet()
        val tx = rows().single()
        assertEquals(wx, tx.accountId)
        assertEquals(8812L, balance(wx))
        repeat(3) {
            bank()
            wallet()
            assertSingle()
            assertEquals(tx.id, rows().single().id)
        }
    }

    @Test fun campusSaleDoesNotBecomeRecharge() = runBlocking {
        bank(detail(prefix + "东北大学"))
        wallet("东北大学")
        assertSingle()
    }

    @Test fun freshLedgerSchoolPaymentUsesOnlyTheBankAndSurvivesResync() = runBlocking {
        accounts.deleteById(campus)
        val name = "东北大学"
        repeat(3) {
            wallet(name)
            bank(detail(prefix + name))
        }
        val tx = rows().single()
        assertEquals(TxType.EXPENSE, tx.type)
        assertEquals(1188L, tx.effectiveAmountCents)
        assertEquals(card, tx.accountId)
        assertNull(tx.targetAccountId)
        assertEquals(8812L, balance(card))
        assertEquals(10000L, balance(wx))
        assertNull(accounts.findByAccountKey("NEU_CAMPUS"))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun disabledLegacyCardDoesNotAbsorbMoneyOrTriggerAnExternalTransfer() = runBlocking {
        accounts.setEnabled(campus, false)
        val name = "东北大学_充值_一卡通充值"
        repeat(2) {
            bank(detail(prefix + name))
            wallet(name)
            assertSingle()
            assertNull(rows().single().targetAccountId)
        }
    }

    @Test fun actualCampusTopUpTransfersOnceWithoutSpending() = runBlocking {
        val name = "东北大学_充值_一卡通充值"
        repeat(2) {
            bank(detail(prefix + name))
            wallet(name)
        }
        val tx = rows().single()
        assertEquals(TxType.TRANSFER, tx.type)
        assertEquals(campus, tx.targetAccountId)
        assertEquals(0L, tx.effectiveAmountCents)
        assertEquals(8812L, balance(card))
        assertEquals(10000L, balance(wx))
        assertEquals(11188L, balance(campus))
    }

    @Test fun anotherPaymentChannelNeverClaimsWechatEvenAtSameShop() = runBlocking {
        bank(detail("支付宝-$shop"))
        wallet()
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    @Test fun sameAmountSameMinuteDifferentShopIsNotAMatch() = runBlocking {
        bank()
        wallet("另一家水果铺")
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
    }

    @Test fun parallelSyncWithReplaysKeepsOneDebit() = runBlocking {
        List(6) { n -> async { if (n % 2 == 0) bank() else wallet() } }.awaitAll()
        assertSingle()
    }

    @Test fun differentMinutesAreNeverMergedByProximity() = runBlocking {
        bank(detail(time = "12:19:59"))
        wallet()
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    @Test fun consecutiveIdenticalWalletPurchasesWaitForExactBankEvidence() = runBlocking {
        repeat(2) { wallet(shop, shop) }
        val payments = rows()
        assertEquals(2, payments.size)
        assertEquals(7624L, balance(wx))
        bank()
        val review = dao.reviews().single()
        assertEquals(2, CmbBillWriter.adjacentMatches(db, review).size)
        assertEquals(10000L, balance(card))
        assertTrue(CmbBillWriter.resolveDuplicate(db, review.dedupHash, payments.first().id))
        repeat(2) { bank(); wallet(shop, shop) }
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun oneBankAndTwoBillsRequireReviewBeforeCountingTheSecond() = runBlocking {
        bank()
        repeat(2) { wallet(shop, shop) }
        assertEquals(1, rows().size)
        val id = rows().single().id
        val pending = dao.reviews()
        assertEquals(2, pending.size)
        assertTrue(WalletNotificationGuard.resolve(db, pending.first().dedupHash, id))
        assertFalse(WalletNotificationGuard.resolve(db, pending.last().dedupHash, id))
        assertTrue(WalletNotificationGuard.resolve(db, pending.last().dedupHash, null))
        repeat(2) { wallet(shop, shop); bank() }
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun weakTenpayMarkerDoesNotClaimTheWallet() = runBlocking {
        wallet()
        repeat(2) { bank(detail("财付通-$shop")) }
        val review = dao.reviews().single()
        assertEquals(wx, rows().single().accountId)
        assertEquals(10000L, balance(card))
        assertTrue(CmbBillWriter.resolveDuplicate(db, review.dedupHash, rows().single().id))
        bank(detail("财付通-$shop"))
        wallet()
        assertSingle()
    }

    @Test fun onlyTheMerchantNameContainsWechat() = runBlocking {
        val title = "书店微信支付服务站"
        bank(detail(title))
        wallet(title)
        assertEquals(1, dao.reviews().size)
        assertEquals(10000L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    private suspend fun notice(method: String = "") =
        SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.WECHAT, PaymentKind.PAYMENT,
            1188, shop, method, at + 15000L, PackageWhitelist.WECHAT))

    @Test fun explicitChangePaymentSurvivesCleanupAndLaterBankDebit() = runBlocking {
        notice("零钱")
        wallet()
        CleanupRunner.purge(db, at + 40L * 86_400_000L)
        repeat(2) { bank(); wallet() }
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    @Test fun walletNotificationAfterQueryCannotDuplicateCardPayment() = runBlocking {
        bank()
        notice()
        wallet()
        assertSingle()
    }

    @Test fun bankNotificationThenVerifiedQueryAndWalletOnlyDebitOneCard() = runBlocking {
        CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit("1234", 1188L, "", at + 17_000, PackageWhitelist.CMB), "")
        val id = rows().single().id
        bank()
        wallet()
        assertEquals(id, rows().single().id)
        assertSingle()
    }

    @Test fun walletFirstKeepsCategoryBudgetAndGetsExactPaymentTime() = runBlocking {
        wallet()
        val tx = rows().single()
        dao.setBudget(tx.id, spread = true, excluded = false, locked = true)
        bank()
        assertSingle()
        val after = rows().single()
        assertTrue(after.monthlySpread && after.budgetLocked)
        assertEquals(tx.categoryId, after.categoryId)
        assertEquals(at + 15_000L, after.occurredAt)
    }

    @Test fun genuineTopUpAfterWalletIsStillAnInternalTransfer() = runBlocking {
        val name = "东北大学_充值_一卡通充值"
        wallet(name)
        repeat(2) { bank(detail(prefix + name)); wallet(name) }
        assertEquals(campus, rows().single().targetAccountId)
        assertEquals(TxType.TRANSFER, rows().single().type)
        assertEquals(8812L, balance(card))
        assertEquals(10000L, balance(wx))
        assertEquals(11188L, balance(campus))
    }

    @Test fun protectedAaIsNotMovedAndNoSecondDebitIsPosted() = runBlocking {
        wallet()
        val id = rows().single().id
        val aaId = db.ledgerExtrasDao().insertAaReceivable(AaReceivableEntity(originTxId = id,
            totalPaidCents = 1188, selfShareCents = 594, remainingCents = 594, createdAt = now))
        dao.applyAaSplit(id, 594L, aaId, ReviewStatus.USER_CONFIRMED)
        repeat(2) { bank() }
        val tx = rows().single()
        assertEquals(aaId, tx.aaReceivableId)
        assertEquals(594L, tx.effectiveAmountCents)
        assertEquals(1, dao.reviews().size)
        assertEquals(10000L, balance(card))
        assertEquals(8812L, balance(wx))
    }

    @Test fun userConfirmedExpenseRequiresExplicitReassignment() = runBlocking {
        wallet()
        val id = rows().single().id
        dao.updateReviewStatus(id, ReviewStatus.USER_CONFIRMED)
        repeat(2) { bank() }
        assertEquals(wx, rows().single().accountId)
        val pending = dao.reviews().single()
        assertTrue(CmbBillWriter.resolveDuplicate(db, pending.dedupHash, id))
        bank()
        wallet()
        assertSingle()
        assertEquals(ReviewStatus.USER_CONFIRMED, rows().single().reviewStatus)
    }

    @Test fun refundMarkRestoresTheBankOnlyOnce() = runBlocking {
        bank()
        repeat(2) {
            WeChatAccessibilityCoordinator.handleBillRows(db, listOf(page().single().copy(refunded = true)), now)
            bank()
        }
        val expense = rows().single { it.type == TxType.EXPENSE }
        assertEquals(0L, expense.effectiveAmountCents)
        assertEquals(card, rows().single { it.refundOfTxId == expense.id }.accountId)
        assertEquals(10000L, balance(card))
        assertEquals(10000L, balance(wx))
    }

    private suspend fun refund() = WeChatAccessibilityCoordinator.handleBillRows(db,
        WeChatBillRowParser.parseNodeRows(listOf("$shop-退款,6月8日12点32分,收入3.00元,按钮"), now, zone).rows, now)

    @Test fun partialWechatRefundAfterPairingCreditsOnlyTheCard() = runBlocking {
        bank()
        wallet()
        repeat(2) { refund(); bank(); wallet() }
        val expense = rows().single { it.type == TxType.EXPENSE }
        assertEquals(888L, expense.effectiveAmountCents)
        assertEquals(card, rows().single { it.refundOfTxId == expense.id }.accountId)
        assertEquals(9112L, balance(card))
        assertEquals(10000L, balance(wx))
    }

    @Test fun existingPartialRefundPreventsSilentWalletMigration() = runBlocking {
        wallet()
        refund()
        repeat(2) { bank(); wallet() }
        assertEquals(2, rows().size)
        assertEquals(888L, rows().single { it.type == TxType.EXPENSE }.effectiveAmountCents)
        assertEquals(1, dao.reviews().size)
        assertEquals(9112L, balance(wx))
        assertEquals(10000L, balance(card))
    }

    @Test fun ordinaryWalletFirstLinksOneBankEntryAndKeepsOtherPurchases() = runBlocking {
        val rows = page(shop, "点心铺", "小书屋")
        WeChatAccessibilityCoordinator.handleBillRows(db, rows, now)
        assertTrue(dao.reviews().isEmpty())
        bank()
        assertTrue(dao.reviews().isEmpty())
        assertEquals(card, dao.findByWechatBill(rows.first().dedupHash)!!.accountId)
        assertEquals(3, dao.count())
    }

    @Test fun onlyTheAmbiguousOrderNeedsReviewAndUserCanClearTenpay() = runBlocking {
        bank(detail("财付通-$shop"))
        val rows = page(shop, "茶铺")
        WeChatAccessibilityCoordinator.handleBillRows(db, rows, now)
        val target = rows.first()
        val review = dao.reviews().single()
        assertEquals(shop, review.merchantRaw)
        val bankId = this@WeChatCmbReconciliationTest.rows().single { it.accountId == card }.id
        assertTrue(WalletNotificationGuard.resolve(db, review.dedupHash, bankId))
        assertEquals(card, dao.findByWechatBill(target.dedupHash)!!.accountId)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(2, dao.count())
    }

    @Test fun tenpayAfterWalletStaysInInboxUntilExplicitChoice() = runBlocking {
        wallet()
        bank(detail("财付通-$shop"))
        wallet()
        val pending = dao.reviews().single()
        assertEquals(WeChatCmbMatcher.CARD_REVIEW, pending.fundingHint)
        assertTrue(CmbBillWriter.resolveDuplicate(db, pending.dedupHash, rows().single().id))
        bank(detail("财付通-$shop"))
        wallet()
        assertSingle()
    }

    @Test fun twoSameMinuteCardsRequireExplicitSelection() = runBlocking {
        val other = addCard("5678")
        bank(detail(), detail(time = "12:20:33", tail = "5678"))
        wallet()
        val row = page().single()
        val pending = dao.reviews().single()
        assertNull(dao.findByWechatBill(row.dedupHash))
        assertFalse(WalletNotificationGuard.resolve(db, pending.dedupHash, Long.MAX_VALUE))
        assertEquals(1, dao.reviews().size)
        assertTrue(WalletNotificationGuard.resolve(db, pending.dedupHash, rows().single { it.accountId == other }.id))
        assertEquals(other, dao.findByWechatBill(row.dedupHash)!!.accountId)
        assertEquals(2, rows().size)
        assertEquals(10000L, balance(wx))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun sameMinuteTwinsCanUseDifferentPaymentMethods() = runBlocking {
        bank()
        wallet(shop, shop)
        val pending = dao.reviews()
        assertEquals(2, pending.size)
        val bankId = rows().single().id
        assertTrue(WalletNotificationGuard.resolve(db, pending.first().dedupHash, null))
        assertTrue(WalletNotificationGuard.resolve(db, pending.last().dedupHash, bankId))
        repeat(2) { wallet(shop, shop); bank() }
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun manualWalletCalibrationBetweenSyncsIsNotCreditedAgain() = runBlocking {
        wallet()
        assertEquals(8812L, balance(wx))
        accounts.updateBalance(wx, 7654L, now)
        repeat(2) { bank(); wallet() }
        assertEquals(card, rows().single().accountId)
        assertEquals(7654L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    private suspend fun cardNotice(memo: String) = CmbCaptureCoordinator.record(db,
        NotifyEvent.CmbDebit("1234", 1188L, memo, at + 15_000, PackageWhitelist.CMB), "")

    @Test fun bareCardNoticeBetweenWalletAndQueryDoesNotBlockLaterProof() = runBlocking {
        wallet()
        cardNotice("")
        bank()
        wallet()
        val pending = WeChatCmbMatcher.pendingRows(db, page()).single()
        WeChatCmbMatcher.confirmDetail(db, pending, WeChatPaymentDetail.parse(receipt(), pending)!!)
        repeat(2) { bank(); wallet() }
        assertSingle()
    }

    @Test fun verifiedCardNotificationFirstAndLaterQueryKeepBothIdentities() = runBlocking {
        cardNotice(prefix + shop)
        wallet()
        val pending = WeChatCmbMatcher.pendingRows(db, page()).single()
        assertEquals(card, rows().single().accountId)
        assertEquals(10000L, balance(wx))
        assertEquals(0, WeChatCmbMatcher.confirmDetail(db, pending, WeChatPaymentDetail.parse(receipt(), pending)!!))
        assertSingle()
        repeat(2) { bank(); wallet(); cardNotice(prefix + shop) }
        assertSingle()
        assertNotNull(rows().single().cmbBillKey)
        assertNotNull(rows().single().wechatBillKey)
    }

    @Test fun walletThenVerifiedNotificationThenQueryReplayOnlyChargesOnce() = runBlocking {
        wallet()
        val id = rows().single().id
        cardNotice(prefix + shop)
        val pending = WeChatCmbMatcher.pendingRows(db, page()).single()
        assertEquals(card, rows().single().accountId)
        assertEquals(10000L, balance(wx))
        assertEquals(0, WeChatCmbMatcher.confirmDetail(db, pending, WeChatPaymentDetail.parse(receipt(), pending)!!))
        repeat(2) { cardNotice(prefix + shop); bank(); wallet() }
        assertSingle()
        assertEquals(id, rows().single().id)
        assertTrue(rows().single().cmbBillKey!!.startsWith("cmbq:"))
    }

    @Test fun knownChangePaymentAndExplicitWeChatBankNotificationAreSeparate() = runBlocking {
        notice("零钱")
        wallet()
        cardNotice(prefix + shop)
        repeat(2) { bank(); wallet() }
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    @Test fun sameMinuteAndMerchantTwoRealCardPaymentsAreBothKept() = runBlocking {
        val entries = arrayOf(detail(time = "12:20:45"), detail())
        bank(*entries)
        wallet(shop, shop)
        val pending = dao.reviews()
        assertEquals(2, pending.size)
        assertTrue(rows().all { it.wechatBillKey == null })
        for ((review, tx) in pending.zip(rows())) {
            assertTrue(WalletNotificationGuard.resolve(db, review.dedupHash, tx.id))
        }
        repeat(2) { bank(*entries); wallet(shop, shop) }
        assertEquals(2, rows().size)
        assertTrue(rows().all { it.accountId == card && it.wechatBillKey != null })
        assertEquals(7624L, balance(card))
        assertEquals(10000L, balance(wx))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun ignoringAnAmbiguousWalletItemPersistsDuringRescan() = runBlocking {
        bank(detail("财付通-$shop"))
        wallet()
        val review = dao.reviews().single()
        assertTrue(CmbBillWriter.ignoreBankReview(db, review.dedupHash))
        repeat(2) { wallet(); bank(detail("财付通-$shop")) }
        assertSingle()
        assertNull(rows().single().wechatBillKey)
    }

    @Test fun priorWechatBillIsNotStolenByAnAlipayNotification() = runBlocking {
        wallet()
        cardNotice("支付宝-$shop")
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    @Test fun paymentChannelMustBeInAnUnambiguousPrefix() {
        assertEquals(CmbQueryParser.Channel.WECHAT, CmbQueryParser.paymentChannel("微信支付：$shop"))
        assertEquals(CmbQueryParser.Channel.WECHAT, CmbQueryParser.paymentChannel("财付通－微信支付—$shop"))
        assertEquals(CmbQueryParser.Channel.TENPAY, CmbQueryParser.paymentChannel("财付通-$shop"))
        assertEquals(CmbQueryParser.Channel.OTHER, CmbQueryParser.paymentChannel("网银在线-京东商城-$shop"))
        assertEquals(CmbQueryParser.Channel.ALIPAY, CmbQueryParser.paymentChannel("支付宝-京东支付-$shop"))
        assertEquals(CmbQueryParser.Channel.OTHER, CmbQueryParser.paymentChannel("支付宝-微信支付-$shop"))
        assertEquals(CmbQueryParser.Channel.UNKNOWN, CmbQueryParser.paymentChannel("商场微信支付服务台"))
    }

    @Test fun walletRefundNotificationAndBillAgreeOnTheOriginalCard() = runBlocking {
        bank()
        wallet()
        val refundNotice = PaymentIntent(PayChannel.WECHAT, PaymentKind.REFUND, 300L, shop, "",
            at + 12 * 60_000L + 4000L, PackageWhitelist.WECHAT)
        SingleSourceLedger.recordIntent(db, refundNotice)
        assertEquals(9112L, balance(card))
        assertEquals(10000L, balance(wx))
        repeat(2) {
            refund()
            SingleSourceLedger.recordIntent(db, refundNotice)
        }
        assertEquals(2, rows().size)
        assertEquals(888L, rows().single { it.type == TxType.EXPENSE }.effectiveAmountCents)
        assertEquals(9112L, balance(card))
        assertEquals(10000L, balance(wx))
    }

    @Test fun separatePaymentAfterCompletedPairIsNeverAbsorbedByTheSameBankRow() = runBlocking {
        bank()
        wallet()
        val paired = rows().single().id
        repeat(2) { wallet(shop, shop) }
        assertEquals(2, rows().size)
        assertEquals(card, dao.findById(paired)!!.accountId)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    @Test fun confirmedCardChoiceDoesNotEnableAlipayToConsumeSameReceipt() = runBlocking {
        val ali = accounts.findByAccountKey("ALIPAY_BALANCE")!!
        accounts.setEnabled(ali.id, true)
        accounts.updateBalance(ali.id, 10000L, at)
        bank()
        SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, 1188L, shop,
            "", at + 15_000L, PackageWhitelist.ALIPAY))
        wallet()
        assertEquals(2, dao.count())
        assertEquals(8812L, balance(ali.id))
        assertEquals(8812L, balance(card))
        assertEquals(10000L, balance(wx))
    }

    @Test fun partialScrollCannotTurnAnAmbiguousPairIntoASilentMatch() = runBlocking {
        bank()
        wallet(shop, shop)
        wallet()
        assertEquals(2, dao.reviews().size)
        assertNull(rows().single().wechatBillKey)
        assertEquals(10000L, balance(wx))
    }

    @Test fun separatelyConfirmedBankNotificationCanStillBeFoundByTheQuery() = runBlocking {
        wallet()
        val walletTx = rows().single()
        dao.updateReviewStatus(walletTx.id, ReviewStatus.USER_CONFIRMED)
        cardNotice(prefix + shop)
        val held = dao.reviews().single()
        assertTrue(CmbBillWriter.resolveDuplicate(db, held.dedupHash, null))
        repeat(2) { bank(); wallet() }
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun backupRestoresPairAfterDiagnosticCleanup() = runBlocking {
        bank()
        wallet()
        CleanupRunner.purge(db, at + 40L * 86_400_000L)
        val repo = BackupRepository(db, context.contentResolver)
        val saved = repo.exportText()
        assertTrue(repo.restoreText(saved) is RestoreResult.Restored)
        wallet()
        bank()
        assertSingle()
    }

    private suspend fun notification(body: String) {
        val input = NotificationPayload(PackageWhitelist.CMB, "动账通知", body, postTime = at + 48_000L)
        val event = CmbParser.parse(input).single()
        CmbCaptureCoordinator.record(db, event, "")
    }

    private suspend fun verifyNotificationBill() {
        val row = page().single()
        assertNull(dao.findByWechatBill(row.dedupHash))
        assertEquals(listOf(row), WeChatCmbMatcher.pendingRows(db, listOf(row)))
        val proof = requireNotNull(WeChatPaymentDetail.parse(receipt(time = "12:20:48"), row))
        assertEquals(0, WeChatCmbMatcher.confirmDetail(db, row, proof))
    }

    @Test fun wechatAndCmbMemoWaitForDetailWithoutTransactionQuery() = runBlocking {
        val body = "尾号1234快捷支付人民币11.88元，交易备注：财付通-微信支付-$shop"
        notification(body)
        val before = rows().single()
        assertEquals(shop, before.merchantRaw)
        assertEquals("WECHAT", before.paymentChannel)
        repeat(2) { wallet(); notification(body) }
        verifyNotificationBill()
        assertEquals(before.id, dao.findByWechatBill(page().single().dedupHash)!!.id)
        assertNull(rows().single().cmbBillKey)
        assertSingle()
    }

    @Test fun walletThenTenpayNoticeWithExactShopKeepsSameIdAndDebitsOnlyCard() = runBlocking {
        wallet()
        val before = rows().single()
        val body = "尾号1234快捷支付11.88元，交易备注：财付通-$shop"
        repeat(2) { notification(body); wallet() }
        verifyNotificationBill()
        assertEquals(before.id, rows().single().id)
        assertSingle()
    }

    @Test fun channelOnlyAndOneBillInSameMinuteCanFillMissingName() = runBlocking {
        val body = "尾号1234通过微信支付快捷支付11.88元"
        notification(body)
        repeat(2) { wallet(); notification(body) }
        verifyNotificationBill()
        assertSingle()
        assertEquals(shop, rows().single().merchantRaw)
    }

    @Test fun onlyChannelWithMultipleSameMinuteBillsWaitsEvenAfterOneScrollsAway() = runBlocking {
        cardNotice("财付通-微信支付")
        wallet(shop, "松果超市")
        wallet(shop)
        assertEquals(1, rows().size)
        assertNull(rows().single().wechatBillKey)
        assertEquals(2, dao.reviews().size)
        assertEquals(10000L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    @Test fun walletFirstChannelOnlyMatchesAllCandidatesBeforeChoosing() = runBlocking {
        wallet(shop, "松果超市")
        cardNotice("微信支付")
        assertEquals(2, rows().size)
        assertEquals(1, dao.reviews().size)
        assertEquals(7624L, balance(wx))
        assertEquals(10000L, balance(card))
    }

    @Test fun tenpayWithoutMerchantWaitsForWechatProofAndDoesNotChargeWallet() = runBlocking {
        cardNotice("财付通")
        repeat(2) { wallet() }
        val tx = rows().single()
        assertEquals(card, tx.accountId)
        assertNull(tx.wechatBillKey)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(1, dao.unresolvedIncludingAutomatic().size)
        assertEquals(page(), WeChatCmbMatcher.pendingRows(db, page()))
        assertEquals(10000L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    private fun receipt(method: String = "招商銀行儲蓄卡(1234)", time: String = "12:20:15", name: String = shop) =
        listOf(name, "-11.88", "目前狀態", "支付成功", "支付時間", "2026/06/08 $time",
            "商家全稱", name, "收單機構", "财付通支付科技有限公司", "支付方式", method, "支付说明",
            "优先支付方式零钱余额不足，已自动更换支付方式完成支付", "交易單號", "9000000000000000000000000001")

    @Test fun unrelatedOrIncompleteDetailNeverAuthorizesAPair() {
        val row = page().single()
        for (bad in listOf(receipt("其他银行储蓄卡(1234)"), receipt("零钱不足"), receipt("招商银行"),
                receipt(time = "12:21:15"), receipt(name = "茶铺"), receipt().dropLast(1),
                receipt() + listOf("支付方式", "零钱"), receipt().map { if (it == "-11.88") "+11.88" else it },
                receipt().map { if (it == "支付成功") "支付失败" else it })) {
            assertNull(WeChatPaymentDetail.parse(bad, row))
        }
    }

    private val smallLabel = "$shop,6月8日12点20分,支出0.70元,按钮"
    private fun smallBill() = WeChatBillRowParser.parseNodeRows(listOf(smallLabel), now, zone).rows.single()
    private fun smallReceipt(method: String = "招商銀行儲蓄卡(1234)") =
        receipt(method, "12:20:20").map { if (it == "-11.88") "-0.70" else it }

    private suspend fun smallPage(seconds: Int = 21) = WeChatAccessibilityCoordinator.handlePage(
        db, listOf("支付成功", shop, "¥0.70", "完成"), at + seconds * 1000L)

    private suspend fun smallCard(memo: String = "", seconds: Int = 24, tail: String = "1234") =
        CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit(tail, 70L, memo, at + seconds * 1000L,
            PackageWhitelist.CMB), "")

    private suspend fun smallSync() = WeChatAccessibilityCoordinator.handleBillRows(db, listOf(smallBill()), now)
    private suspend fun smallNotice(seconds: Int = 22) = LedgerCaptureBridge.persistPaymentInto(db,
        PaymentIntent(PayChannel.WECHAT, PaymentKind.PAYMENT, 70L, shop, "",
            at + seconds * 1000L, PackageWhitelist.WECHAT), "fake-notification-$seconds")

    private suspend fun smallProof(method: String = "招商銀行儲蓄卡(1234)"): Int {
        val row = smallBill()
        val proof = requireNotNull(WeChatPaymentDetail.parse(smallReceipt(method), row, zone))
        return WeChatCmbMatcher.confirmDetail(db, row, proof)
    }

    private suspend fun checkSmallCardOnly() {
        val all = rows()
        assertEquals(1, all.size)
        assertEquals(card, all.single().accountId)
        assertEquals(70L, StatsRules.netExpenseCents(all.map(SingleSourceLedger::toDomain)))
        assertEquals(9930L, balance(card))
        assertEquals(10000L, balance(wx))
    }

    @Test fun bareCmbDebitPairedToWechatCannotAlsoAbsorbAlipayWhenBankArrivesFirst() = runBlocking {
        smallCard()
        smallPage()
        assertSecondWalletIsSeparate()
    }

    @Test fun bareCmbDebitPairedToWechatCannotAlsoAbsorbAlipayWhenWechatArrivesFirst() = runBlocking {
        smallNotice()
        smallCard()
        assertSecondWalletIsSeparate()
    }

    private suspend fun assertSecondWalletIsSeparate() {
        checkSmallCardOnly()
        val ali = accounts.findByAccountKey(PayChannel.ALIPAY.accountKey)!!
        accounts.setEnabled(ali.id, true)
        accounts.updateBalance(ali.id, 10000L, at)
        LedgerCaptureBridge.persistPaymentInto(db, PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT,
            70L, "另一家文具店", "", at + 30_000L, PackageWhitelist.ALIPAY), "ali-other")
        assertEquals(2, dao.count())
        assertEquals(9930L, balance(ali.id))
        smallSync()
        assertEquals(0, smallProof())
        assertEquals(card, dao.findByWechatBill(smallBill().dedupHash)!!.accountId)
        assertEquals(9930L, balance(card))
        assertEquals(10000L, balance(wx))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun smallCardFirstThenRepeatedSuccessPagesWaitForRealMethod() = runBlocking {
        smallCard()
        repeat(2) { smallPage(20 + it) }
        checkSmallCardOnly()
        assertTrue(dao.findByReviewStatus(ReviewStatus.PENDING).isEmpty())
        repeat(2) { smallSync() }
        assertSmallDetailQueuedSilently()
        assertEquals(listOf(smallBill()), WeChatCmbMatcher.pendingRows(db, listOf(smallBill()) + page()))
        checkSmallCardOnly()
        assertEquals(0, smallProof())
        repeat(2) { smallPage(); smallCard(); smallSync() }
        checkSmallCardOnly()
        assertEquals(card, dao.findByWechatBill(smallBill().dedupHash)!!.accountId)
        assertTrue(WeChatCmbMatcher.pendingRows(db, listOf(smallBill())).isEmpty())
    }

    @Test fun smallPageFirstThenDifferentMerchantNoticeMovesMoneyOnce() = runBlocking {
        assertTrue(smallPage().created)
        val id = rows().single().id
        assertEquals(9930L, balance(wx))
        repeat(2) { smallCard(prefix + "测试商贸有限公司") }
        checkSmallCardOnly()
        assertTrue(dao.findByReviewStatus(ReviewStatus.PENDING).isEmpty())
        assertEquals(id, rows().single().id)
        smallSync()
        assertEquals(listOf(smallBill()), WeChatCmbMatcher.pendingRows(db, listOf(smallBill())))
        assertEquals(0, smallProof())
        repeat(2) { smallSync(); smallCard(prefix + "测试商贸有限公司") }
        checkSmallCardOnly()
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun smallBillBeforeBareNotificationCanStillProveIndependentChange() = runBlocking {
        smallSync()
        assertEquals(9930L, balance(wx))
        smallCard()
        checkSmallCardOnly()
        smallSync()
        assertEquals(listOf(smallBill()), WeChatCmbMatcher.pendingRows(db, listOf(smallBill())))
        assertEquals(1, smallProof("零錢"))
        repeat(2) { smallCard(); smallSync(); assertEquals(0, smallProof("零錢")) }
        assertEquals(2, dao.count())
        assertEquals(wx, dao.findByWechatBill(smallBill().dedupHash)!!.accountId)
        assertEquals(9930L, balance(wx))
        assertEquals(9930L, balance(card))
        assertEquals(140L, StatsRules.netExpenseCents(rows().map(SingleSourceLedger::toDomain)))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun smallBankAndPageSameMerchantStillNeedProofAndRejectWrongTail() = runBlocking {
        smallCard(prefix + shop, seconds = 59)
        smallPage(1)
        smallSync()
        checkSmallCardOnly()
        assertEquals(0, smallProof("招商银行储蓄卡(5678)"))
        assertEquals(listOf(smallBill()), WeChatCmbMatcher.pendingRows(db, listOf(smallBill())))
        assertEquals(1, smallProof("微信零钱"))
        repeat(2) { smallCard(prefix + shop, seconds = 59); smallSync() }
        assertEquals(2, dao.count())
        assertEquals(9930L, balance(wx))
        assertEquals(9930L, balance(card))
    }

    @Test fun notificationBeforePageAndBankReplaysCannotReopenACardCharge() = runBlocking {
        smallNotice()
        smallPage()
        assertEquals(wx, rows().single().accountId)
        repeat(2) { smallCard("财付通-测试商贸"); smallNotice(); smallPage() }
        checkSmallCardOnly()
        smallSync()
        assertEquals(0, smallProof())
        repeat(2) { smallCard("财付通-测试商贸"); smallNotice(); smallPage(); smallSync() }
        checkSmallCardOnly()
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun simultaneousNotificationsAndPageOnlyProduceOneExpense() = runBlocking {
        List(3) { listOf(async { smallNotice() }, async { smallCard() }, async { smallPage() }) }.flatten().awaitAll()
        checkSmallCardOnly()
        smallSync()
        val answers = List(3) { async { smallProof("餘額") } }.awaitAll()
        assertEquals(1, answers.sum())
        assertEquals(2, dao.count())
        assertEquals(9930L, balance(card))
        assertEquals(9930L, balance(wx))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun successAtSecondZeroDoesNotOccupyLaterChangeBillIdentity() = runBlocking {
        smallPage(0)
        smallCard(prefix + "风筝文具店")
        smallSync()
        checkSmallCardOnly()
        assertEquals(1, smallProof("零钱"))
        repeat(2) { smallPage(0); smallCard(prefix + "风筝文具店"); smallSync() }
        val all = rows()
        assertEquals(2, all.size)
        assertEquals("风筝文具店", all.single { it.accountId == card }.merchantRaw)
        assertEquals(shop, all.single { it.accountId == wx }.merchantRaw)
        assertEquals(9930L, balance(card))
        assertEquals(9930L, balance(wx))
    }

    @Test fun bankFirstWithMinutePrecisionNoticeStillChecksTheListRow() = runBlocking {
        smallCard()
        val notice = PaymentIntent(PayChannel.WECHAT, PaymentKind.PAYMENT, 70L, shop, "", at, PackageWhitelist.WECHAT)
        repeat(2) { SingleSourceLedger.recordIntent(db, notice); smallSync() }
        checkSmallCardOnly()
        assertEquals(listOf(smallBill()), WeChatCmbMatcher.pendingRows(db, listOf(smallBill())))
        assertEquals(1, smallProof("零钱"))
        repeat(2) { SingleSourceLedger.recordIntent(db, notice); smallSync() }
        assertEquals(2, dao.count())
        assertEquals(9930L, balance(card))
        assertEquals(9930L, balance(wx))
    }

    @Test fun sameAmountEitherSideOfMinuteBoundaryStaysIndependent() = runBlocking {
        smallCard(seconds = -1)
        assertTrue(smallPage(1).created)
        smallSync()
        assertEquals(2, rows().size)
        assertEquals(9930L, balance(card))
        assertEquals(9930L, balance(wx))
        assertTrue(WeChatCmbMatcher.pendingRows(db, listOf(smallBill())).isEmpty())
    }

    @Test fun pageInPreviousMinuteCannotBeMovedByLaterBareDebit() = runBlocking {
        smallPage(59)
        smallCard(seconds = 60)
        assertEquals(2, rows().size)
        assertEquals(9930L, balance(card))
        assertEquals(9930L, balance(wx))
    }

    @Test fun unrelatedAlipayNotificationCannotClaimWechatPage() = runBlocking {
        smallCard("支付宝-$shop")
        smallPage()
        smallSync()
        assertEquals(2, dao.count())
        assertEquals(9930L, balance(card))
        assertEquals(9930L, balance(wx))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun sameAmountSocialTransferIsNotACardPurchase() = runBlocking {
        val sent = PaymentIntent(PayChannel.WECHAT, PaymentKind.TRANSFER_OUT, 70L, "微信转账-好友", "",
            at + 21_000L, PackageWhitelist.WECHAT)
        LedgerCaptureBridge.persistPaymentInto(db, sent, "fake-transfer")
        smallCard()
        assertEquals(2, dao.count())
        assertEquals(9930L, balance(card))
        assertEquals(9930L, balance(wx))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun pendingNotificationSurvivesBackupAndIncompleteDetailWithoutRecharging() = runBlocking {
        smallCard()
        smallPage()
        smallSync()
        val repo = BackupRepository(db, context.contentResolver)
        val backup = repo.exportText()
        assertTrue(repo.restoreText(backup) is RestoreResult.Restored)
        val row = smallBill()
        for (bad in listOf(smallReceipt().dropLast(1), smallReceipt("零钱不足"), smallReceipt("其他银行储蓄卡(1234)"),
            smallReceipt().map { if (it == "-0.70") "-7.00" else it })) {
            assertNull(WeChatPaymentDetail.parse(bad, row, zone))
            smallSync()
            assertEquals(listOf(row), WeChatCmbMatcher.pendingRows(db, listOf(row)))
            checkSmallCardOnly()
        }
        assertSmallDetailQueuedSilently()
        assertEquals(1, smallProof("零钱通"))
        smallSync()
        assertTrue(dao.findByReviewStatus(ReviewStatus.PENDING).isEmpty())
        assertTrue(dao.reviews().isEmpty())
        assertEquals(2, dao.count())
        assertEquals(9930L, balance(wx))
    }

    @Test fun oneReceiptOnTwoCardsCanOnlyClaimTheRightTail() = runBlocking {
        val second = addCard("5678")
        smallCard()
        smallCard(tail = "5678", seconds = 27)
        smallSync()
        smallProof("招商銀行借記卡（5678）")
        assertEquals(second, dao.findByWechatBill(smallBill().dedupHash)!!.accountId)
        assertEquals(2, dao.count())
        assertEquals(10000L, balance(wx))
        assertEquals(9930L, balance(card))
        assertEquals(9930L, balance(second))
    }

    @Test fun twoNoticesOnOneCardDoNotGuessWhenNeitherSecondMatches() = runBlocking {
        smallCard(seconds = 26)
        smallCard(seconds = 48)
        smallSync()
        smallProof()
        assertNull(dao.findByWechatBill(smallBill().dedupHash))
        assertEquals(listOf(smallBill()), WeChatCmbMatcher.pendingRows(db, listOf(smallBill())))
        assertEquals(9860L, balance(card))
        assertEquals(10000L, balance(wx))
    }

    @Test fun sameMinuteIndependentWalletAndCardConfirmedCardFirst() = runBlocking {
        smallCard()
        val bills = WeChatBillRowParser.parseNodeRows(listOf(smallLabel, smallLabel), now, zone).rows
        assertEquals(2, bills.size)
        WeChatAccessibilityCoordinator.handleBillRows(db, bills, now)
        assertEquals(bills, WeChatCmbMatcher.pendingRows(db, bills))
        val cardProof = WeChatPaymentDetail.parse(smallReceipt(), bills.first(), zone)!!
        WeChatCmbMatcher.confirmDetail(db, bills.first(), cardProof)
        val balanceFields = smallReceipt("零钱").dropLast(1) + "9000000000000000000000000002"
        val walletProof = WeChatPaymentDetail.parse(balanceFields, bills.last(), zone)!!
        assertEquals(1, WeChatCmbMatcher.confirmDetail(db, bills.last(), walletProof))
        repeat(2) { WeChatAccessibilityCoordinator.handleBillRows(db, bills, now) }
        assertEquals(2, dao.count())
        assertEquals(card, dao.findByWechatBill(bills.first().dedupHash)!!.accountId)
        assertEquals(wx, dao.findByWechatBill(bills.last().dedupHash)!!.accountId)
        assertEquals(9930L, balance(card))
        assertEquals(9930L, balance(wx))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun repeatedSuccessAfterCardDetailAndBankSyncDoesNotRecreateWalletExpense() = runBlocking {
        cardNotice(prefix + shop)
        val success = listOf("支付成功", shop, "¥11.88", "完成")
        WeChatAccessibilityCoordinator.handlePage(db, success, at + 16_000)
        wallet()
        val pending = WeChatCmbMatcher.pendingRows(db, page()).single()
        WeChatCmbMatcher.confirmDetail(db, pending, WeChatPaymentDetail.parse(receipt(), pending)!!)
        bank()
        assertNotNull(rows().single().cmbBillKey)
        assertFalse(WeChatAccessibilityCoordinator.handlePage(db, success, at + 17_000).created)
        assertSingle()
    }

    @Test fun twoWechatPurchasesBeforeBareDebitAreDisambiguatedByTheirMethods() = runBlocking {
        val bills = WeChatBillRowParser.parseNodeRows(listOf(smallLabel, smallLabel), now, zone).rows
        WeChatAccessibilityCoordinator.handleBillRows(db, bills, now)
        smallCard()
        assertEquals(bills, WeChatCmbMatcher.pendingRows(db, bills))
        val walletProof = WeChatPaymentDetail.parse(smallReceipt("零钱"), bills.first(), zone)!!
        WeChatCmbMatcher.confirmDetail(db, bills.first(), walletProof)
        val fields = smallReceipt().dropLast(1) + "9000000000000000000000000002"
        WeChatCmbMatcher.confirmDetail(db, bills.last(), WeChatPaymentDetail.parse(fields, bills.last(), zone)!!)
        repeat(2) { smallCard(); WeChatAccessibilityCoordinator.handleBillRows(db, bills, now) }
        assertEquals(2, dao.count())
        assertEquals(wx, dao.findByWechatBill(bills.first().dedupHash)!!.accountId)
        assertEquals(card, dao.findByWechatBill(bills.last().dedupHash)!!.accountId)
        assertEquals(9930L, balance(card))
        assertEquals(9930L, balance(wx))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun twoProvenWalletPaymentsLeaveASeparateBankDebit() = runBlocking {
        val bills = WeChatBillRowParser.parseNodeRows(listOf(smallLabel, smallLabel), now, zone).rows
        WeChatAccessibilityCoordinator.handleBillRows(db, bills, now)
        smallCard()
        for ((index, row) in bills.withIndex()) {
            val fields = smallReceipt("零钱").dropLast(1) + "900000000000000000000000000$index"
            val proof = WeChatPaymentDetail.parse(fields, row, zone)!!
            repeat(2) { WeChatCmbMatcher.confirmDetail(db, row, proof) }
        }
        repeat(2) { smallCard(); WeChatAccessibilityCoordinator.handleBillRows(db, bills, now) }
        assertEquals(3, dao.count())
        assertEquals(9860L, balance(wx))
        assertEquals(9930L, balance(card))
        assertTrue(dao.reviews().isEmpty())
    }

    private fun screen(
        labels: List<String>, pkg: String = PackageWhitelist.WECHAT, mirrorText: Boolean = false,
        onClick: ((Int) -> Unit)? = null,
    ) =
        AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
            isVisibleToUser = true
            labels.forEachIndexed { index, label ->
                val node = AccessibilityNodeInfo.obtain().apply {
                    packageName = pkg
                    text = label
                    if (mirrorText) contentDescription = label
                    isClickable = label.contains("按钮")
                    isVisibleToUser = true
                    val top = 40 + 64 * index
                    setBoundsInScreen(Rect(8, top, 208, top + 56))
                }
                // Robolectric 的 getChild 返回副本，监听器需在原节点加入树前绑定。
                if (node.isClickable && onClick != null) shadowOf(node).setOnPerformActionListener { action, _ ->
                    onClick(action)
                    true
                }
                shadowOf(this).addChild(node)
            }
        }

    private fun visitAmbiguousRows(count: Int, leave: Boolean = false, startCancelled: Boolean = false) = runBlocking {
        val controller = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val service = controller.get()
            val shadow = shadowOf(service)
            val labels = listOf("支出￥11.88") + List(count) { "$shop,6月8日12点20分,支出11.88元,按钮" }
            val actions = mutableListOf<Int>()
            val page = screen(labels) { action ->
                actions += action
                shadow.setRootInActiveWindow(if (leave) screen(receipt(), "other.package") else screen(receipt()))
            }
            val sorted = WeChatBillRowParser.parseNodeRows(labels, now).rows
            val reader = WeChatDetailReader {
                if (shadow.globalActionsPerformed.size == actions.size) shadow.setRootInActiveWindow(page)
            }
            shadow.setRootInActiveWindow(page)
            val normal = reader.check(db, labels, now, service) { true }
            assertTrue(normal.onList)
            assertTrue(actions.isEmpty())
            cardNotice("财付通-$shop")
            WeChatAccessibilityCoordinator.handleBillRows(db, sorted, now)
            assertEquals(count, dao.unresolvedIncludingAutomatic().size)
            assertEquals(if (count == 1) 0 else count, dao.reviews().size)
            val result = reader.check(db, labels, now, service) { !startCancelled }
            assertFalse(reader.busy)
            assertTrue(shadow.gesturesDispatched.isEmpty())
            when {
                startCancelled || leave -> {
                    assertFalse(result.onList)
                    assertEquals(if (leave) 1 else 0, actions.size)
                    assertTrue(shadow.globalActionsPerformed.isEmpty())
                    assertEquals(count, dao.unresolvedIncludingAutomatic().size)
                    assertEquals(if (count == 1) 0 else count, dao.reviews().size)
                }
                else -> {
                    assertTrue(result.onList)
                    assertEquals(List(minOf(count, 4)) { AccessibilityNodeInfo.ACTION_CLICK }, actions)
                    assertEquals(List(actions.size) { AccessibilityService.GLOBAL_ACTION_BACK }, shadow.globalActionsPerformed)
                    // 所有模拟详情都使用同一单号，不能认领两次。
                    assertEquals(count - 1, dao.unresolvedIncludingAutomatic().size)
                    assertEquals(count - 1, dao.reviews().size)
                    assertEquals(10000L, balance(wx))
                    assertEquals(8812L, balance(card))
                    val previous = actions.size
                    reader.check(db, labels, now, service) { true }
                    assertEquals(previous, actions.size)
                }
            }
        } finally {
            controller.destroy()
        }
    }

    @Test fun simulatedServiceReadsOnlyAmbiguityThenReturnsToTheList() = visitAmbiguousRows(1)

    @Test fun activeSyncOpensOnlyTheSmallConflictAndDoesNotReopenIt() = checkSmallDetail(null)

    @Test fun activeSyncChecksNonCmbReceiptWithoutReopeningAnAdjacentPayment() = checkSmallDetail(BankApp.PSBC)

    private fun checkSmallDetail(issuer: BankApp?) = runBlocking {
        val controller = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val paidBy = if (issuer == null) card else accounts.upsertAccount(AccountEntity(
                name = issuer.label, accountKey = "test-${issuer.name}", bankName = issuer.label,
                cardLast4 = "1234", type = AccountType.BANK_CARD, kind = AccountKind.ASSET,
                balanceCents = 10_000L, isEnabled = true))
            val service = controller.get()
            val shadow = shadowOf(service)
            val labels = listOf("支出￥1.40", smallLabel, "点心铺,6月8日12点21分,支出0.70元,按钮")
            val clicks = mutableListOf<Int>()
            val list = screen(labels) { action ->
                clicks += action
                val fields = if (issuer == null) smallReceipt() else smallReceipt("中國郵政儲蓄銀行儲蓄卡（1234）")
                shadow.setRootInActiveWindow(screen(fields))
            }
            val bills = WeChatBillRowParser.parseNodeRows(labels, now, zone).rows
            shadow.setRootInActiveWindow(list)
            if (issuer == null) {
                smallCard("财付通-商贸公司")
                smallPage()
            } else {
                assertTrue(smallPage().created)
                val time = at + 49_000L
                assertEquals(BankNotificationLedger.Outcome.MERGED,
                    BankNotificationCapture().receive(db, issuer, "postal-payment", time) {
                        NotificationPayload(issuer.packageName, issuer.label,
                            "尾号1234消费0.70元，商户：财付通-商贸公司", postTime = time)
                    }.single())
                assertEquals(10000L, balance(card))
                assertEquals(10000L, balance(wx))
            }
            repeat(2) {
                WeChatAccessibilityCoordinator.handleBillRows(db, bills, now)
                val reader = WeChatDetailReader {
                    if (shadow.globalActionsPerformed.size == clicks.size) shadow.setRootInActiveWindow(list)
                }
                val result = reader.check(db, labels, now, service) { true }
                assertTrue(result.onList)
                assertEquals(0, result.added)
            }
            assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK), clicks)
            assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), shadow.globalActionsPerformed)
            assertEquals(paidBy, dao.findByWechatBill(smallBill().dedupHash)!!.accountId)
            assertEquals(2, dao.count())
            assertEquals(9930L, balance(paidBy))
            assertEquals(9930L, balance(wx))
            assertTrue(dao.reviews().isEmpty())
        } finally {
            controller.destroy()
        }
    }

    @Test fun deletedTenpayPaymentNeedsACompleteDetailBeforeTheActiveReaderRestoresIt() = runBlocking {
        smallCard("财付通-商贸公司")
        smallPage()
        smallSync()
        assertEquals(0, smallProof())
        val key = smallBill().dedupHash
        val before = requireNotNull(dao.findByWechatBill(key))
        assertTrue(TxRemovalLedger.remove(db, before.id, now) is TxRemovalLedger.Result.RemovedWithBalance)
        assertEquals(10000L, balance(card))

        val controller = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val service = controller.get()
            val shadow = shadowOf(service)
            val labels = listOf("支出￥0.70", smallLabel)
            var clicks = 0
            suspend fun scan(fields: List<String>): Int {
                smallSync()
                val list = screen(labels) {
                    clicks++
                    shadow.setRootInActiveWindow(screen(fields))
                }
                shadow.setRootInActiveWindow(list)
                val reader = WeChatDetailReader {
                    if (shadow.globalActionsPerformed.size == clicks) shadow.setRootInActiveWindow(list)
                }
                val result = reader.check(db, labels, now, service) { true }
                assertTrue(result.onList)
                return result.added
            }
            assertEquals(0, scan(smallReceipt().dropLast(1)))
            assertEquals(1, clicks)
            assertNull(dao.findByWechatBill(key))
            assertEquals(10000L, balance(card))
            assertEquals(10000L, balance(wx))
            assertEquals(1, scan(smallReceipt()))
            assertEquals(0, scan(smallReceipt()))
            assertEquals(2, clicks)
            assertEquals(List(2) { AccessibilityService.GLOBAL_ACTION_BACK }, shadow.globalActionsPerformed)
            assertEquals(at + 20_000L, requireNotNull(dao.findByWechatBill(key)).occurredAt)
            assertTrue(dao.unresolvedIncludingAutomatic().isEmpty())
            checkSmallCardOnly()
        } finally {
            controller.destroy()
        }
    }

    @Test fun offscreenPaymentCanStillOpenAfterScrollingIntoViewInTheSameSync() = runBlocking {
        smallCard()
        smallSync()
        val controller = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val service = controller.get()
            val shadow = shadowOf(service)
            val labels = listOf("支出￥0.70", smallLabel)
            val outside = screen(labels.take(1))
            val top = service.resources.displayMetrics.heightPixels + 10
            shadowOf(outside).addChild(AccessibilityNodeInfo.obtain().apply {
                packageName = PackageWhitelist.WECHAT
                text = smallLabel
                isClickable = true
                isVisibleToUser = true
                setBoundsInScreen(Rect(8, top, 208, top + 56))
            })
            var clicks = 0
            val visible = screen(labels) {
                clicks++
                shadow.setRootInActiveWindow(screen(smallReceipt()))
            }
            val reader = WeChatDetailReader {
                if (shadow.globalActionsPerformed.isNotEmpty()) shadow.setRootInActiveWindow(visible)
            }
            shadow.setRootInActiveWindow(outside)
            assertTrue(reader.check(db, labels, now, service) { true }.onList)
            assertTrue(shadow.globalActionsPerformed.isEmpty())
            assertNull(dao.findByWechatBill(smallBill().dedupHash))
            shadow.setRootInActiveWindow(visible)
            repeat(2) { assertTrue(reader.check(db, labels, now, service) { true }.onList) }
            assertEquals(1, clicks)
            assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), shadow.globalActionsPerformed)
            assertEquals(card, dao.findByWechatBill(smallBill().dedupHash)!!.accountId)
            checkSmallCardOnly()
        } finally {
            controller.destroy()
        }
    }

    @Test fun detailReaderStopsAfterFourAndDoesNotReuseAnOrder() = visitAmbiguousRows(5)
    @Test fun leavingWechatNeverTriggersBackInAnotherApp() = visitAmbiguousRows(1, leave = true)
    @Test fun cancelledSyncNeverClicksOrBacksOut() = visitAmbiguousRows(1, startCancelled = true)

    private suspend fun assertSmallDetailQueuedSilently() {
        assertEquals(1, dao.unresolvedIncludingAutomatic().size)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(listOf(smallBill()), WeChatCmbMatcher.pendingRows(db, listOf(smallBill())))
        assertNull(dao.findByWechatBill(smallBill().dedupHash))
    }

    private suspend fun visitSmallDetail(
        content: List<String>,
        afterBack: List<String>? = listOf("支出￥0.70", smallLabel),
        whileReading: ((Int) -> AccessibilityNodeInfo?)? = null,
    ): Pair<WeChatDetailReader.Result, List<Int>> {
        val controller = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val service = controller.get()
            val shadow = shadowOf(service)
            val labels = listOf("支出￥0.70", smallLabel)
            val list = screen(labels) { shadow.setRootInActiveWindow(screen(content)) }
            smallCard()
            smallSync()
            assertSmallDetailQueuedSilently()
            shadow.setRootInActiveWindow(list)
            var polls = 0
            val reader = WeChatDetailReader {
                if (shadow.globalActionsPerformed.isNotEmpty()) {
                    if (afterBack != null) shadow.setRootInActiveWindow(screen(afterBack))
                } else whileReading?.invoke(++polls)?.let { shadow.setRootInActiveWindow(it) }
            }
            val result = reader.check(db, labels, now, service) { true }
            assertFalse(reader.busy)
            assertTrue(shadow.gesturesDispatched.isEmpty())
            return result to shadow.globalActionsPerformed.toList()
        } finally {
            controller.destroy()
        }
    }

    @Test fun anotherOrderWithTheSameAmountNeverTriggersBackOrClaimsPayment() = runBlocking {
        val (result, actions) = visitSmallDetail(smallReceipt().map { if (it == shop) "另一家店" else it })
        assertEquals(WeChatDetailReader.Route.LEFT, result.route)
        assertTrue(actions.isEmpty())
        assertSmallDetailQueuedSilently()
        checkSmallCardOnly()
    }

    @Test fun anotherMinuteAtTheSameShopAlsoStopsTheSync() = runBlocking {
        val (result, actions) = visitSmallDetail(smallReceipt().map { it.replace("12:20:20", "12:21:20") })
        assertEquals(WeChatDetailReader.Route.LEFT, result.route)
        assertTrue(actions.isEmpty())
        assertSmallDetailQueuedSilently()
        checkSmallCardOnly()
    }

    @Test fun hiddenOrderNumberCannotResolveTheConflict() = runBlocking {
        val root = screen(smallReceipt().dropLast(1))
        shadowOf(root).addChild(AccessibilityNodeInfo.obtain().apply {
            text = smallReceipt().last()
            isVisibleToUser = false
        })
        val (result, actions) = visitSmallDetail(emptyList()) { root }
        assertTrue(result.onList)
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), actions)
        assertNull(dao.findByWechatBill(smallBill().dedupHash))
        assertSmallDetailQueuedSilently()
        checkSmallCardOnly()
    }

    @Test fun incompleteDetailReturnsOnceWithoutClaimingPayment() = runBlocking {
        val (result, actions) = visitSmallDetail(smallReceipt().dropLast(1))
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), actions)
        assertTrue(result.onList)
        assertNull(dao.findByWechatBill(smallBill().dedupHash))
        assertSmallDetailQueuedSilently()
        checkSmallCardOnly()
    }

    @Test fun unreadableDetailFinishesWithoutBlindBackOrUserLeave() = runBlocking {
        val (result, actions) = visitSmallDetail(listOf("賬單詳情", "載入中"))
        assertEquals(WeChatDetailReader.Route.FINISH, result.route)
        assertTrue(actions.isEmpty())
        assertSmallDetailQueuedSilently()
        checkSmallCardOnly()
    }

    @Test fun returningToWechatMainTabDoesNotTriggerDetailBack() = runBlocking {
        val (result, actions) = visitSmallDetail(listOf("微信", "通讯录", "发现", "我"))
        assertEquals(WeChatDetailReader.Route.LEFT, result.route)
        assertTrue(actions.isEmpty())
        assertSmallDetailQueuedSilently()
    }

    @Test fun verifiedDetailSurvivesPartialReloadAfterBack() = runBlocking {
        val (result, actions) = visitSmallDetail(smallReceipt(), listOf("加载中"))
        assertEquals(WeChatDetailReader.Route.FINISH, result.route)
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), actions)
        assertTrue(dao.reviews().isEmpty())
        checkSmallCardOnly()
    }

    @Test fun identicalTextAndDescriptionInOneDetailNodeAreReadOnce() = runBlocking {
        val (result, actions) = visitSmallDetail(emptyList()) {
            screen(smallReceipt(), mirrorText = true)
        }
        assertTrue(result.onList)
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), actions)
        assertTrue(dao.reviews().isEmpty())
        checkSmallCardOnly()
    }

    @Test fun verifiedDetailClearsOnlyItsOwnBankExpenseAndReview() = runBlocking {
        smallCard()
        val id = rows().single().id
        dao.updateReviewStatus(id, ReviewStatus.PENDING)
        smallSync()
        assertSmallDetailQueuedSilently()
        assertEquals(0, smallProof("招商银行储蓄卡(5678)"))
        assertEquals(ReviewStatus.PENDING, dao.findById(id)!!.reviewStatus)
        assertEquals(1, dao.reviews().size)
        assertEquals(0, smallProof())
        repeat(2) { smallSync() }
        assertEquals(ReviewStatus.AUTO_CONFIRMED, dao.findById(id)!!.reviewStatus)
        assertEquals(shop, dao.findById(id)!!.merchantRaw)
        assertTrue(dao.reviews().isEmpty())
        assertTrue(dao.findByReviewStatus(ReviewStatus.PENDING).isEmpty())
        checkSmallCardOnly()
    }

    @Test fun verifiedDetailPreservesManualConfirmationWhileReading() = runBlocking {
        smallCard()
        smallSync()
        val before = rows().single()
        dao.updateReviewStatus(before.id, ReviewStatus.USER_CONFIRMED)
        smallProof()
        val after = dao.findById(before.id)!!
        assertEquals(ReviewStatus.USER_CONFIRMED, after.reviewStatus)
        assertEquals(before.merchantRaw, after.merchantRaw)
        assertTrue(dao.reviews().isEmpty())
        checkSmallCardOnly()
    }

    @Test fun verifiedDetailDoesNotDismissASeparateTransferWarning() = runBlocking {
        smallCard()
        smallSync()
        val id = rows().single().id
        dao.markSync(id, "NEAR_TRANSFER", "另一笔转账")
        dao.updateReviewStatus(id, ReviewStatus.PENDING)
        smallProof()
        val tx = dao.findByWechatBill(smallBill().dedupHash)!!
        assertEquals("NEAR_TRANSFER", tx.syncKind)
        assertEquals(ReviewStatus.PENDING, tx.reviewStatus)
        assertTrue(dao.reviews().isEmpty())
        checkSmallCardOnly()
    }

    @Test fun ignoredDetailIsNeverReportedAsWaitingOrOpenedAgain() = runBlocking {
        smallCard()
        smallSync()
        assertSmallDetailQueuedSilently()
        assertEquals(0, smallProof("招商银行储蓄卡(4321)"))
        assertTrue(CmbBillWriter.ignoreBankReview(db, dao.reviews().single().dedupHash))
        repeat(2) {
            assertEquals("微信付款已忽略", smallSync().single().reason)
            assertTrue(WeChatCmbMatcher.pendingRows(db, listOf(smallBill())).isEmpty())
        }
        assertTrue(dao.reviews().isEmpty())
        assertNull(dao.findByWechatBill(smallBill().dedupHash))
        checkSmallCardOnly()
    }

    @Test fun combinedDetailFieldsStillRequireOneUnambiguousMethod() {
        val labelPairs = listOf(shop, "-0.70", "目前狀態：支付成功", "支付時間，2026/06/08 12:20:20",
            "支付方式：招商銀行儲蓄卡（1234）", "交易單號\n9000000000000000000000000001")
        val row = smallBill()
        assertTrue(WeChatPaymentDetail.isDetailPage(labelPairs, row))
        assertEquals("1234", WeChatPaymentDetail.parse(labelPairs, row)?.cardLast4)
        assertNull(WeChatPaymentDetail.parse(labelPairs + "支付方式：零钱", row))
        assertNull(WeChatPaymentDetail.parse(labelPairs.dropLast(1), row))
    }

    @Test fun serviceReturnsToPebbleEvenWhenWechatIgnoresDetailBack() = checkServiceReturn(false)
    @Test fun serviceDoesNotReturnToPebbleAfterSwitchingApps() = checkServiceReturn(true)

    private fun checkServiceReturn(switchApps: Boolean) = runBlocking {
        val controller = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val service = controller.get()
            val shadow = shadowOf(service)
            val main = shadowOf(android.os.Looper.getMainLooper())
            val labels = listOf("支出￥0.70", smallLabel)
            val list = screen(labels) {
                shadow.setRootInActiveWindow(if (switchApps) screen(emptyList(), "other.app") else screen(smallReceipt()))
            }
            smallCard()
            shadow.setRootInActiveWindow(list)
            var summary: SelectToSpeakService.PatrolSummary? = null
            service.preparePatrol(timeoutMs = 120_000L, autoNavigatePackage = PackageWhitelist.WECHAT,
                onSummaryDone = { summary = it })
            service.handleWeChatTexts(db, list, labels, isScrolled = false, now = now)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (summary == null && System.nanoTime() < deadline) {
                main.idleFor(160L, java.util.concurrent.TimeUnit.MILLISECONDS)
                Thread.sleep(8L)
            }
            assertNotNull(summary)
            assertEquals(switchApps, summary!!.abortedByUserLeave)
            val launch = shadowOf(service.application).nextStartedActivity
            if (switchApps) {
                assertTrue(shadow.globalActionsPerformed.isEmpty())
                assertNull(launch)
                assertSmallDetailQueuedSilently()
            } else {
                assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), shadow.globalActionsPerformed)
                assertEquals(context.packageName, launch?.component?.packageName)
                assertTrue(dao.reviews().isEmpty())
                assertTrue(dao.findByReviewStatus(ReviewStatus.PENDING).isEmpty())
            }
            checkSmallCardOnly()
        } finally {
            controller.destroy()
        }
    }

    @Test fun slowDetailCanStillResolveBeforeGoingBack() = runBlocking {
        val (result, actions) = visitSmallDetail(smallReceipt().dropLast(2)) { poll ->
            if (poll == 14) screen(smallReceipt()) else null
        }
        assertTrue(result.onList)
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), actions)
        assertEquals(card, dao.findByWechatBill(smallBill().dedupHash)!!.accountId)
        assertTrue(dao.reviews().isEmpty())
        checkSmallCardOnly()
    }

    @Test fun verifiedDetailSurvivesReloadAtDifferentListPosition() = runBlocking {
        val (_, actions) = visitSmallDetail(smallReceipt(), listOf("全部交易", "支出￥2.00",
            "另一家店,6月8日12点55分,支出2.00元,按钮"))
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), actions)
        assertEquals(card, dao.findByWechatBill(smallBill().dedupHash)!!.accountId)
        assertTrue(dao.reviews().isEmpty())
        checkSmallCardOnly()
    }

    @Test fun verifiedDetailDoesNotNeedASecondBackWhenWechatStaysOnIt() = runBlocking {
        val (result, actions) = visitSmallDetail(smallReceipt(), afterBack = null)
        assertFalse(result.onList)
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), actions)
        assertEquals(card, dao.findByWechatBill(smallBill().dedupHash)!!.accountId)
        assertTrue(dao.reviews().isEmpty())
        checkSmallCardOnly()
    }

    @Test fun manualReturnWhileDetailLoadsNeverPopsTheBillList() = runBlocking {
        val (result, actions) = visitSmallDetail(smallReceipt().dropLast(1)) { poll ->
            if (poll == 3) screen(listOf("支出￥0.70", smallLabel)) else null
        }
        assertTrue(result.onList)
        assertTrue(actions.isEmpty())
        assertSmallDetailQueuedSilently()
    }

    @Test fun switchingAppsWhileAnIncompleteDetailLoadsPreventsBackAndLink() = runBlocking {
        val (result, actions) = visitSmallDetail(smallReceipt().dropLast(1)) { poll ->
            when (poll) {
                3 -> screen(emptyList(), "other.package")
                4 -> screen(smallReceipt())
                else -> null
            }
        }
        assertFalse(result.onList)
        assertTrue(actions.isEmpty())
        assertSmallDetailQueuedSilently()
        checkSmallCardOnly()
    }

    @Test fun offscreenOrChangedListsAreNeverClickedByPosition() {
        val label = "$shop,6月8日12点20分,支出11.88元,按钮"
        val root = screen(listOf("支出￥11.88", label, label))
        val rows = page(shop, shop)
        assertNull(AccessibilityNodes.wechatRowNode(root, rows, 1, now, 320, 100))
        assertNull(AccessibilityNodes.wechatRowNode(root, page(), 0, now, 320, 800))
        assertNotNull(AccessibilityNodes.wechatRowNode(root, rows, 1, now, 320, 800))
    }

    @Test fun chatCannotMasqueradeAsAListOrDetailEvenWithMatchingLabels() = runBlocking {
        val chat = listOf("按住說話", "聊天信息")
        val labels = chat + listOf("支出￥0.70", smallLabel)
        assertNull(AccessibilityNodes.wechatRowNode(screen(labels), listOf(smallBill()), 0, now, 320, 800))
        val (result, actions) = visitSmallDetail(chat + smallReceipt())
        assertEquals(WeChatDetailReader.Route.LEFT, result.route)
        assertTrue(actions.isEmpty())
        assertSmallDetailQueuedSilently()
        assertNull(dao.findByWechatBill(smallBill().dedupHash))
    }

    @Test fun staleOrProtectedConflictsNeverOpenAnOrder() = runBlocking {
        smallCard()
        smallSync()
        val id = rows().single().id
        val row = smallBill()
        assertTrue(WeChatCmbMatcher.pendingRows(db, listOf(row.copy(refunded = true))).isEmpty())
        assertTrue(WeChatCmbMatcher.canInspect(db, row))
        accounts.setEnabled(card, false)
        assertFalse(WeChatCmbMatcher.canInspect(db, row))
        assertEquals(listOf(row), WeChatCmbMatcher.pendingRows(db, listOf(row)))
        accounts.setEnabled(card, true)
        for (status in listOf(ReviewStatus.IGNORED, ReviewStatus.USER_CONFIRMED)) {
            dao.updateReviewStatus(id, status)
            assertFalse(WeChatCmbMatcher.canInspect(db, row))
        }
        val aa = db.ledgerExtrasDao().insertAaReceivable(AaReceivableEntity(originTxId = id,
            totalPaidCents = 70, selfShareCents = 35, remainingCents = 35, createdAt = now))
        dao.applyAaSplit(id, 35L, aa, ReviewStatus.PENDING)
        val before = dao.findById(id)
        assertFalse(WeChatCmbMatcher.canInspect(db, row))
        smallProof()
        assertEquals(before, dao.findById(id))
        assertEquals(1, dao.reviews().size)
    }

    @Test fun legacyQueryWithoutNotificationNeverEnablesAutomaticClicks() = runBlocking {
        bank(detail("财付通-$shop"))
        wallet()
        assertEquals(1, dao.reviews().size)
        assertFalse(WeChatCmbMatcher.canInspect(db, page().single()))
    }

    @Test fun conflictingStatusesAndEvidenceFromAnotherRowCannotClearAReview() = runBlocking {
        smallCard()
        smallSync()
        val row = smallBill()
        val other = row.copy(dedupHash = row.dedupHash + "#2")
        assertNull(WeChatPaymentDetail.parse(smallReceipt() + listOf("当前状态", "已退款"), row))
        assertNull(WeChatPaymentDetail.parse(smallReceipt(), row.copy(refunded = true)))
        val proof = requireNotNull(WeChatPaymentDetail.parse(smallReceipt(), other))
        assertEquals(0, WeChatCmbMatcher.confirmDetail(db, row, proof))
        assertSmallDetailQueuedSilently()
        assertNull(dao.findByWechatBill(row.dedupHash))
    }

    @Test fun publicSyncEntryReadsOnlyPendingPaymentAndReturnsToPebble() = runBlocking {
        val controller = Robolectric.buildService(SelectToSpeakService::class.java).create()
        val service = controller.get()
        val shadow = shadowOf(service)
        val main = shadowOf(android.os.Looper.getMainLooper())
        val app = shadowOf(service.application)
        val previousDb = LedgerCaptureBridge.databaseOrNull()
        try {
            LedgerCaptureBridge.install(db)
            service.javaClass.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(service)
            val launcher = ComponentName(PackageWhitelist.WECHAT, "test.Launcher")
            shadowOf(context.packageManager).apply {
                addActivityIfNotPresent(launcher)
                addIntentFilterForActivity(launcher, IntentFilter(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                })
            }
            val nowMillis = System.currentTimeMillis()
            val minute = nowMillis / 60_000 * 60_000 - 120_000L
            val time = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(minute), zone)
            val stamp = "${time.monthValue}月${time.dayOfMonth}日${time.hour}点${time.minute}分"
            val labels = listOf("支出￥1.70", "$shop,$stamp,支出0.70元,按钮", "茶铺,$stamp,支出1.00元,按钮")
            val row = WeChatBillRowParser.parseNodeRows(labels, nowMillis, zone).rows.first()
            assertEquals(minute, row.occurredAt)
            val fields = smallReceipt().map {
                if (it.startsWith("2026/")) time.withSecond(20).toString().replace('T', ' ') else it
            }
            val clicks = mutableListOf<Int>()
            val list = screen(labels) { action ->
                clicks += action
                shadow.setRootInActiveWindow(screen(fields))
            }
            shadow.setRootInActiveWindow(list)
            CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit("1234", 70L, "", minute + 24_000L,
                PackageWhitelist.CMB), "")
            fun visit() = service.onAccessibilityEvent(
                AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                    packageName = PackageWhitelist.WECHAT
                })
            visit()
            main.idleFor(500L, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertTrue(clicks.isEmpty())
            assertEquals(1, dao.count())
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                WalletSyncCoordinator.syncSingle(context, db, WalletSyncTarget.WECHAT)
            }
            assertEquals(launcher, app.nextStartedActivity?.component)
            visit()
            val deadline = System.nanoTime() + 7_000_000_000L
            while (!result.isCompleted && System.nanoTime() < deadline) {
                main.idleFor(120L, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (shadow.globalActionsPerformed.isNotEmpty()) shadow.setRootInActiveWindow(list)
                yield()
                Thread.sleep(10L)
            }
            assertTrue(result.isCompleted)
            val summary = result.await()
            assertTrue(summary.started)
            assertFalse(summary.abortedByUserLeave)
            assertEquals(1, summary.inserted)
            assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK), clicks)
            assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK), shadow.globalActionsPerformed)
            assertEquals(context.packageName, app.nextStartedActivity?.component?.packageName)
            assertNull(app.nextStartedActivity)
            assertEquals(card, dao.findByWechatBill(row.dedupHash)!!.accountId)
            assertEquals(9930L, balance(card))
            assertEquals(9900L, balance(wx))
            assertEquals(2, dao.count())
            assertTrue(dao.reviews().isEmpty())
        } finally {
            controller.destroy()
            LedgerCaptureBridge.uninstall(db)
            previousDb?.let(LedgerCaptureBridge::install)
        }
    }
}
