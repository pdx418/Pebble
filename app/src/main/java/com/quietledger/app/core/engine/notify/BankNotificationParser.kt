package com.quietledger.app.core.engine.notify

import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement.Kind
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.model.Money

/** 只从手机银行明确的人民币动账中取一笔。卡尾缺失可以核对，金额和方向不能猜。 */
internal object BankNotificationParser {
    private val reject = Regex(
        """验证码|动态码|校验码|安全码|确认码|口令|OTP|密码|登录|授权码|请勿泄露|风险提示|交易提醒服务|开通提醒|""" +
            """将于|即将|预计|待支付|待付款|待入账|待扣|待还|还款日|还款金额|应还|还款|账单日|账单已出|""" +
            """失败|未成功|没有成功|未完成|未支付|未到账|拒绝|余额不足|处理中|退款中|待确认|待退|退款取消|取消退款|受理中|已受理|申请|预约|限额|预授权|冻结|解冻|""" +
            """优惠券|立减金|抽奖|积分兑换|满\s*\d|最高可|有机会|点击领取|累计消费|累计支出|""" +
            """美元|美金|港币|港元|欧元|日元|英镑|外币|USD|HKD|EUR|JPY|GBP|[$]""", RegexOption.IGNORE_CASE)
    private val tail = Regex(
        """(?:尾号(?:为|是)?|末四位|后四位|尾数|尾码|账户|账号|卡号|借记卡|贷记卡|储蓄卡|信用卡|银行卡|龙卡|卡片|[*＊]{2,})""" +
            """[\s:：为(（【\[＊*]*(\d{4})(?!\d|年|月|元|[./-]\d)""")
    private val sensitive = Regex("""\d(?:[\s-]?\d){7,}""")
    private val balance = Regex("""(?:账户|活期|可用|当前|最新|人民币|账面|本币|可取|交易后)?余额|结余|可用额度|剩余额度|可用信用额|可用金额""")
    private const val NUMBER = """(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d{1,2})?"""
    private val amount = Regex(
        """(?:人民币|CNY|RMB|[¥￥])\s*[:：]?\s*[¥￥]?\s*([+-]?$NUMBER)(?![\d.]|,\d)\s*元?""" +
            """|(?<![\d.,])([+-]?$NUMBER)\s*(?:元|人民币)""", RegexOption.IGNORE_CASE)
    private val refund = Regex("""退款|退货|冲正|退回|消费撤销|撤销消费|退汇|退费""")
    private val credit = Regex("""收入|入账|到账|转入|汇入|存入|贷记(?!卡)|入金|收款(?!方|人)|代发|转存|入帐|收妥""")
    private val debit = Regex("""支出|消费|扣款|扣收|扣费|扣划|扣除|扣账|转出|汇出|取款|取现|支付成功|付款(?!方|人)|缴费|借记(?!卡)|代扣|快捷支付|网银支付|扫码支付|在线支付|刷卡支付|支付(?=[人民币￥¥\d])""")
    private val wechat = Regex("""微信|财付通|財付通|WX支付""")
    private val alipay = Regex("""支付宝|支付寶""")
    private val seller = Regex(
        """(?:交易商户|商户(?:名称|名)?|商家|收款方|收款人|付款方|付款人|交易对方|对方户名|交易摘要|交易备注|摘要|附言)\s*[:：为]\s*([^，,。；;\n|]+)""")
    private val atStore = Regex("""(?:在|向|于(?!\d))([^,，。:：；;\n]{2,42}?)(?:完成|发生|进行|消费|支付|付款|扣款|转出|转入|退款|刷卡)""")
    private val byChannel = Regex("""(?:财付通|財付通|微信支付|微信|支付宝|支付寶)(?:快捷支付|支付)?\s*[-－—:：·]\s*([^,，。；;\n|]+)""")
    private val channelPrefix = Regex("""^(?:(?:财付通|財付通|微信支付|微信|支付宝|支付寶)(?:快捷支付|支付)?\s*(?:[-－—:：·]\s*|$))+""")
    private val endSeller = Regex("""(?:完成)?(?:消费|支付|付款|扣款|转出|转入|退款|入账)?\s*(?:人民币|[￥¥]|\d+[.]\d+元|\d+元)|(?:交易)?时间[:：]|尾号""")

