package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.payment.AlipayFunding
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType

/**
 * 支付宝余额 (`ALIPAY_BALANCE`) 与招商银行卡 (`CMB_4601`) ±2 分钟双向静默交叉合并。
 *
 * 同额和时间仅用于找候选，须同时有商户或明确渠道证据，且只能匹配一笔。
 * 调用方必须已持有 [UnifiedLedgerWriter.withIngestLock] 事务锁。
 */
object AlipayCmbCrossMerger {

    const val WINDOW_MS: Long = TimeWindows.TRANSFER_WINDOW_MS // 120_000L (±2 分钟)
    private const val ALIPAY_KEY = "ALIPAY_BALANCE"
    internal const val CALIBRATED = "ALIPAY_CALIBRATED"
    internal fun cardMatches(card: AccountEntity, funding: AlipayFunding): Boolean {
        if (!BankCardLookup.isEnabledBankCard(card)) return false
        if (funding.last4.isNotEmpty() && card.cardLast4 != funding.last4) return false
        if (funding.bank == "招商银行") return BankCardLookup.isCmbBankCard(card)
        BankApp.forName(funding.bank)?.let { return BankApp.forName(card.bankName) == it && !BankCardLookup.isCmbBankCard(card) }
        return funding.bank.isEmpty() || card.bankName.orEmpty().contains(funding.bank) || card.name.contains(funding.bank)
    }

    fun acceptsAlipay(tx: TransactionEntity) = tx.wechatBillKey == null &&
        (tx.paymentChannel.isEmpty() || tx.paymentChannel == "UNKNOWN" || tx.paymentChannel == "ALIPAY")

    internal fun sameMerchant(first: String, second: String): Boolean {
        fun clean(name: String) = MerchantNormalizer.normalize(name.trim()
            .removePrefix("支付宝").removePrefix("支付寶").trimStart('-', '－', ' ', '：'))
        val a = clean(first)
        val b = clean(second)
        return !isPlaceholderMerchant(a) && !isPlaceholderMerchant(b) &&
            (a == b || (minOf(a.length, b.length) >= 4 && (a.contains(b) || b.contains(a))))
    }

    private fun compatible(bank: String, merchant: String, targetedCard: Boolean): Boolean {
        val bankText = bank.trim().replace("支付寶", "支付宝")
        if (bankText.startsWith("微信") || bankText.startsWith("财付通")) return false
        if (sameMerchant(bankText, merchant)) return true
        val genericBank = isPlaceholderMerchant(bankText)
        val marked = bankText.startsWith("支付宝")
        return (targetedCard || marked) && (genericBank || isPlaceholderMerchant(merchant))
    }

    private val PLACEHOLDER_MERCHANTS = setOf(
        "支付", "付款", "微信", "微信支付", "微信支付消费", "零钱", "已支付", "已支出", "向商户付款",
        "支付宝", "支付宝消费", "付款成功", "支付成功", "消费", "商户", "交易提醒", "支出", "收款",
    )

    fun isPlaceholderMerchant(name: String): Boolean {
        val t = name.trim()
        return t.length <= 1 || t in PLACEHOLDER_MERCHANTS
    }

