package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.engine.ledger.AccountRefundRules
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.wechat.WeChatBillRow
import com.quietledger.app.core.engine.wechat.WeChatPaymentDetail
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType

/** 同分钟同额的银行通知先记银行卡，微信主动同步再用详情核实。保留旧账单已有的关联。 */
internal object WeChatCmbMatcher {
    const val BALANCE = "WECHAT_BALANCE"
    const val CALIBRATED = "WECHAT_CALIBRATED"
    const val CARD_REVIEW = "招行微信支付"
    const val BILL_REVIEW = "微信账单待核对"
    private const val DELETED_PAYMENT = "微信原单已删除，待核对付款方式"
    private const val MINUTE = 60_000L
    private val ordinarySyncKinds = setOf("", "NEW", "MERCHANT")
    private val noticeToken = Regex("""(?:^| )notice=([0-9a-f]{64})(?: |$)""")
    private val walletRoles = CaptureRole.PAYMENT_PAGE.bit or CaptureRole.PAYMENT_NOTIFY.bit

    // 仅有校名的微信消费不代表充值，带有明确充值用途的记录仍按原规则处理。
    fun isCampusSale(name: String) = "东北大学" in name &&
        listOf("充值", "圈存", "圈款", "缴费服务大厅", "统一支付平台", "校园卡", "一卡通").none(name::contains)

    fun sameShop(a: String, b: String): Boolean {
        val name = MerchantNormalizer.normalize(a)
        return !AlipayCmbCrossMerger.isPlaceholderMerchant(name) && name == MerchantNormalizer.normalize(b)
    }

    private suspend fun near(db: AppDatabase, cents: Long, at: Long): List<TransactionEntity> {
        val start = at / MINUTE * MINUTE
        return db.transactionDao().findByAmountWithin(cents, start, start + MINUTE - 1).filter {
            it.reviewStatus != ReviewStatus.IGNORED && it.refundOfTxId == null && it.alipayBillKey == null
        }
    }

    private fun isNotification(tx: TransactionEntity) =
        tx.type == TxType.EXPENSE && tx.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit != 0 &&
            !tx.dedupHash.startsWith("cmbq:") &&
            (tx.cmbBillKey == null || tx.mergedRolesMask and walletRoles != 0)

    private fun isCardReview(review: SyncReviewEntity) =
        review.fundingHint == CARD_REVIEW || BankNotificationLedger.isWechatConflict(review)

    fun isManualBillCheck(review: SyncReviewEntity) =
        review.fundingHint == BILL_REVIEW || review.fundingHint == DELETED_PAYMENT

    fun isBillCheck(review: SyncReviewEntity) =
        isManualBillCheck(review) || review.fundingHint == SyncReviewEntity.AUTO_WECHAT

    private fun isHeldNotice(review: SyncReviewEntity) =
        isCardReview(review) && !review.dedupHash.startsWith("cmbq:")

    private fun supported(account: AccountEntity) = BankCardLookup.isCmbBankCard(account) ||
        BankCardLookup.isEnabledBankCard(account) && BankApp.forName(account.bankName) != null

    private suspend fun resolveCard(db: AppDatabase, proof: WeChatPaymentDetail): AccountEntity? {
        val tail = proof.cardLast4 ?: return null
        val enabled = db.accountDao().getEnabled()
        if (proof.bankName == WeChatPaymentDetail.CMB) return BankCardLookup.resolveCmb(enabled, tail)
        val bank = BankApp.forName(proof.bankName) ?: return null
        return BankNotificationLedger.cards(bank, enabled).singleOrNull { it.cardLast4 == tail }
    }

