package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.engine.payment.AlipayBillPageParser.Row
import com.quietledger.app.core.engine.payment.AlipayPayment

/** 坐标按屏幕千分比归一化。所有候选都来自本帧的支付宝节点，不按固定位置盲点。 */
internal class AlipayDetailScreen(val nodes: List<Node>) {
    data class Node(
        val id: String, val text: String, val description: String,
        val left: Int, val top: Int, val right: Int, val bottom: Int,
        val visible: Boolean, val clickable: Boolean,
    ) {
        val value get() = text.ifEmpty { description }
        val center get() = (top + bottom) / 2
    }

    val list get() = nodes.any { it.value == "全部" } && nodes.any { it.id == "billAmount" }
    val detail get() = nodes.any { it.id == "textView_title" && it.value in TITLES }
    val back get() = nodes.singleOrNull { it.id == "frameLayout_backButton" && it.value == "返回" && it.visible }
    val blocked get() = nodes.any { node -> BLOCKED.any { node.value.contains(it) } }

    /** 只解析有完整金额和日期的账单行。翻页时半截的行留给下一屏。 */
    private fun entries(now: Long): List<Pair<Node, Row>> {
        val rows = mutableListOf<Pair<Node, Row>>()
        for ((i, name) in nodes.withIndex()) {
            if (name.id != "billName") continue
            val labels = mutableListOf(name.value)
            for (j in i + 1 until nodes.size) {
                val n = nodes[j]
                if (n.id == "billName") break
                if (n.id == "billAmount" || n.id == "timeInfo1" || n.id == "timeInfo2") {
                    if (n.text.isNotEmpty()) labels += n.text
                    if (n.description.isNotEmpty() && n.description != n.text) labels += n.description
                }
            }
            val candidate = AlipayBillPageParser.parse(labels, now).rows.singleOrNull() ?: continue
            rows += name to candidate
        }
        return rows
    }

    private fun locate(row: Row, entries: List<Pair<Node, Row>>): Node? {
        val hits = entries.filter { (_, candidate) ->
            candidate.dedupHash == row.dedupHash.substringBefore('#') && !candidate.isCredit &&
                candidate.amountCents == row.amountCents && candidate.occurredAt == row.occurredAt
        }
        val seq = row.dedupHash.substringAfter('#', "0").toIntOrNull() ?: return null
        return hits.getOrNull(seq)?.first
    }

    fun purchase(row: Row, now: Long): Node? {
        if (!list || blocked || row.isCredit || row.amountCents <= 0) return null
        return locate(row, entries(now))?.takeIf { it.visible && it.top >= 170 && it.bottom <= 975 }
    }

    /** true 向较新记录找，false 向较早记录找；目标落在当前时间范围内却匹配不上时停止。 */
    fun towardNewer(row: Row, now: Long): Boolean? {
        if (!list || blocked || row.isCredit) return null
        val all = entries(now)
        val hit = locate(row, all)
        if (hit?.visible == true) return when {
            hit.top < 170 -> true
            hit.bottom > 975 -> false
            else -> null
        }
        // 免押、解冻可能占满一屏，仍有日期可用于定位。它们不能作为可点的支付行。
        val times = all.filter { it.first.visible && it.first.center in 170..975 }
            .map { it.second.occurredAt }.ifEmpty {
                nodes.zipWithNext().mapNotNull { (day, time) ->
                    if (day.id != "timeInfo1" || time.id != "timeInfo2" || !time.visible ||
                        time.center !in 170..975) return@mapNotNull null
                    val date = day.value.split('-')
                    val clock = time.value.split(':')
                    if (date.size != 2 || clock.size != 2) return@mapNotNull null
                    AlipayBillPageParser.occurredAt(null, date[0].toIntOrNull() ?: return@mapNotNull null,
                        date[1].toIntOrNull() ?: return@mapNotNull null, clock[0].toIntOrNull() ?: return@mapNotNull null,
                        clock[1].toIntOrNull() ?: return@mapNotNull null, now)
                }
            }
        if (times.isEmpty()) return null
        return when {
            row.occurredAt >= times.max() -> true
            row.occurredAt <= times.min() -> false
            else -> null
        }
    }

