package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.payment.AlipayBillPageParser.Row
import com.quietledger.app.core.engine.payment.AlipayFunding
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.accessibility.AlipayBillReview
import com.quietledger.app.feature.capture.accessibility.AlipayOrderMatcher

/** 只在入账事务里配对两端的普通付款通知。列表订单号留给支付宝详情核验。 */
internal object AlipayNoticeMatcher {
    const val CARD_REVIEW = "招行支付宝付款待核对"
    private const val MINUTE = 60_000L
    private val payment = CaptureRole.PAYMENT_NOTIFY.bit
    private val bank = CaptureRole.BANK_NOTIFY.bit

    private suspend fun nearby(db: AppDatabase, cents: Long, at: Long): List<TransactionEntity> {
        val minute = at / MINUTE * MINUTE
        return db.transactionDao().findByAmountWithin(cents, minute, minute + MINUTE - 1).filter {
            it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED && it.refundOfTxId == null &&
                it.wechatBillKey == null && it.categoryId != PaymentIntent.SOCIAL_TRANSFER
        }
    }

    /** 已经明确的余额付款、主动同步的流水、手工录入以及其他渠道都不能迁移。 */
    fun isWalletNotice(tx: TransactionEntity) =
        tx.type == TxType.EXPENSE && tx.alipayBillKey == null && tx.wechatBillKey == null && tx.cmbBillKey == null &&
            tx.mergedRolesMask and payment != 0 && tx.mergedRolesMask and bank == 0 &&
            tx.enrichmentState == EnrichmentState.RAW && tx.categoryId != PaymentIntent.SOCIAL_TRANSFER &&
            tx.refundOfTxId == null && tx.reviewStatus != ReviewStatus.IGNORED &&
            tx.paymentChannel in setOf("", AlipayCmbCrossMerger.CALIBRATED)

    suspend fun walletCandidates(db: AppDatabase, cents: Long, at: Long): List<TransactionEntity> {
        val account = db.accountDao().findByAccountKey(PayChannel.ALIPAY.accountKey)?.takeIf { it.isEnabled }
            ?: return emptyList()
        return nearby(db, cents, at).filter { it.accountId == account.id && isWalletNotice(it) }
    }

    /** 招行走独立的通知入口。未知渠道同时遇到两个钱包时不能按调用顺序挑选。 */
    suspend fun incomingCmb(
        db: AppDatabase, review: SyncReviewEntity, channel: Channel, rules: String,
    ): Long? {
        val candidates = walletCandidates(db, review.amountCents, review.occurredAt)
        if (candidates.isEmpty()) return null
        val tx = candidates.singleOrNull()
        if (tx == null || !WeChatCmbMatcher.canMove(db, tx) ||
            channel == Channel.UNKNOWN && WeChatCmbMatcher.walletMatches(db, review, notice = true).isNotEmpty()) {
            db.transactionDao().addReview(review.copy(fundingHint = CARD_REVIEW))
            return 0L
        }
        BankWalletMatcher.moveWallet(db, tx, review.accountId, PayChannel.ALIPAY, review.occurredAt,
            review.merchantRaw, null, rules)
        BankWalletMatcher.linkPendingAlipayOrder(db, tx.id)
        db.transactionDao().addReview(review.copy(originTxId = tx.id, resolved = true))
        return tx.id
    }

    fun isPaired(tx: TransactionEntity) = tx.paymentChannel == PayChannel.ALIPAY.name &&
        tx.mergedRolesMask and bank != 0 && tx.mergedRolesMask and payment != 0 &&
        tx.type == TxType.EXPENSE && tx.wechatBillKey == null

    private fun eligibleCard(tx: TransactionEntity) = tx.mergedRolesMask and bank != 0 &&
        !tx.dedupHash.startsWith("cmbq:") && AlipayCmbCrossMerger.acceptsAlipay(tx) &&
        listOf("微信", "财付通", "財付通").none { tx.merchantRaw.trimStart().startsWith(it) }

    /** 旧版可能只有订单号和银行卡扣款，分类待办仍在。只重查本次遇到的普通扣款。 */
    suspend fun needsLinkedProof(db: AppDatabase, tx: TransactionEntity): Boolean =
        tx.reviewStatus == ReviewStatus.PENDING && tx.alipayBillKey?.startsWith("ali-bill:out:order:") == true &&
            eligibleCard(tx) && BankWalletMatcher.canSettle(db, tx)

