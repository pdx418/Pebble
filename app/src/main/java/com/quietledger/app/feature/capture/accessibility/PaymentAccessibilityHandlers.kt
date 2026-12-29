package com.quietledger.app.feature.capture.accessibility

import android.util.Log
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.engine.wechat.WeChatBillParser
import com.quietledger.app.core.engine.wechat.WeChatBillRowParser
import com.quietledger.app.core.engine.wechat.WeChatPageParser
import com.quietledger.app.core.engine.wechat.WeChatTextNormalizer
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import java.time.ZoneId

/**
 * 微信只读采集处理器（纯 Kotlin，不依赖 Android Service）：
 * - 第 3 层：微信账单明细页（[WeChatBillRowParser] / [WeChatBillParser]）；
 * - 第 2 层：收银台 15 秒暂存 + 支付/转账/扫码成功页 + 收红包/退款页 + 红包 Toast 落闸。
 */
class WeChatAccessibilityHandler {
    data class ScreenCaptureStats(val parsedRows: Int, val inserted: Int)

    private var lastSignature: String = ""
    private var lastChatTitle: String? = null
    private val seenBillStates = mutableSetOf<Pair<String, Boolean>>()

    fun onWindowStateChanged() {
        lastSignature = ""
        seenBillStates.clear()
    }

    suspend fun handleScreen(
        db: AppDatabase,
        texts: List<String>,
        nowMillis: Long,
        lastContentAt: Long,
        isScrolled: Boolean,
        zone: ZoneId = LedgerZone.current,
    ): Int = handleScreenWithStats(db, texts, nowMillis, lastContentAt, isScrolled, zone).inserted

    suspend fun handleScreenWithStats(
        db: AppDatabase,
        texts: List<String>,
        nowMillis: Long,
        lastContentAt: Long,
        isScrolled: Boolean,
        zone: ZoneId = LedgerZone.current,
    ): ScreenCaptureStats {
        if (texts.isEmpty()) return ScreenCaptureStats(0, 0)
        val rowPage = WeChatBillRowParser.parseNodeRows(texts, nowMillis, zone)
        if (rowPage.summaryExpenseCents != null || rowPage.summaryIncomeCents != null || rowPage.rows.size >= 2) {
            // 同一笔转账可在页面停留期间退还。状态更新要重读整页，入库指纹仍沿用原单。
            val fresh = rowPage.rows.count { seenBillStates.add(it.dedupHash to it.refunded) }
            SyncTrace("wechat_screen").event("parsed", "rows" to rowPage.rows.size, "fresh" to fresh,
                "scrolled" to isScrolled, "pageAt" to nowMillis)
            val created = if (fresh == 0) {
                0
            } else {
                // 滚动后第一次看见第 2 笔时，第 1 笔仍要占住原单，不能让新增行再次匹配它。
                val results = WeChatAccessibilityCoordinator.handleBillRows(db, rowPage.rows, nowMillis)
                results.count { it.created }
            }
            if (created > 0) Log.i(TAG, "wechat bill rows recorded: $created")
            return ScreenCaptureStats(parsedRows = rowPage.rows.size, inserted = created)
        }
        if (isScrolled) return ScreenCaptureStats(0, 0)
        val sig = texts.joinToString(SIGN)
        if (sig == lastSignature) return ScreenCaptureStats(0, 0)
        lastSignature = sig

        if (!WeChatBillParser.looksLikeBillPage(texts)) return ScreenCaptureStats(0, 0)
        val bills = WeChatAccessibilityCoordinator.handleBillPage(db, texts, nowMillis)
        val created = bills.count { it.created }
        if (created > 0) Log.i(TAG, "wechat bill backfilled: $created")
        return ScreenCaptureStats(parsedRows = bills.size, inserted = created)
    }

    /**
     * 被动无障碍第 2 层采集（由 `SelectToSpeakService` 在 300ms 页面静止后调用）：
     * 负责识别微信收银台 15 秒暂存、支付/转账/扫码成功页、收红包/退款页，以及同步记录聊天顶栏好友名。
     */
    suspend fun handlePassiveScreen(
        db: AppDatabase,
        texts: List<String>,
        nowMillis: Long,
    ): Int {
        if (texts.isEmpty()) return 0
        val sig = texts.joinToString(SIGN)
        if (sig == lastSignature) return 0
        lastSignature = sig

        updateChatTitleHintIfChatWindow(texts)
        val pageRes = WeChatAccessibilityCoordinator.handlePage(db, texts, nowMillis, chatTitleHint = lastChatTitle)
        return if (pageRes.created) {
            Log.i(TAG, "wechat page recorded")
            1
        } else {
            0
        }
    }

