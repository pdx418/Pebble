package com.quietledger.app.core.engine.cmb

import com.quietledger.app.core.engine.ledger.TransferRules
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.MonthDay

/** 招行公开无障碍节点的文档顺序。金额、日期和余额必须属于同一行，绝不继承相邻日期。 */
object CmbQueryParser {
    enum class Channel { UNKNOWN, WECHAT, TENPAY, ALIPAY, OTHER }

    // 只识别开头的支付渠道，不能拿商户名里的“微信”当付款凭证。
    fun paymentChannel(memo: String): Channel {
        val prefix = channel.find(memo.trim())?.value ?: return Channel.UNKNOWN
        val wechat = "微信支付" in prefix
        val tenpay = "财付通" in prefix
        val alipay = "支付宝" in prefix
        val other = listOf("京东", "网银在线", "银联在线支付").any(prefix::contains)
        return when {
            (alipay || other) && (wechat || tenpay) -> Channel.OTHER
            wechat -> Channel.WECHAT
            tenpay -> Channel.TENPAY
            alipay -> Channel.ALIPAY
            other -> Channel.OTHER
            else -> Channel.UNKNOWN
        }
    }
    private val card = Regex("""^招商银行一卡通(?:[(（][^()（）]{1,12}[)）])?[(（](\d{4})[)）](?:，?按钮)?$""")
    private val option = Regex("""卡片尾号\s*(\d{4})(?!\d)""")
    private val amount = Regex("""([+-]?)[￥¥]?(\d{1,12}|\d{1,3}(?:,\d{3}){1,3})\.(\d{2})""")
    private val day = Regex("""20\d\d-\d\d-\d\d""")
    private val timestamp = Regex("""(20\d\d-\d\d-\d\d)\s+(\d\d:\d\d:\d\d)""")
    private val shortTime = Regex("""(\d{1,2})[-月](\d{1,2})日?\s*(\d{1,2}):(\d{2})""")
    private val tail = Regex("""尾号\s*(\d{4})""")
    private val subTimes = setOf("授权时间", "原交易时间", "交易时间", "扣款时间")
    private val positive = setOf("入账金额", "退款金额", "转入金额", "收款金额")
    private val negative = setOf("扣款金额", "支付金额", "转出金额", "消费金额")
    private val channel = Regex("""^(?:(?:支付宝|京东支付|京东商城|财付通|微信支付|银联在线支付|网银在线|消费)(?:[\-－—:：\s]+|$))+""")
    private val detailFields = setOf("交易卡号", "交易时间", "交易币种", "银行交易类型", "备注", "交易渠道",
        "交易详情", "交易备注", "返回，按钮", "交易账户", "交易对方", "对方户名", "商品信息", "授权时间")

    data class Key(val card: String, val date: LocalDate, val signed: Long)
    data class Row(val key: Key, val kind: String, val balance: Long, val node: Int) {
        val fund get() = TransferRules.isMoneyFundMovement(kind)
        val refund get() = key.signed > 0 && kind.contains("退款")
        val overseas get() = kind.contains("境外") || kind.contains("跨境")
        val overseasPurchase get() = key.signed < 0 && isOverseasPurchase(kind)
        val transfer get() = kind in setOf("转账汇款", "行内转入", "行内转出", "跨行转入", "跨行转出", "汇款到账", "行内转账", "跨行转账")
    }
    data class Query(val card: String, val rows: List<Row>, val incomplete: Int)
    data class Evidence(val key: Key, val time: LocalTime, val merchant: String,
        val authorized: LocalDateTime? = null, val refund: Boolean = false, val peer: String = "",
        val channel: Channel = Channel.UNKNOWN)

    private fun isOverseasPurchase(kind: String) = ("境外" in kind || "跨境" in kind) &&
        ("消费" in kind || "支付" in kind) && "手续费" !in kind && "退款" !in kind && "撤销" !in kind

    fun cardNumber(label: String): String? = card.matchEntire(label.replace(" ", ""))?.groupValues?.get(1)
    fun optionNumber(label: String): String? = if ("卡片名称" in label && "招商银行一卡通" in label)
        option.find(label)?.groupValues?.get(1) else null

    private fun cents(raw: String, signed: Boolean): Long? {
        val m = amount.matchEntire(raw.replace(" ", "").replace('−', '-')) ?: return null
        val sign = m.groupValues[1]
        if (signed && sign.isEmpty()) return null
        val value = m.groupValues[2].replace(",", "").toLong() * 100L + m.groupValues[3].toInt()
        return if (sign == "-") -value else value
    }

    fun query(labels: List<String>): Query? {
        if ("交易查询" !in labels || "银行卡" !in labels || "子账户" !in labels ||
            labels.any { it.contains("选择银行卡") || it.contains("请选择银行卡") } ||
            labels.none { "人民币" in it && "活期" in it }) return null
        val suffix = labels.mapNotNull(::cardNumber).distinct().singleOrNull() ?: return null
        val rows = mutableListOf<Row>()
        var broken = 0
        for ((index, label) in labels.withIndex()) {
            if (!label.startsWith("余额")) continue
            val kind = labels.getOrNull(index - 1).orEmpty()
            val balance = cents(label.removePrefix("余额").trim().trimStart(':', '：'), false)
            val signed = labels.getOrNull(index + 1)?.let { cents(it, true) }
            val date = labels.getOrNull(index + 2)?.takeIf(day::matches)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            if (kind.isBlank() || kind.length > 40 || balance == null || signed == null || signed == 0L || date == null) {
                broken++
                continue
            }
            rows += Row(Key(suffix, date, signed), kind, balance, index + 1)
        }
        val signedCount = labels.count { cents(it, true) != null }
        return Query(suffix, rows, maxOf(broken, signedCount - rows.size))
    }

