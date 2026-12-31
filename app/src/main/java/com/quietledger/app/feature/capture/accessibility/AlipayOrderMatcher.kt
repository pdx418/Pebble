package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.campus.CampusTransferRules
import com.quietledger.app.core.engine.cmb.CmbQueryParser
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.ledger.TransferRules
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.AlipayBillPageParser.Row
import com.quietledger.app.core.engine.payment.AlipayFunding
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.AlipayCmbCrossMerger
import com.quietledger.app.feature.capture.AlipayNoticeMatcher
import com.quietledger.app.feature.capture.BankNotificationLedger
import com.quietledger.app.feature.capture.BankWalletMatcher
import com.quietledger.app.feature.capture.CaptureSignal
import com.quietledger.app.feature.capture.CmbNotificationGuard
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.UnifiedLedgerWriter
import kotlin.math.abs

/** 仅在入账事务内处理核验过订单号、金额、时间和付款方式的支付宝支出。 */
internal object AlipayOrderMatcher {
    private const val WINDOW = TimeWindows.TRANSFER_WINDOW_MS
    private const val ORDER_PREFIX = "ali-bill:out:order:"
    fun verifiedOrder(tx: TransactionEntity) = tx.alipayBillKey?.startsWith(ORDER_PREFIX) == true

    private val generic = setOf("支付宝快捷支付", "网联协议支付", "网联付款交易", "快捷支付", "快捷支付扣款",
        "支付宝扣款", "支付宝支付", "支付宝（中国）网络技术有限公司", "支付宝支付科技有限公司")

    private fun weak(text: String): Boolean {
        val label = text.trim()
        val seller = label.removePrefix("支付宝").removePrefix("支付寶").trimStart('-', '－', '—', '：', ':', ' ')
        return AlipayCmbCrossMerger.isPlaceholderMerchant(seller) || label in generic ||
            seller in generic || label.endsWith("…") || label.endsWith("...")
    }

    /** 未知银行必须是用户已经添加的同名卡，不用默认卡、模糊名称或单独四位数猜账户。 */
    fun matchesCard(card: AccountEntity, method: AlipayFunding): Boolean {
        if (method.kind != AlipayFunding.Kind.BANK || !BankCardLookup.isEnabledBankCard(card) ||
            method.last4.length != 4 || card.cardLast4 != method.last4 || method.bank.isBlank()) return false
        val bank = BankApp.forName(method.bank)
        if (bank != null) return !BankCardLookup.isCmbBankCard(card) && BankApp.forName(card.bankName) == bank
        return if (method.bank == "招商银行") BankCardLookup.isCmbBankCard(card)
            else card.bankName?.trim()?.removeSuffix("股份有限公司") == method.bank
    }

    private fun merchant(row: Row): String {
        val payment = requireNotNull(row.payment)
        val labels = listOf(payment.payee, row.merchantRaw, payment.title).map(String::trim)
        return labels.firstOrNull { !weak(it) } ?: row.merchantRaw
    }

    private fun sameShop(row: Row, name: String): Boolean {
        val payment = requireNotNull(row.payment)
        return listOf(payment.payee, row.merchantRaw, payment.title).any {
            !weak(it) && !weak(name) && AlipayCmbCrossMerger.sameMerchant(name, it)
        }
    }

    private fun compatible(tx: TransactionEntity): Boolean =
        AlipayCmbCrossMerger.acceptsAlipay(tx) && tx.reviewStatus != ReviewStatus.IGNORED &&
            tx.refundOfTxId == null && tx.type != TxType.INCOME &&
            listOf(tx.merchantRaw, tx.merchantNormalized, tx.itemTitle).none {
                it.trim().startsWith("微信") || it.trim().startsWith("财付通") || it.trim().startsWith("財付通")
            }

    private fun close(at: Long, other: Long) = abs(at - other) <= CmbNotificationGuard.WINDOW_MS

    // 两个方向共用判据。渠道明确且只有占位商户时允许同分钟，裸扣款必须紧邻支付时间。
    private fun evidence(
        at: Long, other: Long, channel: PayChannel?, sameMerchant: Boolean, blank: Boolean,
    ): Boolean {
        if (channel == PayChannel.WECHAT) return false
        return sameMerchant || (channel == PayChannel.ALIPAY &&
            (abs(at - other) <= 2_000L || (blank && at / 60_000 == other / 60_000))) ||
            (blank && close(at, other))
    }

    private suspend fun receiptMatches(db: AppDatabase, tx: TransactionEntity, row: Row): Boolean {
        if (!compatible(tx)) return false
        val at = row.occurredAt
        val channel = BankWalletMatcher.bankChannels(db, row.amountCents, at)[tx.id]
            ?: PayChannel.ALIPAY.takeIf { tx.paymentChannel == it.name || tx.merchantRaw.startsWith("支付宝") }
        if (channel == PayChannel.WECHAT) return false
        val labels = listOf(tx.merchantRaw, tx.merchantNormalized, tx.itemTitle)
        val same = labels.any { sameShop(row, it) }
        val isBank = tx.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit != 0
        if (evidence(at, tx.occurredAt, channel, same, isBank && weak(tx.merchantRaw))) return true
        // 保留旧版招行已关联通知对不同商户简称的校验，手记和 CSV 时间不能替代通知。
        if (!isBank || abs(tx.occurredAt - at) > 2_000L) return false
        return db.rawCaptureEventDao().recentNotifications(at - 2_000L, at + 2_000L, row.amountCents,
            LedgerCaptureBridge.EVENT_CMB_DEBIT).any {
            it.source == CaptureSource.CMB_APP_NOTIF && it.linkedTransactionId == tx.id &&
                row.funding.last4 in it.rawTextSanitized
        }
    }

