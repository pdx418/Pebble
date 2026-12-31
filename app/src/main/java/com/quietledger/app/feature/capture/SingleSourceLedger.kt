package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.Classification
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.fusion.role
import com.quietledger.app.core.engine.ledger.AaRules
import com.quietledger.app.core.engine.ledger.RefundRules
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.AlipayFunding
import com.quietledger.app.feature.capture.accessibility.AlipayBillReview
import com.quietledger.app.core.model.AaReceivable
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType

/**
 * SPEC §4.1 规则 A：
 * - 单源事件（微信零钱 / 支付宝余额）默认直接入库并扣减对应钱包余额；
 * - 若 ±60s 内已存在同金额互补银行卡支出（如招行 4601 裸扣款），先走 [CrossSourceMerger] 合并商户名并重分类，
 *   不再插第二行、不再重复扣零钱/余额；
 * - 正常入库前经过四级离线分类器 [Classifier]（商户记忆 → 规则 JSON → 时段启发 → 兜底），
 *   红包/转账未命中规则时保留 `social_transfer`。
 */
object SingleSourceLedger {
    /** 直录一行交易；`null` 表示同一指纹已入库、已被跨源合并吞并，或账户不可用。 */
    suspend fun record(
        db: AppDatabase,
        decision: CaptureDecision,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
    ): TransactionEntity? =
        (decision as? CaptureDecision.DirectRecord)?.let { recordIntent(db, it.intent, rulesJson) }

    /** 幂等指纹：退款行加方向盐，避免「同额同商户同时刻的支付 + 退款」互相顶掉。 */
    fun dedupHashOf(intent: PaymentIntent): String = DedupHash.txHash(
        intent.capturedAt, intent.amountCents, if (intent.awaitingRefundMatch) "${intent.title}#退款" else intent.title
    )

    /** 单源自成事务（受 [UnifiedLedgerWriter] 互斥锁保护）：查账户 → 跨源合并检查 → 分类 → 插交易 → 扣余额。 */
    suspend fun recordIntent(
        db: AppDatabase,
        intent: PaymentIntent,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
    ): TransactionEntity? =
        UnifiedLedgerWriter.withIngestLock(db) { recordInTx(db, intent, rulesJson) }

