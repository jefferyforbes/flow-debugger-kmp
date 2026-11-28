package com.jefferyforbes.flowdebugger.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.jefferyforbes.flowdebugger.DesktopFlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.SpacingInsets
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.ViewInspection
import javax.swing.JButton
import javax.swing.JPanel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class FlowDebuggerDesktopOverlayTest {

    @BeforeTest
    fun setUp() {
        DesktopFlowDebugger.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        DesktopFlowDebugger.resetForTesting()
    }

    @Test
    fun `desktop overlay toggles drawer with shortcuts dismisses with Escape and renders geometry canvas`() = runComposeUiTest {
        val swingRoot = JPanel(null).apply {
            name = "DesktopHost"
            setBounds(0, 0, 400, 300)
            add(JButton("Pay").apply {
                name = "pay_btn"
                setBounds(20, 20, 16, 16)
            })
        }
        DesktopFlowDebugger.init(rootComponent = swingRoot, minTouchTargetDp = 24)

        setContent {
            val focusRequester = remember { FocusRequester() }
            FlowDebuggerDesktopOverlay(modifier = Modifier.size(800.dp, 600.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .focusRequester(focusRequester)
                        .focusable()
                        .testTag("desktop_host_content")
                ) {
                    Text("Desktop App Surface")
                }
            }
            LaunchedEffect(Unit) {
                focusRequester.requestFocus()
            }
        }

        onNodeWithText("Desktop App Surface").assertIsDisplayed()
        assertFalse(FlowDebuggerController.isOpen.value)

        // Toggle open via F12
        onNodeWithTag("desktop_host_content").performKeyInput {
            pressKey(Key.F12)
        }
        waitForIdle()
        assertTrue(FlowDebuggerController.isOpen.value)
        onNodeWithTag(TAG_DEBUGGER_DRAWER).assertIsDisplayed()

        // Close via Escape
        onNodeWithTag("desktop_host_content").performKeyInput {
            pressKey(Key.Escape)
        }
        waitForIdle()
        assertFalse(FlowDebuggerController.isOpen.value)

        // Toggle open via F2
        onNodeWithTag("desktop_host_content").performKeyInput {
            pressKey(Key.F2)
        }
        waitForIdle()
        assertTrue(FlowDebuggerController.isOpen.value)

        // Enable overlays with a structured audit report
        FlowDebuggerController.updateLastAuditReport(
            LayoutAuditReport(
                activityName = "DesktopHost",
                density = 1.0f,
                screenWidthDp = 400,
                screenHeightDp = 300,
                targetThresholdDp = 24,
                touchTargetViolationsCount = 1,
                totalInteractiveElements = 2,
                totalViewsInspected = 2,
                interactiveElements = listOf(
                    TouchTargetViolation(
                        id = "pay_btn",
                        className = "JButton",
                        widthDp = 16,
                        heightDp = 16,
                        passes48dp = false,
                        targetThresholdDp = 24,
                        deficitDp = DeficitDp(8, 8),
                        boundsDp = ComponentBounds(20, 20, 36, 36, 16, 16)
                    ),
                    TouchTargetViolation(
                        id = "ok_btn",
                        className = "JButton",
                        widthDp = 40,
                        heightDp = 28,
                        passes48dp = true,
                        targetThresholdDp = 24,
                        boundsDp = ComponentBounds(50, 20, 90, 48, 40, 28)
                    )
                ),
                views = listOf(
                    ViewInspection(
                        id = "DesktopHost",
                        className = "JPanel",
                        boundsDp = ComponentBounds(0, 0, 400, 300, 400, 300),
                        paddingDp = SpacingInsets(8, 8, 8, 8)
                    )
                )
            )
        )
        FlowDebuggerController.setLayoutBoundsEnabled(true)
        FlowDebuggerController.setTouchTargetOverlayEnabled(true, minTouchTargetDp = 24)
        waitForIdle()

        onNodeWithTag(TAG_DESKTOP_GEOMETRY_CANVAS).assertIsDisplayed()
    }
}
