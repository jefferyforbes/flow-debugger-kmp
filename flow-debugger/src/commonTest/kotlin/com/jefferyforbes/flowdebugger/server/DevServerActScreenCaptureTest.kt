package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.inspector.CommonSettlementPoller
import com.jefferyforbes.flowdebugger.inspector.SemanticScreenSnapshotBuilder
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowManifest
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest

class DevServerActScreenCaptureTest {

    @BeforeTest
    fun setUp() {
        FlowDebuggerController.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        FlowDebuggerController.resetForTesting()
    }

    @Test
    fun `CommonSettlementPoller settles after consecutive quiet signatures and times out when unstable`() = runTest {
        var ticks = 0
        val settled = CommonSettlementPoller.awaitQuietSignature(
            timeoutMs = 200L,
            minQuietFrames = 2,
            intervalMs = 16L,
            delayFn = { ticks++ },
            signatureProvider = { if (ticks < 2) ticks.toLong() else 42L }
        )
        assertTrue(settled)

        var unstableTick = 0L
        val timedOut = CommonSettlementPoller.awaitQuietSignature(
            timeoutMs = 64L,
            minQuietFrames = 2,
            intervalMs = 16L,
            delayFn = {},
            signatureProvider = { ++unstableTick }
        )
        assertFalse(timedOut)
    }

    @Test
    fun `SemanticScreenSnapshotBuilder builds selectors fingerprints and diffs`() {
        val beforeReport = LayoutAuditReport(
            activityName = "ScreenA",
            density = 2f,
            screenWidthDp = 390,
            screenHeightDp = 844,
            targetThresholdDp = 48,
            touchTargetViolationsCount = 0,
            totalInteractiveElements = 1,
            totalViewsInspected = 2,
            interactiveElements = listOf(
                TouchTargetViolation(
                    id = "btn_next",
                    className = "ComposeSemanticsNode(Button)",
                    widthDp = 120,
                    heightDp = 48,
                    passes48dp = true,
                    boundsDp = ComponentBounds(10, 20, 130, 68, 120, 48),
                    text = "Next",
                    testTag = "btn_next"
                )
            )
        )
        val afterReport = LayoutAuditReport(
            activityName = "ScreenB",
            density = 2f,
            screenWidthDp = 390,
            screenHeightDp = 844,
            targetThresholdDp = 48,
            touchTargetViolationsCount = 1,
            totalInteractiveElements = 1,
            totalViewsInspected = 3,
            interactiveElements = listOf(
                TouchTargetViolation(
                    id = "btn_small",
                    className = "ComposeSemanticsNode(Button)",
                    widthDp = 32,
                    heightDp = 32,
                    passes48dp = false,
                    boundsDp = ComponentBounds(10, 20, 42, 52, 32, 32),
                    contentDesc = "Close"
                )
            ),
            defects = listOf(
                LayoutDefect(
                    type = LayoutDefectType.CLIPPED,
                    severity = LayoutDefect.Severity.ERROR,
                    elementId = "title",
                    boundsDp = ComponentBounds(0, 0, 100, 20, 100, 20),
                    message = "Text clipped"
                )
            ),
            layoutIssuesCount = 1
        )

        val before = SemanticScreenSnapshotBuilder.fromReport(beforeReport)
        val after = SemanticScreenSnapshotBuilder.fromReport(afterReport)
        assertEquals("btn_next", before.elements.single().selector.testTag)
        assertEquals("Close", after.elements.single().selector.contentDesc)
        assertNotEquals(before.screenFingerprint, after.screenFingerprint)

        val actResult = SemanticScreenSnapshotBuilder.buildActResult(
            stepName = "TapNext",
            dispatched = true,
            settled = true,
            before = before,
            after = after
        )
        assertTrue(actResult.screenChanged)
        assertEquals(listOf("btn_small"), actResult.addedElementIds)
        assertEquals(listOf("btn_next"), actResult.removedElementIds)
        assertEquals(1, actResult.newTouchViolationsCount)
        assertEquals(1, actResult.newLayoutIssuesCount)
    }

