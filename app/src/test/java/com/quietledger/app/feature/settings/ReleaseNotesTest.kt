package com.quietledger.app.feature.settings

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.MainActivity
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-xxhdpi")
class ReleaseNotesTest {
    @get:Rule val frames = ComposeFrames()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val installed get() = requireNotNull(readAppVersionBadge(context))
    private fun launcher() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

    @Test fun publishedVersionHasDatedNotesAndKeepsHistory() {
        assertEquals("发版前须在 ReleaseNotes.kt 顶部补充本版更新说明",
            installed.versionName.removeSuffix("-debug"), releaseNotes.first().version)
        val notes = releaseNotes.single { it.version == "1.3.1" }.changes
        assertEquals(3, notes.size)
        assertTrue(notes.single { it.text.startsWith("主动同步微信") }.text.endsWith(
            "如果微信同步无法正常触发，请开启手机的屏幕朗读功能，详情请看 GitHub 上的使用教程。"))
        val versions = releaseNotes.map { it.version }
        assertEquals(versions.distinct(), versions)
        assertEquals((14 downTo 0).map { "1.1." + it }, versions.takeLast(15))
        val dates = releaseNotes.map { LocalDate.parse(it.date) }
        assertEquals(dates.sortedDescending(), dates)
        releaseNotes.forEach { note ->
            assertTrue(note.changes.isNotEmpty())
            assertTrue(note.changes.all { it.kind in setOf("新增", "优化", "修复") && it.text.isNotBlank() })
        }
    }

    @Test fun bankTimingAndDeletedPaymentUpdateExplainsWechatReadingAndKeepsPreviousNotes() {
        val update = releaseNotes.single { it.version == "1.3.2" }
        assertEquals("1.3.1", releaseNotes[releaseNotes.indexOf(update) + 1].version)
        val text = update.changes.joinToString { it.text }
        listOf("14 家银行", "交易时间", "只扣银行卡", "招行", "校准").forEach {
            assertTrue(it, text.contains(it))
        }
        val wechat = update.changes.single { it.text.startsWith("主动同步微信") }.text
        assertTrue(wechat.contains("删除后可再次核实"))
        assertTrue(wechat.contains("最多查看 4 笔"))
        assertTrue(wechat.endsWith("如果微信同步无法正常触发，请开启手机的屏幕朗读功能，详情请看 GitHub 上的使用教程。"))
        val description = context.getString(com.quietledger.app.R.string.a11y_bill_description)
        assertTrue(description.contains("仅在手动同步微信时"))
        assertTrue(description.contains("本地原单被删除"))
        assertTrue(description.contains("合计最多 4 笔"))
        assertTrue(description.contains("不会打开银行应用或发起付款"))
    }

    @Test fun newInstallationAndReinstallOfSameVersionStayQuiet() {
        val fresh = installed.copy(isUpgrade = false)
        assertNull(ReleaseNotesReminder.pending(context, fresh))
        assertNull(ReleaseNotesReminder.pending(context, fresh.copy(isUpgrade = true)))
    }

    @Test fun upgradingFromBeforeThisFeaturePromptsUntilDismissed() {
        val upgrade = installed.copy(isUpgrade = true)
        assertEquals(upgrade, ReleaseNotesReminder.pending(context, upgrade))
        assertEquals(upgrade, ReleaseNotesReminder.pending(context, upgrade))
        ReleaseNotesReminder.acknowledge(context, upgrade)
        assertNull(ReleaseNotesReminder.pending(context, upgrade))
        assertNull(ReleaseNotesReminder.forLaunch(context, launcher()))
    }

