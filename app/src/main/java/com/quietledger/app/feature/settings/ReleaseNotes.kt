package com.quietledger.app.feature.settings

import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import com.quietledger.app.MainActivity

internal class ReleaseNote(val version: String, val date: String, vararg val changes: Change)
internal class Change(val kind: String, val text: String)

private fun added(text: String) = Change("新增", text)
private fun improved(text: String) = Change("优化", text)
private fun fixed(text: String) = Change("修复", text)

// 发布时在顶部追加一版。只写用户能感知的变化，避免个人交易示例和开发记录。
internal val releaseNotes = listOf(
    ReleaseNote("1.3.3", "2026-12-31",
        improved("归并商家时，换关键词搜索也会保留勾选。名称自动填入，可修改，确认前能预览消费次数和净支出。"),
        improved("点「已归并」可查看和解除分组。列表底部留白更少，键盘弹出和收起时，输入框和列表一起平滑移动。"),
    ),
    ReleaseNote("1.3.2", "2026-12-31",
        improved("14 家银行优先按通知正文里的交易时间记账。微信、支付宝和银行提醒无论谁先到，能确认是同一笔的，只扣银行卡。"),
        improved("主动同步微信时，已核对的付款被删除后可再次核实。每轮最多查看 4 笔详情，没点开的不计次数。如果微信同步无法正常触发，请开启手机的屏幕朗读功能，详情请看 GitHub 上的使用教程。"),
        fixed("银行延迟重发、招行撤回后换通道补发，可能让同一笔重复扣款。不同订单和折叠通知里的多笔消费会分别核对。"),
        fixed("手动校准零钱或支付宝余额后，迟到的银行提醒或补记的独立钱包消费可能再次改变已校准的余额。"),
    ),
    ReleaseNote("1.3.1", "2026-12-31",
        fixed("微信首页和会话列表里的转账预览可能被误记为收入。收款按实际收款时间入账，重复查看同一笔不会再记一次。"),
        fixed("通过微信用银行卡付款时，无论微信还是银行通知先到，都能避免同一笔消费在零钱和银行卡各扣一次。"),
        improved("主动同步微信时，每轮最多打开 4 笔待核对的付款详情。确认用卡后只保留银行卡扣款，独立的零钱消费分别入账，无法确认的留在收件箱。如果微信同步无法正常触发，请开启手机的屏幕朗读功能，详情请看 GitHub 上的使用教程。"),
    ),
    ReleaseNote("1.3.0", "2026-12-29",
        improved("银行卡改用动账通知记账，不再打开招行查询。只记银行通知时，开启「通知使用权」即可，无需开启无障碍服务。"),
        added("支付宝同步可按付款银行和卡尾号补全商户，或把漏记的消费补到对应银行卡。银行通知晚到时也会核对原单。"),
        improved("微信同步只读账单列表，不再打开付款详情。同一分钟有多笔同额消费时，会结合商户和支付渠道核对。"),
        fixed("支付宝扣款改记银行卡时，已手动校准的钱包余额可能被重复加回。"),
    ),
    ReleaseNote("1.2.1", "2026-12-28",
        fixed("简体中文微信账单页显示「收支统计」时，同步可能停在账单页。"),
        fixed("微信转账被对方退还后，仍可能计入支出。同步时会核对原单的退还状态。"),
        improved("连续转出相同金额时，重复同步已识别的退还记录不会再冲抵另一笔转账。"),
    ),
    ReleaseNote("1.2.0", "2026-12-28",
        improved("Pebble 已移除联网和查看网络状态的权限。微信、支付宝和招行仍可通过各自的应用同步账单。"),
        improved("移除校园卡登录、自动同步和验证码识别，安装包更小。旧账户和流水继续保留，可手动维护余额。"),
        fixed("没有启用校园卡账户时，部分学校扣款会被当成内部转账，导致少算支出。"),
        fixed("微信用招行卡付款时，两边按支付渠道和商户核对，避免同一笔消费重复扣款。"),
    ),
    ReleaseNote("1.1.16", "2026-12-28",
        fixed("微信用招行卡付款时，先同步微信或先同步招行，都能核对同一笔消费，避免在零钱和银行卡各扣一次。"),
        improved("同一分钟有多笔相似付款时，微信同步会按需核对详情。仍无法确认的记录留在收件箱。"),
    ),
    ReleaseNote("1.1.15", "2026-12-27",
        added("工行、建行等 13 家银行支持通过动账通知自动记账。"),
        improved("支付宝从首次同步当月开始核对，区分余额和银行卡付款。再次同步时优先查新账，长按同步按钮可重新核对详情。"),
        improved("银行和微信、支付宝同时提醒付款时，会核对是否为同一笔。存疑的账单先放入收件箱。"),
        improved("招行通知记账仅保留招商银行 App，不再读取掌上生活通知。"),
        fixed("同步支付宝时，翻页偶尔会漏掉账单，同一订单也可能重复入账。"),
    ),
    ReleaseNote("1.1.14", "2026-12-27",
        added("升级后首次打开可查看本次更新。历次更新可在「我的 → 关于 → 更新说明」里回看。"),
        improved("存款和商家卡片换上了海湾灯塔和水岸街市插画。"),
        fixed("在明细、存款、统计和商家之间切换时，标签栏会上下跳动。"),
        fixed("快速切换商家统计时段时，按钮偶尔会闪出黑框。"),
    ),
    ReleaseNote("1.1.13", "2026-12-27",
        fixed("连续给同一位微信好友转相同金额时，偶尔只记下一笔。"),
        fixed("微信转账和红包金额相同时，可能漏记其中一笔。"),
        fixed("同步微信账单时，部分已记过的红包会重复入账。"),
    ),
    ReleaseNote("1.1.12", "2026-12-26",
        fixed("忽略疑似重复的招行账单后，原账单有时无法补全商户和交易时间。"),
        improved("补全账单时，保留你设置的「非本月预算」。"),
    ),
    ReleaseNote("1.1.11", "2026-12-26",
        improved("同步招行时，已记过的支出也能补全商户和交易时间，并沿用记住的分类。你手动改过的内容会保留。"),
    ),
    ReleaseNote("1.1.10", "2026-12-26",
        improved("招行同步减少了页面跳转，登录后会等交易明细显示再继续。"),
        improved("部分境外消费可以补全实际付款时间。"),
    ),
    ReleaseNote("1.1.9", "2026-12-26",
        improved("招行要求验证身份时，同步会暂停等待 8 秒。未完成验证就停止本轮同步，不会入账。"),
    ),
    ReleaseNote("1.1.8", "2026-12-26",
        improved("再次同步招行时，已核对的交易无需逐笔重查，同步更快。"),
        improved("有多张招行卡时，会分别核对每张卡的交易。"),
    ),
    ReleaseNote("1.1.7", "2026-12-26",
        improved("首页「今日可花」换上了「松间月色」背景。"),
        improved("商家统计卡片更紧凑，归并商家时更容易对照名称和金额。"),
    ),
    ReleaseNote("1.1.6", "2026-12-26",
        added("部分退款也能关联原支出，找不到时可手动查找近 90 天的账单。"),
        added("在「账单 → 商家」查看常去的店、消费次数和金额。同一家店的不同名称可以合并统计。"),
    ),
    ReleaseNote("1.1.5", "2026-12-24",
        fixed("部分招行交易会漏记或重复入账。"),
        fixed("同额退款可能漏记，部分微信退款会关联到错误的支出。"),
        fixed("校园卡停用后仍会同步，部分银行卡恢复后未计入总资产。"),
    ),
    ReleaseNote("1.1.4", "2026-12-22",
        added("可以搜索账单、按商户筛选，也可以为账本设置定时备份。"),
        improved("退款可匹配近 30 天的支出。没有标明退款的收入也可以手动关联原支出。"),
        fixed("删除已合并的招行账单后，再次同步时找不到这笔交易。"),
    ),
    ReleaseNote("1.1.3", "2026-12-16",
        improved("交易日期存疑的招行账单会先放入收件箱。你可以确认、合并或忽略这次识别。"),
        fixed("同步微信和支付宝账单时，部分商户的分类会被改掉。"),
    ),
    ReleaseNote("1.1.2", "2026-12-14",
        improved("一键同步只处理已开启的钱包，支持招商银行。校园卡可以在后台同步。"),
        fixed("微信或支付宝重复发送付款通知时，可能多记一笔。"),
    ),
    ReleaseNote("1.1.1", "2026-12-14",
        fixed("招行重复发送扣款通知时，可能重复记账。无法确定的同额交易会先放入收件箱。"),
    ),
    ReleaseNote("1.1.0", "2026-12-14",
        added("一笔支出可以分摊到本月剩余天数，也可以为常用商户记住这个选择。"),
        improved("收件箱会区分新增账单、商户名更新和疑似重复的交易。"),
        fixed("在用餐时段付款时，已记住分类的商户偶尔仍会被分到餐饮。"),
    ),
)