    suspend fun bankMatches(
        db: AppDatabase, review: SyncReviewEntity, forBill: Boolean = true,
    ): List<TransactionEntity> {
        val rows = near(db, review.amountCents, review.occurredAt).filter {
            (!forBill || it.wechatBillKey == null) &&
                it.paymentChannel in setOf("", Channel.UNKNOWN.name, Channel.TENPAY.name, Channel.WECHAT.name)
        }
        if (rows.isEmpty()) return emptyList()
        val enabled = db.accountDao().getEnabled()
        val cards = enabled.filter(::supported).associateBy { it.id }
        val campus = enabled.find { it.accountKey == "NEU_CAMPUS" }?.id
        // 老版本的通用银行渠道只在通知记录里。缺少凭据时不把手工流水、支付宝或其他渠道当微信。
        val oldChannels = if (rows.any { tx -> tx.paymentChannel.isEmpty() && isNotification(tx) &&
                cards[tx.accountId]?.let { !BankCardLookup.isCmbBankCard(it) } == true })
            BankWalletMatcher.bankChannels(db, review.amountCents, review.occurredAt) else emptyMap()
        return rows.filter { tx ->
            val card = cards[tx.accountId] ?: return@filter false
            if (!BankCardLookup.isCmbBankCard(card)) {
                return@filter isNotification(tx) && tx.cmbBillKey == null &&
                    (tx.paymentChannel.isNotEmpty() || tx.id in oldChannels && oldChannels[tx.id] != PayChannel.ALIPAY)
            }
            (tx.type == TxType.EXPENSE || tx.type == TxType.TRANSFER && campus != null && tx.targetAccountId == campus) &&
                (isNotification(tx) || (tx.cmbBillKey != null || tx.dedupHash.startsWith("cmbq:") ||
                    tx.paymentChannel == Channel.WECHAT.name || tx.paymentChannel == Channel.TENPAY.name) &&
                    sameShop(tx.merchantRaw, review.merchantRaw))
        }
    }

    /** 成功页可能连续刷新多次。实时只补占位商户，不把任何一次刷新当作第二张微信账单。 */
    suspend fun matchLiveNotice(
        db: AppDatabase, review: SyncReviewEntity, role: CaptureRole, rules: String,
    ): Long? {
        val cards = bankMatches(db, review, forBill = false).filter(::isNotification)
        if (cards.isEmpty()) return null
        val tx = cards.singleOrNull()
        if (tx == null) {
            if (role == CaptureRole.PAYMENT_NOTIFY) {
                db.transactionDao().addReview(review.copy(fundingHint = BankWalletMatcher.REVIEW_HINT))
            }
            return 0L
        }
        // 一条银行卡扣款只能接收一条独立的微信通知。付款页刷新可以反复出现。
        if (role == CaptureRole.PAYMENT_NOTIFY && tx.mergedRolesMask and role.bit != 0) {
            db.transactionDao().addReview(review.copy(originTxId = tx.id, fundingHint = BankWalletMatcher.REVIEW_HINT))
            return 0L
        }
        if (tx.wechatBillKey == null && canMove(db, tx) && tx.syncKind in ordinarySyncKinds) {
            val state = if (tx.enrichmentState == EnrichmentState.RAW) EnrichmentState.CONTEXT_LINKED else tx.enrichmentState
            db.transactionDao().updateCrossSourceMerge(tx.id, tx.type, tx.effectiveAmountCents, tx.accountId,
                tx.targetAccountId, tx.merchantRaw, tx.merchantNormalized, tx.itemTitle, tx.orderId, state,
                tx.mergedRolesMask or role.bit)
            BankWalletMatcher.settlePurchase(db, tx.id, review.merchantRaw, rules)
            BankWalletMatcher.bindChannel(db, tx, PayChannel.WECHAT, review.occurredAt)
        }
        return tx.id
    }

    suspend fun walletMatches(
        db: AppDatabase, review: SyncReviewEntity, notice: Boolean = isHeldNotice(review),
    ): List<TransactionEntity> {
        val account = db.accountDao().findByAccountKey(PayChannel.WECHAT.accountKey)?.takeIf { it.isEnabled }
            ?: return emptyList()
        val start = review.occurredAt / MINUTE * MINUTE
        val confirmed = db.transactionDao().bankReviewsAt(account.id, review.amountCents, false, start, start + MINUTE - 1)
            .filter { it.resolved && it.fundingHint == "微信零钱" }.mapTo(mutableSetOf()) { it.originTxId }
        return near(db, review.amountCents, review.occurredAt).filter {
            it.accountId == account.id && it.type == TxType.EXPENSE &&
                ((notice && it.wechatBillKey == null) || (it.id !in confirmed && it.paymentChannel != BALANCE)) &&
                it.cmbBillKey == null &&
                it.mergedRolesMask and walletRoles != 0 &&
                (it.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit == 0 || it.wechatBillKey != null) &&
                it.categoryId != PaymentIntent.SOCIAL_TRANSFER && !WeChatOutgoing.isPage(it.dedupHash) &&
                (notice || sameShop(it.merchantRaw, review.merchantRaw))
        }
    }