    @Test fun skippedVersionsOfferTheCurrentUpdateOnlyOnNormalLaunch() {
        ReleaseNotesReminder.acknowledge(context, installed.copy(versionCode = installed.versionCode - 3))
        assertNull(ReleaseNotesReminder.forLaunch(context, null))
        assertNull(ReleaseNotesReminder.forLaunch(context, Intent(context, MainActivity::class.java)))
        assertNull(ReleaseNotesReminder.forLaunch(context, launcher().addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)))
        for (route in listOf(MainActivity.ROUTE_HOME, MainActivity.ROUTE_INBOX, MainActivity.ROUTE_LEDGER,
            "campus_login", MainActivity.ROUTE_MANUAL)) {
            assertNull(ReleaseNotesReminder.forLaunch(context, launcher().putExtra(MainActivity.EXTRA_WIDGET_ROUTE, route)))
        }
        assertEquals(installed, ReleaseNotesReminder.forLaunch(context, launcher()))
        ReleaseNotesReminder.acknowledge(context, installed)
        assertNull(ReleaseNotesReminder.forLaunch(context, launcher()))
    }

    @Test fun newerSeenVersionOrMissingNotesNeverShowAnOldUpdate() {
        assertNull(ReleaseNotesReminder.pending(context, installed.copy(versionName = "99.0", isUpgrade = true)))
        ReleaseNotesReminder.acknowledge(context, installed.copy(versionCode = installed.versionCode + 1))
        assertNull(ReleaseNotesReminder.pending(context, installed.copy(isUpgrade = true)))
    }

    @Test fun mainActivityDefersWidgetEntryThenShowsTheUpgradeOnce() {
        shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        ReleaseNotesReminder.acknowledge(context, installed.copy(versionCode = installed.versionCode - 1))
        val home = launcher().setClass(context, MainActivity::class.java)
        val widget = Intent(home).putExtra(MainActivity.EXTRA_WIDGET_ROUTE, MainActivity.ROUTE_HOME)
        val controller = Robolectric.buildActivity(MainActivity::class.java, widget).setup()
        try {
            val root = controller.get().window.decorView
            nodes(root)
            assertTrue(ShadowDialog.getLatestDialog()?.isShowing != true)
            controller.newIntent(home)
            nodes(root)
            val dialog = requireNotNull(ShadowDialog.getLatestDialog())
            val popup = nodes(requireNotNull(dialog.window).decorView)
            assertTrue(popup.any { it.matches("本次更新") })
            popup.click("我知道了")
            nodes(root)
            assertTrue(!dialog.isShowing)
            controller.newIntent(home)
            nodes(root)
            assertTrue(ShadowDialog.getLatestDialog()?.isShowing != true)
            assertNull(ReleaseNotesReminder.forLaunch(context, home))
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun compactUpdateOpensHistoryAndScrollsToOldestRelease() {
        var dismissed = false
        render(dark = false, content = { ReleaseNotesContent(false) { dismissed = true } }) { root ->
            val first = nodes(root)
            assertTrue(first.any { it.matches("本次更新") })
            assertTrue(first.any { it.matches(releaseNotes.first().changes.first().text) })
            assertTrue(first.none { it.matches("Pebble " + releaseNotes[1].version) })
            assertTrue(first.first { it.matches("我知道了") }.boundsInRoot.bottom < root.height * 2f / 3)
            first.click("全部版本")
            val history = nodes(root)
            assertTrue(history.any { it.matches("更新说明") })
            assertTrue(history.any { it.matches("Pebble " + releaseNotes[1].version) })
            val scroll = history.firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }
            assertTrue(scroll(releaseNotes.lastIndex))
            val oldest = nodes(root)
            assertTrue(oldest.any { it.matches("Pebble 1.1.0") })
            oldest.click("关闭更新说明")
            assertTrue(dismissed)
        }
    }

    @Test fun darkModeWithLargeTextKeepsBothActionsAccessible() {
        val upgrade = installed.copy(isUpgrade = true)
        render(dark = true, content = {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.6f)) {
                ReleaseNotesContent(false) { ReleaseNotesReminder.acknowledge(context, upgrade) }
            }
        }) { root ->
            val popup = nodes(root)
            val history = popup.first { it.matches("全部版本") }.boundsInRoot
            val close = popup.first { it.matches("我知道了") }.boundsInRoot
            assertTrue(history.right < close.left && close.right <= root.width)
            assertTrue(close.height >= 48 * context.resources.displayMetrics.density)
            assertTrue(close.bottom < root.height * 2f / 3)
            popup.click("我知道了")
            assertNull(ReleaseNotesReminder.pending(context, upgrade))
        }
    }

    @Test fun settingsAlwaysOpensHistoryEvenAfterAcknowledgement() {
        ReleaseNotesReminder.acknowledge(context, installed)
        render(dark = true, content = { SettingsContent(SettingsUiState(), {}, {}) }) { root ->
            val settings = nodes(root)
            assertTrue(settings.any { it.matches("隐私说明") })
            settings.click("更新说明")
            nodes(root)
            val dialog = requireNotNull(ShadowDialog.getLatestDialog())
            val history = nodes(requireNotNull(dialog.window).decorView)
            assertTrue(history.any { it.matches("更新说明") })
            assertTrue(history.any { it.matches("Pebble " + releaseNotes.first().version) })
            history.click("关闭更新说明")
            nodes(root)
            assertTrue(!dialog.isShowing)
        }
    }

    private fun render(dark: Boolean, content: @Composable () -> Unit, verify: (View) -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent { QuietLedgerTheme(darkTheme = dark, content = content) }
            verify(activity.window.decorView)
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun nodes(root: View) = frames.nodes(root)

    private fun SemanticsNode.matches(label: String) =
        config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } ||
            label in config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    private fun List<SemanticsNode>.click(label: String) {
        val item = first { it.matches(label) && it.config.contains(SemanticsActions.OnClick) }
        assertTrue(label, item.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
    }
}
