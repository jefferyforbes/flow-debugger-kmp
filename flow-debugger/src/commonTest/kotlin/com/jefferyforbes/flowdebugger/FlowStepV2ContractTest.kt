package com.jefferyforbes.flowdebugger

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.UiSelector
import com.jefferyforbes.flowdebugger.model.ViewInspection
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlowStepV2ContractTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    @BeforeTest
    fun setUp() {
        FlowDebuggerController.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        FlowDebuggerController.resetForTesting()
    }

    @Test
    fun `v1 step json deserializes with default v2 fields`() {
        val rawV1 = """
            {
              "name": "Open Cart",
              "type": "route",
              "target": "cart/summary"
            }
        """.trimIndent()

        val decoded = json.decodeFromString<FlowStep>(rawV1)
        assertEquals("Open Cart", decoded.name)
        assertEquals(StepType.ROUTE, decoded.type)
        assertEquals("cart/summary", decoded.target)
        assertNull(decoded.selector)
        assertNull(decoded.inputText)
        assertNull(decoded.direction)
        assertNull(decoded.timeoutMs)
        assertNull(decoded.expectedText)
        assertNull(decoded.expectedVisible)
        assertFalse(decoded.requireExactUnicode)
    }

    @Test
    fun `v2 interactive step types and UiSelector round-trip`() {
        val steps = listOf(
            FlowStep(
                name = "Tap Pay",
                type = StepType.TAP,
                selector = UiSelector(testTag = "pay_btn", text = "Pay", exactText = false, index = 1)
            ),
            FlowStep(
                name = "Enter Promo",
                type = StepType.INPUT,
                selector = UiSelector(resourceId = "promo_input"),
                inputText = "SAVE20",
                requireExactUnicode = true
            ),
            FlowStep(
                name = "Scroll Basket",
                type = StepType.SCROLL,
                selector = UiSelector(className = "LazyColumn"),
                direction = "down"
            ),
            FlowStep(
                name = "Await Confirmation",
                type = StepType.WAIT_FOR,
                selector = UiSelector(contentDesc = "Order Confirmed"),
                timeoutMs = 4500L
            ),
            FlowStep(
                name = "Assert Total",
                type = StepType.ASSERT,
                selector = UiSelector(testTag = "total_label"),
                expectedText = "£12.50",
                expectedVisible = true
            )
        )

        val encoded = json.encodeToString(steps)
        val decoded = json.decodeFromString<List<FlowStep>>(encoded)
        assertEquals(steps, decoded)
    }

    @Test
    fun `v2 layout audit report defaults and defects round-trip`() {
        val report = LayoutAuditReport(
            activityName = "CheckoutActivity",
            density = 2.0f,
            screenWidthDp = 412,
            screenHeightDp = 915,
            touchTargetViolationsCount = 1,
            totalInteractiveElements = 1,
            totalViewsInspected = 2,
            interactiveElements = listOf(
                TouchTargetViolation(
                    id = "close_btn",
                    className = "ComposeSemanticsNode(Button)",
                    widthDp = 32,
                    heightDp = 32,
                    passes48dp = false,
                    nodePath = "CheckoutScreen > TopBar > IconButton#0",
                    contentDesc = "Close",
                    windowLayer = "PRIMARY"
                )
            ),
            views = listOf(
                ViewInspection(
                    id = "close_btn",
                    className = "ComposeSemanticsNode(Button)",
                    boundsDp = ComponentBounds(8, 8, 40, 40, 32, 32),
                    paddingDp = com.jefferyforbes.flowdebugger.model.SpacingInsets(0, 0, 0, 0),
                    nodePath = "CheckoutScreen > TopBar > IconButton#0",
                    isClickable = true,
                    isClipped = false,
                    windowLayer = "PRIMARY"
                )
            ),
            capabilities = setOf(HierarchyCapability.COMPOSE_SEMANTICS, HierarchyCapability.CLIP_BOUNDS),
            defects = listOf(
                LayoutDefect(
                    type = LayoutDefectType.SIBLING_CROWDING,
                    severity = LayoutDefect.Severity.WARNING,
                    elementId = "close_btn",
                    nodePath = "CheckoutScreen > TopBar > IconButton#0",
                    boundsDp = ComponentBounds(8, 8, 40, 40, 32, 32),
                    relatedElementId = "help_btn",
                    windowLayer = "PRIMARY",
                    message = "Interactive siblings separated by 4dp (< 8dp)",
                    suggestedRemediation = "Add >= 8dp spacing between adjacent controls"
                )
            ),
            layoutIssuesCount = 1,
            windows = listOf(
                WindowLayerInfo(
                    windowId = 1,
                    layer = WindowLayerInfo.WindowLayer.PRIMARY,
                    boundsDp = ComponentBounds(0, 0, 412, 915, 412, 915),
                    title = "Checkout"
                )
            ),
            reqId = "req-12345678"
        )

        val encoded = json.encodeToString(report)
        val decoded = json.decodeFromString<LayoutAuditReport>(encoded)
        assertEquals(report, decoded)
        assertEquals(2, decoded.schemaVersion)
    }

    @Test
    fun `platform capabilities and unsupported action dispatch report explicitly`() {
        val caps = FlowDebuggerController.platformCapabilities()
        assertTrue(caps.platformName.isNotBlank())
        assertTrue(caps.defaultMinTouchTargetDp > 0)

        val outcome = PlatformDispatcher.dispatchStepOutcome(
            FlowStep(name = "Tap Button", type = StepType.TAP, selector = UiSelector(testTag = "cta"))
        )
        if (caps.supportsActionSteps) {
            assertTrue(outcome is PlatformDispatchOutcome.Failed || outcome == PlatformDispatchOutcome.Dispatched)
        } else {
            assertTrue(outcome is PlatformDispatchOutcome.Unsupported || outcome is PlatformDispatchOutcome.Failed)
        }
        assertTrue(FlowDebuggerController.lastError.value?.isNotBlank() == true)

        val auditOutcome = PlatformDispatcher.auditLayoutOutcome(caps.defaultMinTouchTargetDp)
        assertTrue(auditOutcome is PlatformAuditOutcome.Supported || auditOutcome is PlatformAuditOutcome.Error)
        if (auditOutcome is PlatformAuditOutcome.Error) {
            assertFalse(auditOutcome.reason.trim().startsWith("{"))
        }
    }
}
