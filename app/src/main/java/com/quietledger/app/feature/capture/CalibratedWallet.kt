package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.payment.PayChannel

/** 钱包暂扣已经包含在校准余额中。迁到卡后只保留一份已处理的凭证，不进入收件箱。 */
internal object CalibratedWallet {
    private const val PREFIX = "calibrated-wallet:"
    private const val BILL = "${PREFIX}bill:"

    suspend fun remember(db: AppDatabase, tx: TransactionEntity) {
        val key = tx.wechatBillKey?.let { BILL + it } ?: (PREFIX + tx.dedupHash)
        db.transactionDao().addReview(SyncReviewEntity(
            dedupHash = key, accountId = tx.accountId, amountCents = tx.amountCents,
            occurredAt = tx.occurredAt, merchantRaw = tx.merchantRaw, isCredit = false,
            excludeFromBudget = false, originTxId = tx.id, resolved = true, fundingHint = tx.paymentChannel,
        ))
    }

    /** 仅供已核实的独立余额付款使用。插入成功后，调用方在同一事务消费凭证。 */
    suspend fun match(
        db: AppDatabase, wallet: Long, channel: PayChannel, cents: Long, paidAt: Long, merchant: String,
        origin: Long? = null, billKey: String? = null,
    ): String? {
        val dao = db.transactionDao()
        val start = paidAt / 60_000L * 60_000L
        val hint = when (channel) {
            PayChannel.WECHAT -> WeChatCmbMatcher.CALIBRATED
            PayChannel.ALIPAY -> AlipayCmbCrossMerger.CALIBRATED
        }
        val evidence = dao.bankReviewsAt(wallet, cents, false, start, start + 59_999L).singleOrNull {
            if (!it.resolved || !it.dedupHash.startsWith(PREFIX) || it.fundingHint != hint ||
                origin != null && it.originTxId != origin) return@singleOrNull false
            // 微信列表只精确到分钟，优先核对原账单键。通知不能证明之后发生的其他付款。
            if (it.dedupHash.startsWith(BILL)) billKey != null && it.dedupHash == BILL + billKey
            else paidAt / 1000 <= it.occurredAt / 1000 && WeChatCmbMatcher.sameShop(it.merchantRaw, merchant)
        } ?: return null
        val card = dao.findById(evidence.originTxId) ?: return null
        if (card.amountCents != cents || card.occurredAt / 60_000 != paidAt / 60_000 ||
            card.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit == 0 || card.wechatBillKey != null ||
            card.alipayBillKey != null || card.cmbBillKey != null || !BankWalletMatcher.canSettle(db, card) ||
            db.accountDao().findById(card.accountId)?.let(BankCardLookup::isEnabledBankCard) != true) return null
        if (card.paymentChannel != channel.name &&
            !(channel == PayChannel.WECHAT && card.paymentChannel == "TENPAY")) return null
        return evidence.dedupHash
    }
}
