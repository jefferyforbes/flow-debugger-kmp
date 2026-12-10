package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.controller.PlatformLock
import com.jefferyforbes.flowdebugger.inspector.CaptureFormat
import com.jefferyforbes.flowdebugger.inspector.PlatformScreenCapture
import com.jefferyforbes.flowdebugger.inspector.PlatformSettlementMonitor
import com.jefferyforbes.flowdebugger.inspector.ScreenCaptureOptions
import com.jefferyforbes.flowdebugger.inspector.ScreenCaptureOutcome
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Handles `/v1/capture` and inline screenshot capture with serialized overlay mutations
 * and per-capture pull-tab suppression tokens.
 */
internal object DevServerCaptureHandler {

    private val captureMutex = Mutex()
    private val tokenLock = PlatformLock()
    private var suppressionSeq: Long = 0L

    private data class OverlaySnapshot(
        val layoutBounds: Boolean,
        val touchBounds: Boolean,
        val minTouchDp: Int,
        val suppressedPullTabToken: String?
    )

    private fun nextSuppressionToken(): String = tokenLock.withLock {
        suppressionSeq += 1L
        "devserver_capture_$suppressionSeq"
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun captureInlineScreenshotIfRequested(
        query: Map<String, String>,
        bodyObj: JsonObject?
    ): Pair<String, String>? {
        val include = DevServerRouter.bodyBool(bodyObj, "include_screenshot")
            ?: query["include_screenshot"]?.toBooleanStrictOrNull()
            ?: false
        if (!include) return null
        return captureInlineScreenshotSync(DevServerWaitAndSelectorHelper.parseCaptureOptionsFromObj(bodyObj, query))
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun captureInlineScreenshotSync(options: ScreenCaptureOptions): Pair<String, String>? {
        val cleanQuery = mapOf("bounds" to "false", "touch" to "false", "keep_overlays" to "false")
        val (prior, _) = applyCaptureQueryOverlays(cleanQuery)
        return try {
            when (val outcome = PlatformScreenCapture.capturePng(options)) {
                is ScreenCaptureOutcome.Captured -> Base64.encode(outcome.pngBytes) to outcome.format.mimeType
                else -> null
            }
        } finally {
            restoreOverlayState(prior, restoreOverlays = true)
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun captureInlineScreenshot(
        options: ScreenCaptureOptions,
        awaitOverlayRedraw: Boolean
    ): Pair<String, String>? = captureMutex.withLock {
        val cleanQuery = mapOf("bounds" to "false", "touch" to "false", "keep_overlays" to "false")
        val (prior, mutated) = applyCaptureQueryOverlays(cleanQuery)
        try {
            if (mutated && awaitOverlayRedraw) {
                PlatformSettlementMonitor.awaitSettled(timeoutMs = 120L, minQuietFrames = 1)
            }
            when (val outcome = PlatformScreenCapture.capturePng(options)) {
                is ScreenCaptureOutcome.Captured -> Base64.encode(outcome.pngBytes) to outcome.format.mimeType
                else -> null
            }
        } finally {
            restoreOverlayState(prior, restoreOverlays = true)
        }
    }

    fun handleCaptureSync(query: Map<String, String>): HttpFrameCodec.HttpResponse {
        val (prior, _) = applyCaptureQueryOverlays(query)
        val keepOverlays = query["keep_overlays"]?.toBooleanStrictOrNull() ?: false
        return try {
            encodeCaptureOutcome(PlatformScreenCapture.capturePng(parseCaptureOptions(query)))
        } finally {
            restoreOverlayState(prior, restoreOverlays = !keepOverlays)
        }
    }

    suspend fun handleCapture(
        query: Map<String, String>,
        awaitOverlayRedraw: Boolean
    ): HttpFrameCodec.HttpResponse = captureMutex.withLock {
        val (prior, mutated) = applyCaptureQueryOverlays(query)
        val keepOverlays = query["keep_overlays"]?.toBooleanStrictOrNull() ?: false
        try {
            if (mutated && awaitOverlayRedraw) {
                PlatformSettlementMonitor.awaitSettled(timeoutMs = 120L, minQuietFrames = 1)
            }
            encodeCaptureOutcome(PlatformScreenCapture.capturePng(parseCaptureOptions(query)))
        } finally {
            restoreOverlayState(prior, restoreOverlays = !keepOverlays)
        }
    }

    fun parseCaptureOptions(query: Map<String, String>): ScreenCaptureOptions = ScreenCaptureOptions(
        scale = query["scale"]?.toFloatOrNull() ?: 1.0f,
        format = CaptureFormat.fromWireName(query["format"]),
        quality = query["quality"]?.toIntOrNull() ?: 85
    )

    private fun applyCaptureQueryOverlays(query: Map<String, String>): Pair<OverlaySnapshot, Boolean> {
        val priorBounds = FlowDebuggerController.isLayoutBoundsEnabled.value
        val priorTouch = FlowDebuggerController.isTouchTargetOverlayEnabled.value
        val priorMinTouch = FlowDebuggerController.minTouchTargetDp.value
        val bounds = query["bounds"]?.toBooleanStrictOrNull()
        val touch = query["touch"]?.toBooleanStrictOrNull()
        val minTouch = query["min_touch"]?.toIntOrNull()?.takeIf { it > 0 }
        val keepPullTab = query["keep_pull_tab"]?.toBooleanStrictOrNull() ?: false
        var mutated = false
        if (minTouch != null && minTouch != priorMinTouch) {
            FlowDebuggerController.setMinTouchTargetDp(minTouch)
            mutated = true
        }
        if (bounds != null && bounds != priorBounds) {
            FlowDebuggerController.setLayoutBoundsEnabled(bounds)
            mutated = true
        }
        if (touch != null && touch != priorTouch) {
            FlowDebuggerController.setTouchTargetOverlayEnabled(touch)
            mutated = true
        }
        val token = if (!keepPullTab) {
            nextSuppressionToken().also {
                FlowDebuggerController.beginPullTabSuppression(it, ttlMs = 5_000L)
                mutated = true
            }
        } else {
            null
        }
        return OverlaySnapshot(priorBounds, priorTouch, priorMinTouch, token) to mutated
    }

    private fun restoreOverlayState(prior: OverlaySnapshot, restoreOverlays: Boolean) {
        prior.suppressedPullTabToken?.let { FlowDebuggerController.endPullTabSuppression(it) }
        if (restoreOverlays) {
            FlowDebuggerController.setLayoutBoundsEnabled(prior.layoutBounds)
            FlowDebuggerController.setTouchTargetOverlayEnabled(prior.touchBounds)
            FlowDebuggerController.setMinTouchTargetDp(prior.minTouchDp)
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun encodeCaptureOutcome(outcome: ScreenCaptureOutcome): HttpFrameCodec.HttpResponse = when (outcome) {
        is ScreenCaptureOutcome.Captured -> DevServerRouter.okJson(
            buildJsonObject {
                put("format", outcome.format.wireName)
                put("mime_type", outcome.format.mimeType)
                put("encoding", "base64")
                put("width_px", outcome.widthPx)
                put("height_px", outcome.heightPx)
                put("byte_count", outcome.pngBytes.size)
                put("data", Base64.encode(outcome.pngBytes))
            }.toString()
        )
        is ScreenCaptureOutcome.Unsupported -> DevServerRouter.errorResponse(501, "Not Implemented", outcome.reason)
        is ScreenCaptureOutcome.Error -> DevServerRouter.errorResponse(500, "Internal Server Error", outcome.reason)
    }
}