    private fun needsMethod(method: AlipayFunding) = method.kind == AlipayFunding.Kind.UNKNOWN ||
        method.kind == AlipayFunding.Kind.BANK && (method.bank.isBlank() || method.last4.isBlank())

    /** 付款方式还没读全时，只为同分钟、同金额且已双向配对的唯一扣款保留自动重试。 */
    suspend fun waitingForMethod(db: AppDatabase, row: Row): Boolean {
        val method = row.funding
        if (row.isCredit || !needsMethod(method)) return false
        val paired = nearby(db, row.amountCents, row.occurredAt)
            .singleOrNull { it.alipayBillKey == null && eligibleCard(it) } ?: return false
        if (!isPaired(paired) || !BankWalletMatcher.canSettle(db, paired)) return false
        val card = db.accountDao().findById(paired.accountId) ?: return false
        return AlipayCmbCrossMerger.cardMatches(card, method)
    }

    /** 自动核实中的订单必须重试。旧待办只在附近有扣款且缺少付款方式时重开详情。 */
    suspend fun needsCardProof(db: AppDatabase, review: SyncReviewEntity): Boolean {
        if (review.resolved || review.isCredit) return false
        if (review.fundingHint == SyncReviewEntity.AUTO_ALIPAY) return true
        if (!needsMethod(AlipayFunding.detect(review.fundingHint))) return false
        return nearby(db, review.amountCents, review.occurredAt).any { it.alipayBillKey == null && eligibleCard(it) }
    }

    /** 候选有多张卡时，只有详情明确了唯一卡片以后才允许使用支付宝通知。 */
    fun supportsDetail(tx: TransactionEntity, notice: SyncReviewEntity?, paidAt: Long): Boolean {
        if (tx.occurredAt / MINUTE != paidAt / MINUTE || tx.type != TxType.EXPENSE || !eligibleCard(tx)) return false
        if (isPaired(tx)) return true
        return notice != null && !notice.resolved && notice.occurredAt / MINUTE == paidAt / MINUTE &&
            notice.amountCents == tx.amountCents && (notice.originTxId == 0L || notice.originTxId == tx.id)
    }

    suspend fun bindNotice(db: AppDatabase, tx: TransactionEntity, at: Long, merchant: String, rules: String) {
        if (!BankWalletMatcher.canSettle(db, tx)) return
        val dao = db.transactionDao()
        check(dao.addCaptureRole(tx.id, payment) == 1)
        check(dao.linkPayment(tx.id, PayChannel.ALIPAY.name) == 1)
        BankWalletMatcher.bindChannel(db, tx, PayChannel.ALIPAY, at)
        BankWalletMatcher.settlePurchase(db, tx.id, merchant, rules)
    }

    /** 银行先到。未知付款方式只占用同一分钟的一张真实扣款回执，第二条通知不能再消费这张回执。 */
    suspend fun incomingWallet(
        db: AppDatabase, notice: SyncReviewEntity, intent: PaymentIntent, rules: String,
    ): BankWalletMatcher.Decision? {
        if (intent.channel != PayChannel.ALIPAY || intent.kind != PaymentKind.PAYMENT ||
            AlipayFunding.detect(intent.payMethod).kind != AlipayFunding.Kind.UNKNOWN) return null
        // 详情已核准到卡时，迟到的支付宝提醒也不能再扣余额。
        val candidates = nearby(db, notice.amountCents, notice.occurredAt).filter {
            eligibleCard(it) || (AlipayOrderMatcher.verifiedOrder(it) && AlipayCmbCrossMerger.acceptsAlipay(it))
        }
        if (candidates.isEmpty()) return null
        val cards = db.accountDao().getEnabled().filter {
            BankCardLookup.isEnabledBankCard(it)
        }.associateBy { it.id }
        val channels = BankWalletMatcher.bankChannels(db, notice.amountCents, notice.occurredAt)
        val matches = candidates.filter { tx ->
            val card = cards[tx.accountId] ?: return@filter false
            channels[tx.id] != PayChannel.WECHAT &&
                (AlipayOrderMatcher.verifiedOrder(tx) || BankCardLookup.isCmbBankCard(card) ||
                    BankApp.forName(card.bankName) != null && (tx.paymentChannel.isNotEmpty() || tx.id in channels))
        }
        if (matches.isEmpty()) return null
        val dao = db.transactionDao()
        val tx = matches.singleOrNull()
        if (tx == null || tx.mergedRolesMask and payment != 0) {
            // 另一条独立的通知不能复用已配对的银行卡。保留其商户供详情确认余额付款。
            AlipayBillReview.deferNotice(db, notice)
            return BankWalletMatcher.Decision(null)
        }
        val knownOrder = AlipayOrderMatcher.verifiedOrder(tx)
        if ((!knownOrder && tx.alipayBillKey != null) || !BankWalletMatcher.canSettle(db, tx)) {
            AlipayBillReview.deferNotice(db, notice, tx.id)
            return BankWalletMatcher.Decision(null)
        }
        bindNotice(db, tx, notice.occurredAt, notice.merchantRaw, rules)
        dao.addReview(notice.copy(originTxId = tx.id, resolved = true))
        if (knownOrder) settleVerifiedCard(db, tx.id, notice.merchantRaw, rules)
        else BankWalletMatcher.linkPendingAlipayOrder(db, tx.id)
        return BankWalletMatcher.Decision(dao.findById(tx.id))
    }

