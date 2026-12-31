package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.engine.wechat.WeChatBillParser
import com.quietledger.app.core.engine.wechat.WeChatBillRowParser
import com.quietledger.app.core.engine.wechat.WeChatTextNormalizer
import com.quietledger.app.core.engine.wechat.WeChatPageParser

/**
 * 微信自动进入账单页的纯 Kotlin 导航状态机：`我 → 服务/服務 → 钱包/錢包 → 账单/賬單`。
 *
 * 全部节点先经 [WeChatTextNormalizer.toSimplified] 繁简归一并兼容带余额/提示后缀的节点文案
 * （如 `錢包¥41.15`、`零錢 ¥41.15`、`賬單，按鈕`），每一步都要求同时具备至少两个页内锚点词，
 * 避免在聊天窗口或小程序内误点。
 */
object WeChatNavNavigator {

    enum class Target(val labels: List<String>) {
        ME_TAB(listOf("我")),
        SERVICES(listOf("服务", "服務", "支付")),
        WALLET(listOf("钱包", "錢包")),
        BILL(listOf("账单", "賬單")),
    }

    private val SUMMARY_PREFIX_REGEX = Regex("^(?:支出|收入)[¥￥]")

    fun isBillPage(texts: List<String>, nowMillis: Long): Boolean {
        if (WeChatPageParser.hasChatControls(texts) || WeChatBillParser.hasNonBillMarker(texts)) return false
        val rowPage = WeChatBillRowParser.parseNodeRows(texts, nowMillis)
        if (WeChatBillParser.isReportOrStatsPage(texts) && rowPage.rows.isEmpty()) return false
        if (WeChatBillParser.looksLikeBillPage(texts)) return true
        if (rowPage.summaryExpenseCents != null || rowPage.summaryIncomeCents != null || rowPage.rows.size >= 2) {
            return true
        }
        return texts.any { line ->
            val trimmed = WeChatTextNormalizer.toSimplified(line.trim())
            SUMMARY_PREFIX_REGEX.containsMatchIn(trimmed) || trimmed.contains("全部交易")
        }
    }

    fun nextTarget(texts: List<String>, nowMillis: Long): Target? {
        if (texts.isEmpty() || WeChatPageParser.hasChatControls(texts) || isBillPage(texts, nowMillis)) return null
        val simTexts = texts.map { WeChatTextNormalizer.toSimplified(it.trim()) }.filter { it.isNotEmpty() }
        if (simTexts.isEmpty()) return null

        val hasReceivePayCard = simTexts.any { it == "收付款" }
        val hasBill = simTexts.any { s ->
            s == "账单" ||
                ((s.startsWith("账单") || s == "查看账单") && s.length <= 8) ||
                s.startsWith("账单,") ||
                s.startsWith("账单，")
        }
        val hasWalletDetails = simTexts.any { s ->
            s == "零钱" || s.startsWith("零钱¥") || s.startsWith("零钱￥") || s.startsWith("零钱 ") ||
                s == "零钱通" || s.startsWith("零钱通¥") || s.startsWith("零钱通￥") || s.startsWith("零钱通 ") ||
                s == "银行卡" || s.startsWith("银行卡") ||
                s == "亲属卡" || s.startsWith("亲属卡") ||
                s.contains("支付分") || s.contains("分付") ||
                s.contains("安全保障") || s.contains("消费者保护")
        }
        if (hasBill && hasWalletDetails && !hasReceivePayCard) return Target.BILL

        val hasWallet = simTexts.any { s ->
            s == "钱包" || s.startsWith("钱包¥") || s.startsWith("钱包￥") || s.startsWith("钱包 ") ||
                s.startsWith("钱包,") || s.startsWith("钱包，")
        }
        val hasServicesDetails = simTexts.any { s ->
            s == "收付款" ||
                s == "服务" ||
                s.contains("腾讯服务") ||
                s.contains("金融理财") ||
                s.contains("生活服务") ||
                s.contains("交通出行")
        }
        if (hasWallet && hasServicesDetails) return Target.WALLET

        val hasServicesEntry = simTexts.any { s -> s == "服务" || s == "支付" }
        val hasMeDetails = simTexts.any { s ->
            s == "收藏" || s == "朋友圈" || s == "相簿" ||
                s == "卡包" || s.contains("小店") ||
                s == "表情" || s.contains("贴图") ||
                s == "设置" || s == "设定"
        }
        if (hasServicesEntry && hasMeDetails) return Target.SERVICES

        val hasMeTab = simTexts.any { it == "我" }
        val hasMainTabs = simTexts.any { it == "微信" || it == "通讯录" || it == "发现" }
        if (hasMeTab && hasMainTabs) return Target.ME_TAB

        return null
    }
}
