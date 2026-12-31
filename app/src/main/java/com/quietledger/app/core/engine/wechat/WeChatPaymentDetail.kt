package com.quietledger.app.core.engine.wechat

import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import java.time.LocalDateTime
import java.time.ZoneId

/** 仅在一次主动同步内使用。交易单号只生成防重指纹，不写入账本或日志。 */
@ConsistentCopyVisibility
internal data class WeChatPaymentDetail private constructor(
    val paidAt: Long, val cardLast4: String?, val fingerprint: String, val bankName: String?,
    val billKey: String,
) {
    companion object {
        const val CMB = "招商银行"
        private val debit = Regex("""^[-−][¥￥]?([\d,]+(?:\.\d{1,2})?)$""")
        private val card = Regex("""^([\u4e00-\u9fff]{2,20}?)(?:储蓄卡|借记卡|信用卡|一卡通)?[(（](?:\*+|尾号)?(\d{4})[)）]$""")
        private val order = Regex("""\d{16,40}""")
        private val combined = Regex("""^(目前状态|当前状态|支付时间|支付方式|交易单号|商家全称)\s*[:：,，\n]\s*(.+)$""")

        private fun clean(value: String) = WeChatTextNormalizer.toSimplified(value.trim())
            .replace('間', '间').replace('狀', '状').replace('稱', '称').replace('當', '当')
            .replace('記', '记')

        private fun fields(labels: List<String>): List<String> = buildList {
            for (raw in labels) {
                val text = clean(raw).replace("\u200B", "").replace("\u200E", "").replace("\u200F", "")
                if (text.isBlank()) continue
                val pair = combined.matchEntire(text)
                if (pair != null) {
                    add(pair.groupValues[1])
                    add(pair.groupValues[2].trim())
                } else add(text)
            }
        }

        private fun List<String>.field(key: String): String? {
            val i = indices.singleOrNull { this[it].trimEnd(':', '：') == key } ?: return null
            return getOrNull(i + 1)
        }

        private fun List<String>.paidAt(zone: ZoneId): Long? {
            val time = field("支付时间")?.replace('/', '-')?.replace(' ', 'T') ?: return null
            if (time.length != 19) return null
            return runCatching { LocalDateTime.parse(time).atZone(zone).toInstant().toEpochMilli() }.getOrNull()
        }

        /** 用户可能在微信内切到了另一笔交易。缺字段时继续等待，明确不符时放弃返回操作。 */
        fun isOtherPayment(labels: List<String>, row: WeChatBillRow): Boolean {
            val nodes = fields(labels)
            if (nodes.field("支付方式") == null || nodes.field("支付时间") == null) return false
            val amount = nodes.singleOrNull { debit.matches(it) } ?: return false
            if (Money.fromYuan(amount.drop(1).trimStart('¥', '￥')) != row.amountCents) return true
            val time = nodes.paidAt(LedgerZone.current)
            if (time != null && time / 60_000 != row.occurredAt / 60_000) return true
            val header = nodes.getOrNull(nodes.indexOf(amount) - 1) ?: return false
            val fullName = nodes.field("商家全称") ?: return false
            val name = MerchantNormalizer.normalize(clean(row.title))
            return name.isNotBlank() && listOf(header, fullName).none { MerchantNormalizer.normalize(it) == name }
        }

        /** 仅确认处于刚从列表打开的交易详情，不能据此入账。账单本身仍须通过下方的全部核对。 */
        fun isDetailPage(labels: List<String>, row: WeChatBillRow): Boolean {
            val nodes = fields(labels)
            val keys = nodes.mapTo(mutableSetOf()) { it.trimEnd(':', '：') }
            if ("支付时间" !in keys || "支付方式" !in keys) return false
            if ("目前状态" !in keys && "当前状态" !in keys && "交易单号" !in keys &&
                "账单详情" !in keys && "交易详情" !in keys) return false
            return nodes.any { debit.matches(it) && Money.fromYuan(it.drop(1).trimStart('¥', '￥')) == row.amountCents }
        }

        /** 只读取「支付方式」紧邻的值，说明里的“零钱不足”以及收单机构均不是付款凭据。 */
        fun parse(labels: List<String>, row: WeChatBillRow, zone: ZoneId = LedgerZone.current): WeChatPaymentDetail? {
            if (row.kind != PaymentKind.PAYMENT || row.refunded) return null
            val nodes = fields(labels)
            val status = nodes.map { it.trimEnd(':', '：') }.singleOrNull {
                it == "目前状态" || it == "当前状态"
            } ?: return null
            if (nodes.field(status) != "支付成功") return null
            val paidAt = nodes.paidAt(zone) ?: return null
            if (paidAt / 60_000 != row.occurredAt / 60_000) return null
            val amount = nodes.singleOrNull { debit.matches(it) } ?: return null
            if (Money.fromYuan(amount.drop(1).trimStart('¥', '￥')) != row.amountCents) return null
            val name = MerchantNormalizer.normalize(clean(row.title)).takeIf { it.isNotBlank() } ?: return null
            val header = nodes.take(nodes.indexOf(amount)).lastOrNull()
            if (listOfNotNull(header, nodes.field("商家全称")).none { MerchantNormalizer.normalize(it) == name }) return null
            val number = nodes.field("交易单号")?.takeIf(order::matches) ?: return null
            val method = (nodes.field("支付方式") ?: return null).replace(" ", "")
                .replace('國', '国').replace('農', '农').replace('業', '业').replace('郵', '邮')
                .replace('廣', '广').replace('興', '兴').replace('東', '东')
            val fingerprint = DedupHash.sha256Hex("wx-detail", number)
            if (method in setOf("零钱", "微信零钱", "余额", "微信余额", "零钱通"))
                return WeChatPaymentDetail(paidAt, null, fingerprint, null, row.dedupHash)
            val (issuer, tail) = card.matchEntire(method)?.destructured ?: return null
            val bank = when (issuer.removeSuffix("股份有限公司")) {
                CMB, "招行" -> CMB
                else -> BankApp.forName(issuer)?.label ?: return null
            }
            return WeChatPaymentDetail(paidAt, tail, fingerprint, bank, row.dedupHash)
        }
    }
}
