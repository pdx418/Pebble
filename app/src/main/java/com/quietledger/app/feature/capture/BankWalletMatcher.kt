package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.fusion.role
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement
import com.quietledger.app.core.engine.payment.AlipayFunding
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.accessibility.AlipayOrderMatcher
import kotlin.math.abs

/** 金额和时间只缩小范围，必须有银行卡通知或已核实的支付宝订单才能自动关联。 */
internal object BankWalletMatcher {
    const val REVIEW_HINT = "银行卡通知待核对"
    private const val WECHAT_BALANCE = "微信零钱"
    private const val WINDOW = TimeWindows.MERGE_WINDOW_MS

    data class Candidate(val tx: TransactionEntity, val confident: Boolean, val wechatNotice: Boolean = false)
    data class Decision(val original: TransactionEntity?)

    suspend fun canSettle(db: AppDatabase, tx: TransactionEntity): Boolean =
        tx.type == TxType.EXPENSE && tx.refundOfTxId == null && tx.reviewStatus != ReviewStatus.IGNORED &&
            tx.categoryId != PaymentIntent.SOCIAL_TRANSFER && tx.syncKind in setOf("", "NEW", "MERCHANT") &&
            WeChatCmbMatcher.canMove(db, tx)

    /** 已成功配对或由详情证实的普通支出可以没有分类。只收起这一笔的分类待办。 */
    suspend fun settlePurchase(
        db: AppDatabase, id: Long, merchant: String = "", rules: String = LedgerCaptureBridge.rulesJson,
    ) {
        val dao = db.transactionDao()
        val tx = dao.findById(id) ?: return
        if (!canSettle(db, tx)) return
        val fill = AlipayCmbCrossMerger.isPlaceholderMerchant(tx.merchantRaw) &&
            !AlipayCmbCrossMerger.isPlaceholderMerchant(merchant)
        if (fill) SingleSourceLedger.fillPlaceholderInTx(db, tx, merchant, rules)
        // 补商户时可能重新分类为未分类。同步确认的是支付账户，不要求商户先命中分类规则。
        if (tx.reviewStatus == ReviewStatus.PENDING || fill) dao.updateReviewStatus(id, ReviewStatus.AUTO_CONFIRMED)
    }

    suspend fun rememberWallet(db: AppDatabase, tx: TransactionEntity, intent: PaymentIntent) {
        if (intent.channel != PayChannel.WECHAT || intent.kind != PaymentKind.PAYMENT) return
        if (tx.cmbBillKey == null) db.transactionDao().linkPayment(tx.id, WeChatCmbMatcher.BALANCE)
        val confirmed = WalletNotificationGuard.candidate(tx.accountId, intent, tx.dedupHash)
        db.transactionDao().addReview(confirmed.copy(dedupHash = "wx-balance:" + tx.dedupHash,
            merchantRaw = "", resolved = true,
            originTxId = tx.id, fundingHint = WECHAT_BALANCE))
    }

    private fun candidate(
        tx: TransactionEntity, bankChannel: PayChannel?, wallet: PayChannel, other: String, at: Long,
    ): Candidate? {
        if (bankChannel != null && bankChannel != wallet) return null
        if (tx.reviewStatus == ReviewStatus.IGNORED || tx.refundOfTxId != null) return null
        val same = AlipayCmbCrossMerger.sameMerchant(tx.merchantRaw, other)
        val incomplete = AlipayCmbCrossMerger.isPlaceholderMerchant(tx.merchantRaw) ||
            AlipayCmbCrossMerger.isPlaceholderMerchant(other)
        val sameBillMinute = wallet == PayChannel.WECHAT && tx.wechatBillKey != null &&
            tx.occurredAt / 60_000L == at / 60_000L
        val immediate = sameBillMinute || abs(at - tx.occurredAt) <= CmbNotificationGuard.WINDOW_MS
        if (same || (bankChannel == wallet && incomplete && immediate)) return Candidate(tx, true)
        // 同一渠道的公司全称和门店名可能完全不同。延迟送达时保留核对机会，不能再扣一遍。
        if (incomplete || bankChannel == wallet) return Candidate(tx, false)
        return null
    }