    /** 事务内版本：调用方已开 `db.withTransaction`（如回写原始事件），此处不再嵌套开事务。 */
    suspend fun recordInTx(
        db: AppDatabase,
        intent: PaymentIntent,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
        dedupHashOverride: String? = null,
        notificationToken: String? = null,
        confirmedIndependent: Boolean = false,
    ): TransactionEntity? {
        // 账户未启用/不存在时不落账：宁可少记，也不把支付塞进错误钱包。
        val account = db.accountDao().findByAccountKey(intent.accountKey)?.takeIf { it.isEnabled } ?: return null
        val dedupHash = dedupHashOverride?.takeIf { it.isNotBlank() } ?: notificationToken
            ?: WalletNotificationGuard.fingerprint(db, intent, null)
        if (db.transactionDao().findByDedupHash(dedupHash) != null) return null
        val notice = if (dedupHashOverride == null && intent.captureSource == intent.channel.notifSource) {
            WalletNotificationGuard.candidate(account.id, intent, dedupHash)
        } else null
        // 跨源合并保留原单指纹，额外保存已处理的通知键，防止同一通知稍后重新入账。
        suspend fun rememberMerged(id: Long) {
            if (notice != null) db.transactionDao().addReview(notice.copy(originTxId = id, resolved = true))
        }
        // 普通付款成功页和通知都走这里。主动同步有独立的账单指纹，不能把补记的零钱再合回银行卡。
        if (!confirmedIndependent && dedupHashOverride == null && intent.channel == PayChannel.WECHAT &&
            intent.kind == PaymentKind.PAYMENT) {
            // 通知可能恰好在整分送达，不能占掉同商户同金额的列表核对键。
            val live = WalletNotificationGuard.candidate(account.id, intent, "wx-live:$dedupHash")
            if (notice != null && db.transactionDao().review(live.dedupHash) != null) return null
            WeChatCmbMatcher.matchLiveNotice(db, live, intent.captureSource.role(), rulesJson)?.let {
                if (notice != null) db.transactionDao().addReview(live.copy(originTxId = it, resolved = true))
                return if (notificationToken != null && it > 0L) db.transactionDao().findById(it) else null
            }
        }
        if (notice != null) {
            if (db.transactionDao().review(notice.dedupHash) != null) return null
            WeChatOutgoing.matchLateNotice(db, intent, account.id)?.let {
                rememberMerged(it.id)
                return it
            }
            if (!confirmedIndependent) {
                AlipayNoticeMatcher.incomingWallet(db, notice, intent, rulesJson)?.let { return it.original }
            }
            if (WalletNotificationGuard.holdIfNeeded(db, notice, intent)) return null
        }
        val alipay = intent.accountKey == "ALIPAY_BALANCE"
        val explicitWallet = if (alipay) AlipayFunding.detect(intent.payMethod).kind == AlipayFunding.Kind.WALLET
            else "零钱" in intent.payMethod || "零錢" in intent.payMethod
        if (intent.awaitingRefundMatch) {
            if (AccountRefundLedger.hasReview(db, dedupHash)) return null
            val refund = recordRefund(db, account, intent, entityOf(intent, account.id, dedupHash),
                saveUnmatched = !confirmedIndependent, explicitWallet = explicitWallet || confirmedIndependent)
            // 未匹配的退款只有退款核对记录，没有流水指纹。记录通知键，防止重放重复创建信号。
            if (refund == null && notice != null) db.transactionDao().addReview(notice.copy(resolved = true))
            return refund
        }
        // 通知可能没有商户名。是否是充值根据已入账的银行卡转账判断，不靠支付宝通知的文字猜测。
        val liveAlipay = alipay && notice != null
        if (!confirmedIndependent && !explicitWallet && (alipay || dedupHashOverride == null)) {
            BankWalletMatcher.incomingWallet(db, intent, account.id, dedupHash, rulesJson, transfersOnly = liveAlipay)?.let {
                // 账单页把非空返回值视为新增，合并记录只回传给通知入口。
                return if (notice != null) it.original else null
            }
        }
        if (!confirmedIndependent && alipay && !explicitWallet && intent.kind == PaymentKind.PAYMENT) {
            AlipayCmbCrossMerger.mergeAlipayInTx(
                db = db,
                amountCents = intent.amountCents,
                occurredAt = intent.capturedAt,
                incomingMerchant = intent.merchantRaw,
                incomingRoleBit = intent.captureSource.role().bit,
                rulesJson = rulesJson,
                funding = AlipayFunding.detect(intent.payMethod),
                transfersOnly = liveAlipay,
            )?.let { rememberMerged(it.id); return it }
            if (notice != null && AlipayBillReview.holdBankConflict(db, notice)) return null
        }
        // 账单页按自己的序号指纹和配对逻辑补录，不进入通知核对队列。
        val signal = CaptureSignal(
            source = intent.captureSource,
            packageName = intent.packageName,
            type = intent.type,
            amountCents = intent.amountCents,
            accountId = account.id,
            merchantRaw = intent.merchantRaw,
            itemTitle = intent.title,
            dedupHash = dedupHash,
            occurredAt = intent.capturedAt,
            fallbackCategoryId = if (intent.kind.isSocialTransfer) PaymentIntent.SOCIAL_TRANSFER else null,
            // 扫屏清理只回滚未核对的 RAW 通知，用户明确选择的独立账单必须保留。
            enrichmentState = if (confirmedIndependent) EnrichmentState.ENRICHED else EnrichmentState.RAW,
            allowCrossSourceMerge = !alipay && !confirmedIndependent && intent.type == TxType.EXPENSE,
            applyBalanceDelta = true,
        )
        val inserted = when (val outcome = UnifiedLedgerWriter.ingestInTx(db, signal, rulesJson)) {
            is UnifiedLedgerWriter.ItemOutcome.Inserted -> outcome.entity
            is UnifiedLedgerWriter.ItemOutcome.Merged -> {
                rememberMerged(outcome.targetId)
                return null
            }
            else -> return null
        }
        // 保留明确的余额支付证据，招行后到不能迁移它。账单到达后换成正式流水关联。
        if (alipay && (explicitWallet || confirmedIndependent)) {
            check(db.transactionDao().linkAlipayBill(inserted.id, "ali-notice:" + dedupHash) == 1)
        } else if (!alipay && (explicitWallet || confirmedIndependent)) {
            BankWalletMatcher.rememberWallet(db, inserted, intent)
        }
        if (intent.accountKey == "WECHAT_BALANCE" &&
            intent.kind.isSocialTransfer &&
            inserted.reviewStatus == ReviewStatus.PENDING &&
            inserted.categoryId == PaymentIntent.SOCIAL_TRANSFER
        ) {
            val shouldAutoConfirm = if (inserted.type == TxType.EXPENSE) {
                true
            } else if (inserted.type == TxType.INCOME) {
                !hasOpenAaPoolMatch(db, inserted.amountCents)
            } else {
                false
            }
            if (shouldAutoConfirm) {
                db.transactionDao().updateClassification(
                    id = inserted.id,
                    categoryId = inserted.categoryId,
                    tier = inserted.classifyTier,
                    status = ReviewStatus.AUTO_CONFIRMED,
                    isFirstSeen = inserted.isFirstSeen,
                )
                return inserted.copy(reviewStatus = ReviewStatus.AUTO_CONFIRMED)
            }
        }
        return inserted
    }

