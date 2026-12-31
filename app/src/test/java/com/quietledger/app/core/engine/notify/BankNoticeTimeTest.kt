package com.quietledger.app.core.engine.notify

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 全部为虚构通知。 */
class BankNoticeTimeTest {
    private fun at(stamp: String) = LocalDateTime.parse(stamp).atZone(LedgerZone.current).toInstant().toEpochMilli()
    private val minute = at("2026-12-31T19:04:00")
    private val late = at("2026-12-31T19:11:52")
    private val sample = "您账户1234于12月31日19:04在财付通快捷支付1.00元"
    private fun cmb(body: String, post: Long = late, title: String = "动账通知") =
        NotificationPayload(PackageWhitelist.CMB, title, body, postTime = post)
    private fun debit(body: String, post: Long = late, title: String = "动账通知") =
        CmbParser.parse(cmb(body, post, title)).single()
    private fun generic(body: String, bank: BankApp = BankApp.CCB, post: Long = late) =
        NotificationRouter.routeAll(NotificationPayload(bank.packageName, bank.label, body, postTime = post))
            .single() as BankMovement

    @Test fun cmbRepostIgnoresHeadingAndKeepsChannelSeparateFromMerchant() {
        val first = debit(sample, minute + 5_123)
        val later = debit("【银行卡通知】 您账户1234 于12月31日19:04在财付通快捷支付1.00元", title = "招商银行")
        assertEquals(minute + 5_123, first.occurredAt)
        assertEquals(minute, later.occurredAt)
        val time = requireNotNull(later.noticeTime)
        assertEquals(late, time.postedAt)
        assertFalse(time.hasSeconds)
        assertEquals(DedupHash.sha256Hex(sample), time.bodyHash)
        assertEquals(first.noticeTime!!.bodyHash, time.bodyHash)
        assertEquals(Channel.TENPAY, first.channel)
        assertEquals("", first.merchantRaw)
        val ali = debit("【银行卡通知】您账户1234于12月31日19:48在支付宝快捷支付1.00元", at("2026-12-31T19:50:00"))
        assertEquals(Channel.ALIPAY, ali.channel)
        assertEquals("", ali.merchantRaw)
        assertEquals(at("2026-12-31T19:48:00"), ali.occurredAt)
        assertEquals(Channel.UNKNOWN, debit("您账户1234在【微信书店】消费1.00元").channel)
    }

    @Test fun everyGenericBankReadsDebitCreditRefundAndBareChannel() {
        assertEquals(13, BankApp.entries.size)
        for (bank in BankApp.entries) {
            for ((name, channel) in mapOf("财付通" to PayChannel.WECHAT, "支付宝" to PayChannel.ALIPAY)) {
                val debit = generic(sample.replace("财付通", name), bank)
                assertEquals(bank, debit.bank)
                assertEquals(minute, debit.occurredAt)
                assertEquals(channel, debit.channel)
                assertEquals("", debit.merchantRaw)
                assertEquals("1234", debit.cardLast4)
                assertEquals(100L, debit.amountCents)
                assertEquals(BankMovement.Kind.DEBIT, debit.kind)
            }
            val credit = generic("尾号1234于2026/12/31 19:04:24转入人民币12.00元", bank)
            assertEquals(BankMovement.Kind.CREDIT, credit.kind)
            assertTrue(credit.noticeTime!!.hasSeconds)
            assertEquals(minute + 24_000, credit.occurredAt)
            val refund = generic("尾號1234於2026年12月31日19時04分退款12.00元", bank)
            assertEquals(BankMovement.Kind.REFUND, refund.kind)
            assertEquals(minute, refund.occurredAt)
        }
        assertEquals(minute, CmbParser.parseCredits(cmb("您帳戶1234於12月31日19時04分入帳人民幣1.00元")).single().occurredAt)
        assertEquals(minute, CmbParser.parseRefunds(cmb("您账户1234于12月31日19:04在网银在线退款1.00元")).single().occurredAt)
    }

    @Test fun datesUseLedgerZoneAndOnlyTrustRecentPastTransactions() {
        for (time in listOf("2026-12-31 19:04", "12.31 19：04", "12/31 19:04", "12月31日 19时04分")) {
            assertEquals(time, minute, debit(sample.replace("12月31日19:04", time)).occurredAt)
        }
        val jan = at("2027-01-01T00:01:22")
        assertEquals(minute, debit(sample, jan).occurredAt)
        assertEquals(at("2026-12-31T23:59:00"), debit("您账户1234于23:59消费1元", jan).occurredAt)
        assertEquals(at("2028-02-29T23:59:00"), debit("您账户1234于2月29日23:59消费1元", at("2028-03-01T01:00:00")).occurredAt)
        val old = LedgerZone.current
        try {
            LedgerZone.setForTest(ZoneId.of("UTC"))
            assertEquals(at("2026-12-31T19:04:00"), debit(sample, at("2026-12-31T19:05:00")).occurredAt)
        } finally {
            LedgerZone.setForTest(old)
        }
    }