    private fun List<String>.field(label: String): String {
        val index = indexOf(label)
        if (index < 0) return ""
        return getOrNull(index + 1)?.trim()?.takeUnless { it in detailFields }.orEmpty()
    }

    internal fun merchant(text: String): String {
        val clean = text.trim().replaceFirst(channel, "").trim()
        return clean.takeUnless { it in setOf("消费", "支付", "转账", "无", "--", "无备注", "暂无", "退款") ||
            it.matches(Regex("""[\d* ]{12,}""")) }.orEmpty()
    }

    /** 只接受当前点开的同卡、同日、同方向、同金额与同类型详情。 */
    fun detail(labels: List<String>, row: Row): Evidence? {
        if ("交易详情" !in labels || !labels.field("交易卡号").replace(" ", "").endsWith(row.key.card) ||
            !labels.field("交易币种").contains("人民币") || labels.field("银行交易类型") != row.kind) return null
        val signed = labels.mapNotNull { cents(it, true) }.singleOrNull() ?: return null
        val stamp = timestamp.matchEntire(labels.field("交易时间")) ?: return null
        val time = runCatching { LocalDateTime.parse(stamp.groupValues[1] + "T" + stamp.groupValues[2]) }.getOrNull() ?: return null
        if (signed != row.key.signed || time.toLocalDate() != row.key.date) return null
        val shownBalance = labels.firstOrNull { it.startsWith("余额") }
            ?.removePrefix("余额")?.trim()?.trimStart('：', ':')?.let { cents(it, false) }
        if (shownBalance != null && shownBalance != row.balance) return null
        val memo = labels.field("备注").ifBlank { labels.field("交易备注") }.ifBlank { labels.field("对方户名") }
        val peer = if (row.transfer) merchant(labels.field("对方户名").ifBlank { labels.field("交易对方") }) else ""
        val auth = if (row.overseasPurchase) authorization(labels.field("授权时间"), time) else null
        return Evidence(row.key, time.toLocalTime(), merchant(memo), auth, row.refund, peer, paymentChannel(memo))
    }

    private fun parseTime(text: String, latest: LocalDate): LocalDateTime? {
        val m = shortTime.matchEntire(text) ?: return null
        return runCatching {
            val md = MonthDay.of(m.groupValues[1].toInt(), m.groupValues[2].toInt())
            val year = if (md > MonthDay.from(latest)) latest.year - 1 else latest.year
            if (!md.isValidYear(year)) return null
            md.atYear(year).atTime(m.groupValues[3].toInt(), m.groupValues[4].toInt())
        }.getOrNull()
    }

    private fun authorization(text: String, posted: LocalDateTime): LocalDateTime? {
        val time = if (timestamp.matches(text)) runCatching { LocalDateTime.parse(text.replace(' ', 'T')) }.getOrNull()
            else parseTime(text, posted.toLocalDate())
        return time?.takeIf { it <= posted && it >= posted.minusDays(60) }
    }

    /** 动账通知只给已核实的境外消费补授权时间。冻结和撤销不形成独立流水。 */
    fun messages(labels: List<String>, today: LocalDate): List<Evidence> {
        if ("动账通知" !in labels) return emptyList()
        val starts = labels.indices.filter { it > 0 && labels[it - 1] !in subTimes && shortTime.matches(labels[it]) }
        return starts.mapIndexedNotNull { index, start ->
            val kind = labels[start - 1]
            val stamp = parseTime(labels[start], today) ?: return@mapIndexedNotNull null
            val end = starts.getOrNull(index + 1)?.minus(1) ?: labels.size
            if (end <= start || "预授权" in kind || "撤销" in kind || TransferRules.isMoneyFundMovement(kind)) return@mapIndexedNotNull null
            val block = labels.subList(start, end)
            val i = block.indexOfFirst { it in positive || it in negative }
            if (i < 0) return@mapIndexedNotNull null
            val currency = block.getOrNull(i + 1) ?: return@mapIndexedNotNull null
            if (!currency.startsWith('￥') && !currency.startsWith('¥')) return@mapIndexedNotNull null
            val value = if (currency.length == 1) block.getOrNull(i + 2) else currency
            val money = value?.let { cents(it, false) }?.takeIf { it > 0 } ?: return@mapIndexedNotNull null
            val card = tail.matchEntire(block.field("交易账户"))?.groupValues?.get(1) ?: return@mapIndexedNotNull null
            val signed = if (block[i] in positive) money else -money
            val auth = if (signed < 0 && isOverseasPurchase(kind))
                authorization(block.field("授权时间"), stamp.withSecond(59)) else null
            val peer = block.field(if (signed > 0) "付款方" else "收款方")
            val memo = block.field("交易备注")
            Evidence(Key(card, stamp.toLocalDate(), signed), stamp.toLocalTime(), merchant(memo),
                auth, "退款" in kind || block[i] == "退款金额", peer, paymentChannel(memo))
        }
    }
}
