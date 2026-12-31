package com.quietledger.app.core.engine.notify

import com.quietledger.app.core.engine.cmb.CmbQueryParser
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.model.Money

/**
 * 招商银行动账解析（SPEC §3 模拟样本：`招商银行 / 您尾号4601的账户扣款人民币10.01元`）。
 * 全部匹配用显式中文关键词与正则，**禁止任何 Locale 分支**；认不出的文案一律丢弃。
 * 折叠通知的每一行是一笔独立动账，[parse]（扣款）与 [parseCredits]（入账）均返回 **List** 逐行解析。
 */
object CmbParser {
    private val CARD_REGEX = Regex("""(?:尾号(?:为)?|卡号末四位|储蓄卡|信用卡|账户(?:尾号)?)\s*(\d{4})(?!\d|年|[./-]\d)""")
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
    private val REPAYMENT = Regex("""还款(?!日|截止|期限|提醒|时间)""")
    private val NOT_COMPLETED = Regex(
        """失败|未成功|没有成功|未完成|未支付|未付款|未扣款|未入账|未到账|已拒绝|余额不足|处理中|受理中|待确认|""" +
            """待支付|待付款|待扣款|待入账|待到账|将于|即将|预计|预约|预授权|被冻结|口令|密码|登录|支付验证|付款验证|验证支付|验证付款|授权码|""" +
            """验证码|动态码|校验码|安全码|确认码|OTP""",
        RegexOption.IGNORE_CASE,
    )
    private val REFUND_AMOUNT_REGEX = Regex("(?:退款|退货|冲正)\\s*(?:人民币|RMB|CNY)?\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*元")
    private val REFUND_MERCHANT_REGEX = Regex("在([^，,。;；\\s]{1,30}?)(?:退款|退货|冲正)")
    private val CREDIT_AMOUNT_REGEX = Regex("""(?:入账|到账|收入|转入|代发)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)\s*元""")
    private val CREDIT_NOT_DONE = Regex("""尚未|申请|提醒服务|验证码|领取|优惠券""")
    private val CHANNEL = Regex("""(?:在|通过|经由|使用)\s*【?(财付通|微信(?:支付)?|支付宝|网银在线|京东支付|银联在线支付)】?\s*(?=快捷支付|支付|扣款|消费|付款|发生|完成|人民币|[￥¥\d])""")
    private val CMB_KEYWORDS = listOf("招商银行", "招行")
    private val OTHER_BANK_KEYWORDS = listOf(
        "建设银行", "工商银行", "农业银行", "中国银行", "交通银行", "邮储银行", "浦发银行", "中信银行"
    )

    /** 正式采集只拆行和解析时间一次，保持原有扣款、收入、退款的分发顺序。 */
    internal fun parseAll(payload: NotificationPayload): List<NotifyEvent> {
        val rows = extractLines(payload)
        return buildList {
            rows.mapNotNullTo(this) { parseOneDebit(it, payload) }
            rows.mapNotNullTo(this) { parseOneCredit(it, payload) }
            rows.mapNotNullTo(this) { parseOneRefund(it, payload) }
        }
    }

    /** 逐条解析扣款，只在没有可信交易时间时使用投递时间。 */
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

    private fun extractLines(payload: NotificationPayload): List<BankNoticeRow> {
        if (!PackageWhitelist.isCmb(payload.packageName) || payload.postTime <= 0L) return emptyList()
        val heading = payload.title.bankText()
        if (NOT_COMPLETED.containsMatchIn(heading) || bankPromotion.containsMatchIn(heading)) return emptyList()
        return BankNoticeRows.read(payload, NOT_COMPLETED) { line ->
            val text = line.substringBeforeBalance()
            extractAmountText(text) != null || REFUND_AMOUNT_REGEX.containsMatchIn(text) || CREDIT_AMOUNT_REGEX.containsMatchIn(text)
        }.filterNot { NOT_COMPLETED.containsMatchIn(it.body.withoutBankSafetyFooter()) || bankPromotion.containsMatchIn(it.body) }
    }

    private fun paymentChannel(body: String, merchant: String): Channel {
        val fromMerchant = CmbQueryParser.paymentChannel(merchant)
        val channels = CHANNEL.findAll(body).map { match ->
            when (match.groupValues[1]) {
                "财付通" -> Channel.TENPAY
                "微信", "微信支付" -> Channel.WECHAT
                "支付宝" -> Channel.ALIPAY
                else -> Channel.OTHER
            }
        }.toSet() + listOfNotNull(fromMerchant.takeUnless { it == Channel.UNKNOWN })
        if (channels.isEmpty()) return Channel.UNKNOWN
        if (channels.size == 2 && Channel.TENPAY in channels && Channel.WECHAT in channels) return Channel.WECHAT
        return channels.singleOrNull() ?: Channel.OTHER
    }

    private fun hasDebitKeyword(text: String): Boolean = DEBIT_KEYWORDS.any { kw ->
        if (kw == "支付") SAFE_PAY_REGEX.containsMatchIn(text) else text.contains(kw)
    }