    fun parse(payload: NotificationPayload, bank: BankApp): List<BankMovement> {
        if (payload.packageName != bank.packageName || payload.postTime <= 0 || reject.containsMatchIn(payload.title)) {
            return emptyList()
        }
        val lines = payload.textLines.ifEmpty { listOf(payload.text) }
        val title = payload.title.substringBeforeBalance()
        if (lines.size == 1 && amount.containsMatchIn(title) &&
            !amount.containsMatchIn(lines.single().substringBeforeBalance())) {
            return listOfNotNull(parseRow(bank, "", title + "，" + lines.single(), payload.postTime))
        }
        return lines.flatMap { body ->
            // 展开文本既可能是多笔流水，也可能只把一笔的商户、金额、余额分行展示。
            val rows = body.lines().filter { amount.containsMatchIn(it.substringBeforeBalance()) }
            if (rows.size > 1) rows.mapNotNull { parseRow(bank, payload.title, it, payload.postTime) }
            else listOfNotNull(parseRow(bank, payload.title, body, payload.postTime))
        }
    }

    private fun String.substringBeforeBalance() = balance.find(this)?.let { substring(0, it.range.first) } ?: this

    private fun parseRow(bank: BankApp, title: String, body: String, at: Long): BankMovement? {
        if (body.isBlank() || reject.containsMatchIn(body)) return null
        val text = body.substringBeforeBalance()
        val match = amount.findAll(text).singleOrNull() ?: return null
        val value = match.groupValues[1].ifEmpty { match.groupValues[2] }
        val cents = Money.fromYuan(value.removePrefix("-"))?.takeIf { it > 0 } ?: return null
        val tails = tail.findAll("$title $body").map { it.groupValues[1] }.distinct().toList()
        if (tails.size > 1) return null
        val context = "$title $text"
        // 有些通知把商户写在余额之后。只补读标明的商户字段，余额不能参与金额、方向判断。
        val merchantField = seller.find(body)?.groupValues?.get(1)?.substringBeforeBalance()
        val channelText = if (merchantField == null) context else "$context $merchantField"
        val isWechat = wechat.containsMatchIn(channelText)
        val isAlipay = alipay.containsMatchIn(channelText)
        if (isWechat && isAlipay) return null
        val channel = when {
            isWechat -> PayChannel.WECHAT
            isAlipay -> PayChannel.ALIPAY
            else -> null
        }
        // 通道名“微信支付”“支付宝”本身不表示钱已扣，商户名也不能决定收支方向。
        val action = seller.replace(context, "").replace("支付宝", "").replace("支付寶", "")
        val kind = when {
            refund.containsMatchIn(action) -> Kind.REFUND
            credit.containsMatchIn(action) && debit.containsMatchIn(action) -> return null
            credit.containsMatchIn(action) -> Kind.CREDIT
            debit.containsMatchIn(action) -> Kind.DEBIT
            else -> return null
        }
        if ((value.startsWith('-') && kind != Kind.DEBIT) || (value.startsWith('+') && kind == Kind.DEBIT)) return null
        val merchant = (merchantField ?: (byChannel.find(text) ?: atStore.find(text))?.groupValues?.get(1))
            .orEmpty().trim().replace(channelPrefix, "")
            .let { endSeller.split(it, limit = 2).first() }
            .trim(' ', '【', '】', '[', ']', '(', ')', '（', '）', '-', '。')
            .takeUnless { sensitive.containsMatchIn(it) || it.any { c -> c == '*' || c == '＊' } ||
                it.length !in 2..48 || it.none(Char::isLetter) }.orEmpty()
        // 只有“财付通”且没有商户时无法区分具体钱包，仍保留银行卡动账。
        val confirmedChannel = channel.takeUnless {
            it == PayChannel.WECHAT && merchant.isEmpty() && "微信" !in channelText && "WX支付" !in channelText
        }
        return BankMovement(bank, tails.singleOrNull(), kind, cents, merchant, confirmedChannel, at)
    }
}