    internal fun refundCandidates(rows: List<TransactionEntity>, amount: Long, merchant: String) = rows.filter {
        it.type == TxType.EXPENSE && it.reviewStatus != ReviewStatus.IGNORED && it.amountCents >= amount &&
            it.alipayBillKey == null && it.paymentChannel !in setOf(Channel.ALIPAY.name, Channel.OTHER.name) &&
            sameShop(it.merchantRaw, merchant)
    }

    /** 同一商户在钱包、银行卡均有消费时不能猜退款账户。仅对已关联银行卡的原单接管退款。 */
    suspend fun cardRefund(
        db: AppDatabase, rows: List<TransactionEntity>, request: AccountRefundLedger.Request,
    ): AccountRefundLedger.Result? {
        val merchant = AccountRefundRules.stripRefundWords(request.merchantHint)
        val possible = refundCandidates(rows, request.amountCents, merchant)
        if (possible.none { it.wechatBillKey != null && it.paymentChannel == Channel.WECHAT.name &&
                it.accountId != request.accountId }) return null
        val original = possible.singleOrNull()
        if (original == null || db.accountDao().findById(original.accountId)?.let { BankCardLookup.isEnabledBankCard(it) } != true) {
            // 纯列表中的孤立退款仍按原规则处理。已有关联银行卡且存在歧义时必须保留核对入口。
            AccountRefundLedger.holdRefund(db, request.accountId, request.amountCents, request.occurredAt,
                request.title, request.dedupHash, wechatAccountUncertain = true)
            return AccountRefundLedger.Result.Unmatched("微信退款原单待核对")
        }
        // 已有退款时仍用原有同额、时间和剩余可退额保护，避免两端重报再次加钱。
        val first = db.transactionDao().findRefundsOf(original.id).isEmpty()
        return AccountRefundLedger.recordInTx(db, request.copy(accountId = original.accountId,
            merchantHint = merchant, anchorOriginId = original.id.takeIf { first }))
    }

    /** 只新增关联，尤其不能覆盖用户已编辑的银行卡交易。 */
    suspend fun bindBill(db: AppDatabase, original: TransactionEntity, key: String) {
        check(db.transactionDao().linkPayment(original.id, Channel.WECHAT.name, wechatKey = key) == 1)
        if (isNotification(original)) BankWalletMatcher.bindChannel(db, original, PayChannel.WECHAT, original.occurredAt)
    }

    /** 在查找同名零钱消费之前处理旧关联，避免把新录入的同额手工账当成已删除的原单。 */
    suspend fun recheckDeletedBill(db: AppDatabase, wallet: Long, row: WeChatBillRow): Boolean {
        val dao = db.transactionDao()
        val prior = dao.review(billToken(row)) ?: return false
        if (!isBillCheck(prior) || prior.accountId != wallet || prior.isCredit) return false
        if (!prior.resolved) return prior.fundingHint == DELETED_PAYMENT
        if (prior.originTxId == 0L) return true
        if (dao.findById(prior.originTxId) != null) return false
        if (!row.refunded && prior.amountCents == row.amountCents && prior.occurredAt / MINUTE == row.occurredAt / MINUTE) {
            dao.reopenDeletedWechatPayment(prior.dedupHash, wallet, DELETED_PAYMENT)
        }
        return true
    }

