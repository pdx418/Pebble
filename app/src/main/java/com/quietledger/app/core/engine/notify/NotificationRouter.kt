package com.quietledger.app.core.engine.notify

/**
 * 阶段 9 的采集总闸：**第一行**校验包名白名单，命中后按平台分流；白名单外调用方不得再读任何字段。
 * 折叠通知可能含多笔扣款，**落库链路必须走 [routeAll]**。
 */
object NotificationRouter {

    /** 逐条分发：折叠通知里的 N 笔扣款产出 N 个事件，绝不合并、绝不丢第二笔。 */
    fun routeAll(payload: NotificationPayload): List<NotifyEvent> {
        if (!PackageWhitelist.isAllowed(payload.packageName)) return emptyList()
        BankApp.forPackage(payload.packageName)?.let { return BankNotificationParser.parse(payload, it) }
        if (PackageWhitelist.isCmb(payload.packageName)) return CmbParser.parseAll(payload)
        if (payload.combinedText.isBlank()) return emptyList()
        if (payload.packageName == PackageWhitelist.JD_FINANCE) return listOfNotNull(JdFinanceParser.parse(payload))
        if (payload.packageName in PackageWhitelist.ECOMMERCE_PACKAGES) {
            return listOfNotNull(EcommerceParser.parse(payload))
        }
        // 云闪付 / 微信 / 支付宝留待后续阶段，本阶段不产出事件。
        return emptyList()
    }

    /** 单条便捷入口；折叠多笔时只返回第一条。 */
    fun route(payload: NotificationPayload): NotifyEvent? = routeAll(payload).firstOrNull()
}
