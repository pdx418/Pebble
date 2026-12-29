package com.quietledger.app.core.engine.campus

/** 仅供银行和支付钱包识别旧账本中的充值去向。 */
object CampusTransferRules {
    val rechargeKeywords: List<String> = listOf("充值", "圈款", "缴费服务大厅", "统一支付平台", "东北大学", "校园卡")
    private val legacyDestinations = listOf("校园卡充值", "一卡通充值", "东北大学", "缴费服务大厅", "统一支付平台")
    private val otherTransfers = listOf("余额充值", "支付宝充值", "零钱充值", "花呗还款")

    fun isRechargeMerchant(merchant: String): Boolean = rechargeKeywords.any { merchant.contains(it) }

    /** 银行扣款和支付宝付款只在能识别旧账户去向时才按内部转账处理。 */
    internal fun isLegacyTopUp(merchant: String): Boolean =
        (legacyDestinations.any(merchant::contains) || "校园卡" in merchant || "圈款" in merchant) &&
            otherTransfers.none(merchant::contains)

    /** 没有启用旧账户时，不能把普通学校消费当成向账外账户转账。 */
    fun requiresLegacyAccount(merchant: String): Boolean =
        legacyDestinations.any(merchant::contains) && otherTransfers.none(merchant::contains)
}