    /** null 表示继续走钱包逻辑，0 表示已暂存核对或用户明确忽略。 */
    suspend fun incomingBill(
        db: AppDatabase, wallet: Long, row: WeChatBillRow, unique: Boolean, singlePayment: Boolean = unique,
    ): Long? {
        val dao = db.transactionDao()
        val review = WalletNotificationGuard.candidate(wallet, row.toIntent(), row.dedupHash)
            .copy(fundingHint = BILL_REVIEW)
        val prior = dao.review(review.dedupHash)
        // 上一屏留下的冲突，不能因滚动或银行补齐商户名就视为已确认。
        if (prior != null) return if (prior.resolved && prior.originTxId > 0L &&
            dao.findById(prior.originTxId) != null) prior.originTxId else 0L
        val matches = bankMatches(db, review)
        if (matches.isEmpty()) return null
        val original = matches.singleOrNull()
        if (!unique || original == null || isNotification(original) || original.paymentChannel != Channel.WECHAT.name) {
            val automatic = singlePayment && original != null && isNotification(original) &&
                BankWalletMatcher.canSettle(db, original)
            dao.addReview(review.copy(originTxId = original?.id?.takeIf { unique } ?: 0L,
                fundingHint = if (automatic) SyncReviewEntity.AUTO_WECHAT else BILL_REVIEW))
            // 只有银行通知、还没收到微信通知或付款页时，先不改变原单状态，等详情确认。
            if (automatic && original != null && original.mergedRolesMask and walletRoles != 0) {
                BankWalletMatcher.settlePurchase(db, original.id)
            }
            // 同一条待核对通知已在列表中找到唯一对应项，改由账单详情核对。不同的第二条通知不能顺带消掉。
            if (unique && original != null && original.mergedRolesMask and CaptureRole.PAYMENT_NOTIFY.bit == 0) {
                val start = row.occurredAt / MINUTE * MINUTE
                dao.bankReviewsAt(wallet, row.amountCents, false, start, start + MINUTE - 1).singleOrNull {
                    !it.resolved && it.fundingHint == BankWalletMatcher.REVIEW_HINT && it.originTxId == original.id &&
                        sameShop(it.merchantRaw, row.title) && WalletNotificationGuard.kind(it) == PaymentKind.PAYMENT
                }?.let { dao.resolveReview(it.dedupHash, original.id) }
            }
            return 0L
        }
        bindBill(db, original, row.dedupHash)
        return original.id
    }

    suspend fun rememberBank(db: AppDatabase, tx: TransactionEntity, bankKey: String, channel: Channel) {
        if (channel == Channel.UNKNOWN || tx.cmbBillKey != null && tx.cmbBillKey != bankKey) return
        if (tx.alipayBillKey != null || tx.paymentChannel == BALANCE) return
        val source = if (tx.wechatBillKey != null || tx.paymentChannel == Channel.WECHAT.name && channel == Channel.TENPAY)
            Channel.WECHAT.name else channel.name
        if (tx.cmbBillKey != bankKey || tx.paymentChannel != source) {
            check(db.transactionDao().linkPayment(tx.id, source, bankKey = bankKey) == 1)
        }
    }

    /** null 表示没有微信候选，0 表示暂存，正数为保留的原账单。 */
    suspend fun incomingCard(
        db: AppDatabase, review: SyncReviewEntity, channel: Channel, unique: Boolean, campus: Long?,
        notice: Boolean = false,
    ): Long? {
        val candidates = walletMatches(db, review, notice)
        if (candidates.isEmpty()) return null
        val only = candidates.singleOrNull()
        if ((notice || channel == Channel.WECHAT) && unique && only != null &&
            moveToCard(db, only, review, campus, noticeChannel = channel.takeIf { notice })) return only.id
        db.transactionDao().addReview(review.copy(originTxId = only?.id ?: 0L))
        return 0L
    }

    suspend fun canMove(db: AppDatabase, tx: TransactionEntity, manual: Boolean = false) =
        tx.balanceApplied && tx.aaReceivableId == null && tx.effectiveAmountCents == tx.amountCents &&
            tx.reviewStatus != ReviewStatus.IGNORED && tx.refundOfTxId == null &&
            (manual || tx.reviewStatus != ReviewStatus.USER_CONFIRMED) && db.transactionDao().findRefundsOf(tx.id).isEmpty()

    private fun billToken(row: WeChatBillRow) = WalletNotificationGuard.reviewHash(row.kind, row.dedupHash)

