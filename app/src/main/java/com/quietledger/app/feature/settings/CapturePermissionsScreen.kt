package com.quietledger.app.feature.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerCard
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.feature.ledger.common.GlyphKind
import com.quietledger.app.feature.ledger.common.LedgerGlyph
import androidx.compose.runtime.DisposableEffect

/**
 * 「采集与权限」页。
 *
 * 为什么需要它：通知和无障碍服务的授权在 App 里**既没有入口也没有状态**，
 * 而每次 `adb install -r`（覆盖安装）都会清空 `enabled_accessibility_services`。
 * 用户装完新版打开 App，采集实际是断的，却看不出哪里断了。
 *
 * 两个设计要点：
 * 1. **总开关单列**：无障碍总开关关闭时，单个服务开关即使开着也不工作。UI 必须把它说清楚，
 *    否则用户会以为「我明明开了」。这是 [`CapturePermissions.State.BLOCKED_BY_MASTER`] 存在的理由。
 * 2. **回前台自动重测**：用户点进系统设置、开完开关再返回，本页要立刻反映新状态，
 *    不能停在旧快照上让用户以为没生效。
 */
@Composable
fun CapturePermissionsContent(
    modifier: Modifier = Modifier,
    /** 返回后是否已经离开本页由调用方决定；这里只负责渲染与跳转。 */
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val colors = QuietLedgerTheme.colors
    var snapshot by remember { mutableStateOf(CapturePermissions.snapshot(context)) }
    var withinGrace by remember { mutableStateOf(CapturePermissions.isWithinColdStartGrace()) }

    // 从系统设置返回时自动重测：用户开完或重连后必须立刻反映实时连接状态。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                snapshot = CapturePermissions.snapshot(context)
                withinGrace = CapturePermissions.isWithinColdStartGrace()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 若有服务处于已授权但未连上，在冷启动 20 秒宽限期内每秒重测一次：绑定一就绪即转绿，超时再提示重开。
    LaunchedEffect(snapshot, withinGrace) {
        val hasPendingBind = snapshot.entries.any { it.state == CapturePermissions.State.ENABLED_BUT_NOT_RUNNING }
        if (hasPendingBind && withinGrace) {
            kotlinx.coroutines.delay(1_000L)
            snapshot = CapturePermissions.snapshot(context)
            withinGrace = CapturePermissions.isWithinColdStartGrace()
        }
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())
        .padding(start = Dimens.screenPaddingX, end = Dimens.screenPaddingX,
            top = Dimens.pageHeadTop, bottom = Dimens.screenPaddingBottom)) {
        Row(Modifier.fillMaxWidth().padding(bottom = Dimens.pageHeadGap), verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) {
                QuietLedgerText("采集", token = TypeTokens.labelSmall, color = colors.labelSecondary,
                    tabular = false, modifier = Modifier.padding(bottom = 3.dp))
                QuietLedgerText("采集与权限", token = TypeTokens.largeTitle, color = colors.label, tabular = false)
            }
            // 返回用文字而不是 chevron：GlyphKind.CHEVRON 是朝右的，拿去当返回箭头会指向相反方向。
            Box(Modifier.heightIn(min = Dimens.touchTargetMin).clip(RoundedCornerShape(14.dp))
                .semantics { contentDescription = "返回" }
                .clickable(role = Role.Button, onClick = onBack)
                .padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                QuietLedgerText("返回", token = TypeTokens.footnote.copy(weight = 600),
                    color = colors.blue, tabular = false)
            }
        }

        MasterBanner(snapshot.masterEnabled)

        if (snapshot.masterEnabled && !withinGrace &&
            snapshot.entries.any { it.state == CapturePermissions.State.ENABLED_BUT_NOT_RUNNING }
        ) {
            Spacer(Modifier.height(Dimens.cardGap))
            NotRunningBanner()
        }

        CategoryRulesSource.lastFailureMessage?.let { reason ->
            Spacer(Modifier.height(Dimens.cardGap))
            StatusBanner(
                icon = GlyphKind.SCAN,
                tint = colors.orange,
                title = "分类规则加载异常",
                body = "已启用内置基础分类兜底（$reason），新流水仍可正常归类。",
            )
        }

        QuietLedgerText("采集入口（${snapshot.effectiveCount}/${snapshot.entries.size} 已生效）",
            token = TypeTokens.captionStrong, color = colors.labelSecondary, tabular = false,
            modifier = Modifier.padding(top = Dimens.sectionGapTop, bottom = Dimens.sectionGapBottom,
                start = 4.dp, end = 4.dp))

        QuietLedgerCard(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                snapshot.entries.forEachIndexed { index, entry ->
                    PermissionRow(entry, withinGrace = withinGrace, showSeparator = index > 0) {
                        openSettings(context, entry.item)
                    }
                }
            }
        }

        QuietLedgerText(
            "点任意一行会跳到系统设置里对应的开关页，返回后状态自动重新检测。\n" +
                "请按需授权。Pebble 只能读取授权与连接状态，无法替你更改系统设置。",
            token = TypeTokens.labelSmall, color = colors.labelTertiary, tabular = false,
            modifier = Modifier.padding(top = Dimens.cardGap, start = 4.dp, end = 4.dp),
        )

        Spacer(Modifier.height(Dimens.sectionGapTop))
        Box(Modifier.fillMaxWidth().heightIn(min = Dimens.touchTargetMin)
            .clip(RoundedCornerShape(Dimens.radiusCard)).background(colors.fill)
            .clickable(role = Role.Button) {
                snapshot = CapturePermissions.snapshot(context)
                withinGrace = CapturePermissions.isWithinColdStartGrace()
            },
            contentAlignment = Alignment.Center) {
            QuietLedgerText("重新检测", token = TypeTokens.buttonLarge, color = colors.label, tabular = false)
        }
    }
}