    @Test fun trailingLabelsAndExplicitSecondsRemainPrecise() {
        val base = "您账户1234支出1元，余额人民币853.00元，交易时间："
        for ((stamp, expected) in listOf("12月31日19:04" to minute, "19:04:24" to minute + 24_000)) {
            assertEquals(expected, generic(base + stamp).occurredAt)
            assertEquals(expected, debit(base + stamp).occurredAt)
            assertEquals(100L, debit(base + stamp).amountCents)
        }
        val precise = debit(sample.replace("19:04", "19:04:00"), minute + 5_999)
        assertEquals(minute, precise.occurredAt)
        assertTrue(precise.noticeTime!!.hasSeconds)
    }

    @Test fun invalidAmbiguousScheduledOrUnrelatedTimesDoNotMoveATransaction() {
        for (time in listOf("12月31日19:12", "12月31日19:11:53", "12月29日19:04", "2月29日19:04",
            "12月32日19:04", "12月31日25:00", "12月31日19:60", "12月31日19:04:60", "18:30",
            "12月31日18:00至12月31日19:04", "12月31日", "2026-12-30 19:04:8")) {
            val event = debit(sample.replace("12月31日19:04", time))
            assertNull(time, event.noticeTime)
            assertEquals(time, late, event.occurredAt)
        }
        for (label in listOf("商户营业时间", "活动截止时间", "还款截止时间", "提醒时间", "原交易时间")) {
            val event = debit("您账户1234消费1元，$label：12月31日19:04")
            assertNull(label, event.noticeTime)
            assertEquals(late, event.occurredAt)
        }
        assertNull(debit("您账户1234消费1元", title = "交易时间：12月31日19:04").noticeTime)
        val headingOnly = NotificationPayload(BankApp.CCB.packageName, "尾号1234于12月31日19:04消费1元", postTime = late)
        assertEquals(late, (NotificationRouter.route(headingOnly) as BankMovement).occurredAt)
        assertTrue(CmbParser.parseCredits(cmb("您账户1234预计于12月31日19:04入账1元")).isEmpty())
    }

    @Test fun foldedRowsRetainMultiplicityAndNeverBorrowTime() {
        val rows = listOf(sample, sample, sample.replace("19:04", "19:05"), "您账户1234消费1元")
        for (pkg in listOf(PackageWhitelist.CMB, BankApp.ICBC.packageName)) {
            for (payload in listOf(NotificationPayload(pkg, textLines = rows, postTime = late),
                NotificationPayload(pkg, text = rows.joinToString("\n"), postTime = late))) {
                val times = NotificationRouter.routeAll(payload).map {
                    when (it) {
                        is NotifyEvent.CmbDebit -> it.noticeTime
                        is BankMovement -> it.noticeTime
                        else -> error("意外事件")
                    }
                }
                assertEquals(listOf(minute, minute, minute + 60_000, null), times.map { it?.occurredAt })
                assertEquals(listOf(0, 1, 0), times.filterNotNull().map { it.occurrence })
                assertEquals(listOf(2, 2, 1), times.filterNotNull().map { it.multiplicity })
                assertTrue(times.filterNotNull().all { it.folded })
            }
        }
    }

    @Test fun balanceAndOrderAreDistinctEvidenceWithoutPlaintextIdentifiers() {
        val first = debit("$sample，余额12元，订单号：TEST-3456").noticeTime!!
        val second = debit("$sample，余额11元，订单号：TEST-3456").noticeTime!!
        val other = debit("$sample，余额11元，流水号：TEST-3457").noticeTime!!
        assertNotEquals(first.bodyHash, second.bodyHash)
        assertNotEquals(second.bodyHash, other.bodyHash)
        assertEquals(DedupHash.sha256Hex("TEST-3456"), first.orderHash)
        assertEquals(first.orderHash, second.orderHash)
        assertEquals(first.orderHash, generic("$sample，交易單號：TEST-3456").noticeTime!!.orderHash)
        assertEquals(first.orderHash, debit("$sample，交易流水号：TEST-3456").noticeTime!!.orderHash)
        assertNotEquals(second.orderHash, other.orderHash)
        assertFalse(first.toString().contains("TEST-3456"))
        assertNull(debit("$sample，订单号：1234****5678").noticeTime!!.orderHash)
        assertNull(debit("$sample，订单号：TEST-123.456").noticeTime!!.orderHash)
        val merchant = "$sample，商户：青竹书店 订单号：TEST-3456"
        assertEquals("青竹书店", generic(merchant).merchantRaw)
        assertEquals("青竹书店", debit(merchant).merchantRaw)
    }