    suspend fun walletCandidates(db: AppDatabase, event: BankMovement, review: SyncReviewEntity): List<Candidate> {
        if (event.kind != BankMovement.Kind.DEBIT) return emptyList()
        val from = event.occurredAt - WINDOW
        val to = event.occurredAt + WINDOW
        val wallets = db.accountDao().getEnabled().mapNotNull { account ->
            PayChannel.entries.find { it.accountKey == account.accountKey }?.let { account.id to it }
        }.toMap()
        if (wallets.isEmpty()) return emptyList()
        val channel = BankNotificationLedger.channel(event)
        if (channel == Channel.OTHER) return emptyList()
        val purchase = BankNotificationLedger.campusTarget(db, event) == null
        val wechat = if (purchase && channel != Channel.ALIPAY)
            WeChatCmbMatcher.walletMatches(db, review, notice = true).map {
                Candidate(it, WeChatCmbMatcher.canMove(db, it), wechatNotice = true)
            } else emptyList()
        if (purchase && (channel == Channel.WECHAT || channel == Channel.TENPAY)) return wechat
        val roles = CaptureRole.PAYMENT_NOTIFY.bit or CaptureRole.PAYMENT_PAGE.bit
        return wechat + db.transactionDao().findByAmountWithin(event.amountCents, from, to).mapNotNull { tx ->
            val wallet = wallets[tx.accountId] ?: return@mapNotNull null
            if (wallet == PayChannel.WECHAT && purchase) return@mapNotNull null
            if (purchase && wallet == PayChannel.ALIPAY && tx.mergedRolesMask and CaptureRole.PAYMENT_NOTIFY.bit != 0) {
                if (!AlipayNoticeMatcher.isWalletNotice(tx) || tx.occurredAt / 60_000 != event.occurredAt / 60_000)
                    return@mapNotNull null
                return@mapNotNull Candidate(tx, WeChatCmbMatcher.canMove(db, tx))
            }
            if (tx.type != TxType.EXPENSE || tx.paymentChannel == WeChatCmbMatcher.BALANCE || tx.alipayBillKey != null ||
                tx.mergedRolesMask and roles == 0 || tx.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit != 0 ||
                tx.categoryId == PaymentIntent.SOCIAL_TRANSFER) return@mapNotNull null
            val match = candidate(tx, event.channel, wallet, event.merchantRaw, event.occurredAt) ?: return@mapNotNull null
            if (WeChatCmbMatcher.canMove(db, tx)) match else match.copy(confident = false)
        }
    }

    /** 保留原交易 ID、付款侧指纹及预算。只退回此前实际扣过的钱包余额，银行卡扣一次。 */
    suspend fun moveToCard(db: AppDatabase, tx: TransactionEntity, card: Long, event: BankMovement): PayChannel? {
        if (!WeChatCmbMatcher.canMove(db, tx)) return null // 人工选择保留原单，也不能改写已确认、AA 或已退款的账单。
        val key = db.accountDao().findById(tx.accountId)?.accountKey
        val channel = PayChannel.entries.single { it.accountKey == key }
        val name = event.merchantRaw.ifBlank { tx.merchantRaw }
        val target = if (event.channel == PayChannel.WECHAT && WeChatCmbMatcher.isCampusSale(name)) null
            else CmbCaptureCoordinator.campusTarget(db, name)
        moveWallet(db, tx, card, channel, event.occurredAt, event.merchantRaw, target?.id, LedgerCaptureBridge.rulesJson)
        if (channel == PayChannel.ALIPAY) linkPendingAlipayOrder(db, tx.id)
        return channel
    }

