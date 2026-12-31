package com.quietledger.app.feature.capture.accessibility

import android.content.SharedPreferences
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.engine.payment.AlipayBillPageParser.Row
import com.quietledger.app.core.engine.payment.AlipayPayment
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.feature.capture.AlipayNoticeMatcher
import java.time.ZoneId

/** 一轮一个实例。只持久化核对起点、列表摘要和订单摘要，账单、余额以 Room 为准。 */
internal class AlipayIncremental(
    private val prefs: SharedPreferences,
    private val deep: Boolean,
    private val zone: ZoneId = LedgerZone.current,
) {
    // 首次读到账单页时固定起点。跨月、深度核对及中断重试都沿用同一范围。
    private fun historyStart(now: Long): Long = synchronized(prefs) {
        val saved = prefs.getLong(HISTORY_START, Long.MIN_VALUE)
        if (saved != Long.MIN_VALUE) return@synchronized saved
        val start = LedgerZone.yearMonthOf(now, zone).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        prefs.edit().putLong(HISTORY_START, start).apply()
        start
    }

    private val lastAt = prefs.getLong("completeAt", 0L)
    private val previous = prefs.getString("head", "").orEmpty().split('|').filter(String::isNotEmpty)
    private val priorOrders = prefs.getStringSet("orders", emptySet()).orEmpty().associate {
        it.substringBefore('|') to it.substringAfter('|')
    }
    private var checked = false
    private var cardSnapshot = ""
    private var allowShortcut = false
    private val read = linkedMapOf<String, String>()
    private val confirmed = linkedMapOf<String, String>()
    private val purchases = linkedMapOf<String, Row>()
    private val deferred = mutableSetOf<String>()
    private val pendingProof = mutableSetOf<String>()
    private var detailCount = 0
    private var complete = false
    private var shortcut = false

    /** 先保持原生列表连续加载，到历史起点或已核实的旧记录后再反向看详情。
     *  中途切换详情页可能让支付宝下一页一直处于「加载中」。 */
    suspend fun scan(
        db: AppDatabase, labels: List<String>, now: Long, rules: String, atEnd: Boolean,
        detail: suspend (Row) -> AlipayPayment?,
    ): AlipayAccessibilityHandler.PageResult {
        val page = AlipayBillPageParser.parse(labels, now, distinctNodes = true)
        val floor = historyStart(now)
        val inRange = page.rows.filter { it.occurredAt >= floor }
        val native = labels.any { '，' !in it && AlipayBillPageParser.isRowLabel(it) }
        val dao = db.transactionDao()
        if (!checked) {
            checked = true
            // 仅存启用卡集合的摘要。升级或换卡时，复查此前未能定位付款卡的订单。
            val active = db.accountDao().getEnabled()
            cardSnapshot = DedupHash.sha256Hex("cards-v1", *active.filter(BankCardLookup::isEnabledBankCard)
                .sortedBy { it.id }.map { "${it.id}|${it.bankName}|${it.cardLast4}" }.toTypedArray())
            val cardsChanged = prefs.getString("cards", null) != cardSnapshot
            // 删账、恢复备份、原单被撤销后不能沿用旧进度。每天至少完整遍历一次列表。
            allowShortcut = !deep && previous.size >= HEAD_COUNT && now - lastAt in 0L..DAY &&
                priorOrders.values.all { key ->
                    dao.findByAlipayBill(key)?.let {
                        if (AlipayNoticeMatcher.needsLinkedProof(db, it)) pendingProof += key
                        true
                    } ?: dao.review(key)?.let { item ->
                        if (AlipayNoticeMatcher.needsCardProof(db, item)) pendingProof += key
                        if (item.resolved) item.originTxId == 0L
                        else !cardsChanged || !item.fundingHint.contains("尾号") ||
                            AlipayBillReview.choices(item, active).size != 1
                    } == true
                }
        }
        val groups = inRange.groupingBy { it.listKey.substringBefore('#') }.eachCount()
        val ready = mutableListOf<Row>()
        var fresh = 0
        for (row in inRange) {
            val marker = DedupHash.sha256Hex(row.listKey, row.payStatus, row.methodHint)
            if (row.listKey in read) continue
            val oldOrder = priorOrders[marker]
            val needsProof = oldOrder != null && pendingProof.remove(oldOrder)
            val sameMinute = groups.getValue(row.listKey.substringBefore('#')) > 1
            // 普通同步越过一天后仍须遍历列表，但已经绑定且仍存在的订单无需重开。
            // 未解决的付款账户在完整遍历时再匹配，深度同步始终重读详情。
            val canReuse = !deep && !sameMinute && !needsProof && row.occurredAt + 120_000L < now &&
                oldOrder != null && (allowShortcut || dao.findByAlipayBill(oldOrder)?.let {
                    !AlipayNoticeMatcher.needsLinkedProof(db, it)
                } == true)
            if (native && !row.isCredit && row.amountCents > 0L && !canReuse) {
                purchases[row.listKey] = row
            } else if (canReuse) {
                confirmed[marker] = requireNotNull(oldOrder)
            } else {
                ready += row
            }
            read[row.listKey] = marker
            fresh++
        }
        val partial = labels.count(AlipayBillPageParser::isRowLabel) > page.rows.size
        val loading = labels.any { it.trim().trimEnd('.', '…') in LOAD_LABELS }
        val boundary = page.rows.any { it.occurredAt < floor }
        shortcut = allowShortcut && pendingProof.isEmpty() && !partial && !loading &&
            read.values.windowed(HEAD_COUNT).any { it == previous }
        complete = boundary || atEnd || shortcut
        if (complete && purchases.isNotEmpty()) {
            val orders = mutableSetOf<String>()
            suspend fun verify(row: Row): Boolean {
                val payment = detail(row)
                if (payment == null || !orders.add(payment.orderHash)) {
                    deferred += row.listKey
                    return false
                }
                detailCount++
                val detailed = row.copy(payment = payment)
                ready += detailed
                confirmed[read.getValue(row.listKey)] = detailed.billKey
                deferred.remove(row.listKey)
                return true
            }
            var retry: Row? = null
            for (row in purchases.values.toList().asReversed()) {
                if (verify(row)) {
                    // 刚才只露出一部分的记录，可在相邻订单返回后从另一侧再定位一次。
                    retry?.let { verify(it) }
                    retry = null
                } else {
                    retry = row
                }
            }
        }
        val out = AlipayBillWriter.write(db, ready, rules, now)
        SyncTrace("alipay_screen").event("batch", "read" to fresh, "details" to detailCount,
            "deferred" to deferred.size, "boundary" to boundary, "incremental" to shortcut,
            "linked" to out.linked, "held" to out.held, "partial" to partial)
        return AlipayAccessibilityHandler.PageResult(page.rows.size, fresh, out,
            page.rows.minOfOrNull { it.occurredAt }, partial, AlipayBillPageParser.pageMarkers(labels, page.rows),
            loading, complete)
    }

    /** 仅在连续、无遗漏的一轮结束后前进。超时、切出和断页不会掩盖尚未完成的账单。 */
    fun finish(report: AlipaySyncReport, now: Long): String? {
        if (report.reason.isNotEmpty() || report.failed != 0 || report.partial) return null
        if (!complete) return "未到达历史核对起点"
        val cache = if (shortcut) confirmed + priorOrders.filterKeys { it !in confirmed } else confirmed
        val editor = prefs.edit().putStringSet("orders", cache.entries.take(ORDER_LIMIT).mapTo(mutableSetOf()) {
            it.key + "|" + it.value
        })
        if (deferred.isNotEmpty()) {
            // 已成功绑定的可逐单复用，但绝不留下允许提前结束的标记。
            editor.remove("head").remove("completeAt").apply()
            return "还有 ${deferred.size} 笔未读到完整详情"
        }
        editor.putLong("completeAt", if (shortcut) lastAt else now).putString("cards", cardSnapshot)
            .putString("head", read.values.take(HEAD_COUNT).joinToString("|")).apply()
        return null
    }

    private companion object {
        const val HISTORY_START = "firstMonthStart"
        const val HEAD_COUNT = 4
        const val ORDER_LIMIT = 256
        const val DAY = 86_400_000L
        val LOAD_LABELS = setOf("加载中", "加載中", "正在加载", "正在加載")
    }
}
