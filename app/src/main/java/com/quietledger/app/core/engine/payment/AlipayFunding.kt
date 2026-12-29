package com.quietledger.app.core.engine.payment

/** 只取支付方式字段，不把商户名里的“银行”“余额”等字样当成付款凭证。 */
data class AlipayFunding(val kind: Kind, val bank: String = "", val last4: String = "") {
    enum class Kind { WALLET, BANK, HUABEI, MIXED, UNKNOWN }

    val hint: String get() = when (kind) {
        Kind.WALLET -> "支付宝余额"
        Kind.HUABEI -> "花呗"
        Kind.BANK -> bank.ifEmpty { "银行卡" } + last4.takeIf { it.isNotEmpty() }?.let { " 尾号$it" }.orEmpty()
        Kind.MIXED -> "组合支付"
        Kind.UNKNOWN -> "未显示付款方式"
    }

    companion object {
        private val suffix = Regex("""(?:尾号\s*[:：]?|[（(＊*]|卡|银行)\s*(\d{4})(?!\d)""")
        private val bankName = Regex("""([一-鿿]{2,10}银行)""")
        private val prefix = Regex("""^.*(?:支付方式|扣款方式|付款方式|支付渠道|付款渠道|使用|通过|成功|来自|退回)[:：]?""")
        private val banks = mapOf("招行" to "招商银行", "建行" to "建设银行", "工行" to "工商银行",
            "农行" to "农业银行", "中行" to "中国银行", "交行" to "交通银行", "邮储" to "邮储银行")

        fun detect(text: String): AlipayFunding {
            val t = text.replace('銀', '银').replace('儲', '储')
                .replace('號', '号').replace('唄', '呗').replace('餘', '余').replace('額', '额')
                .replace('組', '组').replace('寶', '宝')
                .replace('業', '业').replace('農', '农').replace('設', '设').replace('國', '国')
                .replace('郵', '邮').replace('發', '发').replace('聯', '联').replace('廣', '广')
                .replace('東', '东').replace('興', '兴').replace('華', '华')
            val names = bankName.findAll(t).map { it.value.replace(prefix, "") }
                .filter { it.length > 2 }.toList()
            val name = names.firstOrNull() ?: banks.entries.firstOrNull { t.contains(it.key) }?.value.orEmpty()
            val bank = name.isNotEmpty() || listOf("银行", "储蓄卡", "借记卡", "信用卡", "尾号").any(t::contains)
            val wallet = "余额" in t && "余额不足" !in t
            val huabei = "花呗" in t
            return when {
                "组合支付" in t || listOf(bank, wallet, huabei).count { it } > 1 ||
                    (bank && (names.size > 1 || suffix.findAll(t).count() > 1)) -> AlipayFunding(Kind.MIXED)
                bank -> AlipayFunding(Kind.BANK, name, suffix.find(t)?.groupValues?.get(1).orEmpty())
                huabei -> AlipayFunding(Kind.HUABEI)
                wallet -> AlipayFunding(Kind.WALLET)
                else -> AlipayFunding(Kind.UNKNOWN)
            }
        }
    }
}