    internal suspend fun hasOpenAaPoolMatch(db: AppDatabase, amountCents: Long): Boolean =
        db.ledgerExtrasDao().findAaByStatus(AaStatus.OPEN).any { pool ->
            AaRules.matchesRepaymentRange(
                amountCents,
                AaReceivable(
                    id = pool.id,
                    originTxId = pool.originTxId,
                    totalPaidCents = pool.totalPaidCents,
                    selfShareCents = pool.selfShareCents,
                    remainingCents = pool.remainingCents,
                    headcount = pool.headcount,
                    note = pool.note,
                    status = pool.status,
                    createdAt = pool.createdAt,
                ),
            )
        }

    /** 只在用户选择合并后补全占位商户，手动确认过的账单保持原样。 */
    internal suspend fun fillPlaceholderInTx(
        db: AppDatabase, existing: TransactionEntity, merchant: String, rulesJson: String,
    ) {
        if (existing.reviewStatus == ReviewStatus.USER_CONFIRMED ||
            !AlipayCmbCrossMerger.isPlaceholderMerchant(existing.merchantRaw) ||
            AlipayCmbCrossMerger.isPlaceholderMerchant(merchant)) return
        val raw = merchant.trim()
        db.transactionDao().updateMerchantAndEnrichment(
            id = existing.id, merchantRaw = raw, merchantNormalized = MerchantNormalizer.normalize(raw),
            itemTitle = raw, orderId = existing.orderId, enrichmentState = existing.enrichmentState,
        )
        if (existing.type == TxType.EXPENSE) {
            val verdict = LedgerCaptureBridge.classify(db, rulesJson, raw, existing.amountCents, existing.occurredAt,
                accountId = existing.accountId, txType = existing.type)
            db.transactionDao().updateClassification(existing.id, verdict.categoryId, verdict.tier,
                verdict.reviewStatus, verdict.isFirstSeen)
        }
    }

