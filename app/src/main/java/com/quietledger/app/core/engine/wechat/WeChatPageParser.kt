package com.quietledger.app.core.engine.wechat

import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 微信收银台暂存快照（仅内存暂存 15 秒，待真正弹出成功页或已传送 Toast 才落账）。
 */
data class PendingWeChatCheckout(
    val amountCents: Long,
    val counterparty: String,
    val method: String,
    val isRedPacket: Boolean,
    val isTransfer: Boolean,
    val capturedAt: Long,
)

/**
 * SPEC §3.3 第 2 层：微信「支付成功 / 收款成功 / 红包详情 / 收银台弹窗」文本流解析，纯函数、零 Android 依赖。
 * 统一对副本做繁→简归一后识别要素，同时保留原始商户/好友昵称用于展示。
 */
object WeChatPageParser {
    private val PAGE_ZONE: ZoneId get() = LedgerZone.current
    private val YUAN = Regex("[¥￥]\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)")
    private val YUAN_SUFFIX = Regex("([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*元")
    private val ACTUAL_PAID = Regex("(?:实付金额|实付款|实付|实际支付)\\s*[:：]?\\s*[¥￥]?\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*元?")
    private val INLINE_DISCOUNT = Regex("(?:已优惠|随机立减|立减|优惠|满减|抵扣|券减)\\s*[:：]?\\s*[¥￥]?\\s*[0-9][0-9,]*(?:\\.[0-9]{1,2})?\\s*元?")
    private val MERCHANT = Regex("(?:商户名称|商户全称|商户|支付给|收款方|转账人|转账给|付款给|对方)\\s*[:：]?\\s*([^\\s，,。;；、]+)")
    private val WAITING_RECEIVE = Regex("待\\s*(.+?)\\s*确认收款")
    private val TRANSFER_TO = Regex("向\\s*(.+?)\\s*转账")
    private val TRANSFER_GIVE = Regex("转账给\\s*([^\\s，,。;；、]+)")
    private val RED_PACKET_OWNER = Regex("(.+?)的红包")
    private val METHOD = Regex("(?:支付方式|付款方式|扣款方式)\\s*[:：]?\\s*([^\\s，,。;；、]+)")
    private val INLINE = Regex("(?:微信转账|微信红包)\\s*[-—:：]?\\s*([^\\s，,。;；、]+)")
    private val TIME = Regex("(?<![\\d/-])(?:(\\d{4})[/-])?(\\d{1,2})[/-](\\d{1,2})[ T](\\d{1,2}):(\\d{2})(?::(\\d{2}))?")
    private val MONTH_DAY = Regex("(\\d{1,2})月(\\d{1,2})日")
    private val RECEIVED_LABEL = Regex("""收款[时時][间間]""")
    private val RECEIVED_AT = Regex(
        """收款[时時][间間][\s，,：:、]*(?:(\d{4})\s*[年/-]\s*)?(\d{1,2})\s*[月/-]\s*(\d{1,2})""" +
            """(?:\s*日\s*|[ T]+)(\d{1,2})[:：](\d{2})(?:[:：](\d{2}))?(?![\d:：])""",
    )
    private val HOME_TAB = Regex("""(?:^|[\s,，、])(微信|通讯录|发现|我)(?=$|[\s,，、(（])""")
    private val TRANSFER_PREVIEW = Regex("""[\[【]\s*(?:微信)?转账\s*[\]】]""")

    private val PAY_SUCCESS = listOf("支付成功", "付款成功", "已支付", "扣款成功")
    private val RECEIPT = listOf("已收款", "收款成功", "收款到账")
    private val RED_PACKET = listOf("已存入零钱", "红包详情", "拆开红包")
    private val REFUND = listOf("退款", "过期退还", "已退回", "原路退回")

    /** 页面级硬噪声：整页属于账单汇总/消费报告而非单笔支付成功页。 */
    private val PAGE_NOISE = listOf("汇总", "凭证", "本月", "消费报告")