    /** 待办和能否点开分开判断。临时停用银行卡仍保留待办，重新启用后可以再核对。 */
    suspend fun pendingRows(db: AppDatabase, rows: List<WeChatBillRow>): List<WeChatBillRow> {
        val dao = db.transactionDao()
        val pending = dao.unresolvedIncludingAutomatic().filter { isBillCheck(it) || isCardReview(it) }
        if (pending.isEmpty()) return emptyList()
        val bills = pending.filter(::isBillCheck).mapTo(mutableSetOf()) { it.dedupHash }
        val cards = pending.filter(::isHeldNotice).filter {
            db.accountDao().findById(it.accountId)?.let(::supported) == true
        }
        return rows.filter { row ->
            if (row.kind != PaymentKind.PAYMENT || row.refunded) return@filter false
            if (billToken(row) in bills) return@filter true
            val candidates = cards.filter { it.amountCents == row.amountCents &&
                it.occurredAt / MINUTE == row.occurredAt / MINUTE }
            if (candidates.isEmpty()) return@filter false
            val tx = dao.findByWechatBill(row.dedupHash) ?: return@filter false
            canMove(db, tx) && candidates.any { bank -> walletMatches(db, bank).any { it.id == tx.id } }
        }
    }

    /** 每次点击前重新读取待办。前一笔加载期间用户可能已经处理了下一笔。 */
    suspend fun canInspect(db: AppDatabase, row: WeChatBillRow): Boolean {
        if (row.kind != PaymentKind.PAYMENT || row.refunded) return false
        val dao = db.transactionDao()
        val bill = dao.review(billToken(row))
        if (bill == null) return pendingRows(db, listOf(row)).isNotEmpty()
        if (bill.resolved || !isBillCheck(bill) ||
            db.accountDao().findById(bill.accountId)?.isEnabled != true) return false
        if (bill.fundingHint == DELETED_PAYMENT) return bill.originTxId > 0L &&
            dao.findById(bill.originTxId) == null && dao.findByWechatBill(row.dedupHash) == null
        return bankMatches(db, bill, forBill = false).any {
            isNotification(it) && it.categoryId != PaymentIntent.SOCIAL_TRANSFER && canMove(db, it)
        }
    }

    /** 多笔微信先到时不能任选一笔迁移。全部核实为零钱后，原来的银行通知才是另一笔独立消费。 */
    private suspend fun postSeparateNotice(db: AppDatabase, review: SyncReviewEntity): Int {
        if (!isHeldNotice(review) || review.originTxId != 0L || review.isCredit) return 0
        if (walletMatches(db, review).isNotEmpty()) return 0
        val dao = db.transactionDao()
        val start = review.occurredAt / MINUTE * MINUTE
        val rows = dao.findByAmountWithin(review.amountCents, start, start + MINUTE - 1)
        if (rows.any { it.accountId == review.accountId && it.type != TxType.INCOME } ||
            rows.count { it.paymentChannel == BALANCE && it.wechatBillKey != null &&
                it.reviewStatus != ReviewStatus.IGNORED } < 2) return 0
        if (BankNotificationLedger.isWechatConflict(review))
            return if (BankNotificationLedger.postIndependentInTx(db, review)) 1 else 0
        if (db.accountDao().findById(review.accountId)?.let { BankCardLookup.isCmbBankCard(it) } != true ||
            CmbCaptureCoordinator.campusTarget(db, review.merchantRaw) != null) return 0
        val result = UnifiedLedgerWriter.ingestInTx(db, CaptureSignal(
            source = CaptureSource.CMB_APP_NOTIF, packageName = PackageWhitelist.CMB,
            type = TxType.EXPENSE, amountCents = review.amountCents, accountId = review.accountId,
            merchantRaw = review.merchantRaw, dedupHash = review.dedupHash, occurredAt = review.occurredAt,
            applyBalanceDelta = true,
        )) as? UnifiedLedgerWriter.ItemOutcome.Inserted ?: return 0
        dao.resolveReview(review.dedupHash, result.entity.id)
        db.rawCaptureEventDao().confirmNotification(review.occurredAt, "notice=${review.dedupHash} ",
            result.entity.id, " confirmed=wechat-detail")
        return 1
    }

