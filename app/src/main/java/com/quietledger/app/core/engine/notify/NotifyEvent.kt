package com.quietledger.app.core.engine.notify

import com.quietledger.app.core.engine.cmb.CmbQueryParser
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.model.PendingSignal

/** 统一裁决结果。白名单外、非目标文案、金额非法一律不产出，**绝不产出半成品对象**。 */
sealed interface NotifyEvent {

    data class BankMovement(
        val bank: BankApp,
        val cardLast4: String?,
        val kind: Kind,
        val amountCents: Long,
        val merchantRaw: String,
        val channel: PayChannel?,
        val occurredAt: Long,
        val noticeTime: BankNoticeTime? = null,
    ) : NotifyEvent {
        enum class Kind { DEBIT, CREDIT, REFUND }
    }

    /** 招行扣款：正整数分。 */
    data class CmbDebit(
        val cardLast4: String,
        val amountCents: Long,
        val merchantRaw: String,
        val occurredAt: Long,
        val packageName: String,
        val isRepayment: Boolean = false,
        val channel: CmbQueryParser.Channel = CmbQueryParser.paymentChannel(merchantRaw),
        val noticeTime: BankNoticeTime? = null,
    ) : NotifyEvent

    /** 招行入账（工资、报销、转账入账等，排除退款/冲正以免虚增净收入）：正整数分。 */
    data class CmbCredit(
        val cardLast4: String,
        val amountCents: Long,
        val merchantRaw: String,
        val occurredAt: Long,
        val packageName: String,
        val noticeTime: BankNoticeTime? = null,
    ) : NotifyEvent

    /** 招行退款 / 退货 / 冲正：正整数分，落库时按同卡原支出冲销，不计收入。 */
    data class CmbRefund(
        val cardLast4: String,
        val amountCents: Long,
        val merchantRaw: String,
        val occurredAt: Long,
        val packageName: String,
        val noticeTime: BankNoticeTime? = null,
    ) : NotifyEvent

    /**
     * 京东金融（`com.jd.jrapp`）退款通知：`您使用【微信】支付的订单于…退款19.90元`。
     * [channel] 是括号里的原文（「微信」「招商银行储蓄卡(4601)」），[cardLast4] 仅银行卡渠道有值。
     */
    data class JdFinanceRefund(
        val channel: String,
        val cardLast4: String?,
        val amountCents: Long,
        val occurredAt: Long,
        val packageName: String
    ) : NotifyEvent

    /** 电商无金额信号：只表达「刚在哪个平台支付过」，由融合引擎做 ±15s 关联。 */
    data class EcommerceSignal(val signal: PendingSignal) : NotifyEvent
}