    private fun blocksCredit(text: String): Boolean =
        CREDIT_BLOCKING_DEBITS.any { text.contains(it) } || VERB_AMOUNT_REGEX.containsMatchIn(text)

    private fun extractAmountText(text: String): String? =
        (AMOUNT_REGEX.find(text) ?: YUAN_AMOUNT_REGEX.find(text) ?: VERB_AMOUNT_REGEX.find(text))?.groupValues?.get(1)

    private fun parseOneDebit(row: BankNoticeRow, payload: NotificationPayload): NotifyEvent.CmbDebit? {
        val text = payload.title.bankText() + " " + row.body
        if (OTHER_BANK_KEYWORDS.any { text.contains(it) } && CMB_KEYWORDS.none { text.contains(it) }) return null
        // 退款/入账文案不是支出；只有明确的扣款动词才继续，认不出的文案一律丢弃。
        if (REFUND_KEYWORDS.any { text.contains(it) } || CREDIT_KEYWORDS.any { text.contains(it) } || !hasDebitKeyword(text)) return null
        val cardLast4 = CARD_REGEX.find(text)?.groupValues?.get(1) ?: return null
        val amountText = extractAmountText(text.substringBeforeBalance()) ?: return null
        val amountCents = Money.fromYuan(amountText) ?: return null
        if (amountCents <= 0L) return null
        val merchant = debitMerchant(text).withoutOrderField()
        return NotifyEvent.CmbDebit(
            cardLast4 = cardLast4,
            amountCents = amountCents,
            merchantRaw = merchant.takeUnless(bankChannelOnly::matches).orEmpty(),
            occurredAt = row.time?.occurredAt ?: payload.postTime,
            packageName = payload.packageName,
            isRepayment = REPAYMENT.containsMatchIn(text),
            channel = paymentChannel(row.body, merchant),
            noticeTime = row.time,
        )
    }

    private fun parseOneCredit(row: BankNoticeRow, payload: NotificationPayload): NotifyEvent.CmbCredit? {
        val text = payload.title.bankText() + " " + row.body
        if (OTHER_BANK_KEYWORDS.any { text.contains(it) } && CMB_KEYWORDS.none { text.contains(it) }) return null
        // 退款/冲正或明确扣款动作文案不得按普通入账记成收入。
        if (REFUND_ONLY_KEYWORDS.any { text.contains(it) } || blocksCredit(text) || CREDIT_NOT_DONE.containsMatchIn(text)) return null
        if (CREDIT_KEYWORDS.none { text.contains(it) }) return null
        val cardLast4 = CARD_REGEX.find(text)?.groupValues?.get(1) ?: return null
        val movement = text.substringBeforeBalance()
        val amountText = extractAmountText(movement) ?: CREDIT_AMOUNT_REGEX.find(movement)?.groupValues?.get(1) ?: return null
        val amountCents = Money.fromYuan(amountText) ?: return null
        if (amountCents <= 0L) return null
        val merchant = extractMerchant(text)
            .ifBlank { CREDIT_PREFIX_REGEX.find(row.body)?.groupValues?.get(1)?.trim().orEmpty() }
            .withoutOrderField()
        return NotifyEvent.CmbCredit(
            cardLast4 = cardLast4,
            amountCents = amountCents,
            merchantRaw = merchant,
            occurredAt = row.time?.occurredAt ?: payload.postTime,
            packageName = payload.packageName,
            noticeTime = row.time,
        )
    }

    private fun parseOneRefund(row: BankNoticeRow, payload: NotificationPayload): NotifyEvent.CmbRefund? {
        val text = payload.title.bankText() + " " + row.body
        if (OTHER_BANK_KEYWORDS.any { text.contains(it) } && CMB_KEYWORDS.none { text.contains(it) }) return null
        if (REFUND_ONLY_KEYWORDS.none { text.contains(it) }) return null
        // 「退款失败 / 申请退款」等不是到账，不冲销。
        if (REFUND_NOT_DONE.any { text.contains(it) }) return null
        val cardLast4 = CARD_REGEX.find(text)?.groupValues?.get(1) ?: return null
        val movement = text.substringBeforeBalance()
        val amountText = (AMOUNT_REGEX.find(movement) ?: YUAN_AMOUNT_REGEX.find(movement) ?: REFUND_AMOUNT_REGEX.find(movement))
            ?.groupValues?.get(1) ?: return null
        val amountCents = Money.fromYuan(amountText) ?: return null
        if (amountCents <= 0L) return null
        val merchant = extractMerchant(text)
            .ifBlank { REFUND_MERCHANT_REGEX.find(text)?.groupValues?.get(1)?.trim().orEmpty() }
            .withoutOrderField()
        return NotifyEvent.CmbRefund(
            cardLast4 = cardLast4,
            amountCents = amountCents,
            merchantRaw = merchant,
            occurredAt = row.time?.occurredAt ?: payload.postTime,
            packageName = payload.packageName,
            noticeTime = row.time,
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