    /** 原单删除时指纹也被释放。仅复用同卡、同原单且有正文时间的唯一通知身份。 */
    private suspend fun originalBankNotice(
        db: AppDatabase, review: SyncReviewEntity, card: AccountEntity, start: Long,
    ): Pair<Long, String>? {
        val cmb = BankCardLookup.isCmbBankCard(card)
        val issuer = if (cmb) PackageWhitelist.CMB else BankApp.forName(card.bankName)?.packageName ?: return null
        val kind = if (cmb) LedgerCaptureBridge.EVENT_CMB_DEBIT else BankNotificationLedger.DEBIT_EVENT
        val prior = db.rawCaptureEventDao().recentNotifications(start, start + MINUTE - 1, review.amountCents, kind)
            .singleOrNull {
                it.linkedTransactionId == review.originTxId && it.packageName == issuer &&
                    " clock=${card.id}/normal/" in it.rawTextSanitized
            } ?: return null
        val token = noticeToken.find(prior.rawTextSanitized)?.groupValues?.get(1) ?: return null
        return prior.id to token
    }

    /** 只恢复曾经核准、随后删除的普通付款。以本轮读取的付款方式和付款秒数为准。 */
    private suspend fun restoreDeletedPayment(
        db: AppDatabase, review: SyncReviewEntity, row: WeChatBillRow, proof: WeChatPaymentDetail,
    ): Int {
        val dao = db.transactionDao()
        if (review.originTxId <= 0L || dao.findById(review.originTxId) != null || review.isCredit ||
            review.amountCents != row.amountCents || review.occurredAt / MINUTE != proof.paidAt / MINUTE ||
            dao.findByWechatBill(row.dedupHash) != null || dao.findByDedupHash(row.dedupHash) != null) return 0
        val wallet = db.accountDao().findById(review.accountId)?.takeIf {
            it.isEnabled && it.accountKey == PayChannel.WECHAT.accountKey
        } ?: return 0
        val target = if (proof.cardLast4 == null) wallet else resolveCard(db, proof) ?: return 0
        val start = proof.paidAt / MINUTE * MINUTE
        val end = start + MINUTE - 1
        // 只在恢复前检查跨分相邻一秒的同卡消费，保留核对机会，不据此跨分配对。
        val from = minOf(start, proof.paidAt - 1_000L)
        val through = maxOf(end, proof.paidAt + 1_999L)
        val conflict = dao.findByAmountWithin(row.amountCents, from, through).any {
            val relevant = if (it.occurredAt in start..end) it.accountId == target.id || it.accountId == wallet.id
                else proof.cardLast4 != null && it.accountId == target.id && it.type == TxType.EXPENSE
            relevant && it.type != TxType.INCOME && it.wechatBillKey == null &&
                !CmbNotificationGuard.otherWallet(it, PayChannel.WECHAT) && it.paymentChannel != Channel.OTHER.name
        }
        if (conflict || dao.bankReviewsAt(target.id, row.amountCents, false, start, end).any {
                !it.resolved && (BankNotificationLedger.owns(it.dedupHash) || CmbNotificationGuard.isNotice(it))
            }) return 0
        val notice = if (proof.cardLast4 == null) null else originalBankNotice(db, review, target, start)
        val result = UnifiedLedgerWriter.ingestInTx(db, CaptureSignal(
            source = CaptureSource.WECHAT_A11Y, packageName = PackageWhitelist.WECHAT, type = TxType.EXPENSE,
            accountId = target.id, amountCents = row.amountCents, merchantRaw = row.title, itemTitle = row.title,
            dedupHash = notice?.second ?: row.dedupHash, occurredAt = proof.paidAt, applyBalanceDelta = true,
            enrichmentState = EnrichmentState.ENRICHED, fixedReviewStatus = ReviewStatus.AUTO_CONFIRMED,
        )) as? UnifiedLedgerWriter.ItemOutcome.Inserted ?: return 0
        val channel = if (proof.cardLast4 == null) BALANCE else Channel.WECHAT.name
        check(dao.linkPayment(result.entity.id, channel, wechatKey = row.dedupHash) == 1)
        if (notice != null) {
            check(dao.addCaptureRole(result.entity.id, CaptureRole.BANK_NOTIFY.bit) == 1)
            db.rawCaptureEventDao().finishNotification(notice.first, result.entity.id, "")
        }
        dao.resolveReview(review.dedupHash, result.entity.id)
        return 1
    }

