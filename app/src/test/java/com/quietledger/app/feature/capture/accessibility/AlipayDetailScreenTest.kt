package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.engine.payment.AlipayFunding
import com.quietledger.app.core.engine.payment.AlipayPayment
import com.quietledger.app.feature.capture.accessibility.AlipayDetailScreen.Node
import org.junit.Assert.*
import org.junit.Test

class AlipayDetailScreenTest {
    private val now = AlipayPayment.parseTime("2026-12-27 13:10:15")!!
    private val row = AlipayBillPageParser.parse(listOf("2026年12月", "青竹小铺，-30.00元，，购物，，12-20 10:31"), now).rows.single()
    private fun n(value: String, top: Int, left: Int = 50, id: String = "", desc: String = "", wide: Boolean = false) =
        Node(id, value, desc, left, top, if (wide) 950 else left + 170, top + 30, true, wide)
    private val fields = listOf(
        n("賬單詳情", 71, id = "textView_title"), n("青竹小铺", 150), n("-30.00", 231), n("交易成功", 272),
        n("付款方式", 371), n("招商銀行儲蓄卡（4601）", 371, 560),
        n("支付時間", 440), n("2026-12-20 10:32:03", 440, 415),
        n("收款方全稱", 491), n("星河餐厅", 490, 420), n("更多", 546, wide = true),
        n("商家訂單號", 605), n("4".repeat(28), 605, 310),
        n("賬單管理", 800), n("更多", 74, 790, wide = true),
    )
    private val number = listOf(n("訂單號", 661), n("53".repeat(14), 661, 361))

    @Test fun correctOrderAndActualPaymentMinuteComeFromVerifiedDetail() {
        val collapsed = AlipayDetailScreen(fields)
        assertTrue(collapsed.belongsTo(row))
        assertEquals(546, collapsed.more!!.top)
        assertNull("商家订单号不能当作支付宝订单号", collapsed.payment(row))
        val payment = AlipayDetailScreen(fields + number).payment(row)!!
        assertEquals(AlipayFunding(AlipayFunding.Kind.BANK, "招商银行", "4601"), payment.funding)
        assertEquals(row.occurredAt + 63_000, payment.paidAt)
        assertEquals("星河餐厅", payment.payee)
        assertEquals("青竹小铺", payment.title)
        assertFalse(payment.orderHash.contains("53".repeat(4)))
        assertTrue(row.copy(payment = payment).billKey.startsWith("ali-bill:out:order:"))
        assertEquals(row.listKey, row.copy(payment = payment).listKey)
    }

    @Test fun unverifiedFramesNeverProvidePaymentEvidence() {
        val good = AlipayDetailScreen(fields + number)
        assertNull(good.payment(row.copy(isCredit = true)))
        assertNull(good.payment(row.copy(occurredAt = row.occurredAt - 60_000)))
        assertNull(good.payment(row.copy(amountCents = 100)))
        for (bad in listOf("退款成功", "請輸入支付密碼", "安全验证", "交易关闭")) {
            assertNull(AlipayDetailScreen(fields + number + n(bad, 230)).payment(row))
        }
        assertNull(AlipayDetailScreen(fields + number[0] + n("1234****4567", 661, 361)).payment(row))
        assertNull(AlipayDetailScreen(fields.drop(1) + number).payment(row))
        assertNull(AlipayPayment.parseTime("2026-02-30 10:32:03"))
        assertEquals(AlipayFunding.Kind.MIXED, AlipayFunding.detect("餘額+招商銀行(4601)").kind)
    }

    @Test fun paymentMethodUsesVisibleSameRowOnlyAndConflictingMethodsStayUncertain() {
        val base = fields.filterNot { it.top == 371 } + number + n("付款方式：", 371)
        val split = listOf(n("廣發銀行", 371, 250), n("儲蓄卡", 371, 475), n("尾號：5623", 372, 670))
        val hidden = n("招商银行(4601)", 371, 225).copy(visible = false)
        val view = AlipayDetailScreen(base + split.reversed() + hidden + n("交通银行(9876)", 747, 625))
        assertEquals(AlipayFunding(AlipayFunding.Kind.BANK, "广发银行", "5623"), view.payment(row)!!.funding)
        assertEquals("", AlipayDetailScreen(base + split.take(2)).payment(row)!!.funding.last4)
        val conflict = base + split + n("扣款方式", 732) + n("余额", 732, 420)
        assertEquals(AlipayFunding.Kind.MIXED, AlipayDetailScreen(conflict).payment(row)!!.funding.kind)
        assertEquals(AlipayFunding.Kind.MIXED, AlipayFunding.detect("中国银行 + 交通银行(1234)").kind)
        assertEquals(AlipayFunding.Kind.MIXED, AlipayFunding.detect("招商银行(1234) (5678)").kind)
        assertNull(AlipayDetailScreen(base + split + n("订单号", 712) + n("7".repeat(28), 712, 358)).payment(row))
        assertNull(AlipayDetailScreen(base + split + n("已部分退款", 620)).payment(row))
    }
    @Test fun recheckAcrossNonPaymentRowsAndClippedEdges() {
        fun list(day: String, top: Int, paid: Boolean) = AlipayDetailScreen(listOf(
            n("全部", 120), n("青竹小铺", top, id = "billName"),
            n("-30.00", top, 760, "billAmount", if (paid) "支出30.00元" else ""),
            n(day, top + 35, id = "timeInfo1"), n("10:31", top + 35, 230, "timeInfo2")))
        val gap = list("12-18", 360, false)
        assertNull(gap.purchase(row, now))
        assertEquals(true, gap.towardNewer(row, now))
        assertEquals(false, list("12-23", 300, false).towardNewer(row, now))
        val past = list("12-20", 965, true)
        assertNull(past.purchase(row, now))
        assertEquals(false, past.towardNewer(row, now))
        assertEquals(734, list("12-20", 734, true).purchase(row, now)?.top)
        assertNull(list("12-21", 734, true).purchase(row, now))
    }

    @Test fun onlyExactExpenseCanBeOpenedWithCorrectOccurrence() {
        fun item(y: Int) = listOf(n("青竹小铺", y, id = "billName"),
            n("-30.00", y, 760, "billAmount", "支出30.00元"),
            n("12-20", y + 35, id = "timeInfo1"), n("10:31", y + 35, 230, "timeInfo2"))
        val screen = AlipayDetailScreen(listOf(n("全部", 120)) + item(242) + item(382))
        assertEquals(242, screen.purchase(row, now)?.top)
        assertEquals(382, screen.purchase(row.copy(dedupHash = row.dedupHash + "#1"), now)?.top)
        assertNull(screen.purchase(row.copy(isCredit = true), now))
        assertNull(screen.purchase(row.copy(dedupHash = "different"), now))
        val clipped = AlipayDetailScreen(listOf(n("全部", 120)) + item(82))
        assertNull(clipped.purchase(row, now))
        assertEquals(true, clipped.towardNewer(row, now))
        assertEquals(true, screen.towardNewer(row.copy(occurredAt = row.occurredAt + 60_000), now))
        assertEquals(false, screen.towardNewer(row.copy(occurredAt = row.occurredAt - 60_000), now))
        assertNull(screen.towardNewer(row.copy(isCredit = true), now))
    }
}