    /** 招行与其他银行共用迁移逻辑。调用者在同一事务里核实唯一候选及可迁移性。 */
    suspend fun moveWallet(
        db: AppDatabase, tx: TransactionEntity, card: Long, channel: PayChannel, at: Long,
        bankMerchant: String, target: Long?, rules: String,
    ) {
        val dao = db.transactionDao()
        val accounts = db.accountDao()
        if (tx.paymentChannel != WeChatCmbMatcher.CALIBRATED && tx.paymentChannel != AlipayCmbCrossMerger.CALIBRATED)
            accounts.applyBalanceDelta(tx.accountId, tx.amountCents, at)
        accounts.applyBalanceDelta(card, -tx.amountCents, at)
        if (target != null) accounts.applyBalanceDelta(target, tx.amountCents, at)
        val alipay = channel == PayChannel.ALIPAY && target == null && AlipayNoticeMatcher.isWalletNotice(tx)
        if (alipay && tx.paymentChannel == AlipayCmbCrossMerger.CALIBRATED) CalibratedWallet.remember(db, tx)
        val merchant = when {
            alipay && !AlipayCmbCrossMerger.isPlaceholderMerchant(bankMerchant) &&
                !AlipayCmbCrossMerger.sameMerchant(tx.merchantRaw, bankMerchant) -> bankMerchant
            AlipayCmbCrossMerger.isPlaceholderMerchant(tx.merchantRaw) -> bankMerchant.ifBlank { tx.merchantRaw }
            else -> tx.merchantRaw
        }
        val normalized = MerchantNormalizer.normalize(merchant)
        val type = if (target == null) TxType.EXPENSE else TxType.TRANSFER
        val title = LedgerCaptureBridge.resolveAliasTitle(db, normalized, merchant.ifBlank { tx.itemTitle }, card, type)
        dao.updateCrossSourceMerge(tx.id, type, if (target == null) tx.effectiveAmountCents else 0L,
            card, target, merchant, normalized, title, tx.orderId, EnrichmentState.ENRICHED,
            tx.mergedRolesMask or CaptureRole.BANK_NOTIFY.bit)
        if (target != null) {
            dao.updateClassification(tx.id, PaymentIntent.SOCIAL_TRANSFER, tx.classifyTier, tx.reviewStatus, tx.isFirstSeen)
        } else {
            val verdict = LedgerCaptureBridge.classify(db, rules, merchant, tx.amountCents,
                if (alipay) at else tx.occurredAt, accountId = card, txType = type)
            dao.updateClassification(tx.id, verdict.categoryId, verdict.tier, verdict.reviewStatus, verdict.isFirstSeen)
        }
        check(dao.linkPayment(tx.id, channel.name) == 1)
        if (alipay && at != tx.occurredAt) dao.updateOccurredAt(tx.id, at)
        if (alipay) settlePurchase(db, tx.id)
    }

    /** 确定了一方后，另一钱包的同额消费不能再次领用这张银行回执。 */
    suspend fun bindChannel(db: AppDatabase, tx: TransactionEntity, channel: PayChannel, at: Long) {
        val audit = db.rawCaptureEventDao()
        val receipts = audit.recentNotifications(at - WINDOW, at + WINDOW, tx.amountCents, BankNotificationLedger.DEBIT_EVENT)
            .filter { it.linkedTransactionId == tx.id }
        // 招行通知另走独立入口，没有通用银行回执。配对后也要保留微信渠道，订单号仍等详情确认。
        val linkedWechat = channel == PayChannel.WECHAT && tx.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit != 0 &&
            tx.cmbBillKey == null && tx.reviewStatus != ReviewStatus.USER_CONFIRMED && tx.aaReceivableId == null &&
            tx.type == TxType.EXPENSE && tx.effectiveAmountCents == tx.amountCents
        if ((receipts.isNotEmpty() || linkedWechat) && tx.paymentChannel in setOf("", Channel.UNKNOWN.name))
            check(db.transactionDao().linkPayment(tx.id, channel.name) == 1)
        receipts.filter { "channel=- " in it.rawTextSanitized &&
                PayChannel.entries.none { c -> "channel=${c.name} " in it.rawTextSanitized } }
            .forEach { audit.finishNotification(it.id, tx.id, " channel=${channel.name} ") }
    }

    suspend fun bankChannels(db: AppDatabase, cents: Long, at: Long): Map<Long, PayChannel?> =
        db.rawCaptureEventDao().recentNotifications(at - WINDOW, at + WINDOW, cents, BankNotificationLedger.DEBIT_EVENT)
            .mapNotNull { raw ->
                val id = raw.linkedTransactionId ?: return@mapNotNull null
                val channel = PayChannel.entries.find { "channel=${it.name} " in raw.rawTextSanitized }
                id to channel
            }.sortedBy { it.second != null }.toMap()

    suspend fun cardIds(db: AppDatabase): Set<Long> = db.accountDao().getAll()
        .filter { it.type == AccountType.BANK_CARD }.mapTo(mutableSetOf()) { it.id }

