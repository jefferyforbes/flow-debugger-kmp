package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.SemanticScreenSnapshot
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.UiSelector
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEvent
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SemanticOracleDetectorTest {

    @Test
    fun `placeholder oracle catches leaked tokens while ignoring normal English words`() {
        assertNotNull(SemanticOracleDetector.findLeakedPlaceholder("Total: null"))
        assertNotNull(SemanticOracleDetector.findLeakedPlaceholder("Price: NaN USD"))
        assertNotNull(SemanticOracleDetector.findLeakedPlaceholder("Hello %1\$s"))
        assertNotNull(SemanticOracleDetector.findLeakedPlaceholder("Item {0} ready"))
        assertNotNull(SemanticOracleDetector.findLeakedPlaceholder("IllegalStateException: boom"))

        assertNull(SemanticOracleDetector.findLeakedPlaceholder("Nullable setting enabled"))
        assertNull(SemanticOracleDetector.findLeakedPlaceholder("Banana smoothie £3.50"))
        assertNull(SemanticOracleDetector.findLeakedPlaceholder("100% organic cotton"))
        assertNull(SemanticOracleDetector.findLeakedPlaceholder("   "))
    }

    @Test
    fun `LayoutDefectDetector surfaces leaked placeholder defects automatically`() {
        val node = LayoutDefectDetector.AuditedNodeRecord(
            id = "price_label",
            className = "TextView",
            boundsDp = ComponentBounds(10, 10, 110, 40, 100, 30),
            parentKey = 0,
            windowId = 1,
            windowLayer = WindowLayerInfo.WindowLayer.PRIMARY,
            entryOrder = 1,
            exitOrder = 2,
            isInteractive = false,
            isEditable = false,
            isClipped = false,
            isLeafOrInteractive = true,
            insideScrollable = false,
            text = "Total: £NaN",
            contentDesc = null,
            nodePath = "root/price_label"
        )
        val defects = LayoutDefectDetector.detect(listOf(node), 400, 800, emptySet())
        val leaked = defects.single { it.type == LayoutDefectType.LEAKED_PLACEHOLDER }
        assertEquals(LayoutDefect.Severity.ERROR, leaked.severity)
        assertEquals("price_label", leaked.elementId)
    }

    @Test
    fun `dead tap and stuck loading oracles correlate UI diffs with telemetry events`() {
        val dead = SemanticOracleDetector.detectDeadTap(
            stepType = StepType.TAP,
            targetId = "submit_btn",
            beforeFingerprint = "fp-same",
            afterFingerprint = "fp-same",
            events = emptyList()
        )
        assertNotNull(dead)
        assertEquals(LayoutDefectType.DEAD_TAP, dead.type)

        val notDeadDueToHttp = SemanticOracleDetector.detectDeadTap(
            stepType = StepType.TAP,
            targetId = "submit_btn",
            beforeFingerprint = "fp-same",
            afterFingerprint = "fp-same",
            events = listOf(TelemetryEvent(1L, 10L, TelemetryEventKind.Http, "POST /pay", statusCode = 200))
        )
        assertNull(notDeadDueToHttp)

        val snapWithSpinner = SemanticScreenSnapshot(
            screenFingerprint = "fp-load",
            activityName = "PayActivity",
            density = 2.0f,
            screenWidthDp = 400,
            screenHeightDp = 800,
            targetThresholdDp = 48,
            touchTargetViolationsCount = 0,
            layoutIssuesCount = 0,
            totalInteractiveElements = 1,
            elements = listOf(
                SemanticScreenSnapshot.ActionableElement(
                    id = "checkout_spinner",
                    className = "CircularProgressIndicator",
                    selector = UiSelector(testTag = "checkout_spinner")
                )
            )
        )
        val stuck = SemanticOracleDetector.detectStuckLoading(settled = false, snapshot = snapWithSpinner)
        assertNotNull(stuck)
        assertEquals(LayoutDefectType.STUCK_LOADING_INDICATOR, stuck.type)
        assertNull(SemanticOracleDetector.detectStuckLoading(settled = true, snapshot = snapWithSpinner))
        assertTrue(stuck.message.contains("checkout_spinner"))
    }
}
