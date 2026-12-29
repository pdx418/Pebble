package com.quietledger.app.core.engine.notify

import com.quietledger.app.core.model.Money

/**
 * 招商银行动账解析（SPEC §3 模拟样本：`招商银行 / 您尾号4601的账户扣款人民币10.01元`）。
 * 全部匹配用显式中文关键词与正则，**禁止任何 Locale 分支**；认不出的文案一律丢弃。
 * 折叠通知的每一行是一笔独立动账，[parse]（扣款）与 [parseCredits]（入账）均返回 **List** 逐行解析。
 */
object CmbParser {
    private val CARD_REGEX = Regex("(?:尾号(?:为)?|卡号末四位|储蓄卡|信用卡|账户(?:尾号)?)(\\d{4})(?!\\d)")
    private val AMOUNT_REGEX = Regex("(?:人民币|RMB|CNY)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,4})?)\\s*元?")
    private val VERB_AMOUNT_REGEX = Regex("(?:快捷支付|扣款|消费|支出|已支付|支付)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*元")
    private val YUAN_AMOUNT_REGEX = Regex("[¥￥]\\s*([0-9][0-9,]*(?:\\.[0-9]{1,4})?)")
    private val BRACKET_MERCHANT_REGEX = Regex("在【([^】]+)】")
    private val MERCHANT_REGEX = Regex("""(?:商户名称|商户|交易对象|收款方|付款方|对方)[:：]?\s*([^\s，,。;；、]+)""")
    private val MEMO_REGEX = Regex("""(?:交易备注|交易摘要)\s*[:：]\s*((?:财付通|財付通|微信支付|支付宝|支付寶)[^\s，,。;；、]*)""")
    private val FUNDING_REGEX = Regex("""(?:通过|使用|支付渠道[:：]?|交易渠道[:：]?|支付方式[:：]?)\s*(财付通[-－—]微信支付|微信支付|财付通|支付宝)""")
    private val CREDIT_PREFIX_REGEX = Regex("^(.+?)已于")
    private val DEBIT_KEYWORDS = listOf("快捷支付", "扣款", "消费", "支出", "已支付", "付款成功", "支付")
    private val CREDIT_BLOCKING_DEBITS = listOf("快捷支付", "扣款", "消费", "支出", "已支付", "付款成功")
    private val SAFE_PAY_REGEX = Regex("支付(?!宝)")
    private val CREDIT_KEYWORDS = listOf("入账", "到账", "收入", "转入", "代发")
    private val REFUND_ONLY_KEYWORDS = listOf("退款", "退货", "冲正")
    private val REFUND_KEYWORDS = REFUND_ONLY_KEYWORDS + listOf("入账", "到账")
    private val REPAYMENT_KEYWORDS = listOf("还款")
    private val REFUND_AMOUNT_REGEX = Regex("(?:退款|退货|冲正)\\s*(?:人民币|RMB|CNY)?\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*元")
    private val REFUND_MERCHANT_REGEX = Regex("在([^，,。;；\\s]{1,30}?)(?:退款|退货|冲正)")
    private val CMB_KEYWORDS = listOf("招商银行", "招行")
    private val OTHER_BANK_KEYWORDS = listOf(
        "建设银行", "工商银行", "农业银行", "中国银行", "交通银行", "邮储银行", "浦发银行", "中信银行"
    )

    /** 逐条解析扣款；白名单外、非扣款、非招行、金额或尾号不合法时返回空表。`occurredAt` 取 `postTime`。 */
    fun parse(payload: NotificationPayload): List<NotifyEvent.CmbDebit> =
        extractLines(payload).mapNotNull { parseOneDebit(it, payload) }

    /**
     * 逐条解析招行入账（工资、报销、转账转入等）；刻意排除退款/退货/冲正，防止退款被记成收入虚增净收入。
     */
    fun parseCredits(payload: NotificationPayload): List<NotifyEvent.CmbCredit> =
        extractLines(payload).mapNotNull { parseOneCredit(it, payload) }

    /**
     * 逐条解析招行退款 / 退货 / 冲正（模拟样本：`您账户4601于12月09日18:23在网银在线退款18.52元`）。
     * 退款不是收入：落库时按「同卡原支出」冲销（见 `AccountRefundLedger`），绝不走 [parseCredits]。
     */
    fun parseRefunds(payload: NotificationPayload): List<NotifyEvent.CmbRefund> =
        extractLines(payload).mapNotNull { parseOneRefund(it, payload) }

    private fun extractLines(payload: NotificationPayload): List<String> {
        if (!PackageWhitelist.isCmb(payload.packageName) || payload.postTime <= 0L) return emptyList()
        val title = payload.title.trim()
        val lines = payload.textLines.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .ifEmpty { listOf(payload.text.trim()).filter { it.isNotEmpty() } }
        return lines.map { if (title.isEmpty()) it else "$title $it" }
    }

    private fun hasDebitKeyword(text: String): Boolean = DEBIT_KEYWORDS.any { kw ->
        if (kw == "支付") SAFE_PAY_REGEX.containsMatchIn(text) else text.contains(kw)
    }