    /** 只有同名同额且渠道回执一致的唯一原单可直接关联。钱包来信时连同零钱原单一起消歧。 */
    suspend fun refundOrigin(
        db: AppDatabase, rows: List<TransactionEntity>, cents: Long, merchant: String, channel: PayChannel,
    ): TransactionEntity? {
        val normalized = MerchantNormalizer.normalize(merchant)
        if (AlipayCmbCrossMerger.isPlaceholderMerchant(normalized)) return null
        val original = rows.singleOrNull {
            it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED &&
                it.amountCents == cents && it.merchantNormalized == normalized
        } ?: return null
        val account = db.accountDao().findById(original.accountId) ?: return null
        if (!BankCardLookup.isEnabledBankCard(account)) return null
        if (AlipayOrderMatcher.verifiedOrder(original))
            return original.takeIf { channel == PayChannel.ALIPAY && AlipayCmbCrossMerger.acceptsAlipay(it) }
        if (BankApp.forName(account.bankName) == null) return null
        return original.takeIf { bankChannels(db, cents, it.occurredAt)[it.id] == channel }
    }

    suspend fun bankCandidates(db: AppDatabase, channel: PayChannel, cents: Long, at: Long, merchant: String): List<Candidate> {
        val receipts = bankChannels(db, cents, at)
        if (receipts.isEmpty()) return emptyList()
        val ids = db.accountDao().getEnabled().filter {
            it.type == AccountType.BANK_CARD && BankApp.forName(it.bankName) != null
        }.map { it.id }
        return db.transactionDao().findByIds(receipts.keys.toList()).mapNotNull { tx ->
            if (tx.accountId !in ids || tx.amountCents != cents || tx.type == TxType.INCOME ||
                tx.cmbBillKey != null || tx.dedupHash.startsWith("cmbq:") ||
                (channel == PayChannel.WECHAT && (tx.occurredAt / 60_000L != at / 60_000L ||
                    tx.paymentChannel == Channel.OTHER.name)) ||
                CmbNotificationGuard.otherWallet(tx, channel)) return@mapNotNull null
            candidate(tx, receipts[tx.id], channel, merchant, at)
        }
    }

    // 查询凭证已由账单列表独立核对。实时通知和成功页不带列表序号，只能补同渠道的唯一原单。
    suspend fun liveCandidates(db: AppDatabase, channel: PayChannel, review: SyncReviewEntity): List<Candidate> {
        val notices = bankCandidates(db, channel, review.amountCents, review.occurredAt, review.merchantRaw)
        if (channel == PayChannel.ALIPAY) {
            // 详情已确认了银行卡，即使银行没有推送，迟到的支付宝通知也不能再从余额扣款。
            val at = review.occurredAt
            val cards = db.accountDao().getEnabled().filter(BankCardLookup::isEnabledBankCard).map { it.id }.toSet()
            val orders = db.transactionDao().findByAmountWithin(review.amountCents,
                at - TimeWindows.TRANSFER_WINDOW_MS, at + TimeWindows.TRANSFER_WINDOW_MS)
                .filter { it.accountId in cards && it.type != TxType.INCOME && AlipayOrderMatcher.verifiedOrder(it) &&
                    AlipayCmbCrossMerger.acceptsAlipay(it) }
                .mapNotNull { candidate(it, channel, channel, review.merchantRaw, at) }
            return (orders + notices).distinctBy { it.tx.id }
        }
        val bank = WeChatCmbMatcher.bankMatches(db, review, forBill = false)
            .filter { it.paymentChannel == channel.name || review.fundingHint == REVIEW_HINT && review.originTxId == it.id }
            .map { Candidate(it, true) }
        return (bank + notices).distinctBy { it.tx.id }
    }

