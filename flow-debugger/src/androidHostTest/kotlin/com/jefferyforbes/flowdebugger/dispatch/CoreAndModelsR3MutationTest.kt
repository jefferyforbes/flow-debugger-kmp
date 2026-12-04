package com.jefferyforbes.flowdebugger.dispatch

import android.app.Activity
import android.content.Intent
import android.content.res.Resources
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.view.Window
import com.jefferyforbes.flowdebugger.inspector.LayoutAuditor
import com.jefferyforbes.flowdebugger.model.ActAndSettleResult
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformCapabilities
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.SemanticScreenSnapshot
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.UiSelector
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Test

class CoreAndModelsR3MutationTest {

    @After
    fun tearDown() {
        PlatformDispatcher.setControllerBridge(null)
        PlatformDispatcher.clearActivityForTesting()
        LayoutAuditor.activeRootViewsProvider = null
        LayoutAuditor.clearCacheForTesting()
    }

    @Test
    fun `AndroidPlatformDispatcher covers bridge sink, nested audit scope, reserved extras, and error outcomes`() {
        val reportedReports = mutableListOf<LayoutAuditReport>()
        val reportedErrors = mutableListOf<String>()
        val bridge = object : PlatformDispatchBridge {
            override fun isEngaged(): Boolean = true
            override fun activeScenario(): String = "scen_bridge"
            override fun stateToggles(): Map<String, Boolean> = mapOf("dark" to true)
            override fun stateExtras(): Map<String, String> = mapOf("route" to "ignored", "scenario_id" to "ignored", "toggle_x" to "ignored", "user" to "alice")
            override fun hasStepDispatchedListener(): Boolean = false
            override fun updateLastAuditReport(report: LayoutAuditReport) { reportedReports += report }
            override fun reportError(message: String) { reportedErrors += message }
        }
        PlatformDispatcher.setControllerBridge(bridge)

        val dm = DisplayMetrics().apply {
            density = 1.0f
            widthPixels = 400
            heightPixels = 800
        }
        val res = mockk<Resources>(relaxed = true).apply { every { displayMetrics } returns dm }
        val decor = mockk<ViewGroup>(relaxed = true).apply {
            every { id } returns View.NO_ID
            every { isShown } returns true
            every { width } returns 400
            every { height } returns 800
            every { childCount } returns 0
        }
        val win = mockk<Window>(relaxed = true).apply { every { decorView } returns decor }
        val activity = mockk<Activity>(relaxed = true).apply {
            every { classLoader } returns javaClass.classLoader
            every { resources } returns res
            every { window } returns win
            every { isFinishing } returns false
            every { isDestroyed } returns false
        }
        LayoutAuditor.activeRootViewsProvider = { listOf(decor) }
        PlatformDispatcher.attachActivity(activity)

        // Nested withControllerAuditScope suppresses publishing inside both outer and inner, then restores on exit
        PlatformDispatcher.withControllerAuditScope {
            PlatformDispatcher.withControllerAuditScope {
                val inner = PlatformDispatcher.auditLayoutOutcome(48)
                assertThat(inner).isInstanceOf(PlatformAuditOutcome.Supported::class.java)
            }
            val outerAfterInner = PlatformDispatcher.auditLayoutOutcome(48)
            assertThat(outerAfterInner).isInstanceOf(PlatformAuditOutcome.Supported::class.java)
        }
        assertThat(reportedReports).isEmpty()
        assertThat(PlatformDispatcher.auditLayoutOutcome(48)).isInstanceOf(PlatformAuditOutcome.Supported::class.java)
        assertThat(reportedReports).hasSize(1)

        // Clearing bridge clears reportSink
        PlatformDispatcher.setControllerBridge(null)
        PlatformDispatcher.auditLayoutOutcome(48)
        assertThat(reportedReports).hasSize(1)

        // Finishing / destroyed activity produces Error outcome
        every { activity.isFinishing } returns true
        val finOutcome = PlatformDispatcher.auditLayoutOutcome(48)
        assertThat(finOutcome).isInstanceOf(PlatformAuditOutcome.Error::class.java)
        assertThat((finOutcome as PlatformAuditOutcome.Error).reason).isEqualTo("No active activity")
        assertThat(PlatformDispatcher.auditLayout()).contains("No active activity")

        // Activity / Deeplink / Broadcast failure paths + putStepExtras filtering
        PlatformDispatcher.setControllerBridge(bridge)
        val builtIntents = mutableListOf<Intent>()
        PlatformDispatcher.activityIntentFactory = { _, _ ->
            val compName = mockk<android.content.ComponentName>(relaxed = true).apply {
                every { packageName } returns "com.example.pkg"
            }
            mockk<Intent>(relaxed = true).also { intent ->
                every { intent.resolveActivity(any()) } returns compName
                builtIntents += intent
            }
        }
        every { activity.isFinishing } returns false
        every { activity.packageName } returns "com.example.pkg"
        every { activity.packageManager } returns null
        val failActivityPkg = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(
                name = "go",
                type = StepType.ACTIVITY,
                target = "android.app.Activity",
                extras = mapOf("k1" to "v1"),
                stateToggles = mapOf("t1" to true)
            )
        )
        assertThat(failActivityPkg).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)
        assertThat((failActivityPkg as PlatformDispatchOutcome.Failed).reason).contains("resolved to package")
        assertThat(reportedErrors.last()).contains("resolved to package")

        // Activity resolved to same package, verify putStepExtras and startActivity failure message
        val pm = mockk<android.content.pm.PackageManager>(relaxed = true)
        val actInfo = android.content.pm.ActivityInfo().apply { packageName = "com.example.pkg" }
        val resolveInfo = android.content.pm.ResolveInfo().apply { activityInfo = actInfo }
        every { pm.resolveActivity(any(), any<Int>()) } returns resolveInfo
        every { activity.packageManager } returns pm
        every { activity.startActivity(any()) } throws IllegalStateException("boom-act")
        val failAct = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(
                name = "go2",
                type = StepType.ACTIVITY,
                target = "android.app.Activity",
                extras = mapOf("k1" to "v1", "route" to "skip", "scenario_id" to "skip", "toggle_y" to "skip"),
                stateToggles = mapOf("t1" to true)
            )
        )
        assertThat((failAct as PlatformDispatchOutcome.Failed).reason).contains("boom-act")
        verify { builtIntents.last().putExtra("k1", "v1") }
        verify { builtIntents.last().putExtra("user", "alice") }
        verify { builtIntents.last().putExtra("toggle_t1", true) }
        verify { builtIntents.last().putExtra("toggle_dark", true) }
        verify { builtIntents.last().putExtra("scenario_id", "scen_bridge") }
        verify(exactly = 0) { builtIntents.last().putExtra("route", any<String>()) }

        val failDeep = PlatformDispatcher.dispatchStepOutcome(FlowStep(name = "dl", type = StepType.DEEPLINK, target = "file:///etc/passwd"))
        assertThat((failDeep as PlatformDispatchOutcome.Failed).reason).contains("Blocked unsafe deeplink scheme")

        every { activity.sendBroadcast(any()) } throws IllegalStateException("boom-bcast")
        val failBcast = PlatformDispatcher.dispatchStepOutcome(FlowStep(name = "st", type = StepType.BROADCAST, target = "com.example.ACT"))
        assertThat((failBcast as PlatformDispatchOutcome.Failed).reason).contains("boom-bcast")
    }

    @Test
    fun `model classes expose exact non-default properties and getters`() {
        val caps = PlatformCapabilities(
            platformName = "android",
            supportsLayoutAudit = true,
            supportsActionSteps = true,
            supportsTouchTargetOverlay = true,
            supportsLayoutBoundsOverlay = true,
            supportsCaptureSuppression = true,
            supportsKeepScreenOn = true,
            defaultMinTouchTargetDp = 48,
            note = "ok"
        )
        assertThat(caps.supportsLayoutAudit).isTrue()
        assertThat(caps.supportsActionSteps).isTrue()
        assertThat(caps.supportsTouchTargetOverlay).isTrue()

        val bounds = ComponentBounds(1, 2, 31, 42, 30, 40)
        val violation = TouchTargetViolation(
            id = "v1",
            className = "Button",
            widthDp = 30,
            heightDp = 40,
            passes48dp = false,
            targetThresholdDp = 48,
            boundsDp = bounds,
            isEditable = true,
            actions = listOf("OnClick"),
            nodePath = "Root > v1",
            text = "Buy"
        )
        assertThat(violation.actions).containsExactly("OnClick")
        assertThat(violation.boundsDp).isEqualTo(bounds)
        assertThat(violation.nodePath).isEqualTo("Root > v1")
        assertThat(violation.text).isEqualTo("Buy")
        assertThat(violation.isEditable).isTrue()

        val selector = UiSelector(testTag = "tag", className = "TextField", index = 3)
        assertThat(selector.className).isEqualTo("TextField")
        assertThat(selector.index).isEqualTo(3)

        val elem = SemanticScreenSnapshot.ActionableElement(
            id = "e1",
            className = "Button",
            selector = selector,
            boundsDp = bounds,
            text = "Ok",
            actions = listOf("OnClick")
        )
        assertThat(elem.boundsDp).isEqualTo(bounds)
        assertThat(elem.className).isEqualTo("Button")
        assertThat(elem.text).isEqualTo("Ok")

        val step = FlowStep(name = "in", type = StepType.INPUT, selector = selector, requireExactUnicode = true)
        assertThat(step.requireExactUnicode).isTrue()

        val defect = LayoutDefect(
            type = LayoutDefectType.OVERLAP,
            severity = LayoutDefect.Severity.ERROR,
            elementId = "a",
            boundsDp = bounds,
            message = "msg",
            suggestedRemediation = "fix-it"
        )
        assertThat(defect.suggestedRemediation).isEqualTo("fix-it")

        val snap = SemanticScreenSnapshot(
            screenFingerprint = "fp1",
            activityName = "Main",
            density = 2.0f,
            screenWidthDp = 400,
            screenHeightDp = 800,
            targetThresholdDp = 48,
            touchTargetViolationsCount = 0,
            layoutIssuesCount = 0,
            totalInteractiveElements = 1,
            elements = listOf(elem)
        )
        val actRes = ActAndSettleResult(
            dispatched = true,
            stepName = "tap",
            settled = true,
            screenChanged = true,
            previousFingerprint = "fp0",
            currentFingerprint = "fp1",
            screen = snap
        )
        assertThat(actRes.screenChanged).isTrue()

        val auditReport = LayoutAuditReport(
            activityName = "Main",
            density = 2.5f,
            screenWidthDp = 400,
            screenHeightDp = 800,
            touchTargetViolationsCount = 0,
            totalInteractiveElements = 1,
            totalViewsInspected = 1
        )
        assertThat(auditReport.density).isEqualTo(2.5f)
    }
}
