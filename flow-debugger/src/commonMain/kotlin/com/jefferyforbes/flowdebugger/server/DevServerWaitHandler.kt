package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.inspector.PlatformSettlementMonitor
import com.jefferyforbes.flowdebugger.inspector.SemanticScreenSnapshotBuilder
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.SemanticScreenSnapshot
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Handles `/v1/waitForIdle` and `/v1/wait` condition polling routes for [DevServerRouter].
 */
internal object DevServerWaitHandler {

    private sealed interface WaitPollResult {
        data class Matched(val snapshot: SemanticScreenSnapshot) : WaitPollResult
        data class Pending(val snapshot: SemanticScreenSnapshot, val fingerprint: String) : WaitPollResult
        data class Failed(val response: HttpFrameCodec.HttpResponse) : WaitPollResult
    }

    suspend fun handleWaitForIdle(query: Map<String, String>): HttpFrameCodec.HttpResponse {
        val timeoutMs = query["timeoutMs"]?.toLongOrNull()?.coerceIn(50L, 30_000L) ?: 5_000L
        val minQuietFrames = query["minQuietFrames"]?.toIntOrNull()?.coerceIn(1, 10) ?: 2
        val mark = TimeSource.Monotonic.markNow()
        val idle = PlatformSettlementMonitor.awaitSettled(timeoutMs, minQuietFrames)
        val elapsedMs = mark.elapsedNow().inWholeMilliseconds
        return DevServerRouter.okJson(
            buildJsonObject {
                put("idle", idle)
                put("elapsed_ms", elapsedMs)
                put("min_quiet_frames", minQuietFrames)
            }.toString()
        )
    }

    fun handleWaitSync(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = DevServerRouter.parseBodyObject(request.body)
            ?: return DevServerRouter.errorResponse(400, "Bad Request", "Invalid wait payload")
        val spec = DevServerWaitAndSelectorHelper.parseWaitConditionSpec(
            bodyObj,
            FlowDebuggerController.minTouchTargetDp.value
        )
        if (!DevServerWaitAndSelectorHelper.hasPredicate(spec)) {
            return DevServerRouter.errorResponse(400, "Bad Request", "Wait request requires at least one condition")
        }
        return evaluateWaitProbeOnce(spec, baselineFingerprint = null, elapsedMs = 0L, awaitRedraw = false)
    }

    suspend fun handleWait(
        request: HttpFrameCodec.HttpRequest,
        allowPolling: Boolean
    ): HttpFrameCodec.HttpResponse {
        val bodyObj = DevServerRouter.parseBodyObject(request.body)
            ?: return DevServerRouter.errorResponse(400, "Bad Request", "Invalid wait payload")
        val spec = DevServerWaitAndSelectorHelper.parseWaitConditionSpec(
            bodyObj,
            FlowDebuggerController.minTouchTargetDp.value
        )
        if (!DevServerWaitAndSelectorHelper.hasPredicate(spec)) {
            return DevServerRouter.errorResponse(400, "Bad Request", "Wait request requires at least one condition")
        }
        if (!allowPolling) {
            return evaluateWaitProbeOnce(spec, baselineFingerprint = null, elapsedMs = 0L, awaitRedraw = false)
        }
        return pollWaitUntilMatched(spec)
    }

    private suspend fun pollWaitUntilMatched(
        spec: DevServerWaitAndSelectorHelper.WaitConditionSpec
    ): HttpFrameCodec.HttpResponse {
        val mark = TimeSource.Monotonic.markNow()
        var baselineFp = spec.sinceFingerprint
        var lastSnapshot: SemanticScreenSnapshot? = null
        while (true) {
            when (val probe = probeWaitCondition(spec, baselineFp, mark)) {
                is WaitPollResult.Failed -> return probe.response
                is WaitPollResult.Matched ->
                    return buildWaitResponse(true, mark.elapsedNow().inWholeMilliseconds, probe.snapshot, spec, awaitRedraw = true)
                is WaitPollResult.Pending -> {
                    if (baselineFp == null) baselineFp = probe.fingerprint
                    lastSnapshot = probe.snapshot
                }
            }
            val elapsed = mark.elapsedNow().inWholeMilliseconds
            if (elapsed >= spec.timeoutMs) {
                return buildWaitResponse(false, elapsed, lastSnapshot, spec, awaitRedraw = false)
            }
            delay(minOf(spec.pollIntervalMs, (spec.timeoutMs - elapsed).coerceAtLeast(1L)))
        }
    }