    /** 普通聊天窗口独有文案（按繁转简后匹配）：出现任一条即判定处于聊天窗而非单笔支付/收款详情页。 */
    private val CHAT_CONVERSATION_MARKERS = listOf(
        "按住说话", "按住 说话", "可按住 转为文字", "可按住转为文字", "按住 转为文字",
        "聊天信息", "聊天讯息", "更多功能按钮", "切换语音", "切换键盘",
        "已被接收", "已被领取", "通话时长",
    )

    /** 节点级促销/底栏噪声：只丢弃包含这些词的单个节点，避免真实支付成功页底部的「支付有优惠 / 立减 / 点击查看」误杀整页。 */
    private val NODE_PROMO_NOISE = listOf("立减", "优惠", "满减", "抽奖", "待领取", "点击查看", "查看账单")
    private val CARD_WORDS = listOf("银行", "銀行", "储蓄卡", "借记卡", "借記卡", "信用卡", "尾号")

    private val STANDALONE_EXCLUDE_WORDS = setOf(
        "完成", "确定", "返回", "关闭", "更换", "付款方式", "支付方式", "扣款方式",
        "余额", "零钱", "零钱通", "银行卡", "储蓄卡", "信用卡", "微信支付",
        "微信红包", "微信转账", "确认收款", "付款成功", "支付成功", "已支付",
        "扣款成功", "收款方备注", "付款金额", "实付金额", "交易单号", "支付时间",
        "查看账单", "查看零钱", "消费报告", "使用密码", "付款", "Weixin Pay",
    )

    private val OFFICIAL_ACCOUNT_CARD_MARKERS = listOf(
        "记账日报", "我的账单", "付款服务", "查看交易详情", "日报设置",
        "可给对方留言", "使用余额支付", "使用零钱支付", "总净资产", "余额本地维护", "收件箱",
    )

    private val COMPOSE_EDIT_MARKERS = listOf(
        "放钱进红包", "塞钱进红包", "新增转账说明", "添加转账说明",
    )

    private val CHAT_RETURN_MARKERS = listOf(
        "聊天讯息", "聊天信息", "你建立了一笔转账", "你发起了一笔转账",
        "恭喜发财", "按住说话", "按住 说话", "可按住 转为文字", "可按住转为文字",
        "微信红包", "微信转账",
    )

    fun debounce(lastChangeAt: Long, now: Long, windowMs: Long = DEBOUNCE_MS): Boolean =
        now >= lastChangeAt && now - lastChangeAt >= windowMs

    fun isBankCardMethod(method: String): Boolean {
        if (method.isBlank()) return false
        val sim = WeChatTextNormalizer.toSimplified(method)
        return CARD_WORDS.any(sim::contains)
    }

    /** 发红包/转账编辑页特征：从收银台取消回到编辑页时用于清除暂存、绝不入账。 */
    fun isComposeOrEditPage(texts: List<String>): Boolean {
        if (texts.isEmpty()) return false
        val simJoined = texts.map { WeChatTextNormalizer.toSimplified(it.trim()) }
            .filter(String::isNotEmpty)
            .joinToString(" ")
        return COMPOSE_EDIT_MARKERS.any(simJoined::contains)
    }

    internal fun hasChatControls(texts: List<String>) = texts.any { raw ->
        val label = WeChatTextNormalizer.toSimplified(raw)
        CHAT_CONVERSATION_MARKERS.any(label::contains)
    }

    /** 返回微信聊天窗特征（如发完红包/秒点完成直接跳回聊天窗，不含编辑页与官方账单卡片）。 */
    fun isReturnedToChatWindow(texts: List<String>): Boolean {
        val rawTrimmed = texts.map(String::trim).filter(String::isNotEmpty)
        if (rawTrimmed.isEmpty()) return false
        if (isComposeOrEditPage(rawTrimmed)) return false
        val simJoined = rawTrimmed.map(WeChatTextNormalizer::toSimplified).joinToString(" ")
        if (OFFICIAL_ACCOUNT_CARD_MARKERS.any(simJoined::contains)) return false
        if (WeChatBillParser.isReportOrStatsPage(rawTrimmed)) return false
        if (pageOf(simJoined) != null) return false
        if (WeChatBillParser.looksLikeBillPage(rawTrimmed)) return false
        if (parseCheckoutSheet(rawTrimmed, 1L) != null) return false
        return CHAT_RETURN_MARKERS.any(simJoined::contains)
    }

