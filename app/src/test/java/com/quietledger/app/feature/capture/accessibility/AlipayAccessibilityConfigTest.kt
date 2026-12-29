package com.quietledger.app.feature.capture.accessibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 支付宝只读采集配置回归（已并入服务 A：`accessibility_wechat_bill_config.xml`）。
 */
class AlipayAccessibilityConfigTest {

    private val config: String by lazy {
        val candidates = listOf(
            "src/main/res/xml/accessibility_wechat_bill_config.xml",
            "app/src/main/res/xml/accessibility_wechat_bill_config.xml",
        )
        candidates.map { java.io.File(it) }.firstOrNull { it.exists() }
            ?.readText(Charsets.UTF_8)
            ?: error("找不到 accessibility_wechat_bill_config.xml")
    }

    private val withoutComments: String
        get() = config.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")

    @Test fun testPackageNamesIncludesAlipay() {
        assertTrue("必须包含支付宝包名", withoutComments.contains("com.eg.android.AlipayGphone"))
        assertTrue("使用 packageNames 属性", withoutComments.contains("android:packageNames="))
        assertFalse("不得包含智慧东大包名", withoutComments.contains("com.sunyt.testdemo"))
    }

    /** 手势限于主动同步流程，解析和入账层不操作页面。 */
    @Test fun testAlipayHandlerNeverClicks() {
        val handlers = listOf(
            "src/main/java/com/quietledger/app/feature/capture/accessibility/PaymentAccessibilityHandlers.kt",
            "app/src/main/java/com/quietledger/app/feature/capture/accessibility/PaymentAccessibilityHandlers.kt",
        ).map { java.io.File(it) }.first { it.exists() }.readText(Charsets.UTF_8)
        val alipay = handlers.substring(
            handlers.indexOf("class AlipayAccessibilityHandler"),
            handlers.length,
        )
        listOf("dispatchGesture", "performAction", "RpaGesture").forEach { api ->
            assertFalse("支付宝只读采集不得调用 $api", alipay.contains(api))
        }
    }

    @Test fun testIncludeNotImportantViewsRequired() {
        assertTrue(config.contains("flagIncludeNotImportantViews"))
    }

    @Test fun testSubscribesWindowContentAndScrollEvents() {
        assertTrue(config.contains("typeWindowContentChanged"))
        assertTrue(config.contains("typeWindowStateChanged"))
        assertTrue(config.contains("typeViewScrolled"))
    }
}