    private suspend fun probeWaitCondition(
        spec: DevServerWaitAndSelectorHelper.WaitConditionSpec,
        baselineFp: String?,
        mark: TimeSource.Monotonic.ValueTimeMark
    ): WaitPollResult = when (val outcome = PlatformDispatcher.auditLayoutOutcome(spec.minTouch)) {
        is PlatformAuditOutcome.Unsupported ->
            WaitPollResult.Failed(DevServerRouter.errorResponse(501, "Not Implemented", outcome.reason))
        is PlatformAuditOutcome.Error ->
            WaitPollResult.Failed(DevServerRouter.errorResponse(500, "Internal Server Error", outcome.reason))
        is PlatformAuditOutcome.Supported -> {
            val snap = SemanticScreenSnapshotBuilder.fromReport(outcome.report, spec.interactiveOnly)
            val effectiveBaseline = baselineFp ?: snap.screenFingerprint
            if (!DevServerWaitAndSelectorHelper.matchesCondition(snap, spec, effectiveBaseline)) {
                WaitPollResult.Pending(snap, effectiveBaseline)
            } else {
                val remaining = (spec.timeoutMs - mark.elapsedNow().inWholeMilliseconds).coerceAtLeast(50L)
                val settledOk = !spec.settled || PlatformSettlementMonitor.awaitSettled(remaining.coerceAtMost(1_500L), 2)
                if (settledOk) WaitPollResult.Matched(snap) else WaitPollResult.Pending(snap, effectiveBaseline)
            }
        }
    }

    private fun evaluateWaitProbeOnce(
        spec: DevServerWaitAndSelectorHelper.WaitConditionSpec,
        baselineFingerprint: String?,
        elapsedMs: Long,
        awaitRedraw: Boolean
    ): HttpFrameCodec.HttpResponse = when (val outcome = PlatformDispatcher.auditLayoutOutcome(spec.minTouch)) {
        is PlatformAuditOutcome.Supported -> {
            val snap = SemanticScreenSnapshotBuilder.fromReport(outcome.report, spec.interactiveOnly)
            val matched = DevServerWaitAndSelectorHelper.matchesCondition(snap, spec, baselineFingerprint)
            val screenshot = if (matched && spec.includeScreenshot && !awaitRedraw) {
                DevServerCaptureHandler.captureInlineScreenshotSync(spec.captureOptions)
            } else {
                null
            }
            formatWaitResponse(matched, elapsedMs, snap, screenshot)
        }
        is PlatformAuditOutcome.Unsupported -> DevServerRouter.errorResponse(501, "Not Implemented", outcome.reason)
        is PlatformAuditOutcome.Error -> DevServerRouter.errorResponse(500, "Internal Server Error", outcome.reason)
    }

    private suspend fun buildWaitResponse(
        matched: Boolean,
        elapsedMs: Long,
        snapshot: SemanticScreenSnapshot?,
        spec: DevServerWaitAndSelectorHelper.WaitConditionSpec,
        awaitRedraw: Boolean
    ): HttpFrameCodec.HttpResponse {
        val screenshot = if (matched && spec.includeScreenshot) {
            DevServerCaptureHandler.captureInlineScreenshot(spec.captureOptions, awaitRedraw)
        } else {
            null
        }
        return formatWaitResponse(matched, elapsedMs, snapshot, screenshot)
    }

    private fun formatWaitResponse(
        matched: Boolean,
        elapsedMs: Long,
        snapshot: SemanticScreenSnapshot?,
        screenshot: Pair<String, String>?
    ): HttpFrameCodec.HttpResponse {
        val body = buildJsonObject {
            put("matched", matched)
            put("elapsed_ms", elapsedMs)
            if (!matched) put("error", "Timed out waiting for condition after ${elapsedMs}ms")
            if (snapshot != null) {
                put("screen", DevServerRouter.json.encodeToJsonElement(SemanticScreenSnapshot.serializer(), snapshot))
            }
            if (screenshot != null) {
                put("screenshot_base64", screenshot.first)
                put("screenshot_mime_type", screenshot.second)
            }
        }.toString()
        return if (matched) DevServerRouter.okJson(body) else HttpFrameCodec.HttpResponse(408, "Request Timeout", body)
    }
}
