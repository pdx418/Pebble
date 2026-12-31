package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AaReceivableEntity
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.manual.ManualEntry
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotificationRouter
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.wechat.WeChatBillParser
import com.quietledger.app.core.engine.wechat.WeChatBillRow
import com.quietledger.app.core.engine.wechat.WeChatPaymentDetail
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.accessibility.CmbBillWriter
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator
import com.quietledger.app.feature.ledger.home.ManualLedger
import com.quietledger.app.feature.ledger.ledger.TxRemovalLedger
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 虚构银行通知、微信列表与付款详情，使用正式删除和主动同步入口。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WeChatDeletedPaymentTest {
    private lateinit var db: AppDatabase
    private val capture = BankNotificationCapture()
    private val accounts get() = db.accountDao()
    private val dao get() = db.transactionDao()
    private val at = LocalDateTime.of(2026, 12, 27, 11, 10).atZone(LedgerZone.DEFAULT).toInstant().toEpochMilli()
    private val sample = WeChatBillRow("青竹书店", PaymentKind.PAYMENT, 1200L, at)
    private val method = "工商银行储蓄卡(1234)"
    private var card = 0L
    private var wallet = 0L

    @Before fun prepare() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        runBlocking {
            card = accounts.upsertAccount(AccountEntity(name = "工行测试卡", type = AccountType.BANK_CARD,
                kind = AccountKind.ASSET, accountKey = "test-icbc", bankName = BankApp.ICBC.label,
                cardLast4 = "1234", balanceCents = 10_000L, isEnabled = true))
            wallet = accounts.findByAccountKey(PayChannel.WECHAT.accountKey)!!.id
            accounts.setEnabled(wallet, true)
            accounts.updateBalance(wallet, 10_000L, at)
        }
    }

    @After fun close() = db.close()

    private suspend fun balance(id: Long) = accounts.findById(id)!!.balanceCents!!
    private suspend fun sync(vararg rows: WeChatBillRow) =
        WeChatAccessibilityCoordinator.handleBillRows(db, rows.toList(), at + 86_400_000L)

    private fun proof(row: WeChatBillRow, second: Int = 15, funding: String = method) =
        requireNotNull(WeChatPaymentDetail.parse(listOf(row.title, "-12.00", "目前状态", "支付成功",
            "支付时间", Instant.ofEpochMilli(row.occurredAt).atZone(LedgerZone.DEFAULT).toLocalDateTime()
                .withSecond(second).toString().replace('T', ' '),
            "支付方式", funding, "交易单号", "9000000000000000" + row.dedupHash.hashCode().toUInt()),
            row, LedgerZone.DEFAULT))

    private fun token(row: WeChatBillRow) = WalletNotificationGuard.reviewHash(row.kind, row.dedupHash)

    private suspend fun bind(row: WeChatBillRow = sample, second: Int = 15): Long {
        TimedBankDebit(BankApp.ICBC.label, row.occurredAt, "1234", "财付通快捷支付12.00元", true).send(db, capture)
        sync(row)
        assertTrue(WeChatCmbMatcher.canInspect(db, row))
        assertEquals(0, WeChatCmbMatcher.confirmDetail(db, row, proof(row, second)))
        val tx = requireNotNull(dao.findByWechatBill(row.dedupHash))
        assertEquals(card, tx.accountId)
        val review = requireNotNull(dao.review(token(row)))
        assertTrue(review.resolved)
        assertEquals(tx.id, review.originTxId)
        return tx.id
    }

    private suspend fun delete(id: Long) {
        assertTrue(TxRemovalLedger.remove(db, id, at + 300_000L) is TxRemovalLedger.Result.RemovedWithBalance)
        assertNull(dao.findById(id))
    }

    @Test fun deletedBoundCardPaymentWaitsForFreshDetailThenRestoresExactlyOnce() = runBlocking {
        val original = bind()
        assertEquals(8800L, balance(card))
        delete(original)
        assertEquals(10_000L, balance(card))
        val result = sync(sample).single()
        assertFalse(result.created)
        assertTrue("已删除的交易不能再报已关联", result.txId <= 0L)
        assertEquals(0, dao.count())
        assertEquals(10_000L, balance(wallet))
        assertEquals(listOf(sample), WeChatCmbMatcher.pendingRows(db, listOf(sample)))
        assertTrue(WeChatCmbMatcher.canInspect(db, sample))
        val detail = proof(sample)
        assertEquals(1, WeChatCmbMatcher.confirmDetail(db, sample, detail))
        val restored = requireNotNull(dao.findByWechatBill(sample.dedupHash))
        assertEquals(card, restored.accountId)
        assertEquals(detail.paidAt, restored.occurredAt)
        // 重建采集器，验证原样重投和更换系统标识的延迟重发都不会重扣或新增待办。
        val debit = TimedBankDebit(BankApp.ICBC.label, at, "1234", "财付通快捷支付12.00元", true)
        val post = debit.expectedAt
        val replay = BankNotificationCapture().receive(db, BankApp.ICBC, "bank-$post", post) {
            NotificationPayload(BankApp.ICBC.packageName, "动账通知",
                "您账户1234于12月27日11:10在财付通快捷支付12.00元", postTime = post)
        }
        assertEquals(BankNotificationLedger.Outcome.REPLAY, replay.single())
        debit.send(db, BankNotificationCapture(), replayOf = restored.id)
        repeat(2) {
            sync(sample)
            assertFalse(WeChatCmbMatcher.canInspect(db, sample))
            assertEquals(0, WeChatCmbMatcher.confirmDetail(db, sample, detail))
        }
        assertEquals(1, dao.count())
        assertEquals(restored.id, dao.review(token(sample))!!.originTxId)
        assertTrue(dao.unresolvedIncludingAutomatic().isEmpty())
        assertEquals(8800L, balance(card))
        assertEquals(10_000L, balance(wallet))
    }

    @Test fun cmbOriginalAndLateReissuesAlwaysPointToTheLatestVerifiedRestoration() = runBlocking {
        val cmb = accounts.upsertAccount(accounts.findById(card)!!.copy(id = 0L, name = "招行测试卡",
            accountKey = "test-cmb", bankName = "招商银行", cardLast4 = "5678"))
        suspend fun send(identity: String = "fake-identity", atTime: Long = at + 5000L): CmbCaptureCoordinator.Outcome {
            val payload = NotificationPayload(PackageWhitelist.CMB, "动账通知",
                "您账户5678于12月27日11:10在财付通快捷支付12.00元", postTime = atTime)
            val debit = NotificationRouter.routeAll(payload).single() as NotifyEvent.CmbDebit
            val trace = CmbNotificationGuard.Trace(LedgerCaptureBridge.persistInto(db, debit), identity)
            return CmbCaptureCoordinator.record(db, debit, "", atTime, trace)
        }
        val original = send()
        assertTrue(original.inserted)
        val detail = proof(sample, funding = "招商银行储蓄卡(5678)")
        sync(sample)
        assertEquals(0, WeChatCmbMatcher.confirmDetail(db, sample, detail))
        var id = requireNotNull(original.transactionId)
        assertEquals(id, dao.findByWechatBill(sample.dedupHash)!!.id)
        repeat(2) { round ->
            delete(id)
            assertEquals(10_000L, balance(cmb))
            sync(sample)
            assertTrue(WeChatCmbMatcher.canInspect(db, sample))
            assertEquals(1, WeChatCmbMatcher.confirmDetail(db, sample, detail))
            val restored = requireNotNull(dao.findByWechatBill(sample.dedupHash))
            assertEquals(cmb, restored.accountId)
            assertEquals(detail.paidAt, restored.occurredAt)
            id = restored.id
            for (replay in listOf(send(), send("late-$round", at + 472_000L + round))) {
                assertTrue(replay.deduplicated)
                assertEquals(id, replay.transactionId)
            }
            assertEquals(1, dao.count())
            assertTrue(dao.unresolvedIncludingAutomatic().isEmpty())
            assertEquals(8800L, balance(cmb))
            assertEquals(10_000L, balance(wallet))
            assertEquals(10_000L, balance(card))
        }
    }

    @Test fun threeEqualPaymentsRestoreByBillAndSecondEvenWhenTwoShareAMinute() = runBlocking {
        val labels = listOf("全部交易", "青竹书店", "12月27日11:11", "-12.00",
            "青竹书店", "12月27日11:10", "-12.00", "青竹书店", "12月27日11:10", "-12.00")
        val now = at + 86_400_000L
        val rows = WeChatBillParser.parseNodes(labels, now)
        assertEquals(listOf(at + 60_000L, at, at), rows.map { it.occurredAt })
        assertEquals(3, rows.map { it.dedupHash }.distinct().size)
        val details = rows.zip(listOf(23, 46, 12)).map { (row, second) -> proof(row, second) }
        val formatter = DateTimeFormatter.ofPattern("MM月dd日HH:mm:ss", Locale.ROOT)
        for (detail in details.reversed()) {
            val paid = Instant.ofEpochMilli(detail.paidAt).atZone(LedgerZone.DEFAULT).format(formatter)
            val posted = detail.paidAt + 100L
            val result = capture.receive(db, BankApp.ICBC, "test-$posted", posted) {
                NotificationPayload(BankApp.ICBC.packageName, "动账提醒",
                    "您账户1234于${paid}在财付通快捷支付12.00元", postTime = posted)
            }
            assertEquals(BankNotificationLedger.Outcome.INSERTED, result.single())
        }
        WeChatAccessibilityCoordinator.handleBillPage(db, labels, now)
        assertEquals(rows, WeChatCmbMatcher.pendingRows(db, rows))
        rows.zip(details).forEach { (row, detail) ->
            assertEquals(0, WeChatCmbMatcher.confirmDetail(db, row, detail))
            assertEquals(detail.paidAt, dao.findByWechatBill(row.dedupHash)!!.occurredAt)
        }
        assertEquals(6400L, balance(card))
        rows.forEach { delete(dao.findByWechatBill(it.dedupHash)!!.id) }
        assertEquals(10_000L, balance(card))
        repeat(2) { WeChatAccessibilityCoordinator.handleBillPage(db, labels, now) }
        assertEquals(0, dao.count())
        assertEquals(rows, WeChatCmbMatcher.pendingRows(db, rows))
        assertEquals(0, WeChatCmbMatcher.confirmDetail(db, rows[1], details[2]))
        for ((row, detail) in rows.zip(details)) {
            assertTrue(WeChatCmbMatcher.canInspect(db, row))
            assertEquals(1, WeChatCmbMatcher.confirmDetail(db, row, detail))
            assertEquals(0, WeChatCmbMatcher.confirmDetail(db, row, detail))
            val payment = requireNotNull(dao.findByWechatBill(row.dedupHash))
            assertEquals(card, payment.accountId)
            assertEquals(detail.paidAt, payment.occurredAt)
        }
        repeat(2) { WeChatAccessibilityCoordinator.handleBillPage(db, labels, now) }
        assertEquals(3, dao.count())
        assertTrue(dao.unresolvedIncludingAutomatic().isEmpty())
        assertEquals(6400L, balance(card))
        assertEquals(10_000L, balance(wallet))
    }

    @Test fun freshBalanceProofOnlyChargesWalletOnce() = runBlocking {
        delete(bind())
        sync(sample)
        val receipt = proof(sample, funding = "零钱")
        assertEquals(1, WeChatCmbMatcher.confirmDetail(db, sample, receipt))
        repeat(2) {
            sync(sample)
            assertEquals(0, WeChatCmbMatcher.confirmDetail(db, sample, receipt))
        }
        val tx = requireNotNull(dao.findByWechatBill(sample.dedupHash))
        assertEquals(wallet, tx.accountId)
        assertEquals(receipt.paidAt, tx.occurredAt)
        assertEquals(1, dao.count())
        assertEquals(10_000L, balance(card))
        assertEquals(8800L, balance(wallet))
        assertTrue(dao.unresolvedIncludingAutomatic().isEmpty())
    }

    @Test fun ignoredBillWithZeroOriginStaysIgnoredEvenAfterBankPaymentIsDeleted() = runBlocking {
        TimedBankDebit(BankApp.ICBC.label, at, "1234", "财付通快捷支付12.00元", true).send(db, capture)
        sync(sample)
        assertEquals(0, WeChatCmbMatcher.confirmDetail(db, sample, proof(sample, funding = "工商银行储蓄卡(4321)")))
        assertTrue(CmbBillWriter.ignoreBankReview(db, token(sample)))
        delete(dao.findBetween(at, at + 59_999L).single().id)
        repeat(2) {
            assertEquals("微信付款已忽略", sync(sample).single().reason)
            assertTrue(WeChatCmbMatcher.pendingRows(db, listOf(sample)).isEmpty())
            assertFalse(WeChatCmbMatcher.canInspect(db, sample))
            assertEquals(0, WeChatCmbMatcher.confirmDetail(db, sample, proof(sample)))
        }
        val ignored = requireNotNull(dao.review(token(sample)))
        assertTrue(ignored.resolved)
        assertEquals(0L, ignored.originTxId)
        assertEquals(0, dao.count())
        assertEquals(10_000L, balance(card))
        assertEquals(10_000L, balance(wallet))
    }

    @Test fun disabledOrNonUniqueCardKeepsReviewWithoutWalletFallback() = runBlocking {
        delete(bind())
        sync(sample)
        accounts.setEnabled(card, false)
        suspend fun verifyBlocked() {
            assertEquals(0, WeChatCmbMatcher.confirmDetail(db, sample, proof(sample)))
            sync(sample)
            assertEquals(token(sample), dao.unresolvedIncludingAutomatic().single().dedupHash)
            assertEquals(0, dao.count())
            assertEquals(10_000L, balance(wallet))
            assertEquals(10_000L, balance(card))
        }
        verifyBlocked()
        accounts.setEnabled(card, true)
        val duplicate = accounts.upsertAccount(accounts.findById(card)!!.copy(id = 0L, accountKey = "test-second-icbc"))
        verifyBlocked()
        assertEquals(10_000L, balance(duplicate))
    }

    @Test fun manualEntryAndAaAddedDuringDetailCannotBeClaimedOrChargedAgain() = runBlocking {
        delete(bind())
        sync(sample)
        assertTrue(WeChatCmbMatcher.canInspect(db, sample))
        val draft = ManualEntry.Draft(1200L, TxType.EXPENSE, card, "uncategorized", sample.title, at + 15_000L)
        val manual = ManualLedger.record(db, draft, at + 300_000L) as ManualLedger.Result.Inserted
        suspend fun verifyProtected() {
            val before = requireNotNull(dao.findById(manual.txId))
            assertEquals(0, WeChatCmbMatcher.confirmDetail(db, sample, proof(sample)))
            sync(sample)
            assertEquals(before, dao.findById(manual.txId))
            assertNull(dao.findByWechatBill(sample.dedupHash))
            assertFalse(dao.review(token(sample))!!.resolved)
            assertEquals(1, dao.count())
            assertEquals(8800L, balance(card))
            assertEquals(10_000L, balance(wallet))
        }
        verifyProtected()
        val aa = db.ledgerExtrasDao().insertAaReceivable(AaReceivableEntity(originTxId = manual.txId,
            totalPaidCents = 1200L, selfShareCents = 600L, remainingCents = 600L, createdAt = at + 320_000L))
        dao.applyAaSplit(manual.txId, 600L, aa, ReviewStatus.USER_CONFIRMED)
        verifyProtected()
    }

    @Test fun deletingAnUnverifiedBankCandidateNeverCreatesAVerifiedPayment() = runBlocking {
        TimedBankDebit(BankApp.ICBC.label, at, "1234", "财付通快捷支付12.00元", true).send(db, capture)
        sync(sample)
        val pending = requireNotNull(dao.review(token(sample)))
        assertFalse(pending.resolved)
        assertTrue(pending.originTxId > 0L)
        delete(pending.originTxId)
        repeat(2) {
            sync(sample)
            assertFalse(WeChatCmbMatcher.canInspect(db, sample))
            assertEquals(0, WeChatCmbMatcher.confirmDetail(db, sample, proof(sample)))
        }
        assertFalse(dao.review(token(sample))!!.resolved)
        assertEquals(0, dao.count())
        assertEquals(10_000L, balance(wallet))
        assertEquals(10_000L, balance(card))
    }

    @Test fun sameTailAtAnotherIssuerAndSameMinuteAlipayDebitStayIndependent() = runBlocking {
        delete(bind())
        val other = accounts.upsertAccount(accounts.findById(card)!!.copy(id = 0L, name = "建行测试卡",
            accountKey = "test-ccb", bankName = BankApp.CCB.label))
        TimedBankDebit(BankApp.ICBC.label, at, "1234", "支付宝快捷支付12.00元", true).send(db, capture)
        val alipay = dao.findBetween(at, at + 59_999L).single()
        assertEquals(PayChannel.ALIPAY.name, alipay.paymentChannel)
        sync(sample)
        assertEquals(1, WeChatCmbMatcher.confirmDetail(db, sample, proof(sample)))
        sync(sample)
        assertEquals(alipay, dao.findById(alipay.id))
        assertEquals(card, dao.findByWechatBill(sample.dedupHash)!!.accountId)
        assertEquals(2, dao.count())
        assertEquals(7600L, balance(card))
        assertEquals(10_000L, balance(other))
        assertEquals(10_000L, balance(wallet))
    }

    @Test fun onlyDeletedPaymentIsRecheckedAlongsideARefundAndAConfirmedPayment() = runBlocking {
        val refunded = bind()
        val refund = WeChatBillRow(sample.title, PaymentKind.REFUND, 1200L, at + 180_000L)
        sync(refund)
        val credit = dao.findRefundsOf(refunded).single()
        assertEquals(card, credit.accountId)
        val valid = WeChatBillRow("松果超市", PaymentKind.PAYMENT, 1200L, at + 600_000L)
        val confirmed = bind(valid)
        dao.updateReviewStatus(confirmed, ReviewStatus.USER_CONFIRMED)
        val existing = listOf(refunded, credit.id, confirmed).map { requireNotNull(dao.findById(it)) }
        val missing = WeChatBillRow("南街茶馆", PaymentKind.PAYMENT, 1200L, at + 1_200_000L)
        delete(bind(missing))
        assertEquals(8800L, balance(card))
        val page = listOf(missing, valid, refund, sample)
        sync(*page.toTypedArray())
        assertEquals(listOf(missing), WeChatCmbMatcher.pendingRows(db, page))
        assertEquals(1, WeChatCmbMatcher.confirmDetail(db, missing, proof(missing)))
        repeat(2) { sync(*page.toTypedArray()) }
        assertEquals(existing, existing.map { dao.findById(it.id) })
        assertEquals(4, dao.count())
        assertTrue(WeChatCmbMatcher.pendingRows(db, page).isEmpty())
        assertEquals(7600L, balance(card))
        assertEquals(10_000L, balance(wallet))
    }

    @Test fun unboundWechatDebitOneSecondAcrossMinuteBoundaryNeedsReviewWithoutAutoMerge() = runBlocking {
        delete(bind(second = 59))
        val post = at + 60_100L
        val result = capture.receive(db, BankApp.ICBC, "next-minute", post) {
            NotificationPayload(BankApp.ICBC.packageName, "动账通知",
                "您账户1234于12月27日11:11:00在财付通快捷支付12.00元", postTime = post)
        }
        assertEquals(BankNotificationLedger.Outcome.INSERTED, result.single())
        val next = dao.findBetween(at, at + 120_000L).single()
        val detail = proof(sample, second = 59)
        assertEquals(1000L, next.occurredAt - detail.paidAt)
        assertEquals(card, next.accountId)
        assertEquals(PayChannel.WECHAT.name, next.paymentChannel)
        assertNull(next.wechatBillKey)
        repeat(2) {
            sync(sample)
            assertEquals(0, WeChatCmbMatcher.confirmDetail(db, sample, detail))
            assertEquals(next, dao.findById(next.id))
            assertNull(dao.findByWechatBill(sample.dedupHash))
            assertEquals(token(sample), dao.unresolvedIncludingAutomatic().single().dedupHash)
            assertEquals(1, dao.count())
            assertEquals(8800L, balance(card))
            assertEquals(10_000L, balance(wallet))
        }
    }
}