    @Test
    fun `DevServerRouter rejects malformed act payloads with 400 and enforces auth on screen and capture`() = runTest {
        val token = "tok-sec"
        val headers = mapOf("x-flowdebugger-token" to token)

        assertEquals(
            401,
            DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest("GET", "/v1/screen", emptyMap(), emptyMap(), ""),
                token
            ).statusCode
        )
        assertEquals(
            401,
            DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest("GET", "/v1/capture", emptyMap(), emptyMap(), ""),
                token
            ).statusCode
        )
        assertEquals(
            400,
            DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest("POST", "/v1/act", emptyMap(), headers, "{not-valid"),
                token
            ).statusCode
        )
    }

    @Test
    fun `snapshot cache keys on layout signature and invalidates across controller state mutations`() {
        val sampleReport = LayoutAuditReport(
            activityName = "ScreenA",
            density = 2f,
            screenWidthDp = 390,
            screenHeightDp = 844,
            targetThresholdDp = 48,
            touchTargetViolationsCount = 0,
            totalInteractiveElements = 0,
            totalViewsInspected = 1
        )
        val snapshot = SemanticScreenSnapshotBuilder.fromReport(sampleReport)

        fun seedCache(sig: Long? = 101L) {
            FlowDebuggerController.cacheScreenSnapshot(48, "ScreenA", snapshot, layoutSignature = sig)
            assertNotNull(FlowDebuggerController.getCachedScreenSnapshot(48, "ScreenA", layoutSignature = sig))
        }

        // Layout signature / threshold / screen name mismatches miss cache
        seedCache(101L)
        assertNull(FlowDebuggerController.getCachedScreenSnapshot(48, "ScreenA", layoutSignature = 202L))
        assertNull(FlowDebuggerController.getCachedScreenSnapshot(44, "ScreenA", layoutSignature = 101L))
        assertNull(FlowDebuggerController.getCachedScreenSnapshot(48, "ScreenB", layoutSignature = 101L))

        // Controller state & overlay mutations invalidate cached snapshot
        val mutations: List<() -> Unit> = listOf(
            { FlowDebuggerController.updateScenarioState(scenarioId = "logged_in") },
            { FlowDebuggerController.clearScenarioState() },
            { FlowDebuggerController.setLayoutBoundsEnabled(true) },
            { FlowDebuggerController.toggleLayoutBounds() },
            { FlowDebuggerController.setTouchTargetOverlayEnabled(true) },
            { FlowDebuggerController.toggleTouchTargetOverlay() },
            { FlowDebuggerController.setMinTouchTargetDp(44) },
            { FlowDebuggerController.updateActiveScreen("ScreenB") },
            { FlowDebuggerController.updateLastAuditReport(sampleReport) },
            {
                FlowDebuggerController.loadPreset(
                    FlowDefinition(id = "p1", name = "P1", steps = listOf(FlowStep("s1", StepType.ROUTE, "home"))),
                    autoExecuteFirstStep = false
                )
            },
            {
                FlowDebuggerController.loadManifestJson(
                    """{"app_id":"com.test","flows":[{"id":"f1","name":"F1","steps":[]}]}""",
                    validateAppId = false
                )
            },
            { FlowDebuggerController.resetForTesting() }
        )

        for (mutate in mutations) {
            FlowDebuggerController.updateActiveScreen("ScreenA")
            FlowDebuggerController.setMinTouchTargetDp(48)
            seedCache(101L)
            mutate()
            assertNull(
                FlowDebuggerController.getCachedScreenSnapshot(48, "ScreenA", layoutSignature = 101L)
            )
        }
    }

    @Test
    fun `concurrent v1 capture requests serialize overlay mutations and restore prior state cleanly`() = runTest {
        val token = "tok-cap"
        val headers = mapOf("x-flowdebugger-token" to token)
        FlowDebuggerController.setLayoutBoundsEnabled(false)
        FlowDebuggerController.setTouchTargetOverlayEnabled(true)
        FlowDebuggerController.setMinTouchTargetDp(44)

        val jobs = listOf(
            async {
                DevServerRouter.handleRequestSuspend(
                    HttpFrameCodec.HttpRequest(
                        method = "GET",
                        path = "/v1/capture",
                        query = mapOf("bounds" to "true", "touch" to "false", "min_touch" to "52", "keep_overlays" to "false"),
                        headers = headers,
                        body = ""
                    ),
                    expectedToken = token
                )
            },
            async {
                DevServerRouter.handleRequestSuspend(
                    HttpFrameCodec.HttpRequest(
                        method = "GET",
                        path = "/v1/capture",
                        query = mapOf("bounds" to "false", "touch" to "true", "min_touch" to "40", "keep_overlays" to "false"),
                        headers = headers,
                        body = ""
                    ),
                    expectedToken = token
                )
            }
        )
        jobs.awaitAll()

        assertFalse(FlowDebuggerController.isLayoutBoundsEnabled.value)
        assertTrue(FlowDebuggerController.isTouchTargetOverlayEnabled.value)
        assertEquals(44, FlowDebuggerController.minTouchTargetDp.value)
        assertFalse(FlowDebuggerController.isPullTabSuppressed.value)
    }

    @Test
    fun `v1 act records FrameMetrics when awaitSettlement is false and validates missing ref cleanly`() = runTest {
        TelemetryRingBuffer.resetForTesting()
        val token = "tok-parity"
        val headers = mapOf("x-flowdebugger-token" to token)
        FlowDebuggerController.setOnStepDispatchedListener { }

        val actResp = DevServerRouter.handleRequestSuspend(
            request = HttpFrameCodec.HttpRequest(
                method = "POST",
                path = "/v1/act",
                query = emptyMap(),
                headers = headers,
                body = """{"name":"GoHome","type":"broadcast","target":""}"""
            ),
            expectedToken = token,
            awaitSettlement = false,
            awaitOverlayRedraw = false
        )
        assertTrue(actResp.statusCode in setOf(200, 500), "Expected 200 or 500 without UI root, got: ${actResp.statusCode}")
        val frameEvents = TelemetryRingBuffer.query(kind = TelemetryEventKind.FrameMetrics)
        assertTrue(
            frameEvents.any { it.name == "act:GoHome" && it.attributes["settled"] == "true" },
            "Expected FrameMetrics telemetry for act:GoHome even when awaitSettlement=false"
        )

        val missingRefAct = DevServerRouter.handleRequestSuspend(
            request = HttpFrameCodec.HttpRequest(
                method = "POST",
                path = "/v1/act",
                query = emptyMap(),
                headers = headers,
                body = """{"action":"tap","ref":"e999"}"""
            ),
            expectedToken = token,
            awaitSettlement = false,
            awaitOverlayRedraw = false
        )
        assertEquals(422, missingRefAct.statusCode)
    }
}