    data class Posting(val id: Long, val inserted: Boolean = false)

    /** 返回 null 表示存在歧义，保留到收件箱。已有订单只补缺失信息，未收到通知才补记到卡。 */
    suspend fun post(
        db: AppDatabase, session: UnifiedLedgerWriter.IngestSession, row: Row, wallet: Long,
        rules: String, trace: SyncTrace, competingOrders: List<Row>, notice: SyncReviewEntity? = null,
    ): Posting? {
        val payment = row.payment ?: return null
        if (row.isCredit || row.amountCents <= 0L || row.occurredAt != payment.paidAt ||
            !row.billKey.startsWith(ORDER_PREFIX)) return null
        val accounts = db.accountDao().getEnabled()
        val card = accounts.singleOrNull { matchesCard(it, row.funding) } ?: return null
        val dao = db.transactionDao()
        val at = payment.paidAt
        val nearby = dao.findByAmountWithin(row.amountCents, at - WINDOW, at + WINDOW)
            .filter { it.reviewStatus != ReviewStatus.IGNORED && it.refundOfTxId == null &&
                it.type != TxType.INCOME && it.alipayBillKey == null }
        // 明确属于微信等其他渠道的扣款是另一笔消费。其他证据有冲突时仍交给用户核对。
        val onCard = nearby.filter { it.accountId == card.id && compatible(it) }
            .filter { BankWalletMatcher.bankChannels(db, row.amountCents, it.occurredAt)[it.id] != PayChannel.WECHAT }
        val pending = nearby.filter {
            it.accountId == wallet && it.mergedRolesMask and CaptureRole.PAYMENT_NOTIFY.bit != 0 &&
                (sameShop(row, it.merchantRaw) || (weak(it.merchantRaw) && close(at, it.occurredAt)))
        }
        if (onCard.size + pending.size > 1) return null
        val existing = onCard.singleOrNull() ?: pending.singleOrNull()
        if (existing != null && competingOrders.any { other ->
                val paidAt = other.payment?.paidAt ?: return@any false
                other.billKey != row.billKey && matchesCard(card, other.funding) &&
                    abs(paidAt - existing.occurredAt) <= WINDOW &&
                    (sameShop(other, existing.merchantRaw) || weak(existing.merchantRaw) ||
                        AlipayNoticeMatcher.supportsDetail(existing, notice, paidAt))
            }) return null

        val name = merchant(row)
        val description = listOf(row.merchantRaw, payment.title, payment.payee)
        val internal = description.firstOrNull { TransferRules.isTransferMerchant(it) }
        val destination = when {
            description.any(CampusTransferRules::isLegacyTopUp) -> "NEU_CAMPUS"
            internal != null -> TransferRules.inferCounterpartAccountKey(internal)
            else -> null
        }
        val target = accounts.singleOrNull { it.accountKey == destination && it.id != card.id }
        if (onCard.isNotEmpty()) {
            val tx = onCard.single()
            if (!AlipayNoticeMatcher.supportsDetail(tx, notice, at) && !receiptMatches(db, tx, row)) return null
            if (tx.type == TxType.TRANSFER && target != null && tx.targetAccountId != target.id) return null
            val editable = tx.reviewStatus != ReviewStatus.USER_CONFIRMED && tx.aaReceivableId == null &&
                tx.effectiveAmountCents == tx.amountCents && dao.findRefundsOf(tx.id).isEmpty()
            if (editable && tx.type == TxType.EXPENSE && target != null && tx.balanceApplied) {
                convert(db, tx, card.id, target.id, name, at, rules, trace)
            } else if (editable && weak(tx.merchantRaw) && !weak(name)) {
                enrichWalletBill(db, tx, name, rules, placeholder = true, classify = tx.type == TxType.EXPENSE, audit = trace)
            }
            return Posting(tx.id)
        }

        // 未核实对方账户的还款、理财等不能误算消费。未使用旧校园账户的用户按普通消费处理。
        if (internal != null && target == null && destination != "NEU_CAMPUS" && internal !in generic) return null
        // 通知先于详情被暂存时，不能绕过核对直接补扣银行卡。只让唯一的详情、扣款通知和钱包原单配对。
        val minute = at / 60_000L * 60_000L
        if (dao.bankReviewsAt(card.id, row.amountCents, false, minute, minute + 59_999L).any {
                !it.resolved && (BankNotificationLedger.isAlipayConflict(it) || it.fundingHint == AlipayNoticeMatcher.CARD_REVIEW)
            }) {
            if (target != null) return null
            return AlipayNoticeMatcher.matchHeldDebit(db, row, rules)?.let { Posting(it.id) }
        }
        if (pending.isNotEmpty()) {
            val tx = pending.single()
            if (tx.type != TxType.EXPENSE || !tx.balanceApplied || tx.enrichmentState != EnrichmentState.RAW ||
                tx.reviewStatus == ReviewStatus.USER_CONFIRMED || tx.aaReceivableId != null ||
                tx.effectiveAmountCents != tx.amountCents || dao.findRefundsOf(tx.id).isNotEmpty()) return null
            convert(db, tx, card.id, target?.id, name, at, rules, trace)
            return Posting(tx.id)
        }
        val signal = CaptureSignal(
            source = CaptureSource.ALIPAY_A11Y, packageName = PackageWhitelist.ALIPAY,
            type = if (target == null) TxType.EXPENSE else TxType.TRANSFER,
            amountCents = row.amountCents, effectiveAmountCents = if (target == null) row.amountCents else 0L,
            accountId = card.id, targetAccountId = target?.id, merchantRaw = name,
            fixedCategoryId = if (target == null) null else "social_transfer",
            dedupHash = row.billKey, occurredAt = at, enrichmentState = EnrichmentState.ENRICHED,
            applyBalanceDelta = true, traceEventKind = AlipayBillWriter.EVENT_BILL_SCAN,
            traceSanitizedText = "支付宝银行卡付款",
        )
        val result = session.ingest(signal) as? UnifiedLedgerWriter.ItemOutcome.Inserted ?: return null
        check(dao.linkPayment(result.entity.id, PayChannel.ALIPAY.name) == 1)
        dao.markSync(result.entity.id, "NEW")
        return Posting(result.entity.id, inserted = true)
    }

