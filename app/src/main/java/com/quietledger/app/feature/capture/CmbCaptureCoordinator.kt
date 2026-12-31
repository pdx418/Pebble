package com.quietledger.app.feature.capture

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.PendingSignalEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.engine.cmb.CmbQueryParser
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.campus.CampusTransferRules
import com.quietledger.app.core.engine.classify.Classification
import com.quietledger.app.core.engine.classify.Classifier
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.classify.RuleLoader
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.fusion.FusionEngine
import com.quietledger.app.core.engine.fusion.FusionTx
import com.quietledger.app.core.engine.fusion.SignalLink
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType

/**
 * SPEC §4.1 的「招行扣款 → 账单」接线层（阶段 20 观察项 2/3 的修复点）。
 *
 * 阶段 9–11 只把招行扣款写进 `raw_capture_events`（脱敏审计留痕），**没有任何代码把它转成
 * `transactions` 行**，真机实测「招行通知后 `transactions` 恒 0 行」。本对象补上这一段：
 *
 * 1. 白名单与金额闸门已在 [com.quietledger.app.core.engine.notify.CmbParser] 完成，这里只消费
 *    [NotifyEvent.CmbDebit]，不再重跑正则；
 * 2. 先按 SPEC §4.1 规则 B 查 ±15s 内的未消费电商信号：**唯一命中才回填商户名**并把信号置 `consumed`，
 *    多候选一律不猜（[SignalLink.Ambiguous] 原样保留商户名为空，交收件箱人工确认）；
 * 3. 分类走阶段 7 四级分类器；`merchant_memory` 命中即 `TIER1_MEMORY`，规则命中即 `TIER2_RULE`；
 * 4. 去重先于信号匹配和余额变动，防止回填商户改变同一条通知的身份；
 * 5. 余额扣减与插行同属一个事务，且用单条 `UPDATE ... balance_cents + ?` 原子加减，
 *    避免「读余额→覆盖写」的丢失更新（与 [SingleSourceLedger.applyWalletDelta] 同实现）。
 *
 * 还款类扣款（`isRepayment`）不记为支出：它按 SPEC §4.2 属于「支付宝余额 → 花呗负债」的内部转账，
 * 本阶段缺目标账户无法配对，故**只留原始事件不落交易行**，绝不猜成支出虚增净支出。
 */
object CmbCaptureCoordinator {

    /**
     * 转换结果。[deduplicated] 区分「本次真的插了新行」与「同指纹已存在、幂等返回原行」——
     * 二者都带 transactionId，但只有前者算新增，否则重复推送会被误报成又记了一笔。
     */
    data class Outcome(
        val transactionId: Long? = null,
        val merchantFilled: Boolean = false,
        val deduplicated: Boolean = false,
        val skippedReason: String? = null,
    ) {
        /** 本次是否真正新增了流水行。 */
        val inserted: Boolean get() = transactionId != null && !deduplicated
    }

    /**
     * 落库入口。`rulesJson` 由调用方传入（采集层从 assets 读一次即可），
     * `nowMillis` 显式注入以便单测固定时钟。
     */
    suspend fun record(
        db: AppDatabase,
        event: NotifyEvent.CmbDebit,
        rulesJson: String,
        nowMillis: Long = event.occurredAt,
        trace: CmbNotificationGuard.Trace = CmbNotificationGuard.Trace(),
    ): Outcome {
        val accounts = db.accountDao().getAll()
        val account = BankCardLookup.resolveCmb(accounts, event.cardLast4)
            ?: return Outcome(skippedReason = "尾号 ${event.cardLast4} 无对应启用账户")
        val huabei = if (event.isRepayment) {
            accounts.firstOrNull { it.accountKey == "ALIPAY_HUABEI" && it.isEnabled }
                ?: return Outcome(skippedReason = "还款属内部转账，花呗账户未启用不落支出")
        } else null
        return UnifiedLedgerWriter.withIngestLock(db) {
            CmbNotificationGuard.recordInTx(db, account.id, event.amountCents, event.occurredAt,
                event.merchantRaw, false, event.isRepayment, trace, event.noticeTime, event.channel) { hash ->
                if (huabei != null) recordRepaymentTransferInTx(db, account.id, huabei.id, event, nowMillis, hash)
                else recordInTx(db, account.id, event, rulesJson, nowMillis, hash)
            }
        }
    }