    /**
     * SPEC §4.2：退款行只有回填 `refundOfTxId` 才能被 `countsInNetIncome` 排除，入库时即用阶段 6 的
     * [RefundRules] 匹配窗口内原支出。无匹配退款独立存入 sync_reviews，AA 冲突待确认前不动余额。
     */
    private suspend fun recordRefund(
        db: AppDatabase, account: AccountEntity, intent: PaymentIntent, entity: TransactionEntity, saveUnmatched: Boolean,
        explicitWallet: Boolean,
    ): TransactionEntity? {
        val window = TimeWindows.refundWindowMs()
        val byWindow = db.transactionDao().findBetween(
            intent.capturedAt - window,
            intent.capturedAt + RefundRules.DIRECTION_TOLERANCE_MS,
        )
        val byOrder = entity.orderId?.takeIf { it.isNotBlank() }?.let { db.transactionDao().findByOrderId(it) }.orEmpty()
        val nearby = (byWindow + byOrder).distinctBy { it.id }
        if (!explicitWallet && intent.channel == PayChannel.WECHAT) {
            val request = AccountRefundLedger.Request(account.id, intent.amountCents, intent.capturedAt, intent.title,
                intent.merchantRaw, entity.dedupHash, intent.captureSource, intent.packageName, reportUnmatched = saveUnmatched)
            WeChatCmbMatcher.cardRefund(db, nearby, request)?.let { result ->
                return when (result) {
                    is AccountRefundLedger.Result.Linked -> db.transactionDao().findById(result.refundTxId)
                    is AccountRefundLedger.Result.NeedsReview -> db.transactionDao().findById(result.refundTxId)
                    else -> null
                }
            }
        }
        val bankCards = BankWalletMatcher.cardIds(db)
        if (!explicitWallet && bankCards.isNotEmpty()) {
            val original = BankWalletMatcher.refundOrigin(db, nearby, entity.amountCents, intent.merchantRaw, intent.channel)
            if (original != null) {
                val result = AccountRefundLedger.recordInTx(db, AccountRefundLedger.Request(
                    accountId = original.accountId, amountCents = intent.amountCents, occurredAt = intent.capturedAt,
                    title = intent.title, merchantHint = intent.merchantRaw, dedupHash = entity.dedupHash,
                    captureSource = intent.captureSource, packageName = intent.packageName, requireBillEvidence = true,
                    anchorOriginId = original.id.takeIf { db.transactionDao().findRefundsOf(it).isEmpty() },
                ))
                return when (result) {
                    is AccountRefundLedger.Result.Linked -> db.transactionDao().findById(result.refundTxId)
                    is AccountRefundLedger.Result.NeedsReview -> db.transactionDao().findById(result.refundTxId)
                    else -> null
                }
            }
        }
        // 手机银行的原单不能进入钱包退款兜底，否则会把应退到卡的钱加到零钱或余额。
        val origins = nearby.filterNot {
            it.accountId in bankCards || it.wechatBillKey != null && it.paymentChannel == PayChannel.WECHAT.name
        }.map(::toDomain)
        val alreadyRefundedByOrigin = origins.associate { origin ->
            origin.id to db.transactionDao().findRefundsOf(origin.id).sumOf { it.amountCents }
        }
        return when (val outcome = RefundRules.linkRefund(
            refund = toDomain(entity),
            origins = origins,
            alreadyRefundedByOrigin = alreadyRefundedByOrigin,
        )) {
            is RefundRules.Outcome.Applied -> {
                val linked = entity.copy(refundOfTxId = outcome.refund.refundOfTxId)
                val id = db.transactionDao().insert(linked)
                com.quietledger.app.feature.ledger.ledger.LedgerReconciler
                    .recalculateOriginEffectiveInTx(db, outcome.origin.id)
                applyWalletDelta(db, account, intent); linked.copy(id = id)
            }
            // AA 互斥：只回填关联，禁止自动覆盖原支出净额（SPEC §4.2）。
            is RefundRules.Outcome.NeedsManualReview -> run {
                // 这一支不调用 applyWalletDelta，余额没动 → balance_applied = 0，删除时不回滚。
                val pending = entity.copy(refundOfTxId = outcome.refund.refundOfTxId, balanceApplied = false,
                    syncKind = "AA_REFUND", excludeFromStats = true, reviewStatus = ReviewStatus.PENDING)
                pending.copy(id = db.transactionDao().insert(pending))
            }
            else -> {
                if (!saveUnmatched) return null
                // S10-7 关闭：超 7 天或原支出漏抓的退款不再静默丢弃——写入退款核对记录与审计留痕，仍不虚增净收入。
                val hint = "待核对退款：${intent.title} ${Money.format(intent.amountCents)}元"
                AccountRefundLedger.holdRefund(db, account.id, intent.amountCents, intent.capturedAt, intent.title, entity.dedupHash)
                db.rawCaptureEventDao().insert(
                    RawCaptureEventEntity(
                        eventKind = "UNMATCHED_REFUND",
                        source = intent.captureSource,
                        packageName = intent.packageName,
                        rawTextSanitized = hint,
                        parsedAmountCents = intent.amountCents,
                        capturedAt = intent.capturedAt,
                    )
                )
                null
            }
        }
    }

