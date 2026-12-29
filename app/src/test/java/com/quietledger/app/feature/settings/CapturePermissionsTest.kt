package com.quietledger.app.feature.settings

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 采集权限探测的回归。
 *
 * 重点钉两件事：
 * 1. **无障碍总开关关闭时，单个服务即使开着也不算生效**——这是「看起来开了其实没开」的根源，
 *    也是本轮新增 [CapturePermissions.State.BLOCKED_BY_MASTER] 的理由。
 * 2. 组件名比对必须**精确**：`contains` 会把相似包名误判成已启用。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CapturePermissionsTest {

    // 属性名不能叫 `context`：Robolectric 的测试基类链上有同名字段，会让 @Before 里的赋值被吞掉，
    // 表现是 UninitializedPropertyAccessException（这个坑浪费了一轮排查）。
    private lateinit var appContext: Context

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        // 每个用例从干净状态开始：都不开。
        Settings.Secure.putInt(appContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        Settings.Secure.putString(appContext.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
        Settings.Secure.putString(appContext.contentResolver, "enabled_notification_listeners", "")
    }

    private fun enableA11y(component: String) {
        Settings.Secure.putInt(appContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        Settings.Secure.putString(
            appContext.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "其他包/其他服务:$component",
        )
    }

    // 不能写成 `private val paymentComponent() = "${appContext.packageName}/..."`：属性初始化器在**构造函数**里求值，
    // 那时 @Before 还没执行，会抛 UninitializedPropertyAccessException。必须延迟到方法里算。
    private fun paymentComponent(): String =
        "${appContext.packageName}/${com.google.android.accessibility.selecttospeak.SelectToSpeakService::class.java.name}"

    private fun listenerComponent(): String =
        "${appContext.packageName}/${com.quietledger.app.feature.capture.LedgerNotificationListener::class.java.name}"

    @Test
    fun testNothingEnabledByDefault() {
        val snap = CapturePermissions.snapshot(appContext)
        assertFalse(snap.masterEnabled)
        assertEquals(0, snap.effectiveCount)
        assertFalse(snap.allEffective)
        snap.entries.forEach { assertEquals(CapturePermissions.State.DISABLED, it.state) }
    }

    /** 核心回归位：服务开着但总开关关着 → `BLOCKED_BY_MASTER`，不算生效。 */
    @Test
    fun testServiceOnButMasterOffIsBlocked() {
        Settings.Secure.putString(
            appContext.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, paymentComponent(),
        )
        // 总开关仍为 0。
        assertEquals(CapturePermissions.State.BLOCKED_BY_MASTER,
            CapturePermissions.stateOf(appContext, CapturePermissions.Item.PAYMENT, masterEnabled = false))
        val snap = CapturePermissions.snapshot(appContext)
        val entry = snap.entries.first { it.item == CapturePermissions.Item.PAYMENT }
        assertEquals(CapturePermissions.State.BLOCKED_BY_MASTER, entry.state)
        assertFalse("总开关关着时不能算生效", entry.isEffective)
        assertEquals(0, snap.effectiveCount)
    }

    @Test
    fun testServiceOnAndMasterOnIsEnabled() {
        enableA11y(paymentComponent())
        assertEquals(
            CapturePermissions.State.ENABLED,
            CapturePermissions.stateOf(appContext, CapturePermissions.Item.PAYMENT, connected = { true }),
        )
        assertTrue(
            CapturePermissions.snapshot(appContext, connected = { true })
                .entries.first { it.item == CapturePermissions.Item.PAYMENT }.isEffective,
        )
    }

    /** 验收 1：设置列表中存在且总开关已开，但进程内未连上 → `ENABLED_BUT_NOT_RUNNING` 且不计入生效。 */
    @Test
    fun testServiceEnabledButNotConnectedReturnsNotRunning() {
        enableA11y(paymentComponent())
        assertEquals(
            CapturePermissions.State.ENABLED_BUT_NOT_RUNNING,
            CapturePermissions.stateOf(appContext, CapturePermissions.Item.PAYMENT, connected = { false }),
        )
        val snap = CapturePermissions.snapshot(appContext, connected = { false })
        val entry = snap.entries.first { it.item == CapturePermissions.Item.PAYMENT }
        assertEquals(CapturePermissions.State.ENABLED_BUT_NOT_RUNNING, entry.state)
        assertFalse("授权在但未连上时不得算生效", entry.isEffective)
        assertEquals(0, snap.effectiveCount)
        assertFalse(snap.allEffective)
    }

    /** 验收 2（反向）：设置列表中存在且注入已连接 → 返回 `ENABLED`（防止修过头）。 */
    @Test
    fun testServiceEnabledAndConnectedReturnsEnabled() {
        enableA11y(paymentComponent())
        Settings.Secure.putString(appContext.contentResolver, "enabled_notification_listeners", listenerComponent())
        val snap = CapturePermissions.snapshot(appContext, connected = { it == CapturePermissions.Item.PAYMENT })
        assertEquals(CapturePermissions.State.ENABLED, snap.entries.first { it.item == CapturePermissions.Item.PAYMENT }.state)
        assertEquals(2, snap.effectiveCount)
    }

    /** 验收 3：设置列表被撤销时返回 `DISABLED`，与 `ENABLED_BUT_NOT_RUNNING` 明确区分。 */
    @Test
    fun testRevokedServiceReturnsDisabledDistinctFromNotRunning() {
        Settings.Secure.putInt(appContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        assertEquals(
            CapturePermissions.State.DISABLED,
            CapturePermissions.stateOf(appContext, CapturePermissions.Item.PAYMENT, connected = { true }),
        )
    }

    @Test
    fun testColdStartGraceWindowUsesCaptureHealthGrace() {
        val start = 10_000L
        assertTrue(CapturePermissions.isWithinColdStartGrace(start, start))
        assertTrue(
            CapturePermissions.isWithinColdStartGrace(
                start + com.quietledger.app.feature.capture.CaptureHealthRules.GRACE_MS - 1L,
                start,
            ),
        )
        assertFalse(
            CapturePermissions.isWithinColdStartGrace(
                start + com.quietledger.app.feature.capture.CaptureHealthRules.GRACE_MS,
                start,
            ),
        )
        assertEquals(
            0L,
            CapturePermissions.coldStartRemainingMs(
                start + com.quietledger.app.feature.capture.CaptureHealthRules.GRACE_MS + 500L,
                start,
            ),
        )
    }

    @Test
    fun testHomeWarningBannerRespectsGraceAndGuidesReToggle() {
        Settings.Secure.putInt(appContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        Settings.Secure.putString(appContext.contentResolver, "enabled_notification_listeners", listenerComponent())
        enableA11y(paymentComponent())

        val disconnectedSnap = CapturePermissions.snapshot(appContext, connected = { false })
        assertEquals(null, CapturePermissions.warningText(appContext, withinGrace = true, snap = disconnectedSnap))
        val afterGrace = CapturePermissions.warningText(appContext, withinGrace = false, snap = disconnectedSnap)!!
        assertTrue(afterGrace.contains("关一次再重开"))
        assertFalse(afterGrace.contains("崩溃"))
    }

    /** 通知使用权不受无障碍总开关影响：这是两套独立机制。 */
    @Test
    fun testNotificationIsIndependentOfMasterSwitch() {
        Settings.Secure.putString(appContext.contentResolver, "enabled_notification_listeners", listenerComponent())
        Settings.Secure.putInt(appContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        assertEquals(CapturePermissions.State.ENABLED,
            CapturePermissions.stateOf(appContext, CapturePermissions.Item.NOTIFICATION))
        val snapshot = CapturePermissions.snapshot(appContext)
        assertEquals(null, CapturePermissions.warningText(appContext, withinGrace = false, snap = snapshot))
        val labels = snapshot.entries.associate { it.item to it.subtitle }
        assertTrue("银行" in labels.getValue(CapturePermissions.Item.NOTIFICATION))
        assertEquals("微信 / 支付宝", labels[CapturePermissions.Item.PAYMENT])
    }

    @Test
    fun notificationOnlyDoesNotAskForAccessibilityButAnInterruptedSyncServiceStillWarns() {
        Settings.Secure.putString(appContext.contentResolver, "enabled_notification_listeners", listenerComponent())
        Settings.Secure.putInt(appContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        assertEquals(null, CapturePermissions.warningText(appContext, withinGrace = false))
        enableA11y(paymentComponent())
        Settings.Secure.putInt(appContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        val blocked = CapturePermissions.snapshot(appContext)
        assertTrue(CapturePermissions.warningText(appContext, withinGrace = false, snap = blocked)!!.contains("账单读取"))
        assertTrue(blocked.entries.single { it.item == CapturePermissions.Item.NOTIFICATION }.isEffective)
    }

    /** 相似包名不能被当成已启用——`contains` 就会在这里出错。 */
    @Test
    fun testSimilarPackageNameIsNotMistakenAsEnabled() {
        Settings.Secure.putInt(appContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        Settings.Secure.putString(
            appContext.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "com.quietledger.app.fake/${com.google.android.accessibility.selecttospeak.SelectToSpeakService::class.java.name}",
        )
        assertFalse(
            "相似包名不能判成已启用",
            CapturePermissions.isServiceEnabled(appContext, com.google.android.accessibility.selecttospeak.SelectToSpeakService::class.java,
            ),
        )
    }

    /** 系统把列表存成多段冒号分隔时也要能逐项命中。 */
    @Test
    fun testParsesMultiSegmentList() {
        enableA11y(paymentComponent())
        assertTrue(CapturePermissions.isServiceEnabled(appContext, com.google.android.accessibility.selecttospeak.SelectToSpeakService::class.java,
        ))
    }

    /** 两项跳不同的系统页：跳错页等于没给入口。 */
    @Test
    fun testSettingsActionPerItem() {
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
            CapturePermissions.settingsAction(CapturePermissions.Item.NOTIFICATION))
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS,
            CapturePermissions.settingsAction(CapturePermissions.Item.PAYMENT))
    }

    /** 两项齐备且顺序固定（通知使用权在前，账单读取在后）。 */
    @Test
    fun testSnapshotHasTwoEntriesInOrder() {
        val items = CapturePermissions.snapshot(appContext).entries.map { it.item }
        assertEquals(
            listOf(
                CapturePermissions.Item.NOTIFICATION,
                CapturePermissions.Item.PAYMENT,
            ),
            items,
        )
    }

    /** 全部开启时 `allEffective` 才为真。 */
    @Test
    fun testAllEffectiveRequiresAllTwo() {
        Settings.Secure.putInt(appContext.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        Settings.Secure.putString(appContext.contentResolver, "enabled_notification_listeners", listenerComponent())
        enableA11y(paymentComponent())
        val snap = CapturePermissions.snapshot(appContext, connected = { true })
        assertEquals(2, snap.effectiveCount)
        assertTrue(snap.allEffective)
    }
}