    private suspend fun recordInTx(
        db: AppDatabase,
        accountId: Long,
        event: NotifyEvent.CmbDebit,
        rulesJson: String,
        nowMillis: Long,
        dedupHash: String,
    ): Outcome {
        val matched = matchSignal(db, event)
        val channel = event.channel
        val wechat = channel == Channel.WECHAT || channel == Channel.TENPAY
        val merchant = if (wechat) CmbQueryParser.merchant(event.merchantRaw)
            else event.merchantRaw.ifBlank { matched?.hint.orEmpty() }
        val verdict = classify(db, rulesJson, merchant, event, accountId)
        val campusAccount = if (wechat && WeChatCmbMatcher.isCampusSale(merchant)) null
            else campusTarget(db, merchant)
        val txType = if (campusAccount != null) TxType.TRANSFER else TxType.EXPENSE
        val targetAccountId = campusAccount?.id

        if (txType == TxType.EXPENSE && (channel == Channel.ALIPAY || channel == Channel.UNKNOWN) &&
            listOf("微信", "财付通", "財付通").none { merchant.trimStart().startsWith(it) }) {
            val review = SyncReviewEntity(CmbNotificationGuard.debitKey(dedupHash), accountId, event.amountCents,
                event.occurredAt, merchant, false, false, 0L)
            AlipayNoticeMatcher.incomingCmb(db, review, channel, rulesJson)?.let { id ->
                if (id == 0L) return Outcome(skippedReason = "支付宝付款待核对")
                matched?.id?.let { db.pendingSignalDao().markConsumed(it) }
                return Outcome(id, merchantFilled = true, deduplicated = true)
            }
        }

        // 未注明渠道的普通扣款也可能是微信支付。已知支付宝、其他渠道和内部转账不参与同分同额暂存。
        if (wechat || channel == Channel.UNKNOWN && txType == TxType.EXPENSE) {
            val review = SyncReviewEntity(dedupHash, accountId, event.amountCents, event.occurredAt, merchant,
                false, false, 0L, fundingHint = WeChatCmbMatcher.CARD_REVIEW)
            WeChatCmbMatcher.incomingCard(db, review, channel, true, targetAccountId,
                notice = txType == TxType.EXPENSE)?.let { id ->
                return if (id > 0) Outcome(id, deduplicated = true) else Outcome(skippedReason = "微信付款待核对")
            }
        }
        // 普通扣款已经按自然分钟核对，不能再走旧的两分钟窗口合并相邻消费。校园卡充值仍按转账核对。
        if (txType == TxType.TRANSFER && (channel == Channel.UNKNOWN || channel == Channel.ALIPAY)) {
            AlipayCmbCrossMerger.tryMergeCmbIncomingInTx(
                db = db,
                cmbAccountId = accountId,
                amountCents = event.amountCents,
                occurredAt = event.occurredAt,
                incomingMerchant = merchant,
                incomingType = txType,
                incomingTargetAccountId = targetAccountId,
                incomingRoleBit = CaptureRole.BANK_NOTIFY.bit,
                rulesJson = rulesJson,
                nowMillis = nowMillis,
            )?.let { migrated ->
                matched?.id?.let { db.pendingSignalDao().markConsumed(it) }
                return Outcome(migrated.id, merchantFilled = true, deduplicated = true)
            }
        }

        // SPEC §4.1 规则 A：±60s 内若已有同金额微信/支付宝支出，合并而非双记，且不重复扣招行余额（低可信通知则原子迁移余额）。
        val incomingFusion = FusionTx(
            id = 0L,
            amountCents = event.amountCents,
            occurredAt = event.occurredAt,
            source = CaptureSource.CMB_APP_NOTIF,
            merchantRaw = merchant,
            cardLast4 = event.cardLast4,
            mergedRolesMask = CaptureRole.BANK_NOTIFY.bit,
        )
        if (channel == Channel.UNKNOWN) CrossSourceMerger.tryMergeInTx(
            db = db,
            incoming = incomingFusion,
            rulesJson = rulesJson,
            incomingAccountId = accountId,
            incomingType = txType,
            incomingTargetAccountId = targetAccountId,
        )?.let { hit ->
            matched?.id?.let { db.pendingSignalDao().markConsumed(it) }
            return Outcome(hit.targetId, merchantFilled = hit.merchantFilled, deduplicated = true)
        }
        val normMerchant = MerchantNormalizer.normalize(merchant)
        val resolvedTitle = LedgerCaptureBridge.resolveAliasTitle(db, normMerchant, merchant, accountId, txType)
        val entity = TransactionEntity(
            type = txType,
            amountCents = event.amountCents,
            effectiveAmountCents = if (txType == TxType.TRANSFER) 0L else event.amountCents,
            accountId = accountId,
            targetAccountId = targetAccountId,
            merchantRaw = merchant,
            merchantNormalized = normMerchant,
            itemTitle = resolvedTitle,
            categoryId = if (txType == TxType.TRANSFER) PaymentIntent.SOCIAL_TRANSFER else verdict.categoryId,
            classifyTier = verdict.tier,
            isFirstSeen = verdict.isFirstSeen,
            reviewStatus = verdict.reviewStatus,
            enrichmentState = if (matched != null && event.merchantRaw.isBlank()) {
                EnrichmentState.CONTEXT_LINKED
            } else {
                EnrichmentState.RAW
            },
            dedupHash = dedupHash,
            occurredAt = event.occurredAt,
            createdAt = event.occurredAt.coerceAtMost(nowMillis.coerceAtLeast(0L)),
            mergedRolesMask = CaptureRole.BANK_NOTIFY.bit,
            paymentChannel = if (channel == Channel.UNKNOWN) "" else channel.name,
        )
        val id = db.transactionDao().insert(entity)
        // 余额原子扣减；`balance_cents IS NULL` 不命中（只记流水，不把「未校准」当 0）。
        db.accountDao().applyBalanceDelta(accountId, -event.amountCents, event.occurredAt)
        if (txType == TxType.TRANSFER && targetAccountId != null) {
            db.accountDao().applyBalanceDelta(targetAccountId, event.amountCents, event.occurredAt)
        }
        if (txType == TxType.EXPENSE && (channel == Channel.ALIPAY || channel == Channel.UNKNOWN)) {
            BankWalletMatcher.linkPendingAlipayOrder(db, id)
        }
        // 信号只在真正落库后消费，回滚时不会误吞。
        matched?.id?.let { db.pendingSignalDao().markConsumed(it) }
        return Outcome(id, merchantFilled = matched != null && event.merchantRaw.isBlank())
    }