    @Test fun balanceLabelsDoNotTruncateMerchantsOrReplaceTransactionAmount() {
        val recharge = "您账户1234于12月31日19:04在【支付宝-余额充值】发生快捷支付扣款，人民币1.00元，账户余额人民币89.00元"
        assertEquals("支付宝-余额充值", debit(recharge).merchantRaw)
        assertEquals(Channel.ALIPAY, debit(recharge).channel)
        assertEquals("余额充值", generic(recharge).merchantRaw)
        val bookshop = "您账户1234于12月31日19:04在【余额宝书店】消费1.00元，余额人民币89.00元"
        assertEquals("余额宝书店", debit(bookshop).merchantRaw)
        assertEquals("余额宝书店", generic(bookshop).merchantRaw)
        for (body in listOf(recharge, bookshop, "$sample，余额人民币21.53元")) {
            assertEquals(100L, debit(body).amountCents)
            assertEquals(100L, generic(body).amountCents)
        }
    }

    @Test fun rejectFailuresAndCodesButKeepCompletedDebitsWithOrdinarySafetyAdvice() {
        for (body in listOf(
            "您帳戶1234於12月31日19:04消費1.00元失敗",
            "${sample}失败，未扣款",
            "您账户1234于12月31日19:04消费1.00元，验证码123456，请勿泄露",
            "您账户1234于12月31日19:04消费1.00元，尚未完成",
            "您账户1234将于12月31日19:04扣款1.00元",
            "您账户1234于12月31日19:04退款1.00元，处理中",
        )) assertTrue(body, NotificationRouter.routeAll(cmb(body)).isEmpty())
        assertTrue(NotificationRouter.routeAll(cmb(sample, title = "交易验证码")).isEmpty())
        assertEquals(minute, debit("$sample，非本人操作请立即联系银行，请勿向他人泄露验证码。").occurredAt)
        assertFalse(debit("您账户1234消费1元，信用卡还款截止时间：12月31日19:04").isRepayment)
    }

    @Test fun onlyAStandaloneSafetyFooterIsAllowedAcrossAllIssuers() {
        for (pkg in BankApp.entries.map { it.packageName } + PackageWhitelist.CMB) {
            fun route(body: String, title: String = "动账通知") =
                NotificationRouter.routeAll(NotificationPayload(pkg, title, body, postTime = late))
            val footer = "，请勿泄露验证码。"
            for (suffix in listOf(footer, "，請勿向他人洩露驗證碼！")) {
                when (val event = route(sample + suffix).single()) {
                    is NotifyEvent.CmbDebit -> {
                        assertEquals(pkg, minute, event.occurredAt)
                        assertEquals(Channel.TENPAY, event.channel)
                        assertEquals(100L, event.amountCents)
                    }
                    is BankMovement -> {
                        assertEquals(pkg, minute, event.occurredAt)
                        assertEquals(PayChannel.WECHAT, event.channel)
                        assertEquals(BankMovement.Kind.DEBIT, event.kind)
                        assertEquals(100L, event.amountCents)
                    }
                    else -> error("安全尾注不能改变动账方向")
                }
            }
            for (risk in listOf("验证码123456", "交易驗證碼：345678", "动态码123456", "支付验证",
                "密码验证", "登录", "未付款", "未扣款", "点击领取优惠券", "支付失败")) {
                assertTrue("$pkg $risk", route("$sample，$risk$footer").isEmpty())
                assertTrue("$pkg 标题 $risk", route(sample + footer, risk).isEmpty())
            }
            for (suffix in listOf("，请勿泄露验证码：123456", "，请勿泄露验证码。动态口令：456789",
                "，请勿泄露验证码 987654", "，请勿泄露验证码，验证码已发送")) {
                assertTrue("$pkg $suffix", route(sample + suffix).isEmpty())
            }
        }
    }

    @Test fun promotionsAndIncompletePaymentsNeverProduceBankEvents() {
        for (pkg in BankApp.entries.map { it.packageName } + PackageWhitelist.CMB) {
            for (body in listOf(
                "您帳戶1234於12月31日19:04前消費1元可獲積分",
                "您账户1234在12月31日19:04以前支付1元",
                "您账户1234于12月31日19:04消费1元，未扣款",
                "您帳戶1234於12月31日19:04消費1元失敗",
                "您账户1234于12月31日19:04消费1元，123456是您的交易验证码",
            )) {
                assertTrue("$pkg $body", NotificationRouter.routeAll(NotificationPayload(pkg, text = body, postTime = late)).isEmpty())
            }
            val promotion = NotificationPayload(pkg, "限時優惠", sample, postTime = late)
            assertTrue(pkg, NotificationRouter.routeAll(promotion).isEmpty())
        }
    }

