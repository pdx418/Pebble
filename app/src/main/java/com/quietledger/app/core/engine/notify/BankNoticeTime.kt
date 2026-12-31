package com.quietledger.app.core.engine.notify

import com.quietledger.app.core.engine.wechat.WeChatTextNormalizer
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

/** 只保留可信的银行交易时间和本行摘要。分钟精度时，投递秒数不能作为银行声明的秒数。 */
data class BankNoticeTime(
    val postedAt: Long,
    val hasSeconds: Boolean,
    val bodyHash: String,
    val orderHash: String?,
    val occurredAt: Long,
    val occurrence: Int = 0,
    val multiplicity: Int = 1,
    val folded: Boolean = false,
)

internal data class BankNoticeRow(val body: String, val time: BankNoticeTime?)

/** 银行字段用简体匹配，包含拒绝词，避免只识别了繁体的动账词却漏掉失败、提醒等限制。 */
internal fun String.bankText(): String = WeChatTextNormalizer.toSimplified(this)
    .replace('於', '于').replace('間', '间').replace('幣', '币').replace('憑', '凭')
    .replace('記', '记').replace('貸', '贷').replace('貨', '货').replace('沖', '冲')
    .replace('過', '过').replace('參', '参').replace('敗', '败').replace('將', '将')
    .replace('預', '预').replace('計', '计').replace('應', '应').replace('權', '权')
    .replace('凍', '冻').replace('結', '结').replace('絕', '绝').replace('風', '风')
    .replace('滿', '满').replace('獎', '奖').replace('積', '积').replace('營', '营').replace('業', '业')
    .replace('約', '约').replace('處', '处').replace('歐', '欧').replace('鎊', '镑')
    .replace('廣', '广').replace('獲', '获').replace('會', '会').replace('經', '经')

// 仅在安全检查时忽略独立、完整且位于句末的防骗提示。正文摘要保留原文，标题和提示前的内容照常检查。
private val safetyFooter = Regex("""[，,。；;！!\n]\s*请勿(?:向他人)?[泄洩][露漏]验证码[。.!！]?\s*$""")
internal fun String.withoutBankSafetyFooter() = replace(safetyFooter, "")

// 截止时间不能证明已经消费。只拒绝要求在某时前消费的文案，保留真实动账后的普通截止时间提示。
internal val bankPromotion = Regex(
    """活动推广|限时优惠|优惠券|立减金|抽奖|积分兑换|满\s*\d|最高可|有机会|点击领取|累计消费|累计支出|""" +
        """(?:即可|可)(?:享|获|领|抽)|(?:日|分|秒|[:：]\d{2})\s*(?:以)?前[^，,。；;\n]{0,32}(?:消费|支付|付款|扣款)""")

// 只有余额字段才是金额边界。“余额充值”“余额宝书店”等业务名、商户名仍参与原有识别。
private val balanceField = Regex(
    """(?:(?:账户|活期|可用|当前|最新|人民币|账面|本币|可取|交易后)?余额|结余|可用额度|剩余额度|可用信用额|可用金额)""" +
        """(?=\s*(?:[为是约:：=]|人民币|RMB|CNY|[¥￥+＊*\d-]|$))""", RegexOption.IGNORE_CASE)

internal fun String.substringBeforeBalance() = balanceField.find(this)?.let { substring(0, it.range.first) } ?: this

// 商户字段有时仅复述一个或多个支付渠道，此时保留渠道证据，商户名留空。
internal val bankChannelOnly = Regex("""(?:(?:财付通|微信|支付宝)(?:支付)?(?:快捷(?:支付)?)?(?:[-－—:：·]\s*|$))+""")

private const val ORDER_LABEL = """(?:订单|流水|交易(?:单|流水)?|凭证|参考)(?:编号|号|序号)"""
private val orderLabel = Regex(ORDER_LABEL)
internal fun String.withoutOrderField() = orderLabel.find(this)?.let { substring(0, it.range.first).trim() } ?: this

internal object BankNoticeRows {
    /** 一笔的详情可能换行，只有多行各自带动账金额时才拆开，绝不把不同 textLines 拼成一笔。 */
    fun read(payload: NotificationPayload, reject: Regex, hasAmount: (String) -> Boolean): List<BankNoticeRow> {
        val rows = payload.textLines.filter(String::isNotBlank).ifEmpty { listOf(payload.text) }
            .flatMap { raw ->
                val body = raw.trim().bankText()
                val lines = body.lines()
                val entries = lines.filter(hasAmount)
                if (entries.size <= 1) return@flatMap listOf(body)
                // 单独一行的失败或验证码无法归属到某笔。保留这份正文交给原规则拒绝，其他 textLines 独立处理。
                val unsafe = lines.size != entries.size && body.withoutBankSafetyFooter().lineSequence().any { line ->
                    (reject.containsMatchIn(line) || bankPromotion.containsMatchIn(line)) && !hasAmount(line)
                }
                if (unsafe) listOf(body) else entries
            }.filter(String::isNotBlank)
            .map { BankNoticeRow(it, parseTime(it, payload.postTime)) }
        if (rows.size < 2) return rows
        val totals = rows.mapNotNull { it.time?.bodyHash }.groupingBy { it }.eachCount()
        val seen = mutableMapOf<String, Int>()
        return rows.map { row ->
            val time = row.time ?: return@map row
            val index = seen[time.bodyHash] ?: 0
            seen[time.bodyHash] = index + 1
            row.copy(time = time.copy(occurrence = index, multiplicity = totals.getValue(time.bodyHash), folded = true))
        }
    }