    /** 只迁移未标明余额付款的临时通知，原单 ID、去重键、预算和用户设置随单保留。 */
    private suspend fun convert(
        db: AppDatabase, tx: TransactionEntity, card: Long, target: Long?, name: String,
        at: Long, rules: String, trace: SyncTrace,
    ) {
        val dao = db.transactionDao()
        val accounts = db.accountDao()
        if (tx.accountId != card) {
            if (tx.paymentChannel != AlipayCmbCrossMerger.CALIBRATED) {
                accounts.applyBalanceDelta(tx.accountId, tx.amountCents, at)
            }
            accounts.applyBalanceDelta(card, -tx.amountCents, at)
        }
        if (target != null) accounts.applyBalanceDelta(target, tx.amountCents, at)
        val type = if (target == null) TxType.EXPENSE else TxType.TRANSFER
        dao.updateCrossSourceMerge(tx.id, type, if (target == null) tx.amountCents else 0L, card, target,
            tx.merchantRaw, tx.merchantNormalized, tx.itemTitle, tx.orderId, EnrichmentState.ENRICHED,
            tx.mergedRolesMask or CaptureRole.PAYMENT_PAGE.bit)
        if (target != null) dao.updateClassification(tx.id, "social_transfer", tx.classifyTier, tx.reviewStatus, tx.isFirstSeen)
        check(dao.linkPayment(tx.id, PayChannel.ALIPAY.name) == 1)
        if (!weak(name)) enrichWalletBill(db, requireNotNull(dao.findById(tx.id)), name, rules,
            placeholder = weak(tx.merchantRaw), classify = target == null, audit = trace)
    }

    data class NoticeMatch(val tx: TransactionEntity, val confirmed: Boolean)

    /** 银行通知晚到时，只认仍未绑定银行通知的同卡支付宝订单，不重复扣款或覆盖原订单。 */
    suspend fun pendingDebits(
        db: AppDatabase, card: Long, cents: Long, at: Long, name: String, channel: PayChannel?,
    ): List<NoticeMatch> {
        if (channel == PayChannel.WECHAT || CmbQueryParser.paymentChannel(name) in
            setOf(CmbQueryParser.Channel.WECHAT, CmbQueryParser.Channel.TENPAY, CmbQueryParser.Channel.OTHER)) return emptyList()
        val label = CmbQueryParser.merchant(name)
        return db.transactionDao().findByAmountWithin(cents, at - WINDOW, at + WINDOW).mapNotNull { tx ->
            if (tx.accountId != card || !compatible(tx) || !verifiedOrder(tx) ||
                tx.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit != 0) return@mapNotNull null
            val same = AlipayCmbCrossMerger.sameMerchant(tx.merchantRaw, label)
            val blank = weak(label) || weak(tx.merchantRaw)
            // 详情已验证订单号、发卡行及尾号。银行名称和店铺简称不一致时，只接受本分钟的唯一普通付款。
            if (tx.occurredAt / 60_000L == at / 60_000L && tx.paymentChannel == PayChannel.ALIPAY.name &&
                BankWalletMatcher.canSettle(db, tx)) return@mapNotNull NoticeMatch(tx, true)
            if (!same && !blank && channel == null && !close(at, tx.occurredAt)) return@mapNotNull null
            NoticeMatch(tx, evidence(at, tx.occurredAt, channel, same, blank))
        }
    }
}
