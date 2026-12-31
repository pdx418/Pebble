package com.quietledger.app.feature.capture.accessibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 微信和支付宝账单同步配置回归。
 */
class PaymentAccessibilityConfigTest {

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

    @Test fun walletSyncHasNoScreenCapturePermissionOrImageEngine() {
        assertFalse(withoutComments.contains("canTakeScreenshot"))
        val path = "com/quietledger/app/feature/capture/accessibility"
        listOf("com/google/android/accessibility/selecttospeak/SelectToSpeakService.kt",
            "$path/WalletSyncCoordinator.kt", "$path/AlipayDetailReader.kt",
            "$path/WeChatDetailReader.kt", "$path/AccessibilityNodes.kt").forEach {
            val code = mainSource(it)
            assertFalse(it, code.contains("takeScreenshot") || code.contains("engine.ocr") || code.contains("MediaProjection"))
            assertFalse(it, code.contains("PackageWhitelist.CMB") || code.contains("CmbAccessibilityPatrol"))
            if (it.endsWith("AlipayDetailReader.kt") || it.endsWith("WalletSyncCoordinator.kt")) {
                assertFalse(it, code.contains("WeChatDetailReader") || code.contains("wechatRowNode"))
            }
        }
    }

    @Test fun onlyAnActiveWechatPatrolCanOpenPendingRows() {
        val service = mainSource("com/google/android/accessibility/selecttospeak/SelectToSpeakService.kt")
        val prepare = service.substringAfter("fun preparePatrol(").substringBefore("private val timeoutRunnable")
        assertTrue(prepare.contains("if (expectedForegroundPackage == PackageWhitelist.WECHAT) WeChatDetailReader() else null"))
        val handler = service.substringAfter("fun handleWeChatTexts(").substringBefore("fun handleAlipayTexts(")
        val check = handler.substringAfter("if (isBillPage && activeBillSync) {")
        assertTrue(check.contains("details.check("))
        assertTrue(check.contains("details === wechatDetails && isActiveBillSyncFor(PackageWhitelist.WECHAT)"))
        val reader = mainSource("com/quietledger/app/feature/capture/accessibility/WeChatDetailReader.kt")
        assertTrue(reader.contains("WeChatCmbMatcher.pendingRows("))
        assertTrue(reader.contains("WeChatCmbMatcher.canInspect("))
        assertTrue(reader.contains("attempted.size >= LIMIT"))
        assertFalse(reader.contains("dispatchGesture") || reader.contains("startActivity") || reader.contains("windows."))
        assertFalse(reader.contains("PackageWhitelist.ALIPAY") || reader.contains("getLaunchIntentForPackage"))
    }

    @Test fun testPackageNamesNarrowedToTwoCaptureApps() {
        assertTrue("必须包含微信", withoutComments.contains("com.tencent.mm"))
        assertTrue("必须包含支付宝", withoutComments.contains("com.eg.android.AlipayGphone"))
        assertFalse("已移除云闪付包名", withoutComments.contains("com.unionpay"))
        assertFalse("银行只接收通知", withoutComments.contains("cmb.pb"))
        assertTrue("使用 packageNames 属性", withoutComments.contains("android:packageNames="))
        assertFalse("不应包含智慧东大", withoutComments.contains("com.sunyt.testdemo"))
    }


    /** 读主源码（兼容从项目根或 app 模块目录运行单测）。 */
    private fun mainSource(relative: String): String =
        listOf("src/main/java/$relative", "app/src/main/java/$relative")
            .map { java.io.File(it) }.firstOrNull { it.exists() }
            ?.readText(Charsets.UTF_8)
            ?: error("找不到 $relative")

    private val clickApis = listOf("dispatchGesture", "performAction", "RpaGesture")

    @Test fun testGesturesNeverRunInTheBillHandlerOrWriter() {
        assertTrue("微信和支付宝列表导航需要手势", withoutComments.contains("android:canPerformGestures=\"true\""))
        val handlers = mainSource("com/quietledger/app/feature/capture/accessibility/PaymentAccessibilityHandlers.kt")
        val start = handlers.indexOf("class AlipayAccessibilityHandler")
        val end = handlers.length
        assertTrue("无法定界支付宝处理器", start >= 0 && end > start)
        val readOnlyPart = handlers.substring(start, end)
        clickApis.forEach { api ->
            assertFalse("支付宝处理器不得调用 $api（主动点击触发风控）", readOnlyPart.contains(api))
        }
        val src = mainSource("com/quietledger/app/feature/capture/accessibility/AlipayBillWriter.kt")
        clickApis.forEach { api -> assertFalse("AlipayBillWriter.kt 不得调用 $api", src.contains(api)) }
    }

    @Test fun testIncludeNotImportantViewsStillRequired() {
        assertTrue(
            "微信和支付宝需要 flagIncludeNotImportantViews",
            config.contains("flagIncludeNotImportantViews"),
        )
    }

    @Test fun testSubscribesWindowContentAndScrollEvents() {
        assertTrue(config.contains("typeWindowContentChanged"))
        assertTrue(config.contains("typeWindowStateChanged"))
        assertTrue(config.contains("typeViewScrolled"))
    }
}
