package com.jefferyforbes.flowdebugger.inspector

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Button
import androidx.compose.material.Text
import androidx.compose.material.TextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.jefferyforbes.flowdebugger.DesktopFlowDebugger
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.UiSelector
import javax.swing.SwingUtilities
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopComposeInspectionTest {

    @BeforeTest
    fun setUp() {
        DesktopFlowDebugger.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        DesktopFlowDebugger.resetForTesting()
    }

    @Test
    fun `ComposeSemanticsTreeAuditor detects touch violations crowding and overlaps in Compose UI`() = runComposeUiTest {
        setContent {
            Column(modifier = Modifier.size(400.dp, 300.dp)) {
                Row {
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .testTag("tiny_icon_btn")
                            .clickable {}
                    )
                    Spacer(modifier = Modifier.width(2.dp))
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("ok_btn")
                            .clickable {}
                    ) {
                        Text("OK")
                    }
                }
                Box(modifier = Modifier.size(120.dp, 60.dp)) {
                    Button(
                        onClick = {},
                        modifier = Modifier
                            .size(60.dp, 40.dp)
                            .testTag("overlap_a")
                    ) {
                        Text("A")
                    }
                    Button(
                        onClick = {},
                        modifier = Modifier
                            .offset(x = 30.dp, y = 10.dp)
                            .size(60.dp, 40.dp)
                            .testTag("overlap_b")
                    ) {
                        Text("B")
                    }
                }
            }
        }

        val rootNode = onRoot().fetchSemanticsNode()
        val report = FlowDebuggerAuditAssertions.auditSemanticsNode(
            rootNode = rootNode,
            minTouchTargetDp = 24,
            activityName = "DesktopComposeTest"
        )

        assertEquals("DesktopComposeTest", report.activityName)
        assertTrue(report.touchTargetViolationsCount >= 1)
        val tiny = report.interactiveElements.first { it.id == "tiny_icon_btn" }
        assertEquals(16, tiny.widthDp)
        assertEquals("Modifier.defaultMinSize(minWidth = 24.dp, minHeight = 24.dp)", tiny.suggestedRemediation)

        val defectTypes = report.defects.map { it.type }.toSet()
        assertTrue(LayoutDefectType.OVERLAP in defectTypes)
        assertTrue(LayoutDefectType.SIBLING_CROWDING in defectTypes)
        assertTrue(LayoutDefectType.MISSING_CONTENT_DESCRIPTION in defectTypes)

        assertFailsWith<AssertionError> {
            FlowDebuggerAuditAssertions.assertNoTouchTargetViolations(report)
        }
        assertFailsWith<AssertionError> {
            FlowDebuggerAuditAssertions.assertNoLayoutDefects(report, setOf(LayoutDefect.Severity.ERROR))
        }
    }

    @Test
    fun `FlowDebuggerAuditAssertions passes compliant Compose UI and DesktopPlatformDispatcher executes Compose actions`() = runComposeUiTest {
        var clickCount = 0
        var typedText = ""
        setContent {
            var input by remember { mutableStateOf("") }
            val scrollState = rememberScrollState()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .testTag("main_scroll")
            ) {
                Button(
                    onClick = { clickCount++ },
                    modifier = Modifier
                        .size(width = 120.dp, height = 48.dp)
                        .testTag("submit_cta")
                ) {
                    Text("Submit")
                }
                Spacer(modifier = Modifier.height(16.dp))
                TextField(
                    value = input,
                    onValueChange = {
                        input = it
                        typedText = it
                    },
                    modifier = Modifier
                        .size(width = 220.dp, height = 56.dp)
                        .testTag("promo_field")
                        .semantics(mergeDescendants = false) {}
                )
            }
        }

        val rootNode = onRoot().fetchSemanticsNode()
        val report = FlowDebuggerAuditAssertions.assertScreenPassesAudit(
            rootNode = rootNode,
            minTouchTargetDp = 24,
            activityName = "CompliantScreen"
        )
        assertEquals(0, report.touchTargetViolationsCount)

        val owner = rootNode.root?.semanticsOwner ?: error("Expected RootForTest.semanticsOwner")
        FlowDebuggerAuditAssertions.registerSemanticsOwner("test_root", owner)

        val tapOutcome = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(name = "TapSubmit", type = StepType.TAP, selector = UiSelector(testTag = "submit_cta"))
        )
        assertEquals(PlatformDispatchOutcome.Dispatched, tapOutcome)
        assertEquals(1, clickCount)

        val inputOutcome = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(
                name = "EnterCode",
                type = StepType.INPUT,
                selector = UiSelector(testTag = "promo_field"),
                inputText = "VIP2026"
            )
        )
        assertEquals(PlatformDispatchOutcome.Dispatched, inputOutcome)
        assertEquals("VIP2026", typedText)

        val assertOutcome = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(
                name = "CheckCtaText",
                type = StepType.ASSERT,
                selector = UiSelector(testTag = "submit_cta"),
                expectedText = "Submit"
            )
        )
        assertEquals(PlatformDispatchOutcome.Dispatched, assertOutcome)

        val scrollOutcome = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(name = "ScrollDown", type = StepType.SCROLL, target = "main_scroll", direction = "down")
        )
        assertEquals(PlatformDispatchOutcome.Dispatched, scrollOutcome)

        val auditOutcome = PlatformDispatcher.auditLayoutOutcome(24)
        assertTrue(auditOutcome is PlatformAuditOutcome.Supported)
    }

    @Test
    fun `ComposeUiActionExecutor retains unlabeled scrollables handles truthful BACK and DISMISS_KEYBOARD and polls WAIT_FOR`() = runComposeUiTest {
        var allowDismiss by mutableStateOf(false)
        var dismissed = 0
        var showDelayedBanner by mutableStateOf(false)
        setContent {
            val scrollState = rememberScrollState()
            Column(
                modifier = Modifier
                    .size(width = 320.dp, height = 160.dp)
                    .verticalScroll(scrollState)
            ) {
                Box(modifier = Modifier.size(width = 300.dp, height = 400.dp))
                if (allowDismiss) {
                    Box(
                        modifier = Modifier
                            .size(width = 200.dp, height = 60.dp)
                            .semantics {
                                dismiss {
                                    dismissed++
                                    true
                                }
                            }
                    )
                }
                if (showDelayedBanner) {
                    Text("Ready", modifier = Modifier.testTag("delayed_ready"))
                }
            }
        }

        val rootNode = onRoot().fetchSemanticsNode()
        val owner = rootNode.root?.semanticsOwner ?: error("Expected RootForTest.semanticsOwner")
        FlowDebuggerAuditAssertions.registerSemanticsOwner("parity_root", owner)

        val unlabeledScroll = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(name = "ScrollUnlabeled", type = StepType.SCROLL, direction = "down")
        )
        assertEquals(PlatformDispatchOutcome.Dispatched, unlabeledScroll)

        val unlabeledSwipe = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(name = "SwipeUnlabeled", type = StepType.SWIPE, direction = "up")
        )
        assertEquals(PlatformDispatchOutcome.Dispatched, unlabeledSwipe)

        val backWithoutDismiss = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(name = "BackMissing", type = StepType.BACK)
        )
        assertTrue(backWithoutDismiss is PlatformDispatchOutcome.Failed)

        val dismissKeyboard = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(name = "DismissKb", type = StepType.DISMISS_KEYBOARD)
        )
        assertTrue(dismissKeyboard is PlatformDispatchOutcome.Unsupported)

        allowDismiss = true
        waitForIdle()
        val backWithDismiss = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(name = "BackOk", type = StepType.BACK)
        )
        assertEquals(PlatformDispatchOutcome.Dispatched, backWithDismiss)
        assertEquals(1, dismissed)

        // EDT guard: WAIT_FOR on Swing EDT does not block when absent
        var edtWaitOutcome: PlatformDispatchOutcome? = null
        SwingUtilities.invokeAndWait {
            edtWaitOutcome = PlatformDispatcher.dispatchStepOutcome(
                FlowStep(
                    name = "WaitOnEdt",
                    type = StepType.WAIT_FOR,
                    selector = UiSelector(testTag = "delayed_ready"),
                    timeoutMs = 200L
                )
            )
        }
        assertTrue(edtWaitOutcome is PlatformDispatchOutcome.Failed)
        assertTrue((edtWaitOutcome as PlatformDispatchOutcome.Failed).reason.contains("cannot block"))

        // Off-EDT polling: succeeds when element appears on a later poll tick
        var pollTicks = 0
        val polledOutcome = ComposeUiActionExecutor.pollWaitFor(
            step = FlowStep(
                name = "WaitDelayed",
                type = StepType.WAIT_FOR,
                selector = UiSelector(testTag = "delayed_ready"),
                timeoutMs = 500L
            ),
            platformName = "Desktop",
            isOnUiThread = { false },
            probeOnce = {
                pollTicks++
                if (pollTicks == 2) {
                    showDelayedBanner = true
                    waitForIdle()
                }
                ComposeUiActionExecutor.execute(listOf(owner), FlowStep(
                    name = "WaitDelayed",
                    type = StepType.WAIT_FOR,
                    selector = UiSelector(testTag = "delayed_ready"),
                    timeoutMs = 500L
                ), PlatformDispatcher.capabilities())
            },
            sleepMs = { }
        )
        assertEquals(PlatformDispatchOutcome.Dispatched, polledOutcome)
        assertEquals(2, pollTicks)
    }
}
