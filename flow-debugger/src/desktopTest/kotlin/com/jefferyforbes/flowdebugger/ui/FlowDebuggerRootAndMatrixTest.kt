package com.jefferyforbes.flowdebugger.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.Button
import androidx.compose.material.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.jefferyforbes.flowdebugger.DesktopFlowDebugger
import com.jefferyforbes.flowdebugger.FlowDebuggerRegistry
import com.jefferyforbes.flowdebugger.inspector.FlowDebuggerAuditAssertions
import com.jefferyforbes.flowdebugger.inspector.ScreenMatrixAuditRunner
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class FlowDebuggerRootAndMatrixTest {

    @BeforeTest
    fun setUp() {
        DesktopFlowDebugger.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        DesktopFlowDebugger.resetForTesting()
    }

    @Test
    fun `FlowDebuggerRoot mounts content with overlay and registry lifecycle manages owners`() = runComposeUiTest {
        setContent {
            FlowDebuggerRoot(registrationKey = "main_root") {
                Column(modifier = Modifier.testTag("root_content")) {
                    Button(
                        onClick = {},
                        modifier = Modifier
                            .size(width = 140.dp, height = 48.dp)
                            .testTag("primary_cta")
                    ) {
                        Text("Continue")
                    }
                }
            }
        }

        onNodeWithTag("root_content").assertIsDisplayed()
        onNodeWithTag(TAG_DEBUGGER_PULL_TAB).assertIsDisplayed()

        val owner = onRoot().fetchSemanticsNode().root?.semanticsOwner
            ?: error("Expected RootForTest.semanticsOwner")
        DesktopFlowDebugger.registerSemanticsOwner("desktop_root", owner)
        assertEquals(1, FlowDebuggerRegistry.registeredOwnerCount())

        val report = FlowDebuggerAuditAssertions.assertRegisteredScreensPass(
            minTouchTargetDp = 24,
            activityName = "FlowDebuggerRootScreen"
        )
        assertTrue(report.interactiveElements.any { it.id == "primary_cta" })

        DesktopFlowDebugger.unregisterSemanticsOwner("desktop_root")
        assertEquals(0, FlowDebuggerRegistry.registeredOwnerCount())
    }

    @Test
    fun `assertRegisteredScreensPass fails fast when undersized target exists`() = runComposeUiTest {
        setContent {
            FlowDebuggerRoot(overlayEnabled = false) {
                Box(
                    modifier = Modifier
                        .size(width = 18.dp, height = 18.dp)
                        .testTag("tiny_target")
                        .clickable {}
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
        }

        val owner = onRoot().fetchSemanticsNode().root?.semanticsOwner
            ?: error("Expected RootForTest.semanticsOwner")
        FlowDebuggerRegistry.registerOwnerProvider("lazy_owner") { owner }

        val err = assertFailsWith<AssertionError> {
            FlowDebuggerAuditAssertions.assertRegisteredScreensPass(minTouchTargetDp = 48)
        }
        assertTrue(err.message.orEmpty().contains("tiny_target"))

        FlowDebuggerRegistry.unregisterOwnerProvider("lazy_owner")
        assertEquals(0, FlowDebuggerRegistry.registeredOwnerCount())
    }

    @Test
    fun `ScreenMatrixAuditRunner aggregates failures across every matrix cell`() {
        val cells = listOf(
            ScreenMatrixAuditRunner.MatrixCell(label = "compact_360dp", minTouchTargetDp = 48),
            ScreenMatrixAuditRunner.MatrixCell(label = "tablet_840dp", minTouchTargetDp = 48),
            ScreenMatrixAuditRunner.MatrixCell(label = "font_2x", minTouchTargetDp = 48)
        )

        val err = assertFailsWith<AssertionError> {
            ScreenMatrixAuditRunner.assertMatrixPasses(cells) { cell ->
                when (cell.label) {
                    "compact_360dp" -> LayoutAuditReport(
                        activityName = "Screen",
                        density = 2.0f,
                        screenWidthDp = 360,
                        screenHeightDp = 800,
                        targetThresholdDp = 48,
                        touchTargetViolationsCount = 1,
                        totalInteractiveElements = 1,
                        totalViewsInspected = 1,
                        interactiveElements = listOf(
                            TouchTargetViolation(
                                id = "chip_close",
                                className = "Box",
                                widthDp = 32,
                                heightDp = 32,
                                passes48dp = false,
                                targetThresholdDp = 48
                            )
                        )
                    )
                    "font_2x" -> LayoutAuditReport(
                        activityName = "Screen",
                        density = 2.0f,
                        screenWidthDp = 360,
                        screenHeightDp = 800,
                        targetThresholdDp = 48,
                        touchTargetViolationsCount = 0,
                        totalInteractiveElements = 1,
                        totalViewsInspected = 2,
                        defects = listOf(
                            LayoutDefect(
                                type = LayoutDefectType.CLIPPED,
                                severity = LayoutDefect.Severity.ERROR,
                                elementId = "title_label",
                                boundsDp = ComponentBounds(0, 0, 120, 24, 120, 24),
                                message = "Clipped at 2x font scale"
                            )
                        )
                    )
                    else -> LayoutAuditReport(
                        activityName = "Screen",
                        density = 2.0f,
                        screenWidthDp = 840,
                        screenHeightDp = 1000,
                        targetThresholdDp = 48,
                        touchTargetViolationsCount = 0,
                        totalInteractiveElements = 1,
                        totalViewsInspected = 1
                    )
                }
            }
        }

        val msg = err.message.orEmpty()
        assertTrue(msg.contains("2/3"))
        assertTrue(msg.contains("[compact_360dp]"))
        assertTrue(msg.contains("[font_2x]"))
        assertTrue(msg.contains("chip_close"))
        assertTrue(msg.contains("title_label"))
    }
}