    @Test fun bankMemosKeepTheirFundingChannelAndMerchant() {
        val body = "您账户1234于12月31日19:04通过财付通快捷支付1.00元，交易备注：财付通-微信支付-青竹书店"
        assertEquals(Channel.WECHAT, debit(body).channel)
        assertEquals(PayChannel.WECHAT, generic(body).channel)
        assertEquals("青竹书店", generic(body).merchantRaw)
        val bare = body.removeSuffix("-青竹书店")
        assertEquals(Channel.WECHAT, debit(bare).channel)
        assertEquals("", debit(bare).merchantRaw)
        assertEquals("", generic(bare).merchantRaw)
        val shop = generic("您账户1234于12月31日19:04在【微信书店】消费1.00元")
        assertEquals("微信书店", shop.merchantRaw)
        assertNull(shop.channel)
        assertEquals(Channel.ALIPAY, debit("您账户1234于12月31日19:04消费1元，支付方式：支付宝").channel)
    }

    @Test fun bankSummaryCopiesNeverEraseRepeatedDetailRows() {
        for (pkg in listOf(PackageWhitelist.CMB, BankApp.CCB.packageName)) {
            val summary = NotificationNotice(pkg, "summary", "bank", text = sample, lines = listOf(sample, sample))
            val child = NotificationNotice(pkg, "child", "bank", text = sample)
            val payload = assemblePayload(summary, listOf(summary, child), late)
            assertEquals(listOf(sample, sample), payload.textLines)
            assertEquals(2, NotificationRouter.routeAll(payload).size)
        }
    }
}

/** 通过 Android 展开正文和独立明细入口验证，通知与账户均为虚构数据。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BankExpandedNoticeTest {
    private val first = "您账户1234于12月31日19:04消费1元"
    private val second = "您账户1234于12月31日19:05消费2元"
    private val third = "您账户1234于12月31日19:06消费3元"
    private val post = LocalDateTime.of(2026, 12, 31, 19, 11, 52).atZone(LedgerZone.DEFAULT).toInstant().toEpochMilli()
    private val packages = listOf(PackageWhitelist.CMB) + BankApp.entries.map { it.packageName }

    private fun amounts(pkg: String, style: Notification.Style): List<Long> {
        val notification = Notification.Builder(ApplicationProvider.getApplicationContext<Context>(), "capture")
            .setContentTitle("动账通知").setContentText("展开查看").setStyle(style).build()
        val sbn = StatusBarNotification(pkg, pkg, 21, null, 1000, 0, 0,
            notification, android.os.Process.myUserHandle(), post)
        val payload = requireNotNull(NotificationPayloadReader.readBank(sbn) { emptyList() })
        return NotificationRouter.routeAll(payload).map {
            when (it) {
                is NotifyEvent.CmbDebit -> it.amountCents
                is BankMovement -> {
                    assertEquals(BankMovement.Kind.DEBIT, it.kind)
                    it.amountCents
                }
                else -> error("意外的动账类型")
            }
        }
    }

    @Test fun separateFailureLineCannotBecomeASuccessfulDebit() {
        for (pkg in packages) {
            val text = "$first\n交易失败，未扣款\n$second"
            assertFalse(pkg, 100L in amounts(pkg, Notification.BigTextStyle().bigText(text)))
            assertEquals(pkg, listOf(300L), amounts(pkg, Notification.InboxStyle().addLine(text).addLine(third)))
        }
    }

    @Test fun leadingCodeInvalidatesTheWholeExpandedBodyButNotOtherInboxEntries() {
        for (pkg in packages) {
            val text = "交易驗證碼：345678\n$first\n$second\n请勿泄露验证码。"
            assertEquals(pkg, emptyList<Long>(), amounts(pkg, Notification.BigTextStyle().bigText(text)))
            assertEquals(pkg, listOf(300L), amounts(pkg, Notification.InboxStyle().addLine(text).addLine(third)))
        }
    }

    @Test fun standaloneSafetyFooterAndIndependentValidEntriesArePreserved() {
        for (pkg in packages) {
            val text = "$first\n$second\n請勿向他人洩露驗證碼！"
            assertEquals(pkg, listOf(100L, 200L), amounts(pkg, Notification.BigTextStyle().bigText(text)))
            val inline = "$first，交易失败\n$second\n余额10元"
            assertEquals(pkg, listOf(200L), amounts(pkg, Notification.BigTextStyle().bigText(inline)))
            val rows = Notification.InboxStyle().addLine("$first，未扣款").addLine(second).addLine(third)
            assertEquals(pkg, listOf(200L, 300L), amounts(pkg, rows))
        }
    }
}