    /** 微信确认付款弹窗解析：兼容 `付款方式` 旧节点与 `Weixin Pay` 实机节点树，非收银台弹窗返回 null。 */
    fun parseCheckoutSheet(texts: List<String>, now: Long): PendingWeChatCheckout? {
        if (now <= 0L) return null
        val rawTrimmed = texts.map(String::trim).filter(String::isNotEmpty)
        if (rawTrimmed.isEmpty()) return null
        val simTrimmed = rawTrimmed.map(WeChatTextNormalizer::toSimplified)
        val simJoined = simTrimmed.joinToString(" ")
        val rawJoined = rawTrimmed.joinToString(" ")
        if (PAGE_NOISE.any(simJoined::contains)) return null
        if (WeChatBillParser.isReportOrStatsPage(rawTrimmed)) return null
        if (OFFICIAL_ACCOUNT_CARD_MARKERS.any(simJoined::contains)) return null
        if (isComposeOrEditPage(rawTrimmed)) return null
        // 必须是未完成支付前的收银台弹窗，不能把支付成功/收款/退款页误认作收银台
        if (pageOf(simJoined) != null) return null

        val hasMethodAnchor = simTrimmed.any {
            it.contains("付款方式") || it.contains("支付方式") || it.contains("扣款方式")
        }
        val hasConfirmAnchor = simJoined.contains("付款") ||
            simJoined.contains("使用密码") ||
            simJoined.contains("确认支付") ||
            simJoined.contains("立即支付") ||
            simJoined.contains("塞钱进红包")
        val hasWeixinPayAnchor = rawTrimmed.any { it.contains("Weixin Pay", ignoreCase = true) }

        val amountCents = extractAmountCents(simJoined) ?: return null
        val method = extractMethod(simTrimmed)
        val isRedPacket = simJoined.contains("微信红包") || simJoined.contains("发红包") || simJoined.contains("塞钱进红包")
        val isTransfer = simJoined.contains("转账") || TRANSFER_TO.containsMatchIn(simJoined)

        val counterparty = extractSlice(TRANSFER_TO, simJoined, rawJoined)
            ?: extractSlice(TRANSFER_GIVE, simJoined, rawJoined)
            ?: extractSlice(MERCHANT, simJoined, rawJoined)
            ?: extractSlice(INLINE, simJoined, rawJoined)?.takeUnless(::isInvalidCounterparty)
            ?: rawTrimmed.firstOrNull { line ->
                val sim = WeChatTextNormalizer.toSimplified(line)
                !line.equals("Weixin Pay", ignoreCase = true) &&
                    !isInvalidCounterparty(line) &&
                    !YUAN.containsMatchIn(sim) &&
                    !YUAN_SUFFIX.containsMatchIn(sim) &&
                    !sim.contains("付款方式") &&
                    !sim.contains("支付方式") &&
                    !CARD_WORDS.any(sim::contains)
            }?.takeIf { hasWeixinPayAnchor && !isRedPacket && !isTransfer }
            ?: ""

        val matchedLegacySheet = hasMethodAnchor && hasConfirmAnchor
        val matchedWeixinPaySheet = hasWeixinPayAnchor && (isRedPacket || isTransfer || counterparty.isNotEmpty())
        if (!matchedLegacySheet && !matchedWeixinPaySheet) return null

        return PendingWeChatCheckout(
            amountCents = amountCents,
            counterparty = counterparty,
            method = method,
            isRedPacket = isRedPacket,
            isTransfer = isTransfer,
            capturedAt = now,
        )
    }