    /**
     * 方向 A（招行后到）：招行准备写入金额 [amountCents]、时间 [occurredAt] 的支出/校园卡转账前，
     * 查 `ALIPAY_BALANCE` 在 ±2 分钟内同金额 `EXPENSE`；命中则原地迁移 `account_id -> CMB_4601` 并回滚支付宝余额、扣减招行余额。
     */
    suspend fun tryMergeCmbIncomingInTx(
        db: AppDatabase,
        cmbAccountId: Long,
        amountCents: Long,
        occurredAt: Long,
        incomingMerchant: String,
        incomingType: TxType,
        incomingTargetAccountId: Long?,
        incomingRoleBit: Int,
        rulesJson: String,
        nowMillis: Long,
    ): TransactionEntity? {
        if (amountCents <= 0L) return null
        if (incomingType != TxType.EXPENSE && incomingType != TxType.TRANSFER) return null
        val alipay = db.accountDao().findByAccountKey(ALIPAY_KEY) ?: return null
        val candidates = db.transactionDao()
            .findByAmountWithin(amountCents, occurredAt - WINDOW_MS, occurredAt + WINDOW_MS)
            .filter {
                it.accountId == alipay.id && it.type == TxType.EXPENSE && it.alipayBillKey == null &&
                    it.refundOfTxId == null && it.aaReceivableId == null &&
                    it.reviewStatus != ReviewStatus.IGNORED && it.reviewStatus != ReviewStatus.USER_CONFIRMED &&
                    it.enrichmentState == EnrichmentState.RAW &&
                    compatible(incomingMerchant, it.merchantRaw, false)
            }
        val target = candidates.singleOrNull() ?: return null
        val bestMerchant = pickBetterMerchant(target.merchantRaw, incomingMerchant)
        val bestNorm = MerchantNormalizer.normalize(bestMerchant)
        val bestTitle = bestMerchant.ifBlank { target.itemTitle }
        val newEnrichment = if (!isPlaceholderMerchant(bestMerchant)) {
            EnrichmentState.ENRICHED
        } else {
            target.enrichmentState
        }
        val mergedRoles = target.mergedRolesMask or incomingRoleBit

        // 原子回滚支付宝余额 +X，扣减招行余额 -X；若迁移后为内部转账且有目标账户（如校园卡），同步给目标账户 +X
        if (target.balanceApplied) {
            if (target.paymentChannel != CALIBRATED) db.accountDao().applyBalanceDelta(alipay.id, amountCents, nowMillis)
            db.accountDao().applyBalanceDelta(cmbAccountId, -amountCents, nowMillis)
            if (incomingType == TxType.TRANSFER && incomingTargetAccountId != null) {
                db.accountDao().applyBalanceDelta(incomingTargetAccountId, amountCents, nowMillis)
            }
        }

        db.transactionDao().updateCrossSourceMerge(
            id = target.id,
            type = incomingType,
            effectiveAmountCents = if (incomingType == TxType.TRANSFER) 0L else target.effectiveAmountCents,
            accountId = cmbAccountId,
            targetAccountId = incomingTargetAccountId,
            merchantRaw = bestMerchant,
            merchantNormalized = bestNorm,
            itemTitle = bestTitle,
            orderId = target.orderId,
            enrichmentState = newEnrichment,
            mergedRolesMask = mergedRoles,
        )
        if (target.paymentChannel == CALIBRATED) {
            check(db.transactionDao().linkPayment(target.id, "ALIPAY") == 1)
        }

        if (incomingType == TxType.TRANSFER) {
            db.transactionDao().updateClassification(
                id = target.id,
                categoryId = "social_transfer",
                tier = target.classifyTier,
                status = target.reviewStatus,
                isFirstSeen = target.isFirstSeen,
            )
        } else if (target.reviewStatus != ReviewStatus.USER_CONFIRMED && bestMerchant.isNotBlank()) {
            val verdict = LedgerCaptureBridge.classify(
                db, rulesJson, bestMerchant, amountCents, target.occurredAt,
                accountId = cmbAccountId, txType = incomingType,
            )
            db.transactionDao().updateClassification(
                id = target.id,
                categoryId = verdict.categoryId,
                tier = verdict.tier,
                status = verdict.reviewStatus,
                isFirstSeen = verdict.isFirstSeen,
            )
        }
        return db.transactionDao().findById(target.id)
    }

    /**
     * 方向 B（支付宝后到）：支付宝准备写入金额 [amountCents]、时间 [occurredAt] 的 `EXPENSE` 前，
     * 查 `CMB_4601` 在 ±2 分钟内同金额 `EXPENSE`（或目标为 `NEU_CAMPUS` 的 `TRANSFER`）；
     * 命中则绝不新建第二笔、绝不扣支付宝余额，仅在带来更具体商户名时补全招行记录并重跑未确认分类。
     */
    suspend fun tryMergeAlipayIncomingInTx(
        db: AppDatabase,
        amountCents: Long,
        occurredAt: Long,
        incomingMerchant: String,
        incomingRoleBit: Int,
        rulesJson: String,
        funding: AlipayFunding = AlipayFunding(AlipayFunding.Kind.UNKNOWN),
    ): TransactionEntity? = mergeAlipayInTx(db, amountCents, occurredAt, incomingMerchant, incomingRoleBit,
        rulesJson, funding, transfersOnly = false)