    private val clock = Regex(
        """(?<!\d)(?<!\d:)(\d{1,2})\s*(?::\s*(\d{2})(?:\s*:\s*(\d{2}))?|[时点]\s*(\d{1,2})分(?:\s*(\d{1,2})秒)?)(?!\d|\s*:)""")
    private val chineseDate = Regex("""(?<![\d年])(?:(\d{4})\s*年\s*)?(\d{1,2})\s*月\s*(\d{1,2})\s*日\s*$""")
    private val numericDate = Regex("""(?<![\d./-])(?:(\d{4})([./-]))?(\d{1,2})([./-])(\d{1,2})(?:\s+|T)$""")
    private val explicitTime = Regex("""(?:交易|动账|消费|付款|支付|扣款|入账|到账|退款|转账|发生)时间\s*[:为]?\s*$""")
    private val action = Regex(
        """消费|支付|付款|扣款|扣收|扣费|扣划|扣除|扣账|代扣|支出|取款|取现|缴费|退款|退货|冲正|退回|退汇|退费|""" +
            """存入|收入|入账|入帐|到账|转入|转出|汇入|汇出|代发|借记|贷记|入金|收款|转存|收妥|交易|动账""")
    private val unrelated = Regex(
        """截止|截至|到期|有效期|还款日|最晚|活动|促销|优惠|领取|积分|抽奖|预约|预计|将于|登录|验证码|提醒时间|""" +
            """原交易|原消费|原支付|营业|开店|开放时间|服务时间|推广|限时|下单时间|通知时间|发送时间""")
    private val prefix = Regex("""^(?:(?:【|\[)?(?:银行卡|动账|账户变动|交易|消费|账务变动)(?:通知|提醒)(?:】|])?[:：]?)+""")
    private val order = Regex("""$ORDER_LABEL\s*[:：为]?\s*([A-Za-z0-9][A-Za-z0-9_-]{2,79})(?=$|[\s，,。；;、|】\]）)])""")

    private fun parseTime(body: String, postedAt: Long): BankNoticeTime? {
        val text = body.replace('：', ':')
        val match = clock.findAll(text).singleOrNull() ?: return null
        val before = text.substring(0, match.range.first)
        val after = text.substring(match.range.last + 1)
        val cn = chineseDate.find(before)
        val numeric = numericDate.find(before)
        val date = cn ?: numeric
        val lead = before.substring(0, date?.range?.first ?: before.length).trimEnd()
        if (unrelated.containsMatchIn(lead.takeLast(24)) || after.trimStart().startsWith("前")) return null
        val labelled = explicitTime.containsMatchIn(lead)
        if (!labelled && !action.containsMatchIn(after.take(64))) return null
        if (date == null && !labelled && !lead.endsWith("于")) return null
        val zone = LedgerZone.current
        val posted = Instant.ofEpochMilli(postedAt).atZone(zone)
        val today = posted.toLocalDate()
        val parts = match.groupValues
        val seconds = parts[3].ifEmpty { parts[5] }
        val at = try {
            val time = LocalTime.of(parts[1].toInt(), parts[2].ifEmpty { parts[4] }.toInt(), seconds.toIntOrNull() ?: 0)
            val day = if (date != null) {
                val values = date.groupValues
                if (numeric != null && values[2].isNotEmpty() && values[2] != values[4]) return null
                val month = values[if (cn != null) 2 else 3].toInt()
                val dayOfMonth = values[if (cn != null) 3 else 5].toInt()
                val year = values[1].toIntOrNull() ?: if (month > today.monthValue) today.year - 1 else today.year
                LocalDate.of(year, month, dayOfMonth)
            } else {
                // 无日期只接受刚刚发生的交易，允许 23:59 在次日零点送达。
                if (time > posted.toLocalTime()) today.minusDays(1) else today
            }
            val local = day.atTime(time)
            val offset = zone.rules.getValidOffsets(local).singleOrNull() ?: return null
            local.toInstant(offset).toEpochMilli()
        } catch (_: DateTimeException) {
            return null
        }
        val maxAge = if (date == null) 15 * 60_000L else 48 * 3_600_000L
        if (at <= 0 || at > postedAt || postedAt - at > maxAge) return null
        val normalized = body.filterNot(Char::isWhitespace).replaceFirst(prefix, "")
        val orderId = order.findAll(body).singleOrNull()?.groupValues?.get(1)
        return BankNoticeTime(
            postedAt = postedAt,
            hasSeconds = seconds.isNotEmpty(),
            bodyHash = DedupHash.sha256Hex(normalized),
            orderHash = orderId?.let { DedupHash.sha256Hex(it) },
            occurredAt = if (seconds.isEmpty() && postedAt - at < 60_000L) postedAt else at,
        )
    }
}