    /** 兼容对外入口（无暂存兜底）。 */
    fun parse(texts: List<String>, occurredAt: Long): WeChatPageEvent? =
        parse(texts = texts, occurredAt = occurredAt, pendingCheckout = null, referenceNowMillis = occurredAt)

    /** 三页统一入口（支持繁→简归一 + 无前缀页面提取 + 收银台暂存补全）。 */
    internal fun parse(
        texts: List<String>,
        occurredAt: Long,
        pendingCheckout: PendingWeChatCheckout? = null,
        referenceNowMillis: Long = occurredAt,
    ): WeChatPageEvent? {
        if (occurredAt <= 0L) return null
        val rawTrimmed = texts.map(String::trim).filter(String::isNotEmpty)
        if (rawTrimmed.isEmpty()) return null
        if (WeChatBillParser.hasNonBillMarker(rawTrimmed) || WeChatBillParser.isReportOrStatsPage(rawTrimmed)) return null
        val simTrimmed = rawTrimmed.map(WeChatTextNormalizer::toSimplified)
        val simFull = simTrimmed.joinToString(" ")
        if (PAGE_NOISE.any(simFull::contains)) return null
        if (CHAT_CONVERSATION_MARKERS.any(simFull::contains)) return null
        // 剥离单节点促销/底栏文案（保留含核心锚点节点），raw 与 sim 保持严格 1 对 1 下标同步
        val keepIndices = simTrimmed.indices.filterNot { idx ->
            val simNode = simTrimmed[idx]
            NODE_PROMO_NOISE.any(simNode::contains) && pageOf(simNode) == null && !ACTUAL_PAID.containsMatchIn(simNode)
        }
        val rawClean = keepIndices.map { rawTrimmed[it] }
        val simClean = keepIndices.map { simTrimmed[it] }
        val simText = simClean.joinToString(" ")
        val rawText = rawClean.joinToString(" ")
        if (simText.isBlank()) return null

        val page = pageOf(simText) ?: return null
        val kind = kindOf(page, simText, pendingCheckout)
        val timedReceipt = page == WeChatPageKind.RECEIPT && RECEIVED_LABEL.containsMatchIn(simText)
        // 会话预览和另一行的金额、红包提示可能同时出现在窗口中。
        if ((page == WeChatPageKind.RECEIPT || page == WeChatPageKind.RED_PACKET) && isReceiptPreview(simFull)) return null
        if (page == WeChatPageKind.RECEIPT) {
            if ("对方已收款" in simText || "對方已收款" in simText) return null
            // 详情渲染中可能只读到上半页或转账时间。旧版带明确转账人的收款页仍可即时入账。
            if (!timedReceipt && ("转账时" in simText || "你已收款" in simText ||
                    (kind == PaymentKind.TRANSFER_IN && "转账人" !in simText))) return null
        }
        val explicitTimeMillis = if (timedReceipt) {
            receiptTimeMillis(simText, referenceNowMillis) ?: return null
        } else {
            extractExplicitTimeMillis(rawTrimmed, referenceNowMillis)
        }
        if (explicitTimeMillis != null && explicitTimeMillis < referenceNowMillis - HISTORICAL_CUTOFF_MS) return null
        val amountCents = extractAmountCents(simText)
            ?: pendingCheckout?.takeIf { page == WeChatPageKind.PAY_SUCCESS }?.amountCents
            ?: return null
        if (timedReceipt && hasConflictingAmount(simText, amountCents)) return null

        val parsedMethod = extractMethod(simClean)
        val effectiveMethod = parsedMethod.ifBlank {
            if (page == WeChatPageKind.PAY_SUCCESS) pendingCheckout?.method.orEmpty() else ""
        }
        if (page == WeChatPageKind.PAY_SUCCESS && isBankCardMethod(effectiveMethod)) return null

        val counterparty = extractCounterparty(page, simClean, rawClean, simText, rawText, pendingCheckout)
            ?: return null

        return WeChatPageEvent(page, kind, amountCents, counterparty, effectiveMethod, explicitTimeMillis ?: occurredAt)
    }

