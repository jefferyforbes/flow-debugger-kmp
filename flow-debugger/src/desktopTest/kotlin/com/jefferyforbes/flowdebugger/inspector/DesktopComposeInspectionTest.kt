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
import androidx.compose.ui.semantics.insertTextAtCursor
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import com.jefferyforbes.flowdebugger.DesktopFlowDebugger
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.UiSelector
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
import javax.swing.*
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis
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

    @Test
    fun `auditRootNodes classifies Popup and Dialog layers derives viewport from PRIMARY root and populates windows`() = runComposeUiTest {
        setContent {
            Box(modifier = Modifier.size(400.dp, 300.dp)) {
                Button(onClick = {}, modifier = Modifier.offset(44.dp, 64.dp).size(88.dp, 48.dp).testTag("primary_under_popup")) {
                    Text("Behind")
                }
                Button(onClick = {}, modifier = Modifier.offset(260.dp, 200.dp).size(96.dp, 48.dp).testTag("primary_cta")) {
                    Text("Checkout")
                }
                Popup(offset = IntOffset(40, 60)) {
                    Box(modifier = Modifier.size(100.dp, 64.dp)) {
                        Button(onClick = {}, modifier = Modifier.size(88.dp, 48.dp).testTag("popup_action")) { Text("Filter") }
                    }
                }
                Dialog(onDismissRequest = {}) {
                    Box(modifier = Modifier.size(160.dp, 96.dp)) {
                        Button(onClick = {}, modifier = Modifier.size(96.dp, 48.dp).testTag("dialog_confirm")) { Text("Confirm") }
                    }
                }
            }
        }

        val primaryOwner = onNodeWithTag("primary_cta", useUnmergedTree = true)
            .fetchSemanticsNode().root?.semanticsOwner ?: error("Missing primary SemanticsOwner")
        val popupOwner = onNodeWithTag("popup_action", useUnmergedTree = true)
            .fetchSemanticsNode().root?.semanticsOwner ?: error("Missing popup SemanticsOwner")
        val dialogOwner = onNodeWithTag("dialog_confirm", useUnmergedTree = true)
            .fetchSemanticsNode().root?.semanticsOwner ?: error("Missing dialog SemanticsOwner")
        val primaryRoot = primaryOwner.unmergedRootSemanticsNode

        // Deliberately pass the small Popup owner FIRST to verify viewport derives from PRIMARY root, not owners.first()
        val report = ComposeSemanticsTreeAuditor.auditOwners(
            owners = listOf(popupOwner, dialogOwner, primaryOwner),
            minTouchTargetDp = 48,
            activityName = "MultiLayerScreen"
        )

        val expectedPrimaryWidthDp = (primaryRoot.boundsInRoot.width / report.density).toInt()
        val expectedPrimaryHeightDp = (primaryRoot.boundsInRoot.height / report.density).toInt()
        assertTrue(
            report.screenWidthDp > 160,
            "Viewport (${report.screenWidthDp}dp) must derive from PRIMARY root, windows=${report.windows}"
        )
        assertEquals(expectedPrimaryWidthDp, report.screenWidthDp, "windows=${report.windows}")
        assertEquals(expectedPrimaryHeightDp, report.screenHeightDp, "windows=${report.windows}")
        assertTrue(HierarchyCapability.MULTI_WINDOW in report.capabilities)
        assertEquals(3, report.windows.size)
        assertEquals(WindowLayerInfo.WindowLayer.POPUP, report.windows[0].layer)
        assertEquals(WindowLayerInfo.WindowLayer.DIALOG, report.windows[1].layer)
        assertEquals(WindowLayerInfo.WindowLayer.PRIMARY, report.windows[2].layer)
        assertTrue(
            report.windows[0].boundsDp.width < report.screenWidthDp,
            "Popup WindowLayerInfo should report popup overlay bounds, not full scene bounds: ${report.windows[0]}"
        )

        val primaryBtn = report.interactiveElements.first { it.testTag == "primary_cta" }
        val popupBtn = report.interactiveElements.first { it.testTag == "popup_action" }
        val dialogBtn = report.interactiveElements.first { it.testTag == "dialog_confirm" }
        assertEquals("primary", primaryBtn.windowLayer)
        assertEquals("popup", popupBtn.windowLayer)
        assertEquals("dialog", dialogBtn.windowLayer)
        val primaryBounds = requireNotNull(primaryBtn.boundsDp)
        val primaryCenterX = (primaryBounds.left + primaryBounds.right) / 2
        val primaryCenterY = (primaryBounds.top + primaryBounds.bottom) / 2
        val popupOccludingPrimary = report.views.filter { view ->
            view.windowLayer == "popup" &&
                primaryCenterX in view.boundsDp.left until view.boundsDp.right &&
                primaryCenterY in view.boundsDp.top until view.boundsDp.bottom
        }
        assertTrue(
            popupOccludingPrimary.isEmpty(),
            "Non-overlapping Popup at (40,60) must not emit full-scene popup ViewInspection occluding primary CTA: $popupOccludingPrimary"
        )
        assertTrue(
            report.defects.none { it.type == LayoutDefectType.OFF_SCREEN && it.elementId == primaryBtn.id },
            "Primary CTA inside 400x300 screen must not be flagged OFF_SCREEN when popup registers first: ${report.defects}"
        )

        val primaryUnderPopup = report.interactiveElements.first { it.testTag == "primary_under_popup" }
        val underBounds = requireNotNull(primaryUnderPopup.boundsDp)
        val underCenterX = (underBounds.left + underBounds.right) / 2
        val underCenterY = (underBounds.top + underBounds.bottom) / 2
        val popupOccludingCoveredControl = report.views.filter { view ->
            view.windowLayer == "popup" &&
                underCenterX in view.boundsDp.left until view.boundsDp.right &&
                underCenterY in view.boundsDp.top until view.boundsDp.bottom
        }
        assertTrue(
            popupOccludingCoveredControl.isNotEmpty(),
            "Popup at (40,60) must emit tight popup ViewInspection covering underlying control at (44,64)"
        )

        // Verify no-PRIMARY fallback and peer unmarked PRIMARY preservation
        val overlayOnlyReport = ComposeSemanticsTreeAuditor.auditOwners(
            owners = listOf(popupOwner, dialogOwner),
            minTouchTargetDp = 48,
            activityName = "OverlayOnly"
        )
        assertTrue(overlayOnlyReport.screenWidthDp > 0 && overlayOnlyReport.screenHeightDp > 0)
        assertEquals(
            listOf(WindowLayerInfo.WindowLayer.POPUP, WindowLayerInfo.WindowLayer.DIALOG),
            overlayOnlyReport.windows.map { it.layer }
        )

        val peerPrimaryReport = ComposeSemanticsTreeAuditor.auditRootNodes(
            roots = listOf(primaryRoot, primaryRoot),
            minTouchTargetDp = 48,
            activityName = "DualComposePanelWindow"
        )
        assertEquals(
            listOf(WindowLayerInfo.WindowLayer.PRIMARY, WindowLayerInfo.WindowLayer.PRIMARY),
            peerPrimaryReport.windows.map { it.layer }
        )

        FlowDebuggerAuditAssertions.registerSemanticsOwner("popup_layer", popupOwner)
        FlowDebuggerAuditAssertions.registerSemanticsOwner("dialog_layer", dialogOwner)
        FlowDebuggerAuditAssertions.registerSemanticsOwner("primary_layer", primaryOwner)
        val skiaHostLeaf = JPanel(null).apply {
            name = "SkiaHostLeaf"
            setBounds(0, 0, 400, 300)
        }
        val hostPanel = JPanel(null).apply {
            name = "HostPanel"
            setBounds(0, 0, 400, 300)
            add(skiaHostLeaf)
        }
        val desktopReport = DesktopLayoutAuditor.audit(hostPanel)
        assertTrue(HierarchyCapability.MULTI_WINDOW in desktopReport.capabilities)
        assertEquals(listOf(0, 1, 2), desktopReport.windows.map { it.windowId })
        assertEquals(WindowLayerInfo.WindowLayer.PRIMARY, desktopReport.windows[0].layer)
        assertEquals("HostPanel", desktopReport.windows[0].title)
        assertEquals(WindowLayerInfo.WindowLayer.POPUP, desktopReport.windows[1].layer)
        assertEquals(WindowLayerInfo.WindowLayer.DIALOG, desktopReport.windows[2].layer)
        assertEquals("primary", desktopReport.interactiveElements.first { it.testTag == "primary_cta" }.windowLayer)
        assertEquals("popup", desktopReport.interactiveElements.first { it.testTag == "popup_action" }.windowLayer)
        assertEquals("dialog", desktopReport.interactiveElements.first { it.testTag == "dialog_confirm" }.windowLayer)
        assertTrue(
            desktopReport.defects.none { it.type == LayoutDefectType.OVERLAP },
            "Host leaf panel (windowId=0) and overlay owners must not emit cross-layer OVERLAP defects: ${desktopReport.defects}"
        )

        val nullRootWithOwners = DesktopLayoutAuditor.audit(root = null)
        assertEquals("DesktopComposeHost", nullRootWithOwners.activityName)
        assertEquals(expectedPrimaryWidthDp, nullRootWithOwners.screenWidthDp)
        assertEquals(3, nullRootWithOwners.windows.size)
    }

    @Test
    fun `UiSelector testTag skips earlier untagged Text in BFS order and fails closed when missing`() = runComposeUiTest {
        var checkoutClicks = 0
        setContent {
            Column(modifier = Modifier.size(300.dp, 200.dp)) {
                Text("Checkout")
                Button(
                    onClick = { checkoutClicks++ },
                    modifier = Modifier.size(120.dp, 48.dp).testTag("Checkout")
                ) {
                    Text("Pay")
                }
            }
        }
        val owner = onRoot().fetchSemanticsNode().root?.semanticsOwner
            ?: error("Expected RootForTest.semanticsOwner")
        val caps = PlatformDispatcher.capabilities()

        val tapMatched = ComposeUiActionExecutor.execute(
            owners = listOf(owner),
            step = FlowStep(name = "TapCheckout", type = StepType.TAP, selector = UiSelector(testTag = "Checkout")),
            capabilities = caps
        )
        assertEquals(PlatformDispatchOutcome.Dispatched, tapMatched)
        assertEquals(1, checkoutClicks)

        val tapMissing = ComposeUiActionExecutor.execute(
            owners = listOf(owner),
            step = FlowStep(name = "TapMissing", type = StepType.TAP, selector = UiSelector(testTag = "Missing")),
            capabilities = caps
        )
        assertTrue(tapMissing is PlatformDispatchOutcome.Failed)
    }

    @Test
    fun `untagged node exposing only InsertTextAtCursor is indexed and receives INPUT`() = runComposeUiTest {
        var inserted = ""
        setContent {
            Box(
                modifier = Modifier
                    .size(160.dp, 48.dp)
                    .semantics {
                        insertTextAtCursor { text ->
                            inserted = text.text
                            true
                        }
                    }
            )
        }
        val owner = onRoot().fetchSemanticsNode().root?.semanticsOwner
            ?: error("Expected RootForTest.semanticsOwner")
        val outcome = ComposeUiActionExecutor.execute(
            owners = listOf(owner),
            step = FlowStep(
                name = "InsertText",
                type = StepType.INPUT,
                selector = UiSelector(className = "ComposeSemanticsNode"),
                inputText = "promo42"
            ),
            capabilities = PlatformDispatcher.capabilities()
        )
        assertEquals(PlatformDispatchOutcome.Dispatched, outcome)
        assertEquals("promo42", inserted)
    }

    @Test
    fun `PlatformSettlementMonitor marshals captureLayoutSignature onto EDT and returns null when wedged`() {
        PlatformDispatcher.setRootComponent(JPanel(null).apply { setBounds(0, 0, 200, 120) })
        var posted = 0; PlatformDispatcher.edtPoster = { t -> posted++; SwingUtilities.invokeLater(t) }
        var sig: Long? = null; thread { sig = PlatformSettlementMonitor.captureLayoutSignature() }.join(2_000L)
        assertTrue(sig != null && posted >= 1)
        PlatformDispatcher.edtPoster = {}; var wedged: Long? = 1L
        val ms = measureTimeMillis { thread { wedged = PlatformSettlementMonitor.captureLayoutSignature() }.join(1_000L) }
        assertEquals(null, wedged); assertTrue(ms <= 300L, "Wedged EDT capture took ${ms}ms")
    }
}
