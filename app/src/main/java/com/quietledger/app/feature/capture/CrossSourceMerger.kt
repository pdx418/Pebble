package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.fusion.FusionEngine
import com.quietledger.app.core.engine.fusion.FusionTx
import com.quietledger.app.core.engine.fusion.MergeResult
import com.quietledger.app.core.engine.fusion.role
import com.quietledger.app.core.engine.fusion.tier
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType

/**
 * SPEC §4.1 规则 A（同金额跨源 ±60s 合并）的生产接线层。
 *
 * 判据全部委托给纯函数 [FusionEngine.tryMergeCrossSource]，本对象只负责：
 * 1. 按同金额 + ±60s 窗口查互补层级（`FRONTEND_PAY` ↔ `BANK_CARD`）的既有支出；
 * 2. 命中后把缺失的商户名 / 订单号合并回先到行，并置 `CONTEXT_LINKED`，**绝不插第二条流水、绝不重复扣余额**；
 * 3. 若商户名从空补全为非空且原行未被用户人工确认，则重跑四级分类器写回分类。
 *
 * 刻意只筛互补层级：同源连刷与防抖由各采集入口自身负责（如 `WeChatAccessibilityCoordinator.existing`
 * 与 `AlipayPageAccessibilityService` 文本签名），不干扰同源独立成账语义。
 */
object CrossSourceMerger {

    data class MergeOutcome(
        val targetId: Long,
        val merchantFilled: Boolean,
    )

    /** 事务内执行跨源合并；未命中互补行返回 `null`，由调用方走正常新增路径。 */
    suspend fun tryMergeInTx(
        db: AppDatabase,
        incoming: FusionTx,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
        incomingAccountId: Long? = null,
        incomingType: TxType = TxType.EXPENSE,
        incomingTargetAccountId: Long? = null,
    ): MergeOutcome? {
        val window = TimeWindows.MERGE_WINDOW_MS
        val rows = db.transactionDao().findByAmountWithin(
            incoming.amountCents,
            incoming.occurredAt - window,
            incoming.occurredAt + window,
        ).filter { (it.type == TxType.EXPENSE || it.type == TxType.TRANSFER) && it.refundOfTxId == null && !it.isHumanJudged() }
        if (rows.isEmpty()) return null

        val accountsById = db.accountDao().getAll().associateBy { it.id }
        val incomingTier = incoming.source.tier()
        val candidates = rows.mapNotNull { row ->
            val source = inferSource(accountsById[row.accountId]) ?: return@mapNotNull null
            // 已带来源的微信与招行记录走专用对账，不再用前后 60 秒跨分钟兜底。旧版无来源记录仍可补商户。
            if (incoming.source == CaptureSource.CMB_APP_NOTIF && source == CaptureSource.WECHAT_A11Y &&
                row.mergedRolesMask and (CaptureRole.PAYMENT_PAGE.bit or CaptureRole.PAYMENT_NOTIFY.bit) != 0)
                return@mapNotNull null
            if (source == CaptureSource.CMB_APP_NOTIF && row.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit != 0 &&
                (incoming.source == CaptureSource.WECHAT_A11Y || incoming.source == CaptureSource.WECHAT_NOTIF))
                return@mapNotNull null
            // 交易查询的候选已按渠道、商户和账单身份核对，不能再退回同额时间配对。
            if (incoming.source.role() != CaptureRole.BANK_NOTIFY &&
                (row.cmbBillKey != null || row.dedupHash.startsWith("cmbq:") || row.paymentChannel.isNotBlank()))
                return@mapNotNull null
            // 银行卡与支付宝已由专用配对判断，不能再降级成仅凭同额、时间匹配。
            if (incoming.source.role() == CaptureRole.BANK_NOTIFY && source == CaptureSource.ALIPAY_A11Y) return@mapNotNull null
            if (source.tier() == incomingTier) return@mapNotNull null
            row.toFusion(source, accountsById[row.accountId]?.cardLast4)
        }
        if (candidates.isEmpty()) return null

        return when (val result = FusionEngine.tryMergeCrossSource(incoming, candidates)) {
            is MergeResult.Idempotent -> MergeOutcome(result.targetId, merchantFilled = false)
            is MergeResult.Merged -> applyMerge(
                db = db,
                target = rows.first { it.id == result.targetId },
                targetAccount = accountsById[rows.first { it.id == result.targetId }.accountId],
                merged = result.tx,
                incoming = incoming,
                incomingAccountId = incomingAccountId,
                incomingType = incomingType,
                incomingTargetAccountId = incomingTargetAccountId,
                rulesJson = rulesJson,
            )
            is MergeResult.Independent -> null
        }
    }