    private fun extractCounterparty(
        page: WeChatPageKind,
        simClean: List<String>,
        rawClean: List<String>,
        simText: String,
        rawText: String,
        pendingCheckout: PendingWeChatCheckout?,
    ): String? {
        extractSlice(MERCHANT, simText, rawText)?.takeUnless(::isInvalidCounterparty)?.let { return it }
        extractSlice(INLINE, simText, rawText)?.takeUnless(::isInvalidCounterparty)?.let { return it }
        extractSlice(WAITING_RECEIVE, simText, rawText)?.takeUnless(::isInvalidCounterparty)?.let { return it }

        if (page == WeChatPageKind.RED_PACKET) {
            for (i in simClean.indices) {
                val m = RED_PACKET_OWNER.find(simClean[i]) ?: continue
                val grp = m.groups[1] ?: continue
                val candidate = rawClean[i].substring(grp.range.first, grp.range.last + 1)
                    .trim()
                    .removePrefix("来自")
                    .removePrefix("來自")
                    .trim()
                if (candidate.isNotBlank()) return candidate
            }
        }

        if (page == WeChatPageKind.PAY_SUCCESS) {
            extractStandaloneMerchantBetweenAnchorAndAmount(simClean, rawClean)?.let { return it }
            val pendingCp = pendingCheckout?.counterparty?.trim().orEmpty()
            if (pendingCp.isNotEmpty()) return pendingCp
            return null
        }

        return when (page) {
            WeChatPageKind.RED_PACKET -> "微信红包"
            WeChatPageKind.RECEIPT -> "微信转账"
            WeChatPageKind.REFUND -> null
            WeChatPageKind.PAY_SUCCESS -> null
        }
    }

    private fun extractStandaloneMerchantBetweenAnchorAndAmount(
        simClean: List<String>,
        rawClean: List<String>,
    ): String? {
        val anchorIdx = simClean.indexOfFirst { line -> PAY_SUCCESS.any(line::contains) }
        if (anchorIdx < 0) return null
        val amountIdx = simClean.indices.firstOrNull { idx ->
            idx > anchorIdx && !INLINE_DISCOUNT.containsMatchIn(simClean[idx]) &&
                (YUAN.containsMatchIn(simClean[idx]) || YUAN_SUFFIX.containsMatchIn(simClean[idx]))
        } ?: return null

        for (i in (anchorIdx + 1) until amountIdx) {
            val sim = simClean[i].trim()
            if (sim.isEmpty()) continue
            if (sim in STANDALONE_EXCLUDE_WORDS) continue
            if (PAY_SUCCESS.any(sim::contains) || RECEIPT.any(sim::contains) ||
                RED_PACKET.any(sim::contains) || REFUND.any(sim::contains)
            ) continue
            if (sim.startsWith("付款方式") || sim.startsWith("支付方式") || sim.startsWith("扣款方式")) continue
            if (sim.startsWith("待") && sim.endsWith("确认收款")) continue
            if (TIME.containsMatchIn(sim) || YUAN.containsMatchIn(sim) || YUAN_SUFFIX.containsMatchIn(sim)) continue
            if (sim.all { it.isDigit() || it == '.' || it == ',' || it == '¥' || it == '￥' }) continue
            return rawClean[i].trim()
        }
        return null
    }

    private fun extractMethod(simLines: List<String>): String {
        val joined = simLines.joinToString(" ")
        val direct = METHOD.find(joined)?.groupValues?.get(1)?.trim().orEmpty()
        if (direct.isNotEmpty() && direct !in METHOD_SKIP_TOKENS) return direct

        val anchorIdx = simLines.indexOfFirst {
            it.contains("付款方式") || it.contains("支付方式") || it.contains("扣款方式")
        }
        if (anchorIdx >= 0) {
            for (i in (anchorIdx + 1)..minOf(anchorIdx + 2, simLines.lastIndex)) {
                val cand = simLines[i].trim()
                if (cand.isNotEmpty() && cand !in METHOD_SKIP_TOKENS &&
                    !YUAN.containsMatchIn(cand) && cand != "付款" && cand != "使用密码"
                ) {
                    return cand
                }
            }
        }
        return ""
    }