    suspend fun handleToast(
        db: AppDatabase,
        toastTexts: List<String>,
        nowMillis: Long,
    ): Int {
        val res = WeChatAccessibilityCoordinator.handleToast(db, toastTexts, nowMillis, lastChatTitle)
        return if (res.created) {
            Log.i(TAG, "wechat toast red-packet recorded")
            1
        } else {
            0
        }
    }

    private fun updateChatTitleHintIfChatWindow(texts: List<String>) {
        if (WeChatPageParser.isComposeOrEditPage(texts)) return
        val cleaned = texts.map(String::trim).filter(String::isNotEmpty)
        val sim = cleaned.map(WeChatTextNormalizer::toSimplified)
        if (WeChatPageParser.pageOf(sim.joinToString(" ")) != null) return
        if (WeChatPageParser.parseCheckoutSheet(cleaned, System.currentTimeMillis()) != null) return
        val isChatWindow = sim.any { it.contains("按住说话") || it.contains("按住说話") || it == "发送" || it == "语音" }
        if (!isChatWindow) return
        val candidate = cleaned.firstOrNull { line ->
            val s = WeChatTextNormalizer.toSimplified(line)
            s.length in 1..24 &&
                s !in CHAT_CHROME_WORDS &&
                !s.contains("按住") &&
                !s.contains("微信") &&
                !s.startsWith("转账给") &&
                !s.matches(Regex("^\\d{1,2}:\\d{2}$"))
        }
        if (candidate != null) lastChatTitle = candidate
    }

    companion object {
        private const val TAG = "WeChatHandler"
        private const val SIGN = "\u001F"
        private val CHAT_CHROME_WORDS = setOf(
            "返回", "更多", "发送", "语音", "表情", "更多功能", "发红包", "转账",
            "聊天讯息", "聊天信息", "红包", "恭喜发财，大吉大利",
            "更多资讯", "更多資讯", "更多資訊", "更多信息", "总金额", "金额",
        )
    }
}

/**
 * 支付宝只读采集处理器（纯 Kotlin，不依赖 Android Service）：
 * 仅处理支付宝「我的账单」列表页（[AlipayBillPageParser] + [AlipayBillWriter]），
 * 非账单页（如支付助手消息页）一律返回 0。
 */
class AlipayAccessibilityHandler {
    private val seenBillHashes = mutableSetOf<String>()

    fun onWindowStateChanged() {
        seenBillHashes.clear()
    }

    suspend fun handleScreen(
        db: AppDatabase,
        texts: List<String>,
        nowMillis: Long,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
        isScrolled: Boolean = false,
        zone: ZoneId = LedgerZone.current,
    ): Int = scan(db, texts, nowMillis, rulesJson, zone).outcome.inserted

    data class PageResult(
        val rows: Int = 0,
        val fresh: Int = 0,
        val outcome: AlipayBillWriter.Outcome = AlipayBillWriter.Outcome(),
        val oldest: Long? = null,
        val partial: Boolean = false,
        val markers: Set<String> = emptySet(),
        val loading: Boolean = false,
        val reachedBoundary: Boolean = false,
    )

    suspend fun scan(
        db: AppDatabase,
        texts: List<String>,
        nowMillis: Long,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
        zone: ZoneId = LedgerZone.current,
    ): PageResult {
        if (!AlipayBillPageParser.looksLikeBillPage(texts)) return PageResult()
        val page = AlipayBillPageParser.parse(texts, nowMillis, zone, distinctNodes = true)
        val freshRows = page.rows.filterNot { it.billKey in seenBillHashes }
        val out = AlipayBillWriter.write(db, freshRows, rulesJson, nowMillis)
        // 失败项不能提前写入已读集合。失败后本轮会结束，下一轮可重新核对。
        if (out.failed == 0) freshRows.mapTo(seenBillHashes) { it.billKey }
        val partial = texts.count(AlipayBillPageParser::isRowLabel) > page.rows.size
        SyncTrace("alipay_screen").event("parsed", "rows" to page.rows.size, "fresh" to freshRows.size,
            "pageAt" to nowMillis, "held" to out.held, "failed" to out.failed, "partial" to partial)
        return PageResult(page.rows.size, freshRows.size, out, page.rows.minOfOrNull { it.occurredAt }, partial,
            AlipayBillPageParser.pageMarkers(texts, page.rows),
            texts.any { it.trim().trimEnd('.', '…') in setOf("加载中", "加載中", "正在加载", "正在加載") })
    }

}