    private fun blocksCredit(text: String): Boolean =
        CREDIT_BLOCKING_DEBITS.any { text.contains(it) } || VERB_AMOUNT_REGEX.containsMatchIn(text)

    private fun extractAmountText(text: String): String? =
        (AMOUNT_REGEX.find(text) ?: YUAN_AMOUNT_REGEX.find(text) ?: VERB_AMOUNT_REGEX.find(text))?.groupValues?.get(1)

    private fun parseOneDebit(text: String, payload: NotificationPayload): NotifyEvent.CmbDebit? {
        if (OTHER_BANK_KEYWORDS.any { text.contains(it) } && CMB_KEYWORDS.none { text.contains(it) }) return null
        // 退款/入账文案不是支出；只有明确的扣款动词才继续，认不出的文案一律丢弃。
        if (REFUND_KEYWORDS.any { text.contains(it) } || CREDIT_KEYWORDS.any { text.contains(it) } || !hasDebitKeyword(text)) return null
        val cardLast4 = CARD_REGEX.find(text)?.groupValues?.get(1) ?: return null
        val amountText = extractAmountText(text) ?: return null
        val amountCents = Money.fromYuan(amountText) ?: return null
        if (amountCents <= 0L) return null
        return NotifyEvent.CmbDebit(
            cardLast4 = cardLast4,
            amountCents = amountCents,
            merchantRaw = debitMerchant(text),
            occurredAt = payload.postTime,
            packageName = payload.packageName,
            isRepayment = REPAYMENT_KEYWORDS.any { text.contains(it) }
        )
    }

    private fun parseOneCredit(text: String, payload: NotificationPayload): NotifyEvent.CmbCredit? {
        if (OTHER_BANK_KEYWORDS.any { text.contains(it) } && CMB_KEYWORDS.none { text.contains(it) }) return null
        // 退款/冲正或明确扣款动作文案不得按普通入账记成收入。
        if (REFUND_ONLY_KEYWORDS.any { text.contains(it) } || blocksCredit(text)) return null
        if (CREDIT_KEYWORDS.none { text.contains(it) }) return null
        val cardLast4 = CARD_REGEX.find(text)?.groupValues?.get(1) ?: return null
        val amountText = extractAmountText(text) ?: return null
        val amountCents = Money.fromYuan(amountText) ?: return null
        if (amountCents <= 0L) return null
        val merchant = extractMerchant(text)
            .ifBlank { CREDIT_PREFIX_REGEX.find(text)?.groupValues?.get(1)?.trim().orEmpty() }
        return NotifyEvent.CmbCredit(
            cardLast4 = cardLast4,
            amountCents = amountCents,
            merchantRaw = merchant,
            occurredAt = payload.postTime,
            packageName = payload.packageName
        )
    }

    private fun parseOneRefund(text: String, payload: NotificationPayload): NotifyEvent.CmbRefund? {
        if (OTHER_BANK_KEYWORDS.any { text.contains(it) } && CMB_KEYWORDS.none { text.contains(it) }) return null
        if (REFUND_ONLY_KEYWORDS.none { text.contains(it) }) return null
        // 「退款失败 / 申请退款」等不是到账，不冲销。
        if (REFUND_NOT_DONE.any { text.contains(it) }) return null
        val cardLast4 = CARD_REGEX.find(text)?.groupValues?.get(1) ?: return null
        val amountText = (AMOUNT_REGEX.find(text) ?: YUAN_AMOUNT_REGEX.find(text) ?: REFUND_AMOUNT_REGEX.find(text))
            ?.groupValues?.get(1) ?: return null
        val amountCents = Money.fromYuan(amountText) ?: return null
        if (amountCents <= 0L) return null
        val merchant = extractMerchant(text).ifBlank { REFUND_MERCHANT_REGEX.find(text)?.groupValues?.get(1)?.trim().orEmpty() }
        return NotifyEvent.CmbRefund(
            cardLast4 = cardLast4,
            amountCents = amountCents,
            merchantRaw = merchant,
            occurredAt = payload.postTime,
            packageName = payload.packageName,
        )
    }

    private val REFUND_NOT_DONE = listOf("退款失败", "申请退款", "退款申请", "退款中", "拒绝退款")

    private fun debitMerchant(text: String): String {
        val memo = MEMO_REGEX.find(text)?.groupValues?.get(1).orEmpty()
        val merchant = memo.ifBlank { extractMerchant(text) }.replace("財付通", "财付通").replace("支付寶", "支付宝")
        val route = FUNDING_REGEX.find(text)?.groupValues?.get(1) ?: return merchant
        // 保留通知明确标出的渠道，不从店名中间的“微信”猜测。冲突的渠道交给后续规则排除。
        return if (merchant.isBlank()) route else "$route-$merchant"
    }

    private fun extractMerchant(text: String): String =
        BRACKET_MERCHANT_REGEX.find(text)?.groupValues?.get(1)?.trim()
            ?: MERCHANT_REGEX.find(text)?.groupValues?.get(1)?.trim().orEmpty()
}