    private val METHOD_SKIP_TOKENS = setOf(">", "›", "〉", "更换", "修改", ":")

    private fun isInvalidCounterparty(candidate: String): Boolean {
        val sim = WeChatTextNormalizer.toSimplified(candidate.trim())
        if (sim.isEmpty()) return true
        if (sim in STANDALONE_EXCLUDE_WORDS) return true
        if (sim.startsWith("¥") || sim.startsWith("￥") || YUAN.containsMatchIn(sim) || YUAN_SUFFIX.containsMatchIn(sim)) {
            return true
        }
        return sim.all { it.isDigit() || it == '.' || it == ',' }
    }

    private fun extractSlice(regex: Regex, simText: String, rawText: String): String? {
        val m = regex.find(simText) ?: return null
        val grp = m.groups[1] ?: return null
        val first = grp.range.first
        val lastExclusive = grp.range.last + 1
        if (first < 0 || lastExclusive > rawText.length || first >= lastExclusive) return null
        return rawText.substring(first, lastExclusive).trim().takeIf { it.isNotEmpty() }
    }

    private fun extractAmountCents(simText: String): Long? {
        ACTUAL_PAID.find(simText)?.groupValues?.get(1)?.let(Money::fromYuan)?.takeIf { it > 0L }?.let { return it }
        val cleaned = INLINE_DISCOUNT.replace(simText, " ")
        return (YUAN.find(cleaned) ?: YUAN_SUFFIX.find(cleaned))
            ?.groupValues?.get(1)?.let(Money::fromYuan)?.takeIf { it > 0L }
    }

    private fun isReceiptPreview(text: String): Boolean {
        if (TRANSFER_PREVIEW.containsMatchIn(text)) return true
        val tabs = HOME_TAB.findAll(text).map { it.groupValues[1] }.toSet()
        return tabs.size >= 2 && ("通讯录" in tabs || "发现" in tabs)
    }

    // 同一金额在详情的文字和无障碍描述中可能各出现一次。金额冲突时交给账单同步。
    private fun hasConflictingAmount(text: String, expected: Long): Boolean =
        (YUAN.findAll(text) + YUAN_SUFFIX.findAll(text)).any { Money.fromYuan(it.groupValues[1]) != expected }

    fun pageOf(text: String): WeChatPageKind? {
        val sim = WeChatTextNormalizer.toSimplified(text)
        return when {
            REFUND.any(sim::contains) -> WeChatPageKind.REFUND
            "你已收款" in sim && "已存入零钱" in sim -> WeChatPageKind.RECEIPT
            RED_PACKET.any(sim::contains) -> WeChatPageKind.RED_PACKET
            RECEIPT.any(sim::contains) -> WeChatPageKind.RECEIPT
            PAY_SUCCESS.any(sim::contains) -> WeChatPageKind.PAY_SUCCESS
            else -> null
        }
    }

    /** 收发三态（SPEC §3.3）：发出红包/转账 → EXPENSE；收到/拆红包 → INCOME；一律 `social_transfer`。 */
    fun kindOf(page: WeChatPageKind, text: String): PaymentKind =
        kindOf(page, text, pendingCheckout = null)

    private fun kindOf(
        page: WeChatPageKind,
        text: String,
        pendingCheckout: PendingWeChatCheckout?,
    ): PaymentKind {
        val sim = WeChatTextNormalizer.toSimplified(text)
        return when (page) {
            WeChatPageKind.REFUND -> PaymentKind.REFUND
            WeChatPageKind.RED_PACKET -> PaymentKind.RED_PACKET_IN
            WeChatPageKind.RECEIPT -> if ("转账" in sim || "你已收款" in sim) PaymentKind.TRANSFER_IN else PaymentKind.RECEIPT_IN
            WeChatPageKind.PAY_SUCCESS -> when {
                sim.contains("红包") || pendingCheckout?.isRedPacket == true -> PaymentKind.RED_PACKET_OUT
                sim.contains("转账") || sim.contains("确认收款") || pendingCheckout?.isTransfer == true -> PaymentKind.TRANSFER_OUT
                else -> PaymentKind.PAYMENT
            }
        }
    }