internal object ReleaseNotesReminder {
    private const val PREFS = "release_notes"
    private const val SEEN = "last_seen_version_code"

    fun forLaunch(context: Context, intent: Intent?): AppVersionBadge? {
        // 通知、小组件和钱包同步后自动返回，都不打断当前操作。
        if (intent?.action != Intent.ACTION_MAIN || !intent.hasCategory(Intent.CATEGORY_LAUNCHER) ||
            intent.hasExtra(MainActivity.EXTRA_WIDGET_ROUTE) ||
            intent.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT != 0
        ) return null
        val installed = readAppVersionBadge(context) ?: return null
        return pending(context, installed)
    }

    internal fun pending(context: Context, installed: AppVersionBadge): AppVersionBadge? {
        if (installed.versionName.removeSuffix("-debug") != releaseNotes.first().version) return null
        val seen = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(SEEN, 0L)
        if (seen >= installed.versionCode) return null
        // 旧版没有已读记录。首次加入此功能时，用安装时间区分新装与覆盖升级。
        if (seen == 0L && !installed.isUpgrade) {
            acknowledge(context, installed)
            return null
        }
        return installed
    }

    fun acknowledge(context: Context, installed: AppVersionBadge) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putLong(SEEN, installed.versionCode)
        }
    }
}