    private suspend fun applyMerge(
        db: AppDatabase,
        target: TransactionEntity,
        targetAccount: AccountEntity?,
        merged: FusionTx,
        incoming: FusionTx,
        incomingAccountId: Long?,
        incomingType: TxType,
        incomingTargetAccountId: Long?,
        rulesJson: String,
    ): MergeOutcome {
        val merchantFilled = target.merchantRaw.isBlank() && merged.merchantRaw.isNotBlank()
        val newMerchant = merged.merchantRaw
        val newState = if (target.enrichmentState == EnrichmentState.ENRICHED) {
            EnrichmentState.ENRICHED
        } else {
            merged.enrichmentState
        }

        // 低可信支付通知（如无商户名的支付宝「交易提醒」）先到、高可信银行卡通知后到时：原子回滚原钱包余额并迁移至银行卡/校园卡转账。
        val shouldMigrateAuthority = incoming.source.role() == CaptureRole.BANK_NOTIFY &&
            incomingAccountId != null &&
            target.merchantRaw.isBlank() &&
            targetAccount?.type in listOf(AccountType.ALIPAY_BALANCE, AccountType.WECHAT_BALANCE) &&
            (target.mergedRolesMask and CaptureRole.PAYMENT_NOTIFY.bit) != 0 &&
            (target.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit) == 0

        val newNormalized = MerchantNormalizer.normalize(newMerchant)
        val rawTitleFallback = if (shouldMigrateAuthority && newMerchant.isNotBlank()) {
            newMerchant
        } else {
            target.itemTitle.ifBlank { newMerchant }
        }
        val finalType = if (shouldMigrateAuthority) incomingType else target.type
        val finalAccountId = if (shouldMigrateAuthority) incomingAccountId!! else target.accountId
        val finalTargetAccountId = if (shouldMigrateAuthority) incomingTargetAccountId else target.targetAccountId
        val newItemTitle = LedgerCaptureBridge.resolveAliasTitle(
            db, newNormalized, rawTitleFallback, accountId = finalAccountId, txType = finalType,
        )

        if (shouldMigrateAuthority) {
            db.accountDao().applyBalanceDelta(target.accountId, target.amountCents, target.occurredAt)
            db.accountDao().applyBalanceDelta(incomingAccountId!!, -target.amountCents, incoming.occurredAt)
            if (incomingType == TxType.TRANSFER && incomingTargetAccountId != null) {
                db.accountDao().applyBalanceDelta(incomingTargetAccountId, target.amountCents, incoming.occurredAt)
            }
        }

        db.transactionDao().updateCrossSourceMerge(
            id = target.id,
            type = finalType,
            effectiveAmountCents = target.effectiveAmountCents,
            accountId = finalAccountId,
            targetAccountId = finalTargetAccountId,
            merchantRaw = newMerchant,
            merchantNormalized = newNormalized,
            itemTitle = newItemTitle,
            orderId = merged.orderId,
            enrichmentState = newState,
            mergedRolesMask = merged.mergedRolesMask,
        )
        if (shouldMigrateAuthority && finalType == TxType.TRANSFER && target.reviewStatus != ReviewStatus.USER_CONFIRMED) {
            db.transactionDao().updateClassification(
                id = target.id,
                categoryId = PaymentIntent.SOCIAL_TRANSFER,
                tier = target.classifyTier,
                status = target.reviewStatus,
                isFirstSeen = target.isFirstSeen,
            )
        } else if (merchantFilled && finalType == TxType.EXPENSE && rulesJson.isNotBlank() && target.reviewStatus != ReviewStatus.USER_CONFIRMED) {
            reclassify(db, rulesJson, target.id, newMerchant, target.amountCents, target.occurredAt, finalAccountId, finalType)
        }
        return MergeOutcome(target.id, merchantFilled = merchantFilled)
    }