/** 统一状态横幅：复用于总开关、未绑定提醒与规则加载异常横幅。 */
@Composable
private fun StatusBanner(
    icon: GlyphKind,
    tint: androidx.compose.ui.graphics.Color,
    title: String,
    body: String,
) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(Dimens.radiusCard))
        .background(tint.copy(alpha = 0.14f)).padding(13.dp),
        verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        LedgerGlyph(icon, tint, Modifier.size(17.dp))
        Column(Modifier.weight(1f)) {
            QuietLedgerText(title, token = TypeTokens.subheadline.copy(weight = 650), color = tint, tabular = false)
            QuietLedgerText(
                body,
                token = TypeTokens.caption2.copy(weight = 500),
                color = tint.copy(alpha = 0.85f),
                tabular = false,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** 总开关横幅：开着是绿色说明，关着是橙色警告——后者是本页最需要被看懂的一句话。 */
@Composable
private fun MasterBanner(masterEnabled: Boolean) {
    val colors = QuietLedgerTheme.colors
    StatusBanner(
        icon = if (masterEnabled) GlyphKind.CHECK else GlyphKind.SCAN,
        tint = if (masterEnabled) colors.green else colors.orange,
        title = if (masterEnabled) "无障碍总开关已开启" else "无障碍总开关已关闭",
        body = if (masterEnabled) {
            "无障碍用于微信和支付宝。银行卡动账由通知使用权单独处理。"
        } else {
            "微信和支付宝的页面读取与自动翻页已停用。只记银行卡动账时，添加银行卡并开启通知使用权即可。"
        },
    )
}

/** 授权在、总开关开着，但超过宽限期仍未连上：提示用户先关一次再重新打开，避免「本来就是开的」死循环。 */
@Composable
private fun NotRunningBanner() {
    StatusBanner(
        icon = GlyphKind.SCAN,
        tint = QuietLedgerTheme.colors.orange,
        title = "部分无障碍服务当前未连上系统",
        body = "系统设置里的开关虽然开着，但系统当前没有把服务绑上。请点击下方对应项进入无障碍设置，先把开关关掉、等两秒后再重新打开。",
    )
}

/** 一行权限：图标 + 标题/副标题 + 四态标签 + chevron；整行 54dp 可点。 */
@Composable
private fun PermissionRow(
    entry: CapturePermissions.Entry,
    withinGrace: Boolean,
    showSeparator: Boolean,
    onClick: () -> Unit,
) {
    val colors = QuietLedgerTheme.colors
    val (label, tint) = when (entry.state) {
        CapturePermissions.State.ENABLED -> "已开启" to colors.green
        CapturePermissions.State.BLOCKED_BY_MASTER -> "总开关关了" to colors.orange
        CapturePermissions.State.ENABLED_BUT_NOT_RUNNING ->
            if (withinGrace) "正在连接" to colors.blue else "未连上 · 需重开" to colors.orange
        CapturePermissions.State.DISABLED -> "未开启" to colors.labelTertiary
    }
    Column(Modifier.fillMaxWidth()) {
        if (showSeparator) {
            Box(Modifier.fillMaxWidth().height(Dimens.tabBarTopLine).background(colors.separatorSoft))
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 54.dp)
            .semantics { contentDescription = "${entry.title} $label" }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp)) {
            Box(Modifier.size(28.dp).clip(RoundedCornerShape(8.dp))
                .background(colors.blue.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                LedgerGlyph(GlyphKind.TAG, colors.blue, Modifier.size(15.dp))
            }
            Column(Modifier.weight(1f)) {
                QuietLedgerText(entry.title, token = SettingsSpec.TITLE, color = colors.label,
                    tabular = false, maxLines = 1, overflow = TextOverflow.Ellipsis)
                QuietLedgerText(entry.subtitle, token = SettingsSpec.SUBTITLE, color = colors.labelTertiary,
                    tabular = false, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 1.dp))
            }
            // 状态点 + 文字：不只靠颜色区分（色觉障碍用户也要能读出来）。
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(tint))
                QuietLedgerText(label, token = TypeTokens.caption2.copy(weight = 600), color = tint,
                    tabular = false, maxLines = 1)
            }
            LedgerGlyph(GlyphKind.CHEVRON, colors.labelTertiary, Modifier.size(15.dp))
        }
    }
}

/**
 * 跳系统设置。**跳错页等于没给入口**：通知使用权与无障碍是两套不同的页面。
 * 个别 ROM 没有目标页时回退到「应用详情」，绝不让点击变成静默无反应。
 */
private fun openSettings(context: Context, item: CapturePermissions.Item) {
    val action = CapturePermissions.settingsAction(item)
    val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, null, context, null)
                    // `toUri()` 来自 androidx.core.kotlin，等价于 Uri.parse 且 lint 认这条路径。
                    .setData("package:${context.packageName}".toUri())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
