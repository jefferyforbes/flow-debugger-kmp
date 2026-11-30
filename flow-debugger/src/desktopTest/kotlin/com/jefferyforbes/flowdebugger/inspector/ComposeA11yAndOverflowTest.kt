package com.jefferyforbes.flowdebugger.inspector

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.Button
import androidx.compose.material.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.jefferyforbes.flowdebugger.DesktopFlowDebugger
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerGeometryOverlay
import com.jefferyforbes.flowdebugger.ui.reportTextOverflow
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ComposeA11yAndOverflowTest {

    @BeforeTest
    fun setUp() {
        DesktopFlowDebugger.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        DesktopFlowDebugger.resetForTesting()
    }

    @Test
    fun `auditor flags unlabelled clickable controls while accepting Button with child Text`() = runComposeUiTest {
        setContent {
            Column {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("unlabelled_icon_btn")
                        .clickable {}
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = {},
                    modifier = Modifier
                        .size(width = 120.dp, height = 48.dp)
                        .testTag("labelled_cta")
                ) {
                    Text("Save")
                }
            }
        }

        val report = FlowDebuggerAuditAssertions.auditSemanticsNode(
            rootNode = onRoot().fetchSemanticsNode(),
            minTouchTargetDp = 48
        )

        assertTrue(
            report.defects.any {
                it.type == LayoutDefectType.MISSING_CONTENT_DESCRIPTION && it.elementId == "unlabelled_icon_btn"
            }
        )
        assertFalse(
            report.defects.any {
                it.type == LayoutDefectType.MISSING_CONTENT_DESCRIPTION && it.elementId == "labelled_cta"
            }
        )
    }

    @Test
    fun `auditor detects nested clickable traps and missing stateful roles`() = runComposeUiTest {
        setContent {
            Column {
                Box(
                    modifier = Modifier
                        .size(width = 200.dp, height = 80.dp)
                        .testTag("outer_card")
                        .clickable {}
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 64.dp, height = 48.dp)
                            .testTag("inner_action")
                            .clickable {}
                    ) {
                        Text("Open")
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .size(width = 64.dp, height = 48.dp)
                        .testTag("roleless_switch")
                        .toggleable(value = true, onValueChange = {})
                ) {
                    Text("Wi-Fi")
                }
                Spacer(modifier = Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .size(width = 64.dp, height = 48.dp)
                        .testTag("proper_switch")
                        .toggleable(value = true, role = Role.Switch, onValueChange = {})
                ) {
                    Text("Bluetooth")
                }
            }
        }

        val report = FlowDebuggerAuditAssertions.auditSemanticsNode(
            rootNode = onRoot().fetchSemanticsNode(),
            minTouchTargetDp = 48
        )

        assertTrue(
            report.defects.any {
                it.type == LayoutDefectType.NESTED_CLICKABLE_TRAP && it.elementId == "inner_action"
            }
        )
        assertTrue(
            report.defects.any {
                it.type == LayoutDefectType.MISSING_SEMANTIC_ROLE_OR_STATE && it.elementId == "roleless_switch"
            }
        )
        assertFalse(
            report.defects.any {
                it.type == LayoutDefectType.MISSING_SEMANTIC_ROLE_OR_STATE && it.elementId == "proper_switch"
            }
        )
    }

    @Test
    fun `reportTextOverflow surfaces visual text truncation as TEXT_OVERFLOW and overlay renders it`() = runComposeUiTest {
        setContent {
            var hasOverflow by remember { mutableStateOf(false) }
            Column {
                Text(
                    text = "Extremely long headline that overflows a narrow container",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { result -> hasOverflow = result.hasVisualOverflow },
                    modifier = Modifier
                        .width(40.dp)
                        .testTag("truncated_title")
                        .reportTextOverflow(hasOverflow)
                )
            }
        }

        waitForIdle()
        val report = FlowDebuggerAuditAssertions.auditSemanticsNode(
            rootNode = onRoot().fetchSemanticsNode(),
            minTouchTargetDp = 24
        )
        assertTrue(
            report.defects.any {
                it.type == LayoutDefectType.TEXT_OVERFLOW && it.elementId == "truncated_title"
            }
        )
    }

    @Test
    fun `FlowDebuggerGeometryOverlay accepts extended defect categories without crashing`() = runComposeUiTest {
        val sampleReport = LayoutAuditReport(
            activityName = "OverlayDefectTest",
            density = 1.0f,
            screenWidthDp = 360,
            screenHeightDp = 640,
            targetThresholdDp = 48,
            touchTargetViolationsCount = 0,
            totalInteractiveElements = 0,
            totalViewsInspected = 1,
            defects = listOf(
                LayoutDefect(
                    type = LayoutDefectType.TEXT_OVERFLOW,
                    severity = LayoutDefect.Severity.WARNING,
                    elementId = "title",
                    boundsDp = ComponentBounds(8, 8, 120, 32, 112, 24),
                    message = "Text overflow"
                )
            )
        )
        setContent {
            FlowDebuggerGeometryOverlay(
                report = sampleReport,
                showLayoutBounds = true,
                showTouchTargets = true,
                minTouchTargetDp = 48
            )
        }
        waitForIdle()
    }
}
