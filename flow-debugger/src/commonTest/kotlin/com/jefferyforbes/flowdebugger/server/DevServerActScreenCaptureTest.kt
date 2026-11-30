package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.inspector.CommonSettlementPoller
import com.jefferyforbes.flowdebugger.inspector.SemanticScreenSnapshotBuilder
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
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
}