    private suspend fun classify(db: AppDatabase, rulesJson: String, intent: PaymentIntent): Classification {
        val raw = LedgerCaptureBridge.classify(db, rulesJson, intent.merchantRaw, intent.amountCents, intent.capturedAt)
        // 微信红包/转账以对方昵称为商户名，未命中记忆或规则时保留 social_transfer，不退化成 uncategorized。
        return if (intent.kind.isSocialTransfer && raw.tier == ClassifyTier.UNCLASSIFIED) {
            raw.copy(categoryId = PaymentIntent.SOCIAL_TRANSFER)
        } else {
            raw
        }
    }

    fun entityOf(
        intent: PaymentIntent,
        accountId: Long,
        dedupHash: String,
        verdict: Classification? = null,
    ): TransactionEntity = TransactionEntity(
        type = intent.type, amountCents = intent.amountCents,
        // 退款行匹配到原支出前净额归零：不得抬高任何统计口径（SPEC §4.2）。
        effectiveAmountCents = if (intent.awaitingRefundMatch) 0L else intent.amountCents,
        accountId = accountId, merchantRaw = intent.merchantRaw, itemTitle = intent.title,
        merchantNormalized = MerchantNormalizer.normalize(intent.merchantRaw),
        categoryId = verdict?.categoryId ?: intent.categoryId,
        classifyTier = verdict?.tier ?: ClassifyTier.UNCLASSIFIED,
        isFirstSeen = verdict?.isFirstSeen ?: false,
        reviewStatus = verdict?.reviewStatus ?: ReviewStatus.PENDING,
        enrichmentState = EnrichmentState.RAW, dedupHash = dedupHash,
        occurredAt = intent.capturedAt, createdAt = intent.capturedAt,
        mergedRolesMask = intent.captureSource.role().bit,
    )

    /** Entity → 纯 Kotlin 领域模型，供 [RefundRules] 这类纯函数接口消费。脏数据防御：TRANSFER 但无 targetAccountId 时降级 EXPENSE，防 init 校验崩溃。 */
    fun toDomain(e: TransactionEntity): Transaction {
        val safeType = if (e.type == TxType.TRANSFER && e.targetAccountId == null) TxType.EXPENSE else e.type
        return Transaction(
            id = e.id, type = safeType, amountCents = e.amountCents, effectiveAmountCents = e.effectiveAmountCents,
            accountId = e.accountId,
            targetAccountId = if (safeType == TxType.TRANSFER) e.targetAccountId else null,
            orderId = e.orderId,
            merchantRaw = e.merchantRaw, merchantNormalized = e.merchantNormalized, itemTitle = e.itemTitle,
            categoryId = e.categoryId, classifyTier = e.classifyTier, isFirstSeen = e.isFirstSeen, reviewStatus = e.reviewStatus,
            enrichmentState = e.enrichmentState, refundOfTxId = e.refundOfTxId, aaReceivableId = e.aaReceivableId,
            dedupHash = e.dedupHash, occurredAt = e.occurredAt, createdAt = e.createdAt,
            excludeFromBudget = e.excludeFromBudget, excludeFromStats = e.excludeFromStats,
            balanceApplied = e.balanceApplied,
        )
    }

    /**
     * 余额恒非负：**单条 UPDATE 就地加减**（`balance_cents + ?` 由 SQLite 计算），消除「读余额 → 覆盖写」
     * 的丢失更新，并发两条通知各自原子扣减；`balance_cents IS NULL` 不命中（只记流水，不把 null 当 0）。
     */
    suspend fun applyWalletDelta(db: AppDatabase, account: AccountEntity, intent: PaymentIntent) {
        val delta = if (intent.type == TxType.EXPENSE) -intent.amountCents else intent.amountCents
        db.accountDao().applyBalanceDelta(account.id, delta, intent.capturedAt)
    }
}
