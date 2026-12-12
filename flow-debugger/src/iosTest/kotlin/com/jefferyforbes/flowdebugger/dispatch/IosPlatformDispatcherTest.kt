@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.IosFlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.UiSelector
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.serialization.json.Json
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSURL
import platform.Foundation.setValue
import platform.UIKit.UIButton
import platform.UIKit.UIView
import platform.posix.usleep

class IosPlatformDispatcherTest {

    @BeforeTest
    fun setUp() {
        IosFlowDebugger.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        IosFlowDebugger.resetForTesting()
    }

    @Test
    fun `dispatchStep validates deeplink schemes posts notifications and reports unhandled errors`() {
        val openedUrls = mutableListOf<String>()
        PlatformDispatcher.urlOpener = { url ->
            openedUrls.add(url)
            true
        }

        PlatformDispatcher.dispatchStep(FlowStep("OpenCheckout", StepType.DEEPLINK, "myapp://checkout/step1"))
        assertEquals(listOf("myapp://checkout/step1"), openedUrls)
        assertNull(FlowDebuggerController.lastError.value)

        for (bad in listOf("file:///etc/passwd", "javascript:alert(1)", "data:text/plain,hi", "vbscript:x", "no-scheme", "   ")) {
            FlowDebuggerController.clearError()
            PlatformDispatcher.dispatchStep(FlowStep("BadUrl", StepType.DEEPLINK, bad))
            assertNotNull(FlowDebuggerController.lastError.value, "Expected error for '$bad'")
        }

        FlowDebuggerController.clearError()
        PlatformDispatcher.urlOpener = { false }
        PlatformDispatcher.dispatchStep(FlowStep("FailOpen", StepType.DEEPLINK, "https://example.com"))
        assertTrue(FlowDebuggerController.lastError.value?.contains("Unable to open") == true)

        FlowDebuggerController.clearError()
        FlowDebuggerController.updateScenarioState(
            scenarioId = "gold_user",
            toggles = mapOf("loyalty" to true),
            extras = mapOf("store" to "001")
        )
        var postedName: String? = null
        var postedInfo: Map<Any?, *>? = null
        PlatformDispatcher.notificationPoster = { name, info ->
            postedName = name
            postedInfo = info
        }
        PlatformDispatcher.dispatchStep(
            FlowStep(
                name = "Scan",
                type = StepType.BROADCAST,
                target = "BarcodeScannedNotification",
                extras = mapOf("ean" to "12345"),
                stateToggles = mapOf("vip" to false)
            )
        )
        assertEquals("BarcodeScannedNotification", postedName)
        assertEquals("001", postedInfo?.get("store"))
        assertEquals("12345", postedInfo?.get("ean"))
        assertEquals(true, postedInfo?.get("toggle_loyalty"))
        assertEquals(false, postedInfo?.get("toggle_vip"))
        assertEquals("gold_user", postedInfo?.get("scenario_id"))

        val routed = mutableListOf<FlowStep>()
        PlatformDispatcher.setStepHandler { routed.add(it) }
        PlatformDispatcher.dispatchStep(FlowStep("GoHome", StepType.ROUTE, "/home"))
        assertEquals(listOf("/home"), routed.map { it.target })

        PlatformDispatcher.setStepHandler(null)
        PlatformDispatcher.dispatchStep(FlowStep("MissingHandler", StepType.ACTIVITY, "DetailVC"))
        assertTrue(FlowDebuggerController.lastError.value?.contains("DetailVC") == true)
    }

    @Test
    fun `auditLayout keepScreenOn and IosFlowDebugger URL commands work end to end`() {
        var idleState = false
        PlatformDispatcher.idleTimerSetter = { idleState = it }

        val noRootResult = PlatformDispatcher.auditLayout()
        assertTrue(noRootResult.contains("\"error\""))

        val root = UIView(frame = CGRectMake(0.0, 0.0, 375.0, 667.0)).apply {
            setValue("IosRoot", forKey = "accessibilityIdentifier")
            addSubview(UIButton(frame = CGRectMake(12.0, 12.0, 32.0, 32.0)).apply {
                setValue("small_ios_btn", forKey = "accessibilityIdentifier")
            })
        }
        val manifest = """
            {
              "version": 1,
              "flows": [
                {
                  "id": "ios_checkout",
                  "name": "iOS Checkout",
                  "steps": [
                    { "name": "Step1", "type": "route", "target": "step1" },
                    { "name": "Step2", "type": "route", "target": "step2" }
                  ]
                }
              ]
            }
        """.trimIndent()

        IosFlowDebugger.init(manifestJson = manifest, rootView = root, minTouchTargetDp = 44)
        assertEquals(44, FlowDebuggerController.minTouchTargetDp.value)

        val auditJson = PlatformDispatcher.auditLayout()
        val parsed = Json.decodeFromString<LayoutAuditReport>(auditJson)
        assertEquals("IosRoot", parsed.activityName)
        assertEquals(44, parsed.targetThresholdDp)
        assertEquals(1, parsed.touchTargetViolationsCount)
        assertEquals(parsed, FlowDebuggerController.lastAuditReport.value)

        assertTrue(IosFlowDebugger.handleIncomingUrl("flowdebugger://toggle"))
        assertTrue(FlowDebuggerController.isOpen.value)
        assertTrue(PlatformDispatcher.isKeepScreenOn)
        assertTrue(idleState)

        assertTrue(IosFlowDebugger.handleIncomingUrl("flowdebugger://delay?seconds=7"))
        assertEquals(7, FlowDebuggerController.delaySeconds.value)

        assertTrue(IosFlowDebugger.handleIncomingUrl("flowdebugger://overlay?bounds=true&touch=true"))
        assertTrue(FlowDebuggerController.isLayoutBoundsEnabled.value)
        assertTrue(FlowDebuggerController.isTouchTargetOverlayEnabled.value)

        assertTrue(IosFlowDebugger.handleIncomingUrl("flowdebugger://audit?min_touch=24"))
        assertEquals(0, FlowDebuggerController.lastAuditReport.value?.touchTargetViolationsCount)

        assertTrue(IosFlowDebugger.handleIncomingUrl("flowdebugger://preset?id=ios_checkout&play=true"))
        assertEquals(PlaybackState.PLAYING, FlowDebuggerController.playbackState.value)

        assertTrue(IosFlowDebugger.handleIncomingUrl("flowdebugger://pause"))
        assertEquals(PlaybackState.PAUSED, FlowDebuggerController.playbackState.value)

        assertTrue(IosFlowDebugger.handleIncomingUrl("flowdebugger://next"))
        assertEquals(1, FlowDebuggerController.currentStepIndex.value)

        assertTrue(IosFlowDebugger.handleIncomingUrl("flowdebugger://prev"))
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)