    private fun values(key: Node) = nodes.filter { it !== key && it.visible &&
        it.left >= key.right && it.value.isNotBlank() && it.value !in setOf("复制", "複製") &&
        kotlin.math.abs(it.center - key.center) <= 20 }.sortedBy { it.left }.map { it.value.trim() }.distinct()

    private fun field(vararg labels: String): String {
        val keys = nodes.filter { it.visible && it.value.trimEnd('：', ':') in labels }
        return keys.mapNotNull { values(it).firstOrNull() }.distinct().singleOrNull().orEmpty()
    }

    // 部分版本把银行名称、卡种和尾号拆成同一行的多个节点。只读取付款方式对应的行。
    private fun method(): String {
        val keys = nodes.filter { it.visible && it.value.trimEnd('：', ':') in METHOD }
        val lines = keys.map { values(it).joinToString(" ") }.filter { it.isNotBlank() }.distinct()
        return if (lines.size > 1) "组合支付" else lines.singleOrNull().orEmpty()
    }

    val more: Node? get() {
        val manage = nodes.firstOrNull { it.value in MANAGEMENT } ?: return null
        return nodes.singleOrNull { it.value == "更多" && it.clickable && it.visible &&
            it.top > 240 && it.bottom < manage.top && it.right - it.left >= 600 }
    }

    private val paidAt by lazy {
        AlipayPayment.parseTime(field("付款时间", "付款時間", "支付时间", "支付時間", "交易时间", "交易時間"))
    }
    private fun total(row: Row) = nodes.firstOrNull {
        it.top in 70..345 && AlipayPayment.matchesAmount(it.value, row.amountCents)
    }
    fun belongsTo(row: Row): Boolean {
        val at = paidAt ?: return false
        return detail && !blocked && at - row.occurredAt in 0L..120_000L && total(row) != null
    }

    fun payment(row: Row): AlipayPayment? {
        if (!belongsTo(row)) return null
        val title = nodes.firstOrNull { it.top in 125..211 && it.value.isNotBlank() &&
            it.value !in TITLES && it.value !in SUCCESS && it.bottom <= total(row)!!.top }?.value.orEmpty()
        return AlipayPayment.parse(row, paidAt!!, total(row)!!.value,
            method(),
            field("订单号", "訂單號", "交易号", "交易號", "交易单号", "交易單號", "支付宝交易号", "支付寶交易號"),
            field("收款方全称", "收款方全稱", "商家全称", "商家全稱", "商户全称", "商戶全稱", "收款方"),
            title, nodes.any { it.value in SUCCESS }, nodes.any { it.value in REFUND })
    }

    private companion object {
        val METHOD = setOf("付款方式", "支付方式", "扣款方式", "付款渠道", "支付渠道")
        val TITLES = setOf("账单详情", "賬單詳情", "帳單詳情", "交易详情", "交易詳情")
        val MANAGEMENT = setOf("账单管理", "賬單管理", "帳單管理")
        val SUCCESS = setOf("交易成功", "支付成功", "付款成功", "转账成功", "轉賬成功", "轉帳成功", "已完成", "还款成功", "還款成功")
        val REFUND = setOf("已退款", "部分退款", "已部分退款", "退款成功", "全部退款", "退款完成", "退款中",
            "已全额退款", "已全額退款", "交易关闭", "交易關閉")
        val BLOCKED = listOf("输入支付密码", "輸入支付密碼", "安全验证", "安全驗證", "请验证身份", "請驗證身份",
            "人脸识别验证", "請完成驗證", "指纹验证", "指紋驗證", "登录支付宝", "登錄支付寶", "正在共享屏幕")
    }
}