    internal suspend fun campusTarget(db: AppDatabase, merchant: String) =
        if (!CampusTransferRules.isLegacyTopUp(merchant)) null
        else db.accountDao().findByAccountKey("NEU_CAMPUS")?.takeIf { it.isEnabled }

    /** SPEC §4.1 规则 B 第一路：±15s 未消费信号，唯一命中才回填（多候选不猜）。 */
    private suspend fun matchSignal(db: AppDatabase, event: NotifyEvent.CmbDebit): Hit? {
        if (event.merchantRaw.isNotBlank()) return null
        val window = TimeWindows.SIGNAL_WINDOW_MS
        val candidates = db.pendingSignalDao()
            .findMatchable(event.occurredAt - window, event.occurredAt + window, event.occurredAt)
        if (candidates.isEmpty()) return null
        val probe = FusionTx(
            id = 0L, amountCents = event.amountCents, occurredAt = event.occurredAt,
            source = CaptureSource.CMB_APP_NOTIF, merchantRaw = "",
        )
        // 复用阶段 5 的判据而非另写一遍窗口比较：规则 B 的「唯一命中」语义只有一处事实来源。
        val link = FusionEngine.attachPendingSignal(probe, candidates.map { it.toDomain() }, event.occurredAt)
        return when (link) {
            is SignalLink.Linked -> candidates.firstOrNull { it.id == link.signalId }
                ?.let { Hit(it.id, it.merchantHint) }
            // Ambiguous / NoMatch 都不绑定：宁可留空交收件箱，也不猜平台名。
            else -> null
        }
    }