        assertTrue(IosFlowDebugger.handleIncomingUrl("flowdebugger://stop"))
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)

        assertFalse(IosFlowDebugger.handleIncomingUrl("https://example.com/not-debugger"))
        assertFalse(IosFlowDebugger.handleIncomingUrl("flowdebugger://unknown-cmd"))
    }

    @Test
    fun `openNsUrlOnMainQueue marshals off-main calls and DISMISS_KEYBOARD and WAIT_FOR behave truthfully`() {
        val nsUrl = NSURL.URLWithString("myapp://checkout/pay")!!
        var dispatchedToMainQueue = 0
        var receivedCompletionHandler = false
        var openedUrls = mutableListOf<String>()

        PlatformDispatcher.mainQueueAsyncDispatcher = { block ->
            dispatchedToMainQueue++
            block()
        }
        PlatformDispatcher.nativeUrlOpener = { url, completion ->
            openedUrls += url.absoluteString.orEmpty()
            receivedCompletionHandler = completion != null
            completion?.invoke(true)
        }

        assertTrue(PlatformDispatcher.openNsUrlOnMainQueue(nsUrl, isMainThread = false))
        assertEquals(1, dispatchedToMainQueue)
        assertTrue(receivedCompletionHandler)
        assertEquals(listOf("myapp://checkout/pay"), openedUrls)

        PlatformDispatcher.nativeUrlOpener = { _, completion -> completion?.invoke(false) }
        assertFalse(PlatformDispatcher.openNsUrlOnMainQueue(nsUrl, isMainThread = false))
        assertEquals(2, dispatchedToMainQueue)

        receivedCompletionHandler = true
        PlatformDispatcher.nativeUrlOpener = { _, completion -> receivedCompletionHandler = completion != null }
        assertTrue(PlatformDispatcher.openNsUrlOnMainQueue(nsUrl, isMainThread = true))
        assertEquals(2, dispatchedToMainQueue)
        assertFalse(receivedCompletionHandler)

        val noRootDismiss = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(name = "DismissNoRoot", type = StepType.DISMISS_KEYBOARD)
        )
        assertTrue(noRootDismiss is PlatformDispatchOutcome.Unsupported)

        PlatformDispatcher.setRootView(UIView(frame = CGRectMake(0.0, 0.0, 375.0, 667.0)))
        val withRootDismiss = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(name = "DismissWithRoot", type = StepType.DISMISS_KEYBOARD)
        )
        assertEquals(PlatformDispatchOutcome.Dispatched, withRootDismiss)

        var sleeps = 0
        PlatformDispatcher.waitSleepFn = {
            sleeps++
            usleep(15_000u)
        }
        val waitTimeout = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(
                name = "WaitMissing",
                type = StepType.WAIT_FOR,
                selector = UiSelector(testTag = "never_mounted"),
                timeoutMs = 60L
            )
        )
        assertTrue(waitTimeout is PlatformDispatchOutcome.Failed)
        assertTrue(sleeps >= 1, "Expected WAIT_FOR to poll at least once before timeout")

        // openNsUrlOnMainQueue returns false (not true) when main-queue completion times out
        PlatformDispatcher.openUrlTimeoutNs = 20_000_000L
        PlatformDispatcher.mainQueueAsyncDispatcher = { /* drop block to simulate wedged main queue */ }
        assertFalse(
            PlatformDispatcher.openNsUrlOnMainQueue(nsUrl, isMainThread = false),
            "Timed out main-queue openURL must return false"
        )

        // Bounded runOnMainSyncIfAppBundle fails cleanly on hung main queue instead of wedging forever
        PlatformDispatcher.uiSyncTimeoutMs = 25L
        PlatformDispatcher.forceMainQueueSyncForTesting = true
        val auditTimeout = PlatformDispatcher.auditLayoutOutcome(44)
        assertTrue(auditTimeout is PlatformAuditOutcome.Error, "Expected Error on iOS main-queue timeout, got: $auditTimeout")
        assertTrue((auditTimeout as PlatformAuditOutcome.Error).reason.contains("Timed out waiting for iOS main queue"))

        val dismissTimeout = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(name = "DismissHung", type = StepType.DISMISS_KEYBOARD)
        )
        assertTrue(dismissTimeout is PlatformDispatchOutcome.Failed, "Expected Failed on DISMISS_KEYBOARD timeout")
        PlatformDispatcher.resetForTesting()
    }
}