    /** 普通付款只在同一分钟配对，已记账的内部转账仍按原规则补充支付宝来源。 */
    internal suspend fun mergeAlipayInTx(
        db: AppDatabase, amountCents: Long, occurredAt: Long, incomingMerchant: String, incomingRoleBit: Int,
        rulesJson: String, funding: AlipayFunding, transfersOnly: Boolean,
    ): TransactionEntity? {
        if (amountCents <= 0L || (funding.kind != AlipayFunding.Kind.BANK &&
                funding.kind != AlipayFunding.Kind.UNKNOWN)) return null
        val cards = db.accountDao().getEnabled().filter { BankCardLookup.isCmbBankCard(it) && cardMatches(it, funding) }
        if (cards.isEmpty()) return null
        val targetedCard = funding.last4.isNotEmpty() && cards.size == 1
        val alipayId = db.accountDao().findByAccountKey(ALIPAY_KEY)?.id
        val candidates = db.transactionDao()
            .findByAmountWithin(amountCents, occurredAt - WINDOW_MS, occurredAt + WINDOW_MS)
            .filter { tx ->
                cards.any { it.id == tx.accountId } && acceptsAlipay(tx) && tx.alipayBillKey == null &&
                    tx.refundOfTxId == null && tx.reviewStatus != ReviewStatus.IGNORED &&
                    ((!transfersOnly && tx.type == TxType.EXPENSE) ||
                        (tx.type == TxType.TRANSFER && tx.targetAccountId != alipayId)) &&
                    compatible(tx.merchantRaw, incomingMerchant, targetedCard)
            }
        val target = candidates.singleOrNull() ?: return null
        if (target.reviewStatus == ReviewStatus.USER_CONFIRMED || target.aaReceivableId != null) return target
        val incomingHasRealMerchant = !isPlaceholderMerchant(incomingMerchant)
        val targetIsWeak = isPlaceholderMerchant(target.merchantRaw)
        val shouldUpgradeMerchant = incomingHasRealMerchant && targetIsWeak
        val bestMerchant = if (shouldUpgradeMerchant) incomingMerchant.trim() else target.merchantRaw
        val bestNorm = MerchantNormalizer.normalize(bestMerchant)
        val bestTitle = if (shouldUpgradeMerchant) bestMerchant else target.itemTitle
        val newEnrichment = if (incomingHasRealMerchant) EnrichmentState.ENRICHED else target.enrichmentState
        val mergedRoles = target.mergedRolesMask or incomingRoleBit

        if (shouldUpgradeMerchant || mergedRoles != target.mergedRolesMask || newEnrichment != target.enrichmentState) {
            db.transactionDao().updateCrossSourceMerge(
                id = target.id,
                type = target.type,
                effectiveAmountCents = target.effectiveAmountCents,
                accountId = target.accountId,
                targetAccountId = target.targetAccountId,
                merchantRaw = bestMerchant,
                merchantNormalized = bestNorm,
                itemTitle = bestTitle,
                orderId = target.orderId,
                enrichmentState = newEnrichment,
                mergedRolesMask = mergedRoles,
            )
            if (target.type == TxType.EXPENSE && shouldUpgradeMerchant) {
                val verdict = LedgerCaptureBridge.classify(
                    db, rulesJson, bestMerchant, amountCents, target.occurredAt,
                    accountId = target.accountId, txType = target.type,
                )
                db.transactionDao().updateClassification(
                    id = target.id,
                    categoryId = verdict.categoryId,
                    tier = verdict.tier,
                    status = verdict.reviewStatus,
                    isFirstSeen = verdict.isFirstSeen,
                )
            }
        }
        return db.transactionDao().findById(target.id)
    }

    private fun pickBetterMerchant(existing: String, incoming: String): String {
        val eTrim = existing.trim()
        val iTrim = incoming.trim()
        val eWeak = isPlaceholderMerchant(eTrim)
        val iWeak = isPlaceholderMerchant(iTrim)
        return when {
            eWeak && !iWeak -> iTrim
            !eWeak && iWeak -> eTrim
            !eWeak && !iWeak -> if (iTrim.length > eTrim.length) iTrim else eTrim
            else -> iTrim.ifBlank { eTrim }
        }
    }
}