    internal fun hasReceiptTime(texts: List<String>): Boolean = texts.any(RECEIVED_LABEL::containsMatchIn)

    /** 收款详情通常先展示转账时间。只接受紧跟收款标签的值，兼容标签、日期、时分秒分属不同节点。 */
    private fun receiptTimeMillis(text: String, reference: Long): Long? {
        val today = LedgerZone.localDateOf(reference)
        var received: Long? = null
        for (match in RECEIVED_AT.findAll(text.replace('\u00a0', ' ').replace('\u202f', ' '))) {
            val (year, month, day, hour, minute, second) = match.destructured
            val m = month.toInt()
            val y = year.toIntOrNull() ?: if (m > today.monthValue) today.year - 1 else today.year
            val at = runCatching {
                LocalDateTime.of(y, m, day.toInt(), hour.toInt(), minute.toInt(), second.toIntOrNull() ?: 0)
                    .atZone(PAGE_ZONE).toInstant().toEpochMilli()
            }.getOrNull() ?: return null
            if (at <= 0L || at > reference || (received != null && received != at)) return null
            received = at
        }
        return received
    }

    fun occurredAtOf(texts: List<String>, fallback: Long): Long {
        if (hasReceiptTime(texts)) {
            val joined = texts.joinToString(" ")
            if (pageOf(joined) == WeChatPageKind.RECEIPT) return receiptTimeMillis(joined, fallback) ?: fallback
        }
        return extractExplicitTimeMillis(texts, fallback) ?: fallback
    }

    private fun extractExplicitTimeMillis(texts: List<String>, referenceMillis: Long? = null): Long? {
        val m = texts.asSequence().mapNotNull { TIME.find(it) }.firstOrNull()?.groupValues ?: return null
        val defaultYear = referenceMillis?.takeIf { it > 0L }
            ?.let { Instant.ofEpochMilli(it).atZone(PAGE_ZONE).year }
            ?: LocalDate.now(PAGE_ZONE).year
        return runCatching {
            LocalDateTime.of(
                m[1].ifBlank { defaultYear.toString() }.toInt(),
                m[2].toInt(),
                m[3].toInt(),
                m[4].toInt(),
                m[5].toInt(),
                m[6].ifBlank { "0" }.toInt().coerceIn(0, 59),
            ).atZone(PAGE_ZONE).toInstant().toEpochMilli()
        }.getOrNull()?.takeIf { it > 0L }
    }

    /** 账单页日界：该日北京时间 00:00 的 UTC 毫秒，供「日界 + 时分」拼出真实时刻。 */
    fun dayStart(dayHint: String, pageAt: Long): Long? {
        val today = LocalDateTime.ofInstant(Instant.ofEpochMilli(pageAt), PAGE_ZONE).toLocalDate()
        return (dateOf(dayHint, today) ?: return null).atStartOfDay(PAGE_ZONE).toInstant().toEpochMilli()
    }

    private fun dateOf(dayHint: String, today: LocalDate): LocalDate? {
        val text = WeChatTextNormalizer.toSimplified(dayHint.trim())
        if (text == "今天") return today
        if (text == "昨天") return today.minusDays(1)
        val m = MONTH_DAY.find(text) ?: return null
        return runCatching { LocalDate.of(today.year, m.groupValues[1].toInt(), m.groupValues[2].toInt()) }.getOrNull()
    }

    const val DEBOUNCE_MS: Long = 800L
    private const val HISTORICAL_CUTOFF_MS: Long = 24L * 3_600_000L
}