    private suspend fun reclassify(
        db: AppDatabase,
        rulesJson: String,
        txId: Long,
        merchant: String,
        amountCents: Long,
        occurredAt: Long,
        accountId: Long,
        txType: TxType,
    ) {
        val verdict = runCatching {
            LedgerCaptureBridge.parseRules(rulesJson)
            LedgerCaptureBridge.classify(db, rulesJson, merchant, amountCents, occurredAt, accountId, txType)
        }.getOrNull() ?: return
        db.transactionDao().updateClassification(
            id = txId,
            categoryId = verdict.categoryId,
            tier = verdict.tier,
            status = verdict.reviewStatus,
            isFirstSeen = verdict.isFirstSeen,
        )
    }

    /**
     * 这一行是否由「人」的判断落定过，因而必须排除在自动合并之外。
     *
     * 判据是 `TIER1_MEMORY` + `USER_CONFIRMED` 这个**组合**，它恰好覆盖两类行，且两类都该被排除：
     * 1. **手记行**（`ManualEntry` 写入）：用户亲手记的账。招商卡上既可能躺通知采集的行、
     *    也可能躺手记的行，而 [inferSource] 只能按账户类型反推、分不出这两者。若不排除，
     *    「手记 ¥50 招商卡吃饭」+「微信 ¥50 支付」这两笔**各自真实发生**的支出会被合并成一条，少记一笔。
     * 2. **用户在收件箱里手工改过分类的行**：人的判断已经落定，不该被自动合并改写商户与分类。
     *
     * 为什么不用 `dedupHash` 里有没有 `#manual` 盐来判断：SHA-256 不可反查，
     * 无法由哈希值判断原文是否带盐。
     */
    private fun TransactionEntity.isHumanJudged(): Boolean =
        classifyTier == ClassifyTier.TIER1_MEMORY && reviewStatus == ReviewStatus.USER_CONFIRMED

    private fun inferSource(account: AccountEntity?): CaptureSource? = when (account?.type) {
        // 其他银行须有通知凭据，由 BankWalletMatcher 检查渠道和商户。
        AccountType.BANK_CARD -> CaptureSource.CMB_APP_NOTIF.takeIf {
            BankCardLookup.isCmbBankCard(account)
        }
        AccountType.WECHAT_BALANCE -> CaptureSource.WECHAT_A11Y
        AccountType.ALIPAY_BALANCE -> CaptureSource.ALIPAY_A11Y
        AccountType.CAMPUS_CARD -> CaptureSource.NEU_CAMPUS_A11Y
        AccountType.ALIPAY_HUABEI -> CaptureSource.ALIPAY_A11Y
        null -> null
    }

    private fun TransactionEntity.toFusion(source: CaptureSource, cardLast4: String?): FusionTx = FusionTx(
        id = id,
        amountCents = amountCents.coerceAtLeast(1L),
        occurredAt = occurredAt.coerceAtLeast(1L),
        source = source,
        merchantRaw = merchantRaw,
        orderId = orderId,
        enrichmentState = enrichmentState,
        cardLast4 = cardLast4,
        mergedRolesMask = mergedRolesMask,
    )
}