    private suspend fun classify(
        db: AppDatabase,
        rulesJson: String,
        merchant: String,
        event: NotifyEvent.CmbDebit,
        accountId: Long,
    ): Classification =
        LedgerCaptureBridge.classify(
            db, rulesJson, merchant, event.amountCents, event.occurredAt,
            accountId = accountId, txType = TxType.EXPENSE,
        )

    /** 招行还花呗闭环：记为内部转账（净额 0 不抬高支出），同时原子扣减招行余额与花呗待还负债。 */
    private suspend fun recordRepaymentTransferInTx(
        db: AppDatabase,
        cmbAccountId: Long,
        huabeiAccountId: Long,
        event: NotifyEvent.CmbDebit,
        nowMillis: Long,
        dedupHash: String,
    ): Outcome {
        val title = event.merchantRaw.ifBlank { "花呗还款" }
        val entity = TransactionEntity(
            type = TxType.TRANSFER,
            amountCents = event.amountCents,
            effectiveAmountCents = 0L,
            accountId = cmbAccountId,
            targetAccountId = huabeiAccountId,
            merchantRaw = title,
            merchantNormalized = MerchantNormalizer.normalize(title),
            itemTitle = title,
            categoryId = "social_transfer",
            classifyTier = ClassifyTier.TIER2_RULE,
            isFirstSeen = false,
            reviewStatus = ReviewStatus.AUTO_CONFIRMED,
            enrichmentState = EnrichmentState.RAW,
            dedupHash = dedupHash,
            occurredAt = event.occurredAt,
            createdAt = event.occurredAt.coerceAtMost(nowMillis.coerceAtLeast(0L)),
        )
        val id = db.transactionDao().insert(entity)
        db.accountDao().applyBalanceDelta(cmbAccountId, -event.amountCents, event.occurredAt)
        db.accountDao().applyBalanceDelta(huabeiAccountId, -event.amountCents, event.occurredAt)
        return Outcome(id, merchantFilled = true)
    }

    /** 招行入账（工资/报销/转账转入）→ `TxType.INCOME` 并原子累加招行卡余额。 */
    suspend fun recordCredit(
        db: AppDatabase,
        event: NotifyEvent.CmbCredit,
        rulesJson: String,
        nowMillis: Long = event.occurredAt,
        trace: CmbNotificationGuard.Trace = CmbNotificationGuard.Trace(),
    ): Outcome {
        val account = BankCardLookup.resolveCmb(db.accountDao().getAll(), event.cardLast4)
            ?: return Outcome(skippedReason = "尾号 ${event.cardLast4} 无对应启用账户")
        return UnifiedLedgerWriter.withIngestLock(db) {
            val merchant = event.merchantRaw
            CmbNotificationGuard.recordInTx(db, account.id, event.amountCents, event.occurredAt,
                merchant, true, false, trace, event.noticeTime) { dedupHash ->
                val verdict = if (rulesJson.isNotBlank()) {
                    runCatching {
                        LedgerCaptureBridge.parseRules(rulesJson)
                        LedgerCaptureBridge.classify(
                            db, rulesJson, merchant, event.amountCents, event.occurredAt,
                            accountId = account.id, txType = TxType.INCOME,
                        )
                    }.getOrNull()
                } else null
                val entity = TransactionEntity(
                    type = TxType.INCOME,
                    amountCents = event.amountCents,
                    effectiveAmountCents = event.amountCents,
                    accountId = account.id,
                    merchantRaw = merchant,
                    merchantNormalized = MerchantNormalizer.normalize(merchant),
                    itemTitle = merchant.ifBlank { "银行卡入账" },
                    categoryId = verdict?.categoryId ?: Classifier.UNCATEGORIZED,
                    classifyTier = verdict?.tier ?: com.quietledger.app.core.model.ClassifyTier.UNCLASSIFIED,
                    isFirstSeen = verdict?.isFirstSeen ?: false,
                    reviewStatus = verdict?.reviewStatus ?: ReviewStatus.PENDING,
                    enrichmentState = EnrichmentState.RAW,
                    dedupHash = dedupHash,
                    occurredAt = event.occurredAt,
                    createdAt = event.occurredAt.coerceAtMost(nowMillis.coerceAtLeast(0L)),
                )
                val id = db.transactionDao().insert(entity)
                db.accountDao().applyBalanceDelta(account.id, event.amountCents, event.occurredAt)
                Outcome(id, merchantFilled = merchant.isNotBlank())
            }
        }
    }

