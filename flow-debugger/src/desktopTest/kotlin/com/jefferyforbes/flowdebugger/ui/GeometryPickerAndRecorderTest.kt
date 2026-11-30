package com.jefferyforbes.flowdebugger.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.runComposeUiTest
import com.jefferyforbes.flowdebugger.DesktopFlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.controller.JourneyRecorderController
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.SpacingInsets
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.UiSelector
import com.jefferyforbes.flowdebugger.model.ViewInspection
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class GeometryPickerAndRecorderTest {

    @BeforeTest
    fun setUp() {
        DesktopFlowDebugger.resetForTesting()
        JourneyRecorderController.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        JourneyRecorderController.resetForTesting()
        DesktopFlowDebugger.resetForTesting()
    }

    @Test
    fun `GeometryHitResolver selects smallest nested interactive element and links defects`() {
        val report = LayoutAuditReport(
            activityName = "CartScreen",
            density = 1.0f,
            screenWidthDp = 390,
            screenHeightDp = 844,
            targetThresholdDp = 48,
            touchTargetViolationsCount = 1,
            totalInteractiveElements = 2,
            totalViewsInspected = 2,
            interactiveElements = listOf(
                TouchTargetViolation(
                    id = "outer_container",
                    className = "ComposeSemanticsNode",
                    widthDp = 300,
                    heightDp = 120,
                    passes48dp = true,
                    targetThresholdDp = 48,
                    boundsDp = ComponentBounds(10, 10, 310, 130, 300, 120),
                    actions = listOf("OnClick")
                ),
                TouchTargetViolation(
                    id = "remove_item_btn",
                    className = "ComposeSemanticsNode(Button)",
                    widthDp = 32,
                    heightDp = 32,
                    passes48dp = false,
                    targetThresholdDp = 48,
                    deficitDp = DeficitDp(16, 16),
                    boundsDp = ComponentBounds(40, 40, 72, 72, 32, 32),
                    actions = listOf("OnClick")
                )
            ),
            views = listOf(
                ViewInspection(
                    id = "outer_container",
                    className = "ComposeSemanticsNode",
                    boundsDp = ComponentBounds(10, 10, 310, 130, 300, 120),
                    paddingDp = SpacingInsets(0, 0, 0, 0)
                ),
                ViewInspection(
                    id = "remove_item_btn",
                    className = "ComposeSemanticsNode(Button)",
                    boundsDp = ComponentBounds(40, 40, 72, 72, 32, 32),
                    paddingDp = SpacingInsets(0, 0, 0, 0)
                )
            ),
            defects = listOf(
                LayoutDefect(
                    type = LayoutDefectType.MISSING_CONTENT_DESCRIPTION,
                    severity = LayoutDefect.Severity.WARNING,
                    elementId = "remove_item_btn",
                    boundsDp = ComponentBounds(40, 40, 72, 72, 32, 32),
                    message = "Missing label"
                )
            )
        )

        val picked = GeometryHitResolver.findElementAtDp(report, xDp = 50f, yDp = 55f)
        assertNotNull(picked)
        assertEquals("remove_item_btn", picked.elementId)
        assertEquals(32, picked.widthDp)
        assertEquals(1, picked.matchingDefects.size)
    }

    @Test
    fun `Inspector picker records tapped element and exports runnable FlowManifest`() = runComposeUiTest {
        val report = LayoutAuditReport(
            activityName = "CheckoutScreen",
            density = 1.0f,
            screenWidthDp = 400,
            screenHeightDp = 400,
            targetThresholdDp = 48,
            touchTargetViolationsCount = 1,
            totalInteractiveElements = 1,
            totalViewsInspected = 1,
            interactiveElements = listOf(
                TouchTargetViolation(
                    id = "pay_cta",
                    className = "ComposeSemanticsNode(Button)",
                    widthDp = 120,
                    heightDp = 36,
                    passes48dp = false,
                    targetThresholdDp = 48,
                    deficitDp = DeficitDp(0, 12),
                    boundsDp = ComponentBounds(0, 0, 200, 200, 120, 36),
                    actions = listOf("OnClick")
                )
            )
        )
        FlowDebuggerController.updateLastAuditReport(report)
        FlowDebuggerController.setLayoutBoundsEnabled(true)
        JourneyRecorderController.setInspectPickerEnabled(true)

        setContent {
            Box(modifier = Modifier.fillMaxSize()) {
                FlowDebuggerOverlay()
            }
        }

        onNodeWithTag(TAG_GEOMETRY_OVERLAY_CANVAS).performTouchInput {
            click(Offset(50f, 50f))
        }
        waitForIdle()

        assertEquals("pay_cta", JourneyRecorderController.selectedElement.value?.elementId)
        assertTrue(FlowDebuggerController.isOpen.value)

        onNodeWithText("Inspector").performClick()
        waitForIdle()

        onNodeWithTag(TAG_SELECTED_ELEMENT_CARD).performScrollTo().assertIsDisplayed()
        onNodeWithText("Record Tap").performScrollTo().performClick()
        JourneyRecorderController.recordInput(UiSelector(testTag = "promo_field"), "VIP")
        waitForIdle()

        onNodeWithText("Export JSON").performScrollTo().performClick()
        onNodeWithTag(TAG_RECORDER_MANIFEST_PREVIEW).performScrollTo().assertIsDisplayed()

        onNodeWithText("Run").performScrollTo().performClick()
        assertEquals("recorded_flow", FlowDebuggerController.activePreset.value.id)
        assertEquals(2, FlowDebuggerController.activePreset.value.steps.size)
    }
}