    /** 返回本次新增的消费笔数。读详情时不持有写锁，回来后在同一事务内重新核对尾号和秒数。 */
    suspend fun confirmDetail(db: AppDatabase, row: WeChatBillRow, proof: WeChatPaymentDetail): Int {
        if (row.kind != PaymentKind.PAYMENT || row.refunded || proof.billKey != row.dedupHash ||
            proof.paidAt / MINUTE != row.occurredAt / MINUTE) return 0
        val token = billToken(row)
        val dao = db.transactionDao()
        if (proof.cardLast4 == null && dao.review(token)?.let { isBillCheck(it) && it.fundingHint != DELETED_PAYMENT } == true) {
            return if (WalletNotificationGuard.confirmWechatBalance(db, token, proof.paidAt)) 1 else 0
        }
        var added = 0
        UnifiedLedgerWriter.withIngestLock(db) {
            val review = dao.review(token)?.takeIf { !it.resolved && isBillCheck(it) }
            if (review != null) {
                if (review.fundingHint == DELETED_PAYMENT) {
                    added = restoreDeletedPayment(db, review, row, proof)
                    return@withIngestLock
                }
                if (proof.cardLast4 == null) return@withIngestLock
                val card = resolveCard(db, proof)
                val matches = bankMatches(db, review).filter {
                    it.accountId == card?.id && isNotification(it) && it.categoryId != PaymentIntent.SOCIAL_TRANSFER &&
                        canMove(db, it, manual = true)
                }
                // 通知时间来自系统投递，常与微信相差数秒。多候选或银行交易明细仍须精确到秒。
                val candidate = matches.singleOrNull { it.occurredAt / 1000 == proof.paidAt / 1000 }
                    ?: matches.singleOrNull()?.takeIf { it.cmbBillKey == null && isNotification(it) }
                if (card == null || candidate == null) {
                    // 详情明确给出了另一张卡或出现多笔候选，不能静默绑定错误的扣款。
                    dao.requireManualReview(token, BILL_REVIEW)
                    return@withIngestLock
                }
                bindBill(db, candidate, row.dedupHash)
                dao.resolveReview(token, candidate.id)
                settleVerifiedCard(db, row, card.id)
            } else {
                val tx = dao.findByWechatBill(row.dedupHash) ?: return@withIngestLock
                if (!canMove(db, tx)) return@withIngestLock
                val pending = dao.reviews().filter { isHeldNotice(it) &&
                    it.amountCents == row.amountCents && it.occurredAt / MINUTE == row.occurredAt / MINUTE &&
                    walletMatches(db, it).any { candidate -> candidate.id == tx.id } }
                if (pending.isEmpty()) return@withIngestLock
                if (proof.cardLast4 == null) {
                    check(dao.linkPayment(tx.id, BALANCE) == 1)
                    BankWalletMatcher.settlePurchase(db, tx.id, row.title)
                    pending.singleOrNull()?.let { added = postSeparateNotice(db, it) }
                    return@withIngestLock
                }
                val card = resolveCard(db, proof) ?: return@withIngestLock
                val matches = pending.filter { it.accountId == card.id }
                val bank = matches.singleOrNull { it.occurredAt / 1000 == proof.paidAt / 1000 }
                    ?: matches.singleOrNull()?.takeIf(::isHeldNotice) ?: return@withIngestLock
                if (BankNotificationLedger.isWechatConflict(bank)) {
                    BankNotificationLedger.confirmWechatInTx(db, bank, tx)
                } else {
                    val campus = if (isCampusSale(bank.merchantRaw)) null else CmbCaptureCoordinator.campusTarget(db, bank.merchantRaw)?.id
                    if (moveToCard(db, tx, bank, campus)) dao.resolveReview(bank.dedupHash, tx.id)
                }
                settleVerifiedCard(db, row, card.id)
            }
        }
        return added
    }

    /** 详情核准后同时收起银行卡原流水的待办。重读实际关联，避免迁移未成功时误确认零钱。 */
    private suspend fun settleVerifiedCard(db: AppDatabase, row: WeChatBillRow, accountId: Long) {
        val dao = db.transactionDao()
        val tx = dao.findByWechatBill(row.dedupHash) ?: return
        if (tx.accountId != accountId || tx.paymentChannel != Channel.WECHAT.name || tx.amountCents != row.amountCents) return
        BankWalletMatcher.settlePurchase(db, tx.id, row.title)
    }