    /** 同一笔只能消耗一次同来源通知。不同的同额通知仍需人工核对，页面重扫则复用原记录。 */
    suspend fun incomingWallet(
        db: AppDatabase, intent: PaymentIntent, wallet: Long, token: String, rulesJson: String,
        transfersOnly: Boolean = false,
    ): Decision? {
        if (intent.kind != PaymentKind.PAYMENT) return null
        val dao = db.transactionDao()
        val review = WalletNotificationGuard.candidate(wallet, intent, token)
        if (dao.review(review.dedupHash) != null) return Decision(null)
        val candidates = if (intent.captureSource == intent.channel.notifSource || WeChatOutgoing.isPage(token))
            liveCandidates(db, intent.channel, review)
        else bankCandidates(db, intent.channel, intent.amountCents, intent.capturedAt, intent.merchantRaw)
            .filter { intent.channel != PayChannel.WECHAT || it.tx.wechatBillKey == null &&
                it.tx.occurredAt / 60_000L == intent.capturedAt / 60_000L }
        // 已由详情核准的订单仍使用原有商户与卡片证据，避免迟到通知再次扣余额。
        val matches = if (transfersOnly) candidates.filter {
            it.tx.type == TxType.TRANSFER || AlipayOrderMatcher.verifiedOrder(it.tx)
        } else candidates
        if (matches.isEmpty()) return null
        val tx = matches.singleOrNull()?.takeIf { it.confident }?.tx
        val bit = intent.captureSource.role().bit
        if (tx == null || (intent.captureSource == intent.channel.notifSource && tx.mergedRolesMask and bit != 0)) {
            dao.addReview(review.copy(fundingHint = REVIEW_HINT, originTxId = matches.singleOrNull()?.tx?.id ?: 0L))
            return Decision(null)
        }
        if (tx.reviewStatus != ReviewStatus.USER_CONFIRMED && tx.aaReceivableId == null) {
            dao.updateCrossSourceMerge(tx.id, tx.type, tx.effectiveAmountCents, tx.accountId, tx.targetAccountId,
                tx.merchantRaw, tx.merchantNormalized, tx.itemTitle, tx.orderId, tx.enrichmentState,
                tx.mergedRolesMask or bit)
            SingleSourceLedger.fillPlaceholderInTx(db, tx, intent.merchantRaw, rulesJson)
        }
        dao.addReview(review.copy(originTxId = tx.id, resolved = true))
        bindChannel(db, tx, intent.channel, intent.capturedAt)
        return Decision(dao.findById(tx.id))
    }

    /** 支付宝已先读到带卡号的订单时，只认该行该卡、唯一订单和唯一扣款。 */
    suspend fun linkPendingAlipayOrder(db: AppDatabase, id: Long) {
        val dao = db.transactionDao()
        val row = dao.findById(id) ?: return
        if (!AlipayCmbCrossMerger.acceptsAlipay(row) || row.alipayBillKey != null) return
        val wallet = db.accountDao().findByAccountKey(PayChannel.ALIPAY.accountKey)?.takeIf { it.isEnabled } ?: return
        val at = row.occurredAt
        val cards = db.accountDao().getEnabled()
        val reviews = dao.bankReviewsAt(wallet.id, row.amountCents, false, at - WINDOW, at + WINDOW)
        fun waitingNotice(order: SyncReviewEntity) = reviews.singleOrNull {
            it.resolved && it.originTxId == 0L && it.fundingHint == order.dedupHash &&
                it.occurredAt / 60_000 == at / 60_000 && WalletNotificationGuard.kind(it) == PaymentKind.PAYMENT
        }
        val review = reviews.singleOrNull {
            if (it.resolved || !it.dedupHash.startsWith("ali-bill:")) return@singleOrNull false
            val method = AlipayFunding.detect(it.fundingHint)
            if (method.kind != AlipayFunding.Kind.BANK || method.bank.isBlank() || method.last4.isBlank())
                return@singleOrNull false
            val card = cards.singleOrNull { card -> AlipayOrderMatcher.matchesCard(card, method) }
            card?.id == row.accountId && (AlipayCmbCrossMerger.sameMerchant(it.merchantRaw, row.merchantRaw) ||
                (row.paymentChannel == PayChannel.ALIPAY.name && abs(at - it.occurredAt) <= 2_000L) ||
                (it.dedupHash.startsWith("ali-bill:out:order:") && at / 60_000 == it.occurredAt / 60_000 &&
                    (AlipayNoticeMatcher.isPaired(row) || waitingNotice(it) != null)))
        } ?: return
        val candidates = dao.findByAmountWithin(row.amountCents, review.occurredAt - WINDOW, review.occurredAt + WINDOW)
            .filter { it.accountId == row.accountId && it.type != TxType.INCOME && it.reviewStatus != ReviewStatus.IGNORED }
        if (candidates.singleOrNull()?.id == id && dao.findByAlipayBill(review.dedupHash) == null &&
            dao.linkAlipayBill(id, review.dedupHash) == 1) {
            dao.resolveReview(review.dedupHash, id)
            val notice = waitingNotice(review)
            if (notice != null && !AlipayNoticeMatcher.isPaired(row) && row.type == TxType.EXPENSE &&
                WeChatCmbMatcher.canMove(db, row)) {
                AlipayNoticeMatcher.bindNotice(db, row, notice.occurredAt, notice.merchantRaw, LedgerCaptureBridge.rulesJson)
                dao.resolveReview(notice.dedupHash, id)
            }
            AlipayNoticeMatcher.settleVerifiedCard(db, id, review.merchantRaw, LedgerCaptureBridge.rulesJson)
        }
    }
}