    /** 多笔支付宝付款先到时，必须有唯一的卡、未入账的扣款通知，以及能由详情认出的唯一钱包原单。 */
    suspend fun matchHeldDebit(db: AppDatabase, row: Row, rules: String): TransactionEntity? {
        val proof = row.payment ?: return null
        val method = proof.funding
        if (method.kind != AlipayFunding.Kind.BANK || method.last4.isBlank() || method.bank.isBlank()) return null
        val enabled = db.accountDao().getEnabled()
        val card = enabled.singleOrNull { AlipayOrderMatcher.matchesCard(it, method) } ?: return null
        val dao = db.transactionDao()
        val at = proof.paidAt
        val start = at / MINUTE * MINUTE
        val held = dao.bankReviewsAt(card.id, row.amountCents, false, start, start + MINUTE - 1)
            .singleOrNull { !it.resolved } ?: return null
        val token = held.dedupHash.substringAfterLast(':')
        if (dao.findByDedupHash(token) != null || nearby(db, row.amountCents, at).any { it.accountId == card.id }) return null
        when {
            BankNotificationLedger.isAlipayConflict(held) -> {
                val event = BankNotificationLedger.movement(held)
                if (BankNotificationLedger.choices(event, enabled).singleOrNull()?.id != card.id ||
                    BankNotificationLedger.campusTarget(db, event) != null) return null
            }
            held.fundingHint == CARD_REVIEW && CmbNotificationGuard.isNotice(held) &&
                BankCardLookup.isCmbBankCard(card) -> {
                if (WeChatCmbMatcher.walletMatches(db, held, notice = true).isNotEmpty()) return null
            }
            else -> return null
        }
        val names = listOf(row.merchantRaw, proof.payee, proof.title)
        val wallet = walletCandidates(db, row.amountCents, at).singleOrNull { tx ->
            names.any { AlipayCmbCrossMerger.sameMerchant(tx.merchantRaw, it) }
        } ?: return null
        if (!WeChatCmbMatcher.canMove(db, wallet)) return null
        BankWalletMatcher.moveWallet(db, wallet, card.id, PayChannel.ALIPAY, held.occurredAt,
            held.merchantRaw, null, rules)
        dao.resolveReview(held.dedupHash, wallet.id)
        db.rawCaptureEventDao().confirmNotification(held.occurredAt, "notice=$token ", wallet.id,
            " channel=ALIPAY confirmed=alipay-detail")
        return dao.findById(wallet.id)
    }

    /** 只收起本次已经核准的普通消费，未确认的退款、AA、转账及手动编辑仍归用户处理。 */
    suspend fun settleVerifiedCard(
        db: AppDatabase, id: Long, merchant: String, rules: String, notice: SyncReviewEntity? = null,
    ) {
        val dao = db.transactionDao()
        val tx = dao.findById(id) ?: return
        if (tx.alipayBillKey?.startsWith("ali-bill:out:order:") != true || !BankWalletMatcher.canSettle(db, tx)) return
        if (!isPaired(tx) && notice != null && supportsDetail(tx, notice, notice.occurredAt)) {
            bindNotice(db, tx, notice.occurredAt, merchant, rules)
        } else if (eligibleCard(tx)) {
            // 银行通知与实际付款详情已核实即可，不要求另有一条支付宝通知。
            BankWalletMatcher.settlePurchase(db, id, merchant, rules)
        }
    }
}