    /** 原地迁移账户，保留原 id、分类、分摊及预算选项。列表指纹交给待核对项。 */
    suspend fun moveToCard(
        db: AppDatabase, tx: TransactionEntity, review: SyncReviewEntity, campus: Long?, manual: Boolean = false,
        noticeChannel: Channel? = null,
    ): Boolean {
        val dao = db.transactionDao()
        if (!canMove(db, tx, manual)) return false
        val accounts = db.accountDao()
        val time = review.occurredAt
        if (tx.paymentChannel != CALIBRATED) {
            accounts.applyBalanceDelta(tx.accountId, tx.amountCents, time)
        } else if (noticeChannel != null && !manual && campus == null) {
            // 后续详情可能证实是独立的零钱消费，保留校准时已经包含这笔支出的证据。
            CalibratedWallet.remember(db, tx)
        }
        accounts.applyBalanceDelta(review.accountId, -tx.amountCents, time)
        if (campus != null) accounts.applyBalanceDelta(campus, tx.amountCents, time)
        // 同分同额只表示可能重复。两家店名不同时，银行卡保留自己的商户，微信订单稍后独立核对。
        val cardName = review.merchantRaw.takeIf { noticeChannel != null &&
            !AlipayCmbCrossMerger.isPlaceholderMerchant(it) && !sameShop(tx.merchantRaw, it) }
        val normalized = cardName?.let { MerchantNormalizer.normalize(it) } ?: tx.merchantNormalized
        val title = cardName?.let {
            LedgerCaptureBridge.resolveAliasTitle(db, normalized, it, review.accountId, TxType.EXPENSE)
        } ?: tx.itemTitle
        dao.updateCrossSourceMerge(tx.id, if (campus == null) TxType.EXPENSE else TxType.TRANSFER,
            if (campus == null) tx.effectiveAmountCents else 0L, review.accountId, campus, cardName ?: tx.merchantRaw,
            normalized, title, tx.orderId, EnrichmentState.ENRICHED,
            tx.mergedRolesMask or CaptureRole.BANK_NOTIFY.bit)
        if (campus != null) dao.updateClassification(tx.id, PaymentIntent.SOCIAL_TRANSFER, tx.classifyTier,
            tx.reviewStatus, tx.isFirstSeen)
        // 银行通知的事件令牌不能占用随后交易查询的正式指纹。
        val bankKey = review.dedupHash.takeIf { it.startsWith("cmbq:") }
        if (noticeChannel != null) {
            // 成功页正好出现在整分时，也可能和稍后的列表指纹相同。
            val bill = tx.wechatBillKey
            val reserved = bill ?: tx.dedupHash.takeIf {
                tx.occurredAt % MINUTE == 0L && it == DedupHash.txHash(tx.occurredAt, tx.amountCents, tx.merchantRaw)
            }
            val token = if (BankNotificationLedger.owns(review.dedupHash)) review.dedupHash.substringAfterLast(':')
                else review.dedupHash
            if (reserved != null) check(dao.deferWechatBill(tx.id, reserved, token) == 1)
            if (bill != null) {
                dao.addReview(SyncReviewEntity(WalletNotificationGuard.reviewHash(PaymentKind.PAYMENT, bill),
                    tx.accountId, tx.amountCents, tx.occurredAt, tx.merchantRaw, false, false, tx.id,
                    fundingHint = SyncReviewEntity.AUTO_WECHAT))
            }
        }
        val channel = when (noticeChannel) {
            null, Channel.UNKNOWN -> Channel.WECHAT.name
            else -> noticeChannel.name
        }
        check(dao.linkPayment(tx.id, channel, bankKey = bankKey) == 1)
        if (bankKey == null) dao.addReview(review.copy(originTxId = tx.id, resolved = true))
        if (!manual && tx.occurredAt != time) dao.updateOccurredAt(tx.id, time)
        if (noticeChannel != null && campus == null && !manual) BankWalletMatcher.settlePurchase(db, tx.id)
        return true
    }
}
