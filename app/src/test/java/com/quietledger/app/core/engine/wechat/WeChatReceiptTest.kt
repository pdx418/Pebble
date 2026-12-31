package com.quietledger.app.core.engine.wechat

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.accessibility.AccessibilityNodes
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator as WeChat
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityHandler
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WeChatReceiptTest {
    private val receivedAt = LocalDateTime.of(2026, 4, 17, 14, 8, 24)
        .atZone(LedgerZone.current).toInstant().toEpochMilli()
    private val openedAt = receivedAt + 17 * 60_000L + 891L
    private val tabs = listOf("微信", "通訊錄", "發現", "我")
    private val preview = "[轉帳] 已收款"
    private val bill = WeChatBillRow("转账-来自小朵", PaymentKind.TRANSFER_IN, 1_625L, receivedAt - 24_000L)
    private val detail = listOf(
        "你已收款，資金已存入餘額，￥16.25", "你已收款，資金已存入餘額", "¥16.25", "餘額",
        "轉帳時間", "2026年4月17日 13:51:39",
        "收款時間", "2026年4月17日 14:08:24", "賬單詳情",
    )
    private lateinit var db: AppDatabase

    @Before fun setup() = runBlocking {
        WeChat.clearPendingCheckout()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        db.accountDao().updateBalance(wallet().id, 10_000L, receivedAt - 60_000L)
        Unit
    }

    @After fun cleanup() {
        WeChat.clearPendingCheckout()
        db.close()
    }

    private suspend fun wallet() = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!

    @Test fun passiveServiceIgnoresOffscreenAmountThenReadsTheRealDetailOnce() = runBlocking {
        val controller = Robolectric.buildService(SelectToSpeakService::class.java).create()
        val service = controller.get()
        try {
            fun visit(labels: List<String>, at: Long, hidden: String? = null) {
                val root = AccessibilityNodeInfo().apply { packageName = "com.tencent.mm" }
                labels.forEach { line ->
                    shadowOf(root).addChild(AccessibilityNodeInfo().apply { text = line; isVisibleToUser = true })
                }
                hidden?.let {
                    shadowOf(root).addChild(AccessibilityNodeInfo().apply {
                        contentDescription = it
                        isVisibleToUser = false
                    })
                }
                val nodes = AccessibilityNodes.collectLabelsWithWindowFallback(service, root, 40, 2500, "com.tencent.mm")
                if (hidden != null) assertTrue(hidden in nodes)
                val done = CountDownLatch(1)
                service.handleWeChatTexts(db, root, nodes, isScrolled = false, now = at) { done.countDown() }
                assertTrue(done.await(5, TimeUnit.SECONDS))
            }
            visit(tabs + preview, openedAt, "其他金额 ￥7.31")
            assertEquals(0, db.transactionDao().count())
            visit(detail, openedAt + 500L)
            visit(tabs + preview, openedAt + 2_000L, "余额 ￥7.31")
            visit(detail, openedAt + 180_000L)
            val tx = db.transactionDao().findBetween(0, openedAt + 180_000L).single()
            assertEquals(receivedAt, tx.occurredAt)
            assertEquals(1_625L, tx.amountCents)
            assertEquals(11_625L, wallet().balanceCents)
        } finally {
            controller.destroy()
        }
    }

    @Test fun homeAndPartialTransferPreviewsNeverCreditTheWallet() = runBlocking {
        val handler = WeChatAccessibilityHandler()
        val pages = listOf(
            tabs + listOf("其他金额 ￥7.31", preview),
            listOf("微信(2)", "通讯录", "发现", "我", "转账人：小朵", "已收款", "7.31元"),
            listOf("[转账] 已收款", "其他金额", "￥7.31"),
            listOf("【微信轉賬】已收款", "7.31元"),
            listOf("轉帳", "已收款", "¥7.31"),
            tabs + detail,
            tabs + listOf(preview, "已存入零錢", "￥7.31"),
        )
        pages.forEachIndexed { i, labels ->
            handler.onWindowStateChanged()
            assertEquals("页面 $i", 0, handler.handlePassiveScreen(db, labels, openedAt + i * 90_000L))
        }
        assertEquals(0, db.transactionDao().count())
        assertEquals(0, db.rawCaptureEventDao().count())
        assertEquals(10_000L, wallet().balanceCents)
    }

    @Test fun traditionalDetailUsesReceiptTimeEvenAfterReopeningAndBillEnrichment() = runBlocking {
        val handler = WeChatAccessibilityHandler()
        assertEquals(1, handler.handlePassiveScreen(db, detail, openedAt))
        val original = db.transactionDao().findBetween(0, openedAt).single()
        assertEquals(TxType.INCOME, original.type)
        assertEquals(1_625L, original.amountCents)
        assertEquals(receivedAt, original.occurredAt)
        handler.onWindowStateChanged()
        assertEquals(0, handler.handlePassiveScreen(db, detail, openedAt + 200_000L))
        val match = WeChat.handleBillRows(db, listOf(bill), openedAt + 300_000L).single()
        assertEquals(original.id, match.txId)
        assertFalse(match.created)
        assertFalse(WeChat.handlePage(db, detail, openedAt + 400_000L).created)
        assertEquals(1, db.transactionDao().count())
        assertEquals(11_625L, wallet().balanceCents)
    }

    @Test fun billFirstKeepsTheKnownNameAndCreditsOnlyOnce() = runBlocking {
        val first = WeChat.handleBillRows(db, listOf(bill), openedAt).single()
        assertTrue(first.created)
        val detailResult = WeChat.handlePage(db, detail, openedAt + 180_000L)
        assertFalse(detailResult.created)
        assertEquals(first.txId, detailResult.txId)
        assertEquals(bill.title, db.transactionDao().findById(first.txId)!!.merchantRaw)
        assertEquals(1, db.transactionDao().count())
        assertEquals(11_625L, wallet().balanceCents)
    }

    @Test fun enrichedLegacyReceiptWithinTheSameSecondSurvivesReopening() = runBlocking {
        val first = WeChat.handlePage(db, listOf("已收款", "¥16.25", "转账人：小朵"), receivedAt + 688)
        assertTrue(first.created)
        assertEquals(first.txId, WeChat.handleBillRows(db, listOf(bill), openedAt).single().txId)
        val before = db.transactionDao().findById(first.txId)!!
        assertEquals(bill.title, before.merchantRaw)
        val again = WeChat.handlePage(db, detail, openedAt + 120_000L)
        assertFalse(again.created)
        assertEquals(first.txId, again.txId)
        assertEquals(before, db.transactionDao().findById(first.txId))
        assertEquals(1, db.transactionDao().count())
        assertEquals(11_625L, wallet().balanceCents)
    }

    @Test fun labelledTimeWinsOverEarlierTransferOrOtherTimestamps() {
        val forms = listOf(
            listOf("转账时间：2026-04-17 13:51:39", "收款时间：2026-04-17 14:08:24"),
            listOf("转账时间", "2026/04/17 13:51:39", "收款时间", "2026/4/17 14:08:24"),
            listOf("转账时间 2026年4月16日 13:51:39 收款时间 2026年4月17日 14:08:24"),
            listOf("轉賬時間", "2026年4月17日 13:51:39", "收款時間", "收款時間，2026年4月17日 14:08:24"),
            listOf("收款時間", "2026 年 4 月 17 日", "14：08：24", "轉帳時間 2026年4月17日 13:51:39"),
        )
        for (fields in forms) {
            val labels = listOf("你已收款，资金已存入余额", "¥16.25") + fields
            val event = WeChatPageParser.parse(labels, openedAt)!!
            assertEquals(PaymentKind.TRANSFER_IN, event.kind)
            assertEquals(receivedAt, event.occurredAt)
            assertEquals(receivedAt, WeChatPageParser.occurredAtOf(labels, openedAt))
        }
    }

    @Test fun incompleteConflictingOrStaleDetailsNeverUseViewingTime() = runBlocking {
        val start = listOf("你已收款，资金已存入余额", "¥16.25", "转账时间 2026-04-17 13:51:39")
        val broken = listOf(
            start.take(2), start, start + "收款时间",
            start + "收款时间 待确认",
            start + "收款时间 2026年4月31日 14:08:24",
            start + "收款时间 2026年4月17日 14:08:79",
            start + "收款时间 2026年4月15日 14:08:24",
            start + "收款时间 2026年4月18日 14:08:24",
            detail + "收款时间 2026年4月17日 14:20:09",
            listOf("￥7.31") + detail,
            listOf("對方已收款", "¥16.25") + detail.drop(4),
        )
        broken.forEachIndexed { i, lines ->
            assertNull("页面 $i", WeChatPageParser.parse(lines, openedAt))
            assertFalse(WeChat.handlePage(db, lines, openedAt).created)
        }
        assertEquals(0, db.transactionDao().count())
        assertEquals(10_000L, wallet().balanceCents)
    }

    @Test fun differentReceiptSecondsAtTheSameAmountAreSeparate() = runBlocking {
        val second = detail.map { it.replace("14:08:24", "14:08:39") }
        assertTrue(WeChat.handlePage(db, detail, openedAt).created)
        assertTrue(WeChat.handlePage(db, second, openedAt + 2_000L).created)
        assertFalse(WeChat.handlePage(db, detail, openedAt + 150_000L).created)
        assertFalse(WeChat.handlePage(db, second, openedAt + 180_000L).created)
        assertEquals(listOf(receivedAt, receivedAt + 15_000L),
            db.transactionDao().findBetween(0, openedAt).map { it.occurredAt }.sorted())
        assertEquals(13_250L, wallet().balanceCents)
    }

    @Test fun homePreviewCannotConsumeAnOutgoingCheckout() = runBlocking {
        val checkout = listOf("向小朵轉賬", "￥16.25", "Weixin Pay")
        val success = listOf("付款成功", "待 小朵 確認收款", "¥16.25", "完成")
        assertFalse(WeChat.handlePage(db, checkout, openedAt).created)
        assertFalse(WeChat.handlePage(db, tabs + preview + "￥16.25", openedAt + 400L).created)
        assertNotNull(WeChat.currentPendingCheckout(openedAt + 600L))
        assertTrue(WeChat.handlePage(db, success, openedAt + 900L).created)
        val row = db.transactionDao().findBetween(0, openedAt + 1_000L).single()
        assertEquals(TxType.EXPENSE, row.type)
        assertEquals(8_375L, wallet().balanceCents)
    }

    @Test fun directOutgoingAndIncomingAtTheSameAmountStayIndependent() = runBlocking {
        val outgoing = listOf("向小朵转账", "￥16.25", "Weixin Pay")
        assertFalse(WeChat.handlePage(db, outgoing, receivedAt - 2_000L).created)
        assertTrue(WeChat.handleToast(db, listOf("转账成功"), receivedAt - 1_000L).created)
        assertTrue(WeChat.handlePage(db, detail, openedAt).created)
        assertFalse(WeChat.handlePage(db, detail, openedAt + 300_000L).created)
        assertEquals(setOf(TxType.INCOME, TxType.EXPENSE),
            db.transactionDao().findBetween(0, openedAt).map { it.type }.toSet())
        assertEquals(2, db.transactionDao().count())
        assertEquals(10_000L, wallet().balanceCents)
    }

    @Test fun yearBoundaryAndSimplifiedChangeBalanceStillUseTheReceipt() {
        val now = LocalDateTime.of(2027, 1, 1, 0, 1, 12)
            .atZone(LedgerZone.current).toInstant().toEpochMilli()
        val labels = listOf("你已收款，资金已存入零钱", "￥16.25", "转账时间", "12月31日 23:41:00",
            "收款时间", "12月31日 23:59:12", "账单详情")
        val tx = WeChatPageParser.parse(labels, now)!!
        assertEquals(PaymentKind.TRANSFER_IN, tx.kind)
        assertEquals(now - 120_000L, tx.occurredAt)
        val withoutTransferTime = WeChatPageParser.parse(labels.take(2) + labels.drop(4), now)!!
        assertEquals(tx, withoutTransferTime)
        assertNull(WeChatPageParser.parse(labels, now + 86_400_000L))
    }
}
