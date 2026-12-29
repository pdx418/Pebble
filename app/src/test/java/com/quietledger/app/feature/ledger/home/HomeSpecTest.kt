package com.quietledger.app.feature.ledger.home

import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import com.quietledger.app.core.engine.budget.BudgetCalculator
import com.quietledger.app.core.engine.budget.BudgetPeriod
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.BudgetConfig
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.TypeTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/** 首页规格守卫：冻结令牌逐项核对 + 源码静态扫描 + 真实渲染 + [HomePresenter] 口径。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class HomeSpecTest {

    private val root: File by lazy { locateRoot() }
    private val raw: String by lazy { File(root, "design/ui_tokens.json").readText() }
    private val homeDir: File by lazy { File(root, "app/src/main/java/com/quietledger/app/feature/ledger/home") }
    private val sources: List<File> by lazy { homeDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
    private val code: String by lazy { sources.joinToString("\n") { it.readText() } }

    private fun locateRoot(): File {
        var dir: File? = File("").absoluteFile
        repeat(6) {
            if (dir != null && File(dir, "design/ui_tokens.json").isFile) return dir
            dir = dir?.parentFile
        }
        throw AssertionError("未找到 design/ui_tokens.json：${File("").absolutePath}")
    }

    private fun block(from: String, to: String): String {
        val start = raw.indexOf(from)
        val end = if (start < 0) -1 else raw.indexOf(to, start)
        assertTrue("无法定界 $from", start >= 0 && end > start)
        return raw.substring(start, end)
    }

    private fun intIn(text: String, pattern: String): Int {
        val m = Regex(pattern).find(text)
        assertNotNull("令牌缺 $pattern", m)
        return m!!.groupValues[1].toInt()
    }

    // ---------------- 冻结令牌 ↔ 组件常量 ----------------

    @Test
    fun testWalletGridColumnsAndGapMatchFrozenTokens() {
        val layoutGrid = block("\"grid\": {", "\"breakpoints\": {")
        assertEquals("ui_tokens.grid.columns", 2, intIn(layoutGrid, "\"columns\":\\s*(\\d+)"))
        assertEquals("ui_tokens.grid.gap", 12, intIn(layoutGrid, "\"gap\":\\s*(\\d+)"))
        assertEquals("网格列数", 2, WalletGridSpec.COLUMNS)
        assertEquals("卡片间距", 12f, WalletGridSpec.GAP.value, 0.001f)
        assertEquals("间距必须取令牌 Dimens.cardGap", Dimens.cardGap.value, WalletGridSpec.GAP.value, 0.001f)
        // S15-1：整页只有一个滚动容器，2×2 网格用 Column + 两行等宽 Row 实现。
        assertFalse("首页不得再嵌 LazyVerticalGrid（无限高约束会抛异常）", code.contains("LazyVerticalGrid("))
        assertTrue("网格需按 COLUMNS 分行", code.contains("chunked(WalletGridSpec.COLUMNS)"))
        assertTrue("每行两卡需等宽", code.contains("Modifier.weight(1f)"))
    }

    @Test
    fun testWalletCardMetricsMatchFrozenTokens() {
        val walletCard = block("\"walletCard\": {", "\"syncButton\": {")
        assertEquals("令牌 minHeight", 112, intIn(walletCard, "\"minHeight\":\\s*(\\d+)"))
        assertEquals("卡最小高", 112f, WalletGridSpec.MIN_HEIGHT.value, 0.001f)
        assertEquals("令牌 radius", 12, intIn(walletCard, "\"radius\":\\s*(\\d+)"))
        assertEquals("圆角取令牌", 20f, Dimens.radiusCard.value, 0.001f)
        assertEquals("钱包卡圆角", 22f, Dimens.radiusWalletCard.value, 0.001f)
        assertEquals("令牌图标 26dp", 26, intIn(walletCard, "\"size\":\\s*(\\d+)"))
        assertEquals("图标尺寸", 26f, WalletGridSpec.ICON_SIZE.value, 0.001f)
        assertEquals("图标圆角 7dp", 7f, WalletGridSpec.ICON_RADIUS.value, 0.001f)
        assertEquals("卡内左右内边距 15dp", 15f, WalletGridSpec.PADDING_X.value, 0.001f)
        assertEquals("卡内上内边距 14dp", 14f, WalletGridSpec.PADDING_TOP.value, 0.001f)
        assertEquals("卡内下内边距 15dp", 15f, WalletGridSpec.PADDING_BOTTOM.value, 0.001f)
        assertEquals("令牌 title 13sp/550", 13, intIn(walletCard, "\"title\":\\s*\\{[^}]*\"size\":\\s*(\\d+)"))
        assertEquals("卡标题取 footnote", 13, WalletGridSpec.TITLE.sizeSp)
        assertEquals("卡标题字重 550", 550, WalletGridSpec.TITLE.weight)
    }

    @Test
    fun testOverviewAndWalletTypographyMatchFrozenTokens() {
        assertEquals("今日可花 30sp", 30, TypeTokens.overviewValue.sizeSp)
        assertEquals("总净资产 19sp", 19, TypeTokens.netWorth.sizeSp)
        assertEquals("钱包余额 27sp", 27, TypeTokens.walletBalance.sizeSp)
        val scale = block("\"scale\": [", "\"rules\": [")
        assertEquals("令牌 overviewValue", 30, intIn(scale, "\"token\":\\s*\"overviewValue\",\\s*\"size\":\\s*(\\d+)"))
        assertEquals("令牌 netWorth", 19, intIn(scale, "\"token\":\\s*\"netWorth\",\\s*\"size\":\\s*(\\d+)"))
        assertEquals("令牌 walletBalance", 27, intIn(scale, "\"token\":\\s*\"walletBalance\",\\s*\"size\":\\s*(\\d+)"))
    }

    @Test
    fun testOverviewCardSpecMatchesFrozenTokens() {
        val overview = block("\"overviewCard\": {", "\"pendingBanner\": {")
        assertEquals("令牌内边距 15dp 上", 15, intIn(overview, "\"padding\":\\s*\"(\\d+)dp"))
        assertEquals("进度条高度 4dp", 4f, OverviewSpec.BAR_HEIGHT.value, 0.001f)
        assertEquals("进度条圆角 2dp", 2f, OverviewSpec.BAR_RADIUS.value, 0.001f)
        assertEquals("总览左右内边距 16dp", 16f, OverviewSpec.PADDING_X.value, 0.001f)
        assertTrue("总览预算环形进度须含 BudgetRing 与 drawArc 描边",
            code.contains("BudgetRing(") && code.contains("drawArc("))
    }

    @Test
    fun testPendingBannerAndEmptySpecsMatchFrozenTokens() {
        val banner = block("\"pendingBanner\": {", "\"transactionRow\": {")
        assertEquals("横幅最小高 54dp", 54, intIn(banner, "\"minHeight\":\\s*(\\d+)"))
        assertEquals("横幅标题 15sp/650", 650, PendingSpec.TITLE.weight)
        assertEquals("横幅标题 15sp", 15, PendingSpec.TITLE.sizeSp)
        assertEquals("横幅副标题 11sp/500", 500, PendingSpec.SUB.weight)
        assertEquals("横幅副标题 11sp", 11, PendingSpec.SUB.sizeSp)
        assertEquals("圆点 8dp", 8f, PendingSpec.DOT.value, 0.001f)
        assertEquals("圆点光晕 4dp 外扩 → 16dp", 16f, PendingSpec.GLOW.value, 0.001f)
        val bannerSource = File(homeDir, "HomeScreen.kt").readText()
            .substringAfter("fun PendingBanner(").substringBefore("object WalletGridSpec")
        assertTrue("横幅最小高须为 54dp", bannerSource.contains("heightIn(min = 54.dp)"))
        assertTrue("横幅橙色底须 14%", bannerSource.contains("alpha = 0.14f"))
        assertTrue("PENDING == 0 必须整条不渲染", bannerSource.contains("if (count <= 0) return"))
        val empty = block("\"emptyState\": {", "\"switch\": {")
        assertEquals("空态上内边距 34dp", 34, intIn(empty, "\"padding\":\\s*\"(\\d+)dp"))
        val ledgerScreenCode = File(root, "app/src/main/java/com/quietledger/app/feature/ledger/ledger/LedgerScreen.kt").readText()
        assertTrue("账单空态必须含 64dp 圆形图标", empty.contains("\"size\": 64") && ledgerScreenCode.contains("size(64.dp)"))
        assertTrue("账单空态上内边距取令牌 34dp", ledgerScreenCode.contains("top = 34.dp"))
        val homeScreenCode = File(homeDir, "HomeScreen.kt").readText()
        assertFalse("首页已移除今日流水区块", homeScreenCode.contains("home_today"))
        assertFalse("首页已移除今日流水手记入口", homeScreenCode.contains("TodayEmptyCard") || homeScreenCode.contains("TodayList"))
    }

    @Test
    fun testPageHeadMatchesFrozenTokens() {
        val head = block("\"pageHeadTop\": 8", "\"pageHeadGap\": 14")
        assertEquals("令牌 pageHeadTop 8dp", 8, intIn(head, "\"pageHeadTop\":\\s*(\\d+)"))
        assertEquals("页头上边距只叠加一次", 8f, Dimens.pageHeadTop.value, 0.001f)
        assertEquals("页头图标按钮 48dp 热区", 48f, Dimens.touchTargetMin.value, 0.001f)
        assertEquals("页头图标按钮圆角 14dp", 14f, HeadSpec.ICON_RADIUS.value, 0.001f)
        assertEquals("页头图标 21dp", 21f, HeadSpec.GLYPH.value, 0.001f)
        val homeSource = File(homeDir, "HomeScreen.kt").readText()
        assertFalse("页头已去除冗余「我的」人像按钮", homeSource.contains("R.string.head_me"))
        assertTrue("页头须有设置图标按钮", homeSource.contains("R.string.head_theme"))
        assertEquals("外层 vertical 只允许出现一次 pageHeadTop",
            1, Regex("top = Dimens\\.pageHeadTop").findAll(homeSource).count())
    }

    // ---------------- 真实渲染（Robolectric + Compose 测量） ----------------

    private fun renderState() = HomeUiState(
        loading = false, dateLabel = "2026年11月22日 · 周日", pendingCount = 2,
        quota = BudgetCalculator.calculate(
            com.quietledger.app.core.engine.budget.BudgetPeriod.of("2026-11", 22),
            listOf(BudgetConfig(monthKey = "2026-11", monthlyLimitCents = 300000L, fixedReserveCents = 50000L)),
            40000L, 1800L,
        ),
        netWorthCents = 481723L, connectedWallets = 4,
        wallets = listOf(
            WalletCardModel(1L, "招商银行卡", 326850L, "BANK_CARD", "储蓄卡 · 尾号 4601", false),
            WalletCardModel(2L, "微信零钱", 43218L, "WECHAT_BALANCE", "含零钱通", false),
            WalletCardModel(3L, "支付宝余额", 118000L, "ALIPAY_BALANCE", "含余额宝", false),
            WalletCardModel(4L, "校园卡", 9655L, "CAMPUS_CARD", "历史账户 · 手动维护", true),
        ),
        todayRows = listOf(
            TodayRowModel(1L, "食堂", "餐饮 · 校园卡", 1800L, TxType.EXPENSE, "dining", false),
            TodayRowModel(2L, "转账", "人情/转账 · 微信零钱", 8800L, TxType.INCOME, "social_transfer", false),
        ),
    )

    /** S15-1 回归守卫：真正 measure/layout 首页，任何滚动容器约束冲突都会在此抛异常。 */
    @Test
    fun testHomeContentRendersWithoutNestedScrollCrash() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { QuietLedgerTheme { HomeContent(renderState(), {}, {}, {}) } }
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 1080, 2400)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("首页必须完成测量", decor.measuredWidth > 0 && decor.measuredHeight > 0)
        assertEquals("整页高度由外层滚动容器独占", 2400, decor.measuredHeight)
    }

    @Test
    fun moonlitCardKeepsQuotaRingAndSetupOnNarrowScreens() {
        val period = BudgetPeriod.of("2026-12", 26)
        val budget = listOf(BudgetConfig(monthKey = "2026-12", monthlyLimitCents = 150000L, fixedReserveCents = 50000L))
        val ready = BudgetCalculator.calculate(period, budget, 68440L, 1280L)
        val over = BudgetCalculator.calculate(period, budget, 98800L, 1840L)
        var setupOpened = false
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            QuietLedgerTheme(darkTheme = true) {
                Box {
                    // 320dp 屏幕扣除首页两侧各 16dp。
                    Column(Modifier.width(288.dp)) {
                        for (quota in listOf(ready, over, BudgetCalculator.Outcome.NotConfigured)) {
                            OverviewCard(quota, 843832L, 6, onSetupBudget = { setupOpened = true })
                        }
                    }
                }
            }
        }
        val decor = activity.window.decorView
        shadowOf(Looper.getMainLooper()).idle()
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 960, 2400)
        shadowOf(Looper.getMainLooper()).idle()
        val labels = mutableMapOf<String, SemanticsNode>()
        fun visit(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { labels[it.text] = node }
            node.children.forEach(::visit)
        }
        visit(decor.allViews.filterIsInstance<ViewRootForTest>().first().semanticsOwner.rootSemanticsNode)
        for ((amount, percent) in listOf("¥39.80" to "69%", "¥0.00" to "100%")) {
            val value = labels.getValue(amount).boundsInRoot
            val ring = labels.getValue(percent).boundsInRoot
            assertTrue("月景不能挤掉金额或进度", value.width > 0 && ring.width > 0 && value.right < ring.left)
        }
        assertTrue(labels.containsKey("已超支 ¥16.40"))
        assertTrue(labels.containsKey("未设置预算"))
        labels.getValue("一键配置").config[SemanticsActions.OnClick].action?.invoke()
        assertTrue("未配置时仍可打开预算设置", setupOpened)
    }

    // ---------------- 静态扫描禁令 ----------------

    @Test
    fun testHomeSourcesHaveNoGradientBlurOrEmoji() {
        assertTrue("未扫描到首页源码", sources.size >= 2)
        listOf("radialGradient", "sweepGradient", "Modifier.blur", "RenderEffect", "backdropFilter")
            .forEach { token -> assertFalse("首页源码出现禁用特效 $token", code.contains(token)) }
        val emoji = Regex("[\\uD800-\\uDBFF][\\uDC00-\\uDFFF]|[\\u2600-\\u27BF\\u2B00-\\u2BFF]")
        sources.forEach { file ->
            assertFalse("${file.name} 出现 emoji 图标", emoji.containsMatchIn(file.readText()))
        }
    }

    @Test
    fun testWalletCardNeverShowsMonthlySpend() {
        // 断言对象是**钱包卡本身**：卡片只放「图标 + 名称 + 余额」，不得出现本月支出行。
        // 不能对整个 home/ 目录做 contains("本月")——预算设置弹层（BudgetSetupSheet.kt）里
        // 「本月预算」「本月上限」是完全正当的文案，按目录一刀切会把合法页面误判成违规。
        val walletCard = File(homeDir, "HomeScreen.kt").readText()
            .substringAfter("private fun WalletCard(").substringBefore("private fun SyncPill(")
        assertFalse("钱包卡不得出现「本月」文案", walletCard.contains("本月"))
        assertFalse(
            "钱包卡不得出现 monthSpend 口径",
            walletCard.contains("monthSpend") || walletCard.contains("netExpenseCents"),
        )
        assertEquals("卡片只允许一处金额渲染", 1, Regex("Money\\.format\\(").findAll(walletCard).count())
        // 卡片区域外、首页文件内也不得有按月统计口径（防止统计逻辑被塞回首页渲染层）。
        val homeSource = File(homeDir, "HomeScreen.kt").readText()
        assertFalse("首页渲染层不得直接算月度支出", homeSource.contains("monthSpend"))
    }

    /**
     * 源码里可解析的尺寸常量。
     *
     * 支持两种定义形态：
     * - 字面量 `val X = 48.dp`；
     * - 别名 `val X = Dimens.touchTargetMin` / `val Y = X`（`SheetSpec.CLOSE_SIZE = Dimens.touchTargetMin`
     *   就属这一类，只认字面量会把它算成 0 并误判「热区不足」）。
     *
     * 解析范围含 `Dimens.kt`、`AppRoot.kt`、`LedgerSheet.kt` 与 `home/` 全部源码——
     * 任何被这些文件引用到的常量都必须能被换算出来，否则断言会把合规代码判成违规。
     */
    private val dimensionConstants: Map<String, Float> by lazy {
        val files = sources.map { it.readText() } + listOf(
            File(root, "app/src/main/java/com/quietledger/app/core/ui/theme/Dimens.kt").readText(),
            File(root, "app/src/main/java/com/quietledger/app/AppRoot.kt").readText(),
            File(root, "app/src/main/java/com/quietledger/app/feature/ledger/ledger/LedgerSheet.kt").readText(),
        )
        // 第一轮：字面量 `val X = 48.dp`。
        val literal = files.flatMap { text ->
            Regex("val (\\w+)\\s*=\\s*([\\d.]+)\\.dp").findAll(text)
                .map { it.groupValues[1] to it.groupValues[2].toFloat() }.toList()
        }.toMap()
        // 第二轮：别名 `val X = Dimens.Y` / `val X = Y`，沿链最多解 4 层，防止自引用死循环。
        val mutable = literal.toMutableMap()
        files.flatMap { text ->
            Regex("val (\\w+)\\s*=\\s*([A-Za-z_][\\w.]*)\\s*(?:;|$)", RegexOption.MULTILINE).findAll(text)
                .map { it.groupValues[1] to it.groupValues[2] }.toList()
        }.forEach { (name, ref) ->
            var cur = ref
            repeat(4) {
                val key = cur.substringAfterLast('.')
                val hit = mutable[key]
                if (hit != null) { mutable[name] = hit; return@forEach }
                cur = key
                if (!cur.contains('.')) return@repeat
            }
        }
        mutable
    }

    /** 从 `Modifier`/`modifier` 起点消费完整的 `.name(...)` / `.name { ... }` 链，返回链文本。 */
    private fun chainAt(text: String, start: Int): String {
        var pos = start + "modifier".length
        while (true) {
            while (pos < text.length && text[pos].isWhitespace()) pos++
            if (pos >= text.length || text[pos] != '.') return text.substring(start, pos)
            while (pos < text.length && (text[pos] == '.' || text[pos].isLetterOrDigit())) pos++
            while (pos < text.length && text[pos].isWhitespace()) pos++
            if (pos >= text.length) return text.substring(start, pos)
            val opener = text[pos]
            if (opener != '(' && opener != '{') return text.substring(start, pos)
            val closer = if (opener == '(') ')' else '}'
            var depth = 0
            while (pos < text.length) {
                val c = text[pos]
                if (c == opener) depth++
                if (c == closer) depth--
                pos++
                if (depth == 0) break
            }
        }
    }

    /** 链里所有尺寸声明的最小值；`48.dp`、`Dimens.touchTargetMin`、`WalletGridSpec.MIN_HEIGHT` 都要能解析。 */
    private fun smallestHitArea(chain: String): Float = Regex(
        "(?<![A-Za-z])(?:size|sizeIn|height|heightIn|width|widthIn)\\([^)]*\\)"
    ).findAll(chain).mapNotNull { decl ->
        val inner = decl.value
        Regex("([\\d.]+)\\.dp").findAll(inner).map { it.groupValues[1].toFloat() }.maxOrNull()
            ?: Regex("\\b([A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*)\\b").findAll(inner)
                .mapNotNull { dimensionConstants[it.groupValues[1].substringAfterLast('.')] }
                .maxOrNull()
    }.minOrNull() ?: 0f

    @Test
    fun testEveryClickableDeclaresTouchTarget() {
        var checked = 0
        sources.forEach { file ->
            val text = file.readText()
            Regex("\\b(?:Modifier|modifier)\\b(?=\\s*\\.)").findAll(text).forEach { anchor ->
                val chain = chainAt(text, anchor.range.first)
                if (!chain.contains(".clickable(")) return@forEach
                checked++
                val minArea = smallestHitArea(chain)
                val line = text.substring(0, anchor.range.first).count { it == '\n' } + 1
                assertTrue(
                    "${file.name}:$line 的可点元素未声明 ≥48dp 热区（实测 $minArea）：$chain",
                    minArea >= 48f,
                )
            }
        }
        assertTrue("未扫描到任何可点元素，断言无效", checked >= 4)
    }

    // ---------------- HomePresenter 口径 ----------------

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val today: LocalDate = LocalDate.of(2026, 11, 22)
    private val now: Long = today.atStartOfDay(zone).toInstant().toEpochMilli() + 12 * 3600_000L

    private fun account(id: Long, type: AccountType, balance: Long?, enabled: Boolean = true) = Account(
        id = id, name = type.name, type = type,
        kind = if (type == AccountType.ALIPAY_HUABEI) AccountKind.LIABILITY else AccountKind.ASSET,
        accountKey = "K$id", balanceCents = balance, isEnabled = enabled,
    )

    private fun tx(
        id: Long, cents: Long, type: TxType = TxType.EXPENSE, day: Long = 22,
        status: ReviewStatus = ReviewStatus.AUTO_CONFIRMED, category: String = "dining", accountId: Long = 1L,
    ) = Transaction(
        id = id, type = type, amountCents = cents, effectiveAmountCents = cents, accountId = accountId,
        categoryId = category, reviewStatus = status, dedupHash = "h$id",
        occurredAt = today.withDayOfMonth(day.toInt()).atStartOfDay(zone).toInstant().toEpochMilli() + 9 * 3600_000L,
    )

    private fun txAt(id: Long, cents: Long, date: LocalDate) = Transaction(
        id = id, type = TxType.EXPENSE, amountCents = cents, effectiveAmountCents = cents, accountId = 1L,
        categoryId = "dining", reviewStatus = ReviewStatus.AUTO_CONFIRMED, dedupHash = "h$id",
        occurredAt = date.atStartOfDay(zone).toInstant().toEpochMilli() + 9 * 3600_000L,
    )

    private val accounts = listOf(
        account(1L, AccountType.BANK_CARD, 326850L),
        account(2L, AccountType.WECHAT_BALANCE, 43218L),
        account(3L, AccountType.ALIPAY_BALANCE, 118000L),
        account(4L, AccountType.CAMPUS_CARD, 9655L),
        account(5L, AccountType.ALIPAY_HUABEI, 5000L),
        account(6L, AccountType.BANK_CARD, 100L, enabled = false),
    )

    @Test
    fun testBankSummarySubtitleUsesRealBankNames() {
        fun card(id: Long, bank: String?, balance: Long?) =
            account(id, AccountType.BANK_CARD, balance).copy(bankName = bank, cardLast4 = "%04d".format(id))

        val mixed = listOf(card(11L, "招商银行", 100L), card(12L, "建设银行", null), card(13L, "招商银行", 50L))
        val summary = HomePresenter.present(mixed, emptyMap(), emptyList(), null, now, zone)
            .wallets.single { it.isBankSummary }
        assertEquals("多家银行按卡片顺序去重列出，不再写死招商银行", "共 3 张 · 招商银行 / 建设银行", summary.subtitle)
        assertEquals("汇总金额仍为已校准卡之和", 150L, summary.balanceCents)

        assertEquals("共 2 张 · 招商银行", HomePresenter.bankSummarySubtitle(listOf("招商银行", " 招商银行 "), 2))
        assertEquals("共 4 张 · 3 家银行", HomePresenter.bankSummarySubtitle(listOf("招商银行", "建设银行", "中国银行", "招商银行"), 4))
        assertEquals("共 2 张 · 储蓄卡", HomePresenter.bankSummarySubtitle(emptyList(), 2))
    }

    @Test fun historicalWalletRendersWithNoSyncButtonAndOtherButtonsStillWork() {
        val bank = accounts.first().copy(bankName = "招商银行", cardLast4 = "1234", accountKey = "CMB_1234")
        val input = listOf(bank) + accounts.drop(1)
        val state = HomePresenter.present(input, emptyMap(), emptyList(), null, now, zone)
        val clicks = mutableListOf<Long>()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            QuietLedgerTheme {
                WalletGrid(state.wallets, onWalletClick = {}, onSyncWallet = { clicks += it.accountId })
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        val nodes = mutableListOf<SemanticsNode>()
        fun visit(node: SemanticsNode) {
            nodes += node
            node.children.forEach(::visit)
        }
        visit(decor.allViews.filterIsInstance<ViewRootForTest>().first().semanticsOwner.rootSemanticsNode)
        assertTrue(nodes.any { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "历史账户 · 手动维护" }
        })
        val buttons = nodes.filter {
            "同步" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }
        assertEquals(null, state.wallets.single { it.accountId == bank.id }.syncTarget)
        assertEquals(2, buttons.size)
        buttons.forEach { it.config[SemanticsActions.OnClick].action!!.invoke() }
        assertEquals(listOf(2L, 3L), clicks.sorted())
    }

    @Test
    fun testPresenterKeepsFourEnabledAssetWallets() {
        val state = HomePresenter.present(accounts, mapOf("dining" to "餐饮"), emptyList(), null, now, zone)
        assertEquals("四钱包 + 存款基金 = 5 张卡", 5, state.wallets.size)
        assertEquals(1, state.wallets.count { it.isSavingsFund })
        assertEquals("净资产 = 资产 − 负债（不含已关闭账户及存款基金）", 326850L + 43218L + 118000L + 9655L - 5000L, state.netWorthCents)
        assertEquals("已连钱包数（不含存款基金）", 4, state.connectedWallets)
        val legacy = state.wallets.single { it.isCampus }
        assertEquals("历史账户 · 手动维护", legacy.subtitle)
        assertEquals(null, legacy.syncTarget)
        assertEquals("副标题取令牌示例", "储蓄卡 · 尾号 4601", HomePresenter.subtitleOf(
            accounts.first().copy(bankName = "储蓄卡", cardLast4 = "4601")
        ))
    }

    @Test
    fun testPresenterWithoutBudgetIsNotConfigured() {
        val state = HomePresenter.present(accounts, emptyMap(), emptyList(), null, now, zone)
        assertTrue("从未配置预算应为 NotConfigured", state.quota is BudgetCalculator.Outcome.NotConfigured)
    }

    @Test
    fun testPresenterOverspendTurnsNegativeQuota() {
        val budget = BudgetConfig(monthKey = "2026-11", monthlyLimitCents = 300000L, fixedReserveCents = 50000L)
        val heavy = (1L..20L).map { tx(it, 30000L, day = 21) }
        val state = HomePresenter.present(accounts, emptyMap(), heavy, budget, now, zone)
        val quota = state.quota as BudgetCalculator.Outcome.Ready
        assertTrue("超支后 rawTodayQuota < 0", quota.rawTodayQuotaCents < 0L)
        assertEquals("展示值夹零", 0L, quota.displayQuotaCents)
        assertTrue("超支金额为正", quota.overspentCents > 0L)
    }

    /** S15-2：跨月时上月支出不得计入「今日之前已花」，与原型 `quota()` 的当月口径一致。 */
    @Test
    fun testPresenterIgnoresPreviousMonthSpend() {
        val budget = BudgetConfig(monthKey = "2026-11", monthlyLimitCents = 300000L, fixedReserveCents = 50000L)
        val rows = listOf(
            txAt(1L, 120000L, LocalDate.of(2026, 10, 28)),
            txAt(2L, 10000L, LocalDate.of(2026, 11, 21)),
            txAt(3L, 1800L, LocalDate.of(2026, 11, 22)),
        )
        val state = HomePresenter.present(accounts, emptyMap(), rows, budget, now, zone)
        val quota = state.quota as BudgetCalculator.Outcome.Ready
        assertEquals("只累计当月且早于今日", 10000L, quota.spentBeforeTodayCents)
        assertEquals("今日支出", 1800L, quota.spentTodayCents)
        assertEquals("(300000-50000-10000)/9-1800", (300000L - 50000L - 10000L) / 9L - 1800L, quota.rawTodayQuotaCents)
    }

    @Test
    fun testPresenterTodayRowsAndPendingCount() {
        val todayRows = listOf(
            tx(1L, 1800L),
            tx(2L, 1200L, day = 21),
            tx(3L, 8800L, type = TxType.INCOME, category = "social_transfer"),
            tx(4L, 600L, status = ReviewStatus.IGNORED),
        )
        val state = HomePresenter.present(
            accounts, mapOf("dining" to "餐饮", "social_transfer" to "人情/转账"), todayRows, null, now, zone,
        )
        assertEquals("今日流水只含当日", 3, state.todayRows.size)
        assertEquals("待核对笔数", 0, state.pendingCount)
        assertEquals("金额符号口径取原类型", TxType.INCOME, state.todayRows.first { it.txId == 3L }.type)
        assertTrue("已忽略行仍展示", state.todayRows.any { it.isIgnored })
        assertTrue("副标题含 分类 · 账户", state.todayRows.first().subtitle.contains("餐饮 · "))
    }

    @Test
    fun testDesensitizedSeedAndEmptyBankCardsEntryAndTemplates() {
        val seeds = com.quietledger.app.core.database.SeedData.accounts()
        assertTrue("默认种子不得包含硬编码银行卡", seeds.none { it.type == AccountType.BANK_CARD })
        assertEquals(
            "首次安装默认仅开启微信零钱",
            listOf("WECHAT_BALANCE"),
            seeds.filter { it.isEnabled }.map { it.accountKey },
        )
        assertTrue("新账本不预置旧版校园卡", seeds.none { it.type == AccountType.CAMPUS_CARD })
        assertEquals(setOf("ALIPAY_BALANCE", "ALIPAY_HUABEI"),
            seeds.filterNot { it.isEnabled }.map { it.accountKey }.toSet())

        val wechatOnly = listOf(account(2L, AccountType.WECHAT_BALANCE, 43218L))
        val emptyBankState = HomePresenter.present(wechatOnly, emptyMap(), emptyList(), null, now, zone)
        assertTrue("无银行卡时不展示银行卡列表", emptyBankState.bankCards.isEmpty())
        assertTrue("无银行卡时不生成空汇总卡", emptyBankState.wallets.none { it.isBankSummary })
        assertEquals("仅微信零钱计入已连钱包数", 1, emptyBankState.connectedWallets)
        assertEquals("净资产仅统计已启用资产账户", 43218L, emptyBankState.netWorthCents)

        assertFalse(
            "CsvBillImporter.AI_PROMPT 不得含示例尾号 4601",
            com.quietledger.app.core.backup.CsvBillImporter.AI_PROMPT.contains("4601"),
        )
        assertFalse("首页源码不得含示例尾号占位 4602", code.contains("4602"))
        assertTrue("首页钱包区无银行卡时需提供添加银行卡入口", code.contains("AddBankCardGridTile"))
    }
}