    /**
     * 招行退款 / 退货 / 冲正 → 按同卡原支出冲销：退款行不计收入、原支出净额扣减、卡余额加回。
     * 同一笔退款若京东金融 / 微信账单页也报了，由 [AccountRefundLedger] 的跨来源去重只冲一次。
     */
    suspend fun recordRefund(db: AppDatabase, event: NotifyEvent.CmbRefund): AccountRefundLedger.Result =
        recordRefund(db, event, CmbNotificationGuard.Trace())

    internal suspend fun recordRefund(
        db: AppDatabase, event: NotifyEvent.CmbRefund, trace: CmbNotificationGuard.Trace,
    ): AccountRefundLedger.Result {
        val account = BankCardLookup.resolveCmb(db.accountDao().getAll(), event.cardLast4)
            ?: return AccountRefundLedger.Result.Unmatched("尾号 ${event.cardLast4} 无对应启用账户")
        val title = if (event.merchantRaw.isBlank()) "招行退款" else "${event.merchantRaw}-退款"
        return UnifiedLedgerWriter.withIngestLock(db) {
            val time = event.noticeTime
            val token = if (time == null) DedupHash.txHash(event.occurredAt, event.amountCents, "${title}#招行退款")
                else DedupHash.sha256Hex("cmb-refund", account.id.toString(), event.amountCents.toString(),
                    trace.identity ?: TimedBankNotice.identity(time))
            val request = AccountRefundLedger.Request(
                accountId = account.id, amountCents = event.amountCents, occurredAt = event.occurredAt,
                title = title, merchantHint = event.merchantRaw, dedupHash = token,
                captureSource = CaptureSource.CMB_APP_NOTIF, packageName = event.packageName,
            )
            if (time == null) AccountRefundLedger.recordInTx(db, request)
            else TimedBankNotice(time, account.id, Channel.UNKNOWN)
                .refundInTx(db, LedgerCaptureBridge.EVENT_CMB_REFUND, request, trace.id)
        }
    }

    private data class Hit(val id: Long, val hint: String)

    /** `PendingSignalEntity` → 纯 Kotlin 领域模型，供 [FusionEngine] 消费。 */
    private fun PendingSignalEntity.toDomain() =
        com.quietledger.app.core.model.PendingSignal(
            id = id, source = source, merchantHint = merchantHint, packageName = packageName,
            capturedAt = capturedAt, expiresAt = expiresAt, consumed = consumed,
        )

    /** 供 `LedgerCaptureBridge` 复用的分类兜底：规则文件坏了也不能挡住记账。 */
    fun fallbackClassification(): Classification =
        Classification(Classifier.UNCATEGORIZED, ClassifyTier.UNCLASSIFIED, false, ReviewStatus.PENDING)
}
