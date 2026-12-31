package com.quietledger.app.feature.capture

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.NotificationNotice
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotificationPayloadReader
import com.quietledger.app.core.engine.notify.NotificationRouter
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.notify.assemblePayload
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.BankNotificationLedger.Outcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BankNoticeReplayTest {
    private val minute = LocalDateTime.of(2026, 12, 31, 19, 4).atZone(LedgerZone.DEFAULT).toInstant().toEpochMilli()
    private val first = minute + 5_123
    private val late = minute + 472_000
    private val body = "您账户1234于12月31日19:04在财付通快捷支付1.00元"
    private val issuer = BankApp.ICBC
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private val dao get() = db.transactionDao()
    private var cmb = 0L
    private var other = 0L

    @Before fun prepare() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        runBlocking {
            cmb = card("招商银行")
            other = card(issuer.label)
        }
    }

    @After fun close() = db.close()

    private suspend fun card(bank: String, tail: String = "1234") = db.accountDao().upsertAccount(
        AccountEntity(name = bank, accountKey = "test-$bank-$tail", bankName = bank, cardLast4 = tail,
            type = AccountType.BANK_CARD, kind = AccountKind.ASSET, balanceCents = 10_000L))

    private suspend fun balance(id: Long) = db.accountDao().findById(id)!!.balanceCents!!
    private suspend fun rows() = dao.findBetween(0L, Long.MAX_VALUE)

    private suspend fun post(cmbApp: Boolean, at: Long, key: String, text: String = body,
        title: String = "动账通知", lines: List<String> = emptyList(), stamp: Long = at): List<Outcome> {
        val pkg = if (cmbApp) PackageWhitelist.CMB else issuer.packageName
        val payload = NotificationPayload(pkg, title, text, lines, at)
        // 每次都重建采集器，不能依赖进程内快照才能拦截重发。
        if (!cmbApp) return BankNotificationCapture().receive(db, issuer, key, stamp) { payload }
        return NotificationRouter.routeAll(payload).mapIndexed { index, event ->
            val trace = CmbNotificationGuard.Trace(LedgerCaptureBridge.persistInto(db, event), "$key/$stamp/$index")
            val result = when (event) {
                is NotifyEvent.CmbDebit -> CmbCaptureCoordinator.record(db, event, "", trace = trace)
                is NotifyEvent.CmbCredit -> CmbCaptureCoordinator.recordCredit(db, event, "", trace = trace)
                else -> error("unexpected event")
            }
            when {
                result.inserted -> Outcome.INSERTED
                result.deduplicated -> Outcome.REPLAY
                else -> Outcome.HELD
            }
        }
    }

    @Test fun delayedRedeliveryWithNewIdentityDoesNotChargeOrOpenAReview() = runBlocking {
        for (app in listOf(true, false)) {
            assertEquals(Outcome.INSERTED, post(app, first, "initial").single())
            val results = (1..4).map { index ->
                async(Dispatchers.IO) { post(app, late + index, "repost-$index", "【银行卡通知】$body", "银行").single() }
            }.awaitAll()
            assertTrue(results.toString(), results.all { it == Outcome.REPLAY })
        }
        assertEquals(listOf(first, first), rows().map { it.occurredAt })
        assertEquals(9900L, balance(cmb))
        assertEquals(9900L, balance(other))
        assertTrue(dao.unresolvedIncludingAutomatic().isEmpty())
    }

    @Test fun twoRealDeliveriesInOneMinuteStaySeparateAndAmbiguousLateCopyIsHeld() = runBlocking {
        for (app in listOf(true, false)) {
            assertEquals(Outcome.INSERTED, post(app, first, "first").single())
            assertEquals(Outcome.INSERTED, post(app, first + 25_000, "next").single())
            assertEquals(Outcome.HELD, post(app, late, "unclear").single())
        }
        assertEquals(4, dao.count())
        assertEquals(2, dao.reviews().size)
        for (review in dao.reviews()) {
            val matches = if (review.accountId == cmb) CmbNotificationGuard.matches(db, review)
                else BankNotificationLedger.matches(db, review)
            assertEquals(setOf(first, first + 25_000), matches.map { it.occurredAt }.toSet())
            assertTrue(matches.all { it.accountId == review.accountId })
        }
        assertEquals(9800L, balance(cmb))
        assertEquals(9800L, balance(other))
    }

    @Test fun identicalMinuteOnlyNoticesLessThanFiveSecondsApartKeepReviewEvidence() = runBlocking {
        for (app in listOf(true, false)) {
            post(app, first, "first")
            assertEquals(Outcome.HELD, post(app, first + 1859, "second").single())
        }
        assertEquals(2, dao.count())
        assertEquals(2, dao.reviews().size)
        assertTrue(dao.reviews().all { it.originTxId > 0 && it.occurredAt == first + 1859 })
        assertEquals(9900L, balance(cmb))
        assertEquals(9900L, balance(other))
    }

    @Test fun differentSystemKeysCanArriveInTheSameMillisecond() = runBlocking {
        for (app in listOf(true, false)) {
            post(app, first, "one")
            assertEquals(Outcome.HELD, post(app, first, "two").single())
        }
        assertEquals(2, dao.count())
        assertEquals(2, dao.reviews().size)
        assertEquals(9900L, balance(cmb))
        assertEquals(9900L, balance(other))
    }

    @Test fun existingSystemIdentitySurvivesUpgradeAndDistinctSecondsInOneKeyAreNotLost() = runBlocking {
        val plain = body.replace("于12月31日19:04", "")
        assertEquals(Outcome.INSERTED, post(false, first, "legacy", plain).single())
        assertEquals(Outcome.REPLAY, post(false, late, "legacy", stamp = first).single())
        for (second in listOf("21", "22")) {
            val text = body.replace("19:04", "19:04:$second")
            assertEquals(Outcome.INSERTED, post(false, first + 30_000, "fixed", text).single())
        }
        assertEquals(3, dao.count())
        assertEquals(9700L, balance(other))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun differentOrdersSecondsOrChannelsOverrideProximityEvenWhenDeliveryIsLate() = runBlocking {
        for (app in listOf(true, false)) {
            val receipts = listOf(
                "$body，订单号：TEST-A123456", "$body，订单号：TEST-B123456",
                body.replace("19:04", "19:04:12"), body.replace("19:04", "19:04:13"),
                body.replace("财付通", "支付宝").replace("19:04", "19:04:13"),
            )
            for ((i, text) in receipts.withIndex()) {
                assertEquals(text, Outcome.INSERTED, post(app, late + i, "item-$i", text, stamp = late).single())
            }
            assertEquals(Outcome.REPLAY, post(app, late + 2000, "changed", receipts.first()).single())
            val kind = if (app) "CMB_DEBIT" else "BANK_DEBIT"
            val audit = db.rawCaptureEventDao().recentNotifications(minute, minute + 59_999, 100L, kind)
            assertTrue(audit.isNotEmpty())
            assertTrue(audit.none { "TEST-" in it.rawTextSanitized || "财付通" in it.rawTextSanitized })
        }
        assertTrue(dao.reviews().isEmpty())
        assertEquals(10, dao.count())
        assertEquals(9500L, balance(cmb))
        assertEquals(9500L, balance(other))
    }

    @Test fun explicitSameOrderStillReplaysIfBalanceChangesOrTheSameLineIsShownTwice() = runBlocking {
        val order = "$body，订单号：TEST-SAME，余额21元"
        for (app in listOf(true, false)) {
            assertEquals(listOf(Outcome.INSERTED, Outcome.REPLAY), post(app, first, "group", lines = listOf(order, order)))
            assertEquals(Outcome.REPLAY, post(app, first + 1, "changed", order.replace("21元", "20元")).single())
        }
        assertEquals(2, dao.count())
        assertTrue(dao.reviews().isEmpty())
        assertEquals(9900L, balance(cmb))
        assertEquals(9900L, balance(other))
    }

    @Test fun aManualEntryAtDeliveryTimeCannotSupplyLegacyBankEvidence() = runBlocking {
        val manual = TransactionEntity(type = TxType.EXPENSE, amountCents = 100, effectiveAmountCents = 100,
            accountId = cmb, categoryId = "uncategorized", itemTitle = "手工账单", reviewStatus = ReviewStatus.USER_CONFIRMED,
            dedupHash = DedupHash.txHash(late, 100, ""), occurredAt = late, createdAt = late)
        val original = dao.insert(manual)
        assertEquals(Outcome.INSERTED, post(true, late, "notification").single())
        assertEquals(manual.copy(id = original), dao.findById(original))
        assertEquals(2, dao.count())
        assertEquals(9900L, balance(cmb))
    }

    @Test fun sameMinuteIdenticalFoldedRowsAreIndependentAndReplayable() = runBlocking {
        val lines = listOf(body, body, body.replace("19:04", "19:03"))
        for (app in listOf(true, false)) {
            assertEquals(List(3) { Outcome.INSERTED }, post(app, first, "group", lines = lines))
            assertEquals(List(3) { Outcome.REPLAY }, post(app, late, "new-group", lines = lines.reversed()))
        }
        assertEquals(6, dao.count())
        assertEquals(9700L, balance(cmb))
        assertEquals(9700L, balance(other))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun differentCardAndDirectionAreNeverReplayedTogether() = runBlocking {
        for (app in listOf(true, false)) {
            val second = card(if (app) "招商银行" else issuer.label, "4321")
            post(app, first, "first")
            post(app, late, "second", body.replace("1234", "4321"))
            val income = "您账户1234于12月31日19:04工资入账人民币1.00元"
            assertEquals(Outcome.INSERTED, post(app, first + 1, "income", income).single())
            assertEquals(Outcome.REPLAY, post(app, late, "income-copy", income).single())
            assertEquals(9900L, balance(second))
        }
        assertEquals(2, rows().count { it.type == TxType.INCOME })
        assertEquals(10000L, balance(cmb))
        assertEquals(10000L, balance(other))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun unmatchedRefundRepeatedMinutesLaterCreatesJustOneReviewPerCard() = runBlocking {
        val refund = "您账户1234于12月31日19:04在网银在线退款1.00元"
        suspend fun send(at: Long): AccountRefundLedger.Result {
            val payload = NotificationPayload(PackageWhitelist.CMB, "招商银行", refund, postTime = at)
            val event = NotificationRouter.routeAll(payload).single() as NotifyEvent.CmbRefund
            return CmbCaptureCoordinator.recordRefund(db, event)
        }
        assertTrue(send(first) is AccountRefundLedger.Result.Unmatched)
        assertTrue(send(late) is AccountRefundLedger.Result.Duplicate)
        assertEquals(Outcome.HELD, post(false, first, "original", refund).single())
        assertEquals(Outcome.REPLAY, post(false, late, "copy", refund).single())
        assertEquals(2, dao.reviews().size)
        assertTrue(dao.reviews().all { AccountRefundLedger.isRefundReview(it.dedupHash) && it.occurredAt == first })
        assertEquals(0, dao.count())
        assertEquals(10000L, balance(cmb))
        assertEquals(10000L, balance(other))
    }

    @Test fun androidFoldedNotificationCanGrowByAnIdenticalRowWithoutChangingWhen() = runBlocking {
        val service = Robolectric.buildService(LedgerNotificationListener::class.java)
        val previous = LedgerCaptureBridge.databaseOrNull()
        LedgerCaptureBridge.install(db)
        try {
            fun send(pkg: String, count: Int) {
                val style = Notification.InboxStyle()
                repeat(count) { style.addLine(body) }
                val note = Notification.Builder(context, "capture").setContentTitle("动账通知")
                    .setContentText(body).setStyle(style).setWhen(first).build()
                service.get().onNotificationPosted(StatusBarNotification(pkg, pkg, 123, null, 1000, 0, 0,
                    note, android.os.Process.myUserHandle(), first + count))
            }
            for ((i, pkg) in listOf(PackageWhitelist.CMB, issuer.packageName).withIndex()) {
                for (count in 1..2) {
                    send(pkg, count)
                    withTimeout(5_000L) { while (dao.count() < 2 * i + count) delay(10) }
                }
            }
            assertEquals(4, dao.count())
            assertEquals(9800L, balance(cmb))
            assertEquals(9800L, balance(other))
            assertTrue(dao.reviews().isEmpty())
        } finally {
            service.destroy()
            LedgerCaptureBridge.uninstall(db)
            previous?.let { LedgerCaptureBridge.install(it) }
        }
    }

    @Test fun androidBankReaderAndAssemblerKeepBothRowsButNotTheSummary() {
        for (pkg in listOf(PackageWhitelist.CMB, issuer.packageName)) {
            val note = Notification.Builder(context, "capture").setContentTitle("动账通知")
                .setContentText(body).setStyle(Notification.InboxStyle().addLine(body).addLine(body)).build()
            val sbn = StatusBarNotification(pkg, pkg, 122, null, 1000, 0, 0,
                note, android.os.Process.myUserHandle(), first)
            val payload = requireNotNull(NotificationPayloadReader.readBank(sbn) { emptyList() })
            val own = NotificationNotice(pkg, "key", null, "动账通知", body, listOf(body, body))
            val pure = assemblePayload(own, emptyList(), first)
            assertEquals(listOf(body, body), payload.textLines)
            assertEquals(pure.textLines, payload.textLines)
            assertEquals(2, NotificationRouter.routeAll(payload).size)
        }
    }
}
