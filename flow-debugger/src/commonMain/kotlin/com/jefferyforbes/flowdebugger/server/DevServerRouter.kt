package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.faults.FaultRegistry
import com.jefferyforbes.flowdebugger.inspector.CaptureFormat
import com.jefferyforbes.flowdebugger.inspector.PlatformScreenCapture
import com.jefferyforbes.flowdebugger.inspector.PlatformSettlementMonitor
import com.jefferyforbes.flowdebugger.inspector.ScreenCaptureOptions
import com.jefferyforbes.flowdebugger.inspector.ScreenCaptureOutcome
import com.jefferyforbes.flowdebugger.inspector.SemanticOracleDetector
import com.jefferyforbes.flowdebugger.inspector.SemanticScreenSnapshotBuilder
import com.jefferyforbes.flowdebugger.model.ActAndSettleResult
import com.jefferyforbes.flowdebugger.model.EnvOverrideState
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerEnvOverride
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.SemanticScreenSnapshot
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEvent
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Shared HTTP/JSON router for Flow Debugger's embedded loopback DevServer across Desktop,
 * iOS Simulator, and Android targets.
 */
object DevServerRouter {

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        isLenient = true
    }

    @Serializable
    internal data class DevServerHealthPayload(
        val status: String,
        val protocol: Int,
        val platform: String,
        @SerialName("active_screen") val activeScreen: String,
        @SerialName("supports_layout_audit") val supportsLayoutAudit: Boolean,
        @SerialName("supports_action_steps") val supportsActionSteps: Boolean,
        @SerialName("default_min_touch_target_dp") val defaultMinTouchTargetDp: Int
    )

    @Serializable
    internal data class ActivePresetPayload(
        val id: String,
        val name: String,
        val currentStep: Int,
        val totalSteps: Int
    )

    @Serializable
    internal data class DevServerStatusPayload(
        val isOpen: Boolean,
        val playbackState: String,
        val activePreset: ActivePresetPayload,
        val delaySeconds: Int,
        val activeScreen: String,
        val touchBoundsOverlay: Boolean,
        val layoutBoundsOverlay: Boolean,
        val lastAuditViolations: Int,
        val lastError: String?,
        val isKeepScreenOn: Boolean,
        val activeScenario: String?,
        val activeStateToggles: Map<String, Boolean>,
        val activeStateExtras: Map<String, String>,
        val minTouchTargetDp: Int,
        val isPullTabSuppressed: Boolean
    )

    internal suspend fun handleRawBytesSuspend(readChunk: (ByteArray) -> Int, expectedToken: String): ByteArray =
        handleConnectionFrameSuspend(readChunk, expectedToken, allowKeepAlive = false).first

    internal suspend fun handleConnectionFrameSuspend(
        readChunk: (ByteArray) -> Int,
        expectedToken: String,
        allowKeepAlive: Boolean = true
    ): Pair<ByteArray, Boolean> {
        var keepAlive = false
        val response = when (val parsed = HttpFrameCodec.readRequest(readChunk)) {
            is HttpFrameCodec.ParseOutcome.Error -> errorResponse(parsed.statusCode, statusTextFor(parsed.statusCode), parsed.message)
            is HttpFrameCodec.ParseOutcome.Parsed -> {
                keepAlive = allowKeepAlive && parsed.request.headers["connection"]?.lowercase() == "keep-alive"
                handleRequestSuspend(parsed.request, expectedToken)
            }
        }
        return HttpFrameCodec.formatResponse(response, keepAlive) to keepAlive
    }

    internal suspend fun handleRequestSuspend(
        request: HttpFrameCodec.HttpRequest,
        expectedToken: String
    ): HttpFrameCodec.HttpResponse {
        val authError = authorizeRequest(request, expectedToken)
        if (authError != null) return authError
        if (request.method == "GET" && request.path == "/v1/health") return handleHealth()
        return try {
            when ("${request.method} ${request.path}") {
                "GET /v1/screen" -> handleScreen(request.query, awaitOverlayRedraw = true)
                "GET /v1/waitForIdle" -> handleWaitForIdle(request.query)
                "POST /v1/wait" -> handleWait(request, allowPolling = true)
                "POST /v1/act" -> handleAct(request, awaitSettlement = true)
                "POST /v1/act/batch" -> handleActBatch(request, awaitSettlement = true)
                "GET /v1/capture" -> handleCapture(request.query, awaitOverlayRedraw = true)
                else -> dispatchAuthenticatedRoute(request)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val formatted = formatUnhandledThrowable(t)
            FlowDebuggerController.reportError(formatted)
            val errMsg = "${t::class.simpleName ?: "Throwable"}: ${t.message ?: "Unhandled DevServer exception"}"
            HttpFrameCodec.HttpResponse(
                statusCode = 500,
                statusText = "Internal Server Error",
                bodyJson = buildJsonObject {
                    put("error", errMsg)
                    put("stack_trace", formatted)
                }.toString()
            )
        }
    }

    private fun formatUnhandledThrowable(t: Throwable): String {
        val typeName = t::class.simpleName ?: "Throwable"
        val message = t.message ?: "Unhandled DevServer exception"
        val topFrames = t.stackTraceToString().lineSequence().take(25).joinToString("\n")
        return "$typeName: $message\n$topFrames"
    }

    internal fun handleRequest(
        request: HttpFrameCodec.HttpRequest,
        expectedToken: String
    ): HttpFrameCodec.HttpResponse {
        if (request.method == "GET" && request.path == "/v1/health") {
            return handleHealth()
        }
        val authError = authorizeRequest(request, expectedToken)
        if (authError != null) return authError
        return dispatchAuthenticatedRoute(request)
    }

    private fun authorizeRequest(
        request: HttpFrameCodec.HttpRequest,
        expectedToken: String
    ): HttpFrameCodec.HttpResponse? {
        if (request.method == "GET" && request.path == "/v1/health") return null
        val providedToken = request.headers["x-flowdebugger-token"].orEmpty()
        return if (!constantTimeEquals(providedToken, expectedToken)) {
            errorResponse(401, "Unauthorized", "Missing or invalid X-FlowDebugger-Token")
        } else {
            null
        }
    }

    private val SIMPLE_PLAYBACK_ROUTES = setOf("play", "pause", "stop", "next", "prev", "toggle")

    private fun dispatchAuthenticatedRoute(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val key = "${request.method} ${request.path}"
        if (request.method == "POST" && request.path.startsWith("/v1/playback/")) {
            val action = request.path.removePrefix("/v1/playback/")
            if (action in SIMPLE_PLAYBACK_ROUTES) return dispatchPlaybackSlug(action)
        }
        return when (key) {
            "GET /v1/status" -> okJson(buildStatusJson())
            "GET /v1/audit" -> handleAudit(request.query)
            "GET /v1/screen" -> handleScreenSync(request.query)
            "POST /v1/manifest" -> handleManifest(request.body)
            "POST /v1/step" -> handleStep(request.body)
            "POST /v1/clear-toggles" -> okCommand("clear_toggles") { FlowDebuggerController.clearScenarioState() }
            else -> dispatchConfigRoute(key, request)
        }
    }

    private fun dispatchPlaybackSlug(action: String): HttpFrameCodec.HttpResponse = when (action) {
        "play" -> okCommand("play") { FlowDebuggerController.play() }
        "pause" -> okCommand("pause") { FlowDebuggerController.pause() }
        "stop" -> okCommand("stop") { FlowDebuggerController.stop() }
        "next" -> okCommand("next") { FlowDebuggerController.stepNext() }
        "prev" -> okCommand("prev") { FlowDebuggerController.stepPrevious() }
        else -> okCommand("toggle") { FlowDebuggerController.toggle() }
    }

    private fun dispatchConfigRoute(key: String, request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse =
        when (key) {
            "POST /v1/preset" -> handlePreset(request)
            "POST /v1/delay" -> handleDelay(request)
            "POST /v1/overlay" -> handleOverlay(request)
            "POST /v1/scenario" -> handleScenario(request)
            "POST /v1/state-toggle" -> handleStateToggle(request)
            "POST /v1/act" -> handleActSync(request)
            "POST /v1/act/batch" -> handleActBatchSync(request)
            "POST /v1/wait" -> handleWaitSync(request)
            "GET /v1/capture" -> handleCaptureSync(request.query)
            else -> dispatchObservabilityRoute(key, request)
        }

    private fun dispatchObservabilityRoute(key: String, request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse =
        when (key) {
            "GET /v1/faults" -> buildFaultsResponse()
            "POST /v1/faults" -> handleFaults(request)
            "GET /v1/events" -> handleEvents(request.query)
            "POST /v1/events/clear" -> okCommand("clear_events") { TelemetryRingBuffer.clear() }
            "GET /v1/env" -> okJson(json.encodeToString(EnvOverrideState.serializer(), FlowDebuggerEnvOverride.current()))
            "POST /v1/env" -> handleEnv(request)
            else -> errorResponse(404, "Not Found", "Unknown endpoint '$key'")
        }

    private fun handleHealth(): HttpFrameCodec.HttpResponse {
        val caps = PlatformDispatcher.capabilities()
        val payload = DevServerHealthPayload(
            status = "ok",
            protocol = 1,
            platform = caps.platformName,
            activeScreen = FlowDebuggerController.activeScreenName.value,
            supportsLayoutAudit = caps.supportsLayoutAudit,
            supportsActionSteps = caps.supportsActionSteps,
            defaultMinTouchTargetDp = caps.defaultMinTouchTargetDp
        )
        return okJson(json.encodeToString(DevServerHealthPayload.serializer(), payload))
    }

    private fun handleAudit(query: Map<String, String>): HttpFrameCodec.HttpResponse {
        val minTouch = resolveMinTouch(query)
        return when (val outcome = PlatformDispatcher.auditLayoutOutcome(minTouch)) {
            is PlatformAuditOutcome.Supported -> {
                FlowDebuggerController.updateLastAuditReport(outcome.report)
                okJson(json.encodeToString(LayoutAuditReport.serializer(), outcome.report))
            }
            is PlatformAuditOutcome.Unsupported ->
                errorResponse(501, "Not Implemented", outcome.reason)
            is PlatformAuditOutcome.Error ->
                errorResponse(500, "Internal Server Error", outcome.reason)
        }
    }

    private fun handleScreenSync(query: Map<String, String>): HttpFrameCodec.HttpResponse =
        buildScreenResponse(query, screenshot = captureInlineScreenshotIfRequested(query, bodyObj = null))

    private suspend fun handleScreen(
        query: Map<String, String>,
        awaitOverlayRedraw: Boolean
    ): HttpFrameCodec.HttpResponse {
        val includeScreenshot = query["include_screenshot"]?.toBooleanStrictOrNull() == true
        val screenshot = if (includeScreenshot) {
            captureInlineScreenshot(parseCaptureOptions(query), awaitOverlayRedraw)
        } else {
            null
        }
        return buildScreenResponse(query, screenshot)
    }

    private fun buildScreenResponse(
        query: Map<String, String>,
        screenshot: Pair<String, String>?
    ): HttpFrameCodec.HttpResponse {
        val minTouch = resolveMinTouch(query)
        val interactiveOnly = query["interactive_only"]?.toBooleanStrictOrNull() ?: false
        return when (val outcome = PlatformDispatcher.auditLayoutOutcome(minTouch)) {
            is PlatformAuditOutcome.Supported -> {
                FlowDebuggerController.updateLastAuditReport(outcome.report)
                val fullSnapshot = SemanticScreenSnapshotBuilder.fromReport(outcome.report, interactiveOnly = false)
                FlowDebuggerController.cacheScreenSnapshot(
                    minTouch,
                    FlowDebuggerController.activeScreenName.value,
                    fullSnapshot,
                    PlatformSettlementMonitor.captureLayoutSignature()
                )
                val baseSnapshot = if (interactiveOnly) {
                    SemanticScreenSnapshotBuilder.fromReport(outcome.report, interactiveOnly = true)
                } else {
                    fullSnapshot
                }
                val responseSnapshot = if (screenshot != null) {
                    baseSnapshot.copy(screenshotBase64 = screenshot.first, screenshotMimeType = screenshot.second)
                } else {
                    baseSnapshot
                }
                okJson(json.encodeToString(SemanticScreenSnapshot.serializer(), responseSnapshot))
            }
            is PlatformAuditOutcome.Unsupported ->
                errorResponse(501, "Not Implemented", outcome.reason)
            is PlatformAuditOutcome.Error ->
                errorResponse(500, "Internal Server Error", outcome.reason)
        }
    }

    private data class ParsedActPayload(
        val step: FlowStep,
        val timeoutMs: Long,
        val minQuietFrames: Int,
        val minTouch: Int,
        val diffOnly: Boolean,
        val includeScreenshot: Boolean,
        val captureOptions: ScreenCaptureOptions,
        val includeEvents: Boolean = false
    )

    private sealed interface ActParseOutcome {
        data class Valid(val payload: ParsedActPayload) : ActParseOutcome
        data class MissingElement(val reason: String) : ActParseOutcome
        data object Invalid : ActParseOutcome
    }

    private fun parseActPayload(request: HttpFrameCodec.HttpRequest): ActParseOutcome {
        val bodyObj = parseBodyObject(request.body) ?: return ActParseOutcome.Invalid
        val minTouch = resolveIntOption(bodyObj, request.query, "min_touch", FlowDebuggerController.minTouchTargetDp.value)
            .coerceAtLeast(1)
        val step = when (val resolution = DevServerWaitAndSelectorHelper.resolveStepFromObject(bodyObj, minTouch, json)) {
            is DevServerWaitAndSelectorHelper.StepResolution.Resolved -> resolution.step
            is DevServerWaitAndSelectorHelper.StepResolution.MissingElement ->
                return ActParseOutcome.MissingElement(resolution.reason)
            DevServerWaitAndSelectorHelper.StepResolution.InvalidPayload -> return ActParseOutcome.Invalid
        }
        return ActParseOutcome.Valid(buildParsedActPayload(step, bodyObj, request.query, minTouch))
    }

    private fun buildParsedActPayload(
        step: FlowStep,
        bodyObj: JsonObject,
        query: Map<String, String>,
        minTouch: Int,
    ): ParsedActPayload {
        val timeoutMs = resolveLongOption(bodyObj, query, "timeout_ms", 1_500L).coerceIn(50L, 3_500L)
        val minQuiet = resolveIntOption(bodyObj, query, "min_quiet_frames", 2).coerceIn(1, 5)
        val diffOnly = resolveBoolOption(bodyObj, query, "diff_only", false)
        val includeScreenshot = resolveBoolOption(bodyObj, query, "include_screenshot", false)
        val includeEvents = resolveBoolOption(bodyObj, query, "include_events", false)
        val captureOptions = DevServerWaitAndSelectorHelper.parseCaptureOptionsFromObj(bodyObj, query)
        return ParsedActPayload(step, timeoutMs, minQuiet, minTouch, diffOnly, includeScreenshot, captureOptions, includeEvents)
    }

    private fun resolveLongOption(bodyObj: JsonObject, query: Map<String, String>, key: String, default: Long): Long =
        bodyInt(bodyObj, key)?.toLong() ?: query[key]?.toLongOrNull() ?: default

    private fun handleActSync(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse =
        when (val outcome = parseActPayload(request)) {
            is ActParseOutcome.Valid -> executeAct(outcome.payload, settled = true)
            is ActParseOutcome.MissingElement -> errorResponse(422, "Unprocessable Entity", outcome.reason)
            ActParseOutcome.Invalid -> errorResponse(400, "Bad Request", "Invalid FlowStep or act payload")
        }

    private suspend fun handleWaitForIdle(query: Map<String, String>): HttpFrameCodec.HttpResponse {
        val timeoutMs = query["timeoutMs"]?.toLongOrNull()?.coerceIn(50L, 30_000L) ?: 5_000L
        val minQuietFrames = query["minQuietFrames"]?.toIntOrNull()?.coerceIn(1, 10) ?: 2
        val mark = TimeSource.Monotonic.markNow()
        val idle = PlatformSettlementMonitor.awaitSettled(timeoutMs, minQuietFrames)
        val elapsedMs = mark.elapsedNow().inWholeMilliseconds
        return okJson(
            buildJsonObject {
                put("idle", idle)
                put("elapsed_ms", elapsedMs)
                put("min_quiet_frames", minQuietFrames)
            }.toString()
        )
    }

    private fun handleWaitSync(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = parseBodyObject(request.body)
            ?: return errorResponse(400, "Bad Request", "Invalid wait payload")
        val spec = DevServerWaitAndSelectorHelper.parseWaitConditionSpec(
            bodyObj,
            FlowDebuggerController.minTouchTargetDp.value
        )
        if (!DevServerWaitAndSelectorHelper.hasPredicate(spec)) {
            return errorResponse(400, "Bad Request", "Wait request requires at least one condition")
        }
        return evaluateWaitProbeOnce(spec, baselineFingerprint = null, elapsedMs = 0L, awaitRedraw = false)
    }

    private sealed interface WaitPollResult {
        data class Matched(val snapshot: SemanticScreenSnapshot) : WaitPollResult
        data class Pending(val snapshot: SemanticScreenSnapshot, val fingerprint: String) : WaitPollResult
        data class Failed(val response: HttpFrameCodec.HttpResponse) : WaitPollResult
    }

    private suspend fun handleWait(
        request: HttpFrameCodec.HttpRequest,
        allowPolling: Boolean
    ): HttpFrameCodec.HttpResponse {
        val bodyObj = parseBodyObject(request.body)
            ?: return errorResponse(400, "Bad Request", "Invalid wait payload")
        val spec = DevServerWaitAndSelectorHelper.parseWaitConditionSpec(
            bodyObj,
            FlowDebuggerController.minTouchTargetDp.value
        )
        if (!DevServerWaitAndSelectorHelper.hasPredicate(spec)) {
            return errorResponse(400, "Bad Request", "Wait request requires at least one condition")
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
        is PlatformAuditOutcome.Unsupported -> WaitPollResult.Failed(errorResponse(501, "Not Implemented", outcome.reason))
        is PlatformAuditOutcome.Error -> WaitPollResult.Failed(errorResponse(500, "Internal Server Error", outcome.reason))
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
                captureInlineScreenshotSync(spec.captureOptions)
            } else {
                null
            }
            formatWaitResponse(matched, elapsedMs, snap, screenshot)
        }
        is PlatformAuditOutcome.Unsupported -> errorResponse(501, "Not Implemented", outcome.reason)
        is PlatformAuditOutcome.Error -> errorResponse(500, "Internal Server Error", outcome.reason)
    }

    private suspend fun buildWaitResponse(
        matched: Boolean,
        elapsedMs: Long,
        snapshot: SemanticScreenSnapshot?,
        spec: DevServerWaitAndSelectorHelper.WaitConditionSpec,
        awaitRedraw: Boolean
    ): HttpFrameCodec.HttpResponse {
        val screenshot = if (matched && spec.includeScreenshot) {
            captureInlineScreenshot(spec.captureOptions, awaitRedraw)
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
                put("screen", json.encodeToJsonElement(SemanticScreenSnapshot.serializer(), snapshot))
            }
            if (screenshot != null) {
                put("screenshot_base64", screenshot.first)
                put("screenshot_mime_type", screenshot.second)
            }
        }.toString()
        return if (matched) okJson(body) else HttpFrameCodec.HttpResponse(408, "Request Timeout", body)
    }

    private suspend fun handleAct(
        request: HttpFrameCodec.HttpRequest,
        awaitSettlement: Boolean
    ): HttpFrameCodec.HttpResponse {
        val parsed = when (val outcome = parseActPayload(request)) {
            is ActParseOutcome.Valid -> outcome.payload
            is ActParseOutcome.MissingElement -> return errorResponse(422, "Unprocessable Entity", outcome.reason)
            ActParseOutcome.Invalid -> return errorResponse(400, "Bad Request", "Invalid FlowStep or act payload")
        }
        val preSnapshot = captureSnapshotOrEmpty(parsed.minTouch)
        val beforeSeq = TelemetryRingBuffer.latestSeq()
        val actMark = TimeSource.Monotonic.markNow()
        return when (val outcome = PlatformDispatcher.dispatchStepOutcome(parsed.step)) {
            PlatformDispatchOutcome.Dispatched ->
                completeDispatchedAct(parsed, awaitSettlement, preSnapshot, beforeSeq, actMark)
            is PlatformDispatchOutcome.Unsupported -> errorResponse(501, "Not Implemented", outcome.reason)
            is PlatformDispatchOutcome.Failed -> errorResponse(422, "Unprocessable Entity", outcome.reason)
        }
    }

    private suspend fun completeDispatchedAct(
        parsed: ParsedActPayload,
        awaitSettlement: Boolean,
        preSnapshot: SemanticScreenSnapshot,
        beforeSeq: Long,
        actMark: TimeSource.Monotonic.ValueTimeMark
    ): HttpFrameCodec.HttpResponse {
        FlowDebuggerController.invalidateScreenSnapshotCache()
        val settled = if (awaitSettlement) {
            PlatformSettlementMonitor.awaitSettled(parsed.timeoutMs, parsed.minQuietFrames)
        } else {
            true
        }
        val settleDurationMs = actMark.elapsedNow().inWholeMilliseconds
        TelemetryRingBuffer.record(
            kind = TelemetryEventKind.FrameMetrics,
            name = "act:${parsed.step.name}",
            durationMs = settleDurationMs,
            attributes = mapOf("settled" to settled.toString())
        )
        val postOutcome = PlatformDispatcher.auditLayoutOutcome(parsed.minTouch)
        val screenshot = captureOptionalActScreenshot(parsed)
        val actEvents = TelemetryRingBuffer.query(sinceSeq = beforeSeq)
        val meta = ActResponseMeta(
            diffOnly = parsed.diffOnly,
            screenshot = screenshot,
            settleDurationMs = settleDurationMs,
            events = if (parsed.includeEvents) actEvents else emptyList(),
            step = parsed.step,
            oracleEvents = actEvents
        )
        return buildActResponse(parsed.step.name, settled, preSnapshot, postOutcome, meta)
    }

    private suspend fun captureOptionalActScreenshot(parsed: ParsedActPayload): Pair<String, String>? =
        if (parsed.includeScreenshot) captureInlineScreenshot(parsed.captureOptions, awaitOverlayRedraw = true) else null

    private fun executeAct(parsed: ParsedActPayload, settled: Boolean): HttpFrameCodec.HttpResponse {
        val preSnapshot = captureSnapshotOrEmpty(parsed.minTouch)
        val beforeSeq = TelemetryRingBuffer.latestSeq()
        val actMark = TimeSource.Monotonic.markNow()
        return when (val outcome = PlatformDispatcher.dispatchStepOutcome(parsed.step)) {
            PlatformDispatchOutcome.Dispatched -> {
                FlowDebuggerController.invalidateScreenSnapshotCache()
                val settleDurationMs = actMark.elapsedNow().inWholeMilliseconds
                val postOutcome = PlatformDispatcher.auditLayoutOutcome(parsed.minTouch)
                val screenshot = if (parsed.includeScreenshot) captureInlineScreenshotSync(parsed.captureOptions) else null
                val actEvents = TelemetryRingBuffer.query(sinceSeq = beforeSeq)
                val meta = ActResponseMeta(
                    diffOnly = parsed.diffOnly,
                    screenshot = screenshot,
                    settleDurationMs = settleDurationMs,
                    events = if (parsed.includeEvents) actEvents else emptyList(),
                    step = parsed.step,
                    oracleEvents = actEvents
                )
                buildActResponse(parsed.step.name, settled, preSnapshot, postOutcome, meta)
            }
            is PlatformDispatchOutcome.Unsupported -> errorResponse(501, "Not Implemented", outcome.reason)
            is PlatformDispatchOutcome.Failed -> errorResponse(422, "Unprocessable Entity", outcome.reason)
        }
    }

    private data class ParsedBatchPayload(
        val stepObjects: List<JsonObject>,
        val stopOnFailure: Boolean,
        val settleBetweenSteps: Boolean,
        val timeoutMs: Long,
        val minQuietFrames: Int,
        val minTouch: Int,
        val diffOnly: Boolean,
        val includeScreenshot: Boolean,
        val captureOptions: ScreenCaptureOptions,
        val includeEvents: Boolean = false
    )

    private fun parseBatchPayload(request: HttpFrameCodec.HttpRequest): ParsedBatchPayload? {
        val bodyObj = parseBodyObject(request.body) ?: return null
        val stepsElement = bodyObj["steps"] as? JsonArray ?: return null
        if (stepsElement.isEmpty() || stepsElement.size > 20) return null
        val stepObjects = stepsElement.mapNotNull { it as? JsonObject }
        if (stepObjects.size != stepsElement.size) return null
        return ParsedBatchPayload(
            stepObjects = stepObjects,
            stopOnFailure = bodyBool(bodyObj, "stop_on_failure") ?: true,
            settleBetweenSteps = bodyBool(bodyObj, "settle_between_steps") ?: true,
            timeoutMs = resolveIntOption(bodyObj, request.query, "timeout_ms", 1_500).toLong().coerceIn(50L, 3_500L),
            minQuietFrames = resolveIntOption(bodyObj, request.query, "min_quiet_frames", 2).coerceIn(1, 5),
            minTouch = resolveIntOption(bodyObj, request.query, "min_touch", FlowDebuggerController.minTouchTargetDp.value).coerceAtLeast(1),
            diffOnly = resolveBoolOption(bodyObj, request.query, "diff_only", false),
            includeScreenshot = resolveBoolOption(bodyObj, request.query, "include_screenshot", false),
            captureOptions = DevServerWaitAndSelectorHelper.parseCaptureOptionsFromObj(bodyObj, request.query),
            includeEvents = resolveBoolOption(bodyObj, request.query, "include_events", false)
        )
    }

    private fun resolveIntOption(obj: JsonObject, query: Map<String, String>, key: String, default: Int): Int =
        bodyInt(obj, key) ?: query[key]?.toIntOrNull() ?: default

    private fun resolveBoolOption(obj: JsonObject, query: Map<String, String>, key: String, default: Boolean): Boolean =
        bodyBool(obj, key) ?: query[key]?.toBooleanStrictOrNull() ?: default

    private data class BatchStepOutcome(
        val stepName: String,
        val dispatched: Boolean,
        val settled: Boolean,
        val entry: JsonObject
    )

    private data class BatchRunSummary(
        val lastStepName: String,
        val allDispatched: Boolean,
        val lastSettled: Boolean,
        val stepResults: List<JsonObject>,
        val invalidIndex: Int? = null
    )

    private data class BatchResponseContext(
        val summary: BatchRunSummary,
        val preSnapshot: SemanticScreenSnapshot,
        val parsed: ParsedBatchPayload,
        val screenshot: Pair<String, String>?,
        val settleDurationMs: Long,
        val events: List<TelemetryEvent>
    )

    private fun handleActBatchSync(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val parsed = parseBatchPayload(request)
            ?: return errorResponse(400, "Bad Request", "Invalid batch payload (expected 1..20 steps)")
        val preSnapshot = captureSnapshotOrEmpty(parsed.minTouch)
        val beforeSeq = TelemetryRingBuffer.latestSeq()
        val batchMark = TimeSource.Monotonic.markNow()
        val summary = runBatchStepsSync(parsed)
        summary.invalidIndex?.let { return errorResponse(400, "Bad Request", "Invalid step object at index $it") }
        val screenshot = if (parsed.includeScreenshot) captureInlineScreenshotSync(parsed.captureOptions) else null
        val events = if (parsed.includeEvents) TelemetryRingBuffer.query(sinceSeq = beforeSeq) else emptyList()
        return buildBatchActResponse(
            BatchResponseContext(summary, preSnapshot, parsed, screenshot, batchMark.elapsedNow().inWholeMilliseconds, events)
        )
    }

    private fun runBatchStepsSync(parsed: ParsedBatchPayload): BatchRunSummary {
        val stepResults = mutableListOf<JsonObject>()
        var allDispatched = true
        var lastStepName = "batch"
        for ((index, stepObj) in parsed.stepObjects.withIndex()) {
            val stepOutcome = executeSingleBatchStepSync(index, stepObj, parsed.minTouch)
                ?: return BatchRunSummary(lastStepName, false, true, stepResults, invalidIndex = index)
            lastStepName = stepOutcome.stepName
            stepResults += stepOutcome.entry
            if (!stepOutcome.dispatched) {
                allDispatched = false
                if (parsed.stopOnFailure) break
            }
        }
        return BatchRunSummary(lastStepName, allDispatched, true, stepResults)
    }

    private suspend fun handleActBatch(
        request: HttpFrameCodec.HttpRequest,
        awaitSettlement: Boolean
    ): HttpFrameCodec.HttpResponse {
        val parsed = parseBatchPayload(request)
            ?: return errorResponse(400, "Bad Request", "Invalid batch payload (expected 1..20 steps)")
        val preSnapshot = captureSnapshotOrEmpty(parsed.minTouch)
        val beforeSeq = TelemetryRingBuffer.latestSeq()
        val batchMark = TimeSource.Monotonic.markNow()
        val summary = runBatchStepsSuspend(parsed, awaitSettlement)
        summary.invalidIndex?.let { return errorResponse(400, "Bad Request", "Invalid step object at index $it") }
        val screenshot = if (parsed.includeScreenshot) {
            captureInlineScreenshot(parsed.captureOptions, awaitOverlayRedraw = true)
        } else {
            null
        }
        val events = if (parsed.includeEvents) TelemetryRingBuffer.query(sinceSeq = beforeSeq) else emptyList()
        return buildBatchActResponse(
            BatchResponseContext(summary, preSnapshot, parsed, screenshot, batchMark.elapsedNow().inWholeMilliseconds, events)
        )
    }

    private suspend fun runBatchStepsSuspend(
        parsed: ParsedBatchPayload,
        awaitSettlement: Boolean
    ): BatchRunSummary {
        val stepResults = mutableListOf<JsonObject>()
        var allDispatched = true
        var lastSettled = true
        var lastStepName = "batch"
        for ((index, stepObj) in parsed.stepObjects.withIndex()) {
            val stepOutcome = executeSingleBatchStepSuspend(index, stepObj, parsed, awaitSettlement)
                ?: return BatchRunSummary(lastStepName, false, lastSettled, stepResults, invalidIndex = index)
            lastStepName = stepOutcome.stepName
            lastSettled = stepOutcome.settled
            stepResults += stepOutcome.entry
            if (!stepOutcome.dispatched) {
                allDispatched = false
                if (parsed.stopOnFailure) break
            }
        }
        return BatchRunSummary(lastStepName, allDispatched, lastSettled, stepResults)
    }

    private fun executeSingleBatchStepSync(
        index: Int,
        stepObj: JsonObject,
        minTouch: Int
    ): BatchStepOutcome? {
        val step = when (val res = DevServerWaitAndSelectorHelper.resolveStepFromObject(stepObj, minTouch, json)) {
            is DevServerWaitAndSelectorHelper.StepResolution.Resolved -> res.step
            is DevServerWaitAndSelectorHelper.StepResolution.MissingElement ->
                return BatchStepOutcome("step_$index", false, true, batchErrorEntry(index, "step_$index", res.reason))
            DevServerWaitAndSelectorHelper.StepResolution.InvalidPayload -> return null
        }
        return when (val outcome = PlatformDispatcher.dispatchStepOutcome(step)) {
            PlatformDispatchOutcome.Dispatched -> {
                FlowDebuggerController.invalidateScreenSnapshotCache()
                BatchStepOutcome(step.name, true, true, batchSuccessEntry(index, step.name, settled = true))
            }
            is PlatformDispatchOutcome.Unsupported ->
                BatchStepOutcome(step.name, false, false, batchErrorEntry(index, step.name, outcome.reason))
            is PlatformDispatchOutcome.Failed ->
                BatchStepOutcome(step.name, false, false, batchErrorEntry(index, step.name, outcome.reason))
        }
    }

    private suspend fun executeSingleBatchStepSuspend(
        index: Int,
        stepObj: JsonObject,
        parsed: ParsedBatchPayload,
        awaitSettlement: Boolean
    ): BatchStepOutcome? {
        val step = when (val res = DevServerWaitAndSelectorHelper.resolveStepFromObject(stepObj, parsed.minTouch, json)) {
            is DevServerWaitAndSelectorHelper.StepResolution.Resolved -> res.step
            is DevServerWaitAndSelectorHelper.StepResolution.MissingElement ->
                return BatchStepOutcome("step_$index", false, false, batchErrorEntry(index, "step_$index", res.reason))
            DevServerWaitAndSelectorHelper.StepResolution.InvalidPayload -> return null
        }
        return when (val outcome = PlatformDispatcher.dispatchStepOutcome(step)) {
            PlatformDispatchOutcome.Dispatched -> {
                FlowDebuggerController.invalidateScreenSnapshotCache()
                val shouldSettle = awaitSettlement && (parsed.settleBetweenSteps || index == parsed.stepObjects.lastIndex)
                val settled = if (shouldSettle) PlatformSettlementMonitor.awaitSettled(parsed.timeoutMs, parsed.minQuietFrames) else true
                BatchStepOutcome(step.name, true, settled, batchSuccessEntry(index, step.name, settled))
            }
            is PlatformDispatchOutcome.Unsupported ->
                BatchStepOutcome(step.name, false, false, batchErrorEntry(index, step.name, outcome.reason))
            is PlatformDispatchOutcome.Failed ->
                BatchStepOutcome(step.name, false, false, batchErrorEntry(index, step.name, outcome.reason))
        }
    }

    private fun batchSuccessEntry(index: Int, name: String, settled: Boolean): JsonObject = buildJsonObject {
        put("index", index)
        put("name", name)
        put("dispatched", true)
        put("settled", settled)
    }

    private fun batchErrorEntry(index: Int, name: String, error: String): JsonObject = buildJsonObject {
        put("index", index)
        put("name", name)
        put("dispatched", false)
        put("error", error)
    }

    private fun buildBatchActResponse(
        ctx: BatchResponseContext
    ): HttpFrameCodec.HttpResponse = when (val postOutcome = PlatformDispatcher.auditLayoutOutcome(ctx.parsed.minTouch)) {
        is PlatformAuditOutcome.Supported -> {
            FlowDebuggerController.updateLastAuditReport(postOutcome.report)
            val afterSnapshot = SemanticScreenSnapshotBuilder.fromReport(postOutcome.report)
            FlowDebuggerController.cacheScreenSnapshot(
                afterSnapshot.targetThresholdDp,
                FlowDebuggerController.activeScreenName.value,
                afterSnapshot,
                PlatformSettlementMonitor.captureLayoutSignature()
            )
            val actResult = SemanticScreenSnapshotBuilder.buildActResult(
                stepName = ctx.summary.lastStepName,
                dispatched = ctx.summary.allDispatched,
                settled = ctx.summary.lastSettled,
                before = ctx.preSnapshot,
                after = afterSnapshot,
                options = SemanticScreenSnapshotBuilder.ActResultOptions(
                    diffOnly = ctx.parsed.diffOnly,
                    screenshotBase64 = ctx.screenshot?.first,
                    screenshotMimeType = ctx.screenshot?.second
                )
            ).copy(settleDurationMs = ctx.settleDurationMs, events = ctx.events)
            val actObj = json.encodeToJsonElement(ActAndSettleResult.serializer(), actResult)
            okJson(
                buildJsonObject {
                    put("stepsExecuted", ctx.summary.stepResults.size)
                    put("allDispatched", ctx.summary.allDispatched)
                    put("settled", ctx.summary.lastSettled)
                    put("stepResults", buildJsonArray { ctx.summary.stepResults.forEach { add(it) } })
                    put("result", actObj)
                }.toString()
            )
        }
        is PlatformAuditOutcome.Unsupported -> errorResponse(501, "Not Implemented", postOutcome.reason)
        is PlatformAuditOutcome.Error -> errorResponse(500, "Internal Server Error", postOutcome.reason)
    }

    private data class ActResponseMeta(
        val diffOnly: Boolean = false,
        val screenshot: Pair<String, String>? = null,
        val settleDurationMs: Long? = null,
        val events: List<TelemetryEvent> = emptyList(),
        val step: FlowStep? = null,
        val oracleEvents: List<TelemetryEvent> = events
    )

    private fun buildActResponse(
        stepName: String,
        settled: Boolean,
        preSnapshot: SemanticScreenSnapshot,
        postOutcome: PlatformAuditOutcome,
        meta: ActResponseMeta = ActResponseMeta()
    ): HttpFrameCodec.HttpResponse = when (postOutcome) {
        is PlatformAuditOutcome.Supported -> {
            FlowDebuggerController.updateLastAuditReport(postOutcome.report)
            val afterSnapshot = SemanticScreenSnapshotBuilder.fromReport(postOutcome.report)
            FlowDebuggerController.cacheScreenSnapshot(
                afterSnapshot.targetThresholdDp,
                FlowDebuggerController.activeScreenName.value,
                afterSnapshot,
                PlatformSettlementMonitor.captureLayoutSignature()
            )
            val oracleDefects = collectPostActOracleDefects(meta.step, settled, preSnapshot, afterSnapshot, meta.oracleEvents)
            val enrichedAfter = if (oracleDefects.isNotEmpty()) {
                afterSnapshot.copy(
                    defects = afterSnapshot.defects + oracleDefects,
                    layoutIssuesCount = afterSnapshot.layoutIssuesCount + oracleDefects.size
                )
            } else {
                afterSnapshot
            }
            val result = SemanticScreenSnapshotBuilder.buildActResult(
                stepName = stepName,
                dispatched = true,
                settled = settled,
                before = preSnapshot,
                after = enrichedAfter,
                options = SemanticScreenSnapshotBuilder.ActResultOptions(
                    diffOnly = meta.diffOnly,
                    screenshotBase64 = meta.screenshot?.first,
                    screenshotMimeType = meta.screenshot?.second
                )
            ).copy(settleDurationMs = meta.settleDurationMs, events = meta.events)
            okJson(json.encodeToString(ActAndSettleResult.serializer(), result))
        }
        is PlatformAuditOutcome.Unsupported -> errorResponse(501, "Not Implemented", postOutcome.reason)
        is PlatformAuditOutcome.Error -> errorResponse(500, "Internal Server Error", postOutcome.reason)
    }

    private fun collectPostActOracleDefects(
        step: FlowStep?,
        settled: Boolean,
        before: SemanticScreenSnapshot,
        after: SemanticScreenSnapshot,
        events: List<TelemetryEvent>
    ): List<SemanticScreenSnapshot.DefectSummary> {
        val out = mutableListOf<SemanticScreenSnapshot.DefectSummary>()
        if (step != null) {
            val targetLabel = step.selector?.testTag ?: step.selector?.resourceId ?: step.target.ifBlank { step.name }
            SemanticOracleDetector.detectDeadTap(
                stepType = step.type,
                targetId = targetLabel,
                beforeFingerprint = before.screenFingerprint,
                afterFingerprint = after.screenFingerprint,
                events = events
            )?.let(out::add)
        }
        SemanticOracleDetector.detectStuckLoading(settled, after)?.let(out::add)
        return out
    }

    private fun handleEvents(query: Map<String, String>): HttpFrameCodec.HttpResponse {
        val sinceSeq = query["since_seq"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val rawKind = query["kind"]?.takeIf { it.isNotBlank() }
        val kind = if (rawKind != null) {
            TelemetryRingBuffer.parseKindOrNull(rawKind)
                ?: return errorResponse(400, "Bad Request", "Unknown telemetry event kind '$rawKind'")
        } else {
            null
        }
        val limit = query["limit"]?.toIntOrNull()?.coerceIn(1, TelemetryRingBuffer.DEFAULT_CAPACITY) ?: 50
        val events = TelemetryRingBuffer.query(sinceSeq = sinceSeq, kind = kind, limit = limit)
        val payload = buildJsonObject {
            put("latest_seq", TelemetryRingBuffer.latestSeq())
            put("count", events.size)
            put("events", buildJsonArray {
                events.forEach { add(json.encodeToJsonElement(TelemetryEvent.serializer(), it)) }
            })
        }.toString()
        return okJson(payload)
    }

    private fun handleEnv(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = parseBodyObject(request.body)
        val reset = bodyBool(bodyObj, "reset") ?: false
        val base = if (reset) EnvOverrideState() else FlowDebuggerEnvOverride.current()
        val fontScale = (bodyObj?.get("font_scale") as? JsonPrimitive)?.contentOrNull?.toFloatOrNull()
        val darkMode = bodyBool(bodyObj, "dark_mode")
        val rtl = bodyBool(bodyObj, "rtl")
        val orientation = bodyStr(bodyObj, "orientation")
        val recreate = bodyBool(bodyObj, "recreate") ?: false
        val next = EnvOverrideState(
            fontScale = fontScale ?: base.fontScale,
            darkMode = darkMode ?: base.darkMode,
            rtl = rtl ?: base.rtl,
            orientation = orientation ?: base.orientation
        )
        PlatformDispatcher.applyEnvOverride(next, recreate = recreate)
        FlowDebuggerController.invalidateScreenSnapshotCache()
        return buildEnvResponse(FlowDebuggerEnvOverride.current(), recreate)
    }

    private fun buildEnvResponse(current: EnvOverrideState, recreate: Boolean): HttpFrameCodec.HttpResponse {
        val platform = PlatformDispatcher.capabilities().platformName.lowercase()
        val unsupported = buildList {
            if (current.orientation != null && platform != "android") add("orientation")
            if (recreate && platform != "android") add("recreate")
        }
        val payload = buildJsonObject {
            current.fontScale?.let { put("font_scale", it) }
            current.darkMode?.let { put("dark_mode", it) }
            current.rtl?.let { put("rtl", it) }
            current.orientation?.let { put("orientation", it) }
            if (unsupported.isNotEmpty()) {
                put("unsupported_fields", buildJsonArray { unsupported.forEach { add(JsonPrimitive(it)) } })
            }
        }.toString()
        return okJson(payload)
    }

    private fun captureSnapshotOrEmpty(minTouch: Int): SemanticScreenSnapshot {
        val signature = PlatformSettlementMonitor.captureLayoutSignature()
        val screenName = FlowDebuggerController.activeScreenName.value
        FlowDebuggerController.getCachedScreenSnapshot(minTouch, screenName, signature)?.let {
            return it
        }
        return when (val outcome = PlatformDispatcher.auditLayoutOutcome(minTouch)) {
            is PlatformAuditOutcome.Supported -> SemanticScreenSnapshotBuilder.fromReport(outcome.report).also {
                FlowDebuggerController.cacheScreenSnapshot(minTouch, screenName, it, signature)
            }
            else -> SemanticScreenSnapshot(
                screenFingerprint = "0000000000000000",
                activityName = FlowDebuggerController.activeScreenName.value,
                density = 1f,
                screenWidthDp = 0,
                screenHeightDp = 0,
                targetThresholdDp = minTouch,
                touchTargetViolationsCount = 0,
                layoutIssuesCount = 0,
                totalInteractiveElements = 0
            )
        }
    }

    private data class OverlaySnapshot(
        val layoutBounds: Boolean,
        val touchBounds: Boolean,
        val minTouchDp: Int,
        val suppressedPullTabToken: String?
    )

    @OptIn(ExperimentalEncodingApi::class)
    private fun captureInlineScreenshotIfRequested(
        query: Map<String, String>,
        bodyObj: JsonObject?
    ): Pair<String, String>? {
        val include = bodyBool(bodyObj, "include_screenshot")
            ?: query["include_screenshot"]?.toBooleanStrictOrNull()
            ?: false
        if (!include) return null
        return captureInlineScreenshotSync(DevServerWaitAndSelectorHelper.parseCaptureOptionsFromObj(bodyObj, query))
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun captureInlineScreenshotSync(options: ScreenCaptureOptions): Pair<String, String>? {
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
    private suspend fun captureInlineScreenshot(
        options: ScreenCaptureOptions,
        awaitOverlayRedraw: Boolean
    ): Pair<String, String>? {
        val cleanQuery = mapOf("bounds" to "false", "touch" to "false", "keep_overlays" to "false")
        val (prior, mutated) = applyCaptureQueryOverlays(cleanQuery)
        return try {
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

    private fun handleCaptureSync(query: Map<String, String>): HttpFrameCodec.HttpResponse =
        executeCaptureWithSavedOverlays(query) { PlatformScreenCapture.capturePng(parseCaptureOptions(query)) }

    private suspend fun handleCapture(
        query: Map<String, String>,
        awaitOverlayRedraw: Boolean
    ): HttpFrameCodec.HttpResponse {
        val (prior, mutated) = applyCaptureQueryOverlays(query)
        val keepOverlays = query["keep_overlays"]?.toBooleanStrictOrNull() ?: false
        return try {
            if (mutated && awaitOverlayRedraw) {
                PlatformSettlementMonitor.awaitSettled(timeoutMs = 120L, minQuietFrames = 1)
            }
            encodeCaptureOutcome(PlatformScreenCapture.capturePng(parseCaptureOptions(query)))
        } finally {
            restoreOverlayState(prior, restoreOverlays = !keepOverlays)
        }
    }

    private fun parseCaptureOptions(query: Map<String, String>): ScreenCaptureOptions = ScreenCaptureOptions(
        scale = query["scale"]?.toFloatOrNull() ?: 1.0f,
        format = CaptureFormat.fromWireName(query["format"]),
        quality = query["quality"]?.toIntOrNull() ?: 85
    )

    private inline fun executeCaptureWithSavedOverlays(
        query: Map<String, String>,
        captureFn: () -> ScreenCaptureOutcome
    ): HttpFrameCodec.HttpResponse {
        val (prior, _) = applyCaptureQueryOverlays(query)
        val keepOverlays = query["keep_overlays"]?.toBooleanStrictOrNull() ?: false
        return try {
            encodeCaptureOutcome(captureFn())
        } finally {
            restoreOverlayState(prior, restoreOverlays = !keepOverlays)
        }
    }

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
            "devserver_capture".also {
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
        is ScreenCaptureOutcome.Captured -> okJson(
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
        is ScreenCaptureOutcome.Unsupported -> errorResponse(501, "Not Implemented", outcome.reason)
        is ScreenCaptureOutcome.Error -> errorResponse(500, "Internal Server Error", outcome.reason)
    }

    private fun resolveMinTouch(query: Map<String, String>): Int {
        val requested = query["min_touch"]?.toIntOrNull()?.takeIf { it > 0 }
        return requested ?: FlowDebuggerController.minTouchTargetDp.value
    }

    private fun handleManifest(body: String): HttpFrameCodec.HttpResponse {
        if (body.isBlank()) {
            return errorResponse(400, "Bad Request", "Manifest body must not be empty")
        }
        val loaded = FlowDebuggerController.loadManifestJson(body)
        if (!loaded) {
            val err = FlowDebuggerController.lastError.value ?: "Invalid manifest JSON"
            return errorResponse(400, "Bad Request", err)
        }
        return okJson(
            buildJsonObject {
                put("loaded", true)
                put("presets", FlowDebuggerController.allPresets.value.size)
                put("active_preset_id", FlowDebuggerController.activePreset.value.id)
            }.toString()
        )
    }

    private fun handleStep(body: String): HttpFrameCodec.HttpResponse {
        val step = runCatching { json.decodeFromString(FlowStep.serializer(), body) }.getOrNull()
            ?: return errorResponse(400, "Bad Request", "Invalid FlowStep JSON body")
        val outcome = PlatformDispatcher.dispatchStepOutcome(step)
        return when (outcome) {
            PlatformDispatchOutcome.Dispatched -> okJson(
                buildJsonObject {
                    put("dispatched", true)
                    put("step", step.name)
                }.toString()
            )
            is PlatformDispatchOutcome.Unsupported -> errorResponse(501, "Not Implemented", outcome.reason)
            is PlatformDispatchOutcome.Failed -> errorResponse(422, "Unprocessable Entity", outcome.reason)
        }
    }

    private fun handlePreset(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = parseBodyObject(request.body)
        val id = bodyStr(bodyObj, "id") ?: request.query["id"]
        if (id.isNullOrBlank()) {
            return errorResponse(400, "Bad Request", "Missing preset 'id'")
        }
        val preset = FlowDebuggerController.allPresets.value.firstOrNull { it.id.equals(id, ignoreCase = true) }
            ?: return errorResponse(404, "Not Found", "Preset '$id' not found")
        val play = bodyBool(bodyObj, "play") ?: request.query["play"]?.toBooleanStrictOrNull() ?: false
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = !play)
        if (play) FlowDebuggerController.play()
        return okJson(buildJsonObject { put("preset", preset.id); put("playing", play) }.toString())
    }

    private fun handleDelay(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = parseBodyObject(request.body)
        val seconds = bodyInt(bodyObj, "seconds") ?: request.query["seconds"]?.toIntOrNull()
        if (seconds == null || seconds <= 0) {
            return errorResponse(400, "Bad Request", "Positive 'seconds' required")
        }
        FlowDebuggerController.setDelaySeconds(seconds)
        return okJson(buildJsonObject { put("delay_seconds", seconds) }.toString())
    }

    private fun handleOverlay(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = parseBodyObject(request.body)
        val minTouch = bodyInt(bodyObj, "min_touch") ?: request.query["min_touch"]?.toIntOrNull()
        if (minTouch != null && minTouch > 0) {
            FlowDebuggerController.setMinTouchTargetDp(minTouch)
        }
        val bounds = bodyBool(bodyObj, "bounds") ?: request.query["bounds"]?.toBooleanStrictOrNull()
        val touch = bodyBool(bodyObj, "touch") ?: request.query["touch"]?.toBooleanStrictOrNull()
        if (bounds == null && touch == null && minTouch == null) {
            return errorResponse(400, "Bad Request", "Provide 'bounds', 'touch', or 'min_touch'")
        }
        bounds?.let { FlowDebuggerController.setLayoutBoundsEnabled(it) }
        touch?.let { FlowDebuggerController.setTouchTargetOverlayEnabled(it) }
        return okJson(
            buildJsonObject {
                put("bounds", FlowDebuggerController.isLayoutBoundsEnabled.value)
                put("touch", FlowDebuggerController.isTouchTargetOverlayEnabled.value)
            }.toString()
        )
    }

    private fun handleScenario(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = parseBodyObject(request.body)
        val reset = bodyBool(bodyObj, "reset") ?: request.query["reset"]?.toBooleanStrictOrNull() ?: false
        val scenario = bodyStr(bodyObj, "scenario") ?: request.query["scenario"]
        if (!reset && scenario.isNullOrBlank()) {
            return errorResponse(400, "Bad Request", "Provide 'scenario' or 'reset=true'")
        }
        if (reset) {
            FlowDebuggerController.clearScenarioState()
        } else if (!scenario.isNullOrBlank()) {
            FlowDebuggerController.updateScenarioState(scenarioId = scenario)
        }
        return okJson(buildJsonObject { put("scenario", FlowDebuggerController.activeScenario.value ?: "") }.toString())
    }

    private fun handleStateToggle(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = parseBodyObject(request.body)
        val reset = bodyBool(bodyObj, "reset") ?: request.query["reset"]?.toBooleanStrictOrNull() ?: false
        if (reset) {
            FlowDebuggerController.clearScenarioState()
            return okJson("""{"reset":true}""")
        }
        val key = bodyStr(bodyObj, "key") ?: request.query["key"]
        val rawValue = bodyStr(bodyObj, "value")
            ?: bodyBool(bodyObj, "value")?.toString()
            ?: request.query["value"]
        if (key.isNullOrBlank() || rawValue == null) {
            return errorResponse(400, "Bad Request", "Provide 'key' and 'value' (or 'reset=true')")
        }
        val boolVal = rawValue.lowercase().toBooleanStrictOrNull()
        if (boolVal != null) {
            FlowDebuggerController.updateScenarioState(toggles = mapOf(key to boolVal))
        } else {
            FlowDebuggerController.updateScenarioState(extras = mapOf(key to rawValue))
        }
        return okJson(buildJsonObject { put("key", key); put("value", rawValue) }.toString())
    }

    private fun handleFaults(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = parseBodyObject(request.body)
        val reset = bodyBool(bodyObj, "reset") ?: request.query["reset"]?.toBooleanStrictOrNull() ?: false
        val clockOffset = (bodyObj?.get("clock_offset_ms") as? JsonPrimitive)?.longOrNull
            ?: request.query["clock_offset_ms"]?.toLongOrNull()
        val offline = bodyBool(bodyObj, "offline_mode")
            ?: bodyBool(bodyObj, "offline")
            ?: request.query["offline"]?.toBooleanStrictOrNull()
        val overridesObj = bodyObj?.get("http_overrides") as? JsonObject
        val parsedOverrides = parseHttpFaultOverrides(overridesObj)
        FaultRegistry.configure(
            clockOffsetMs = clockOffset,
            offlineMode = offline,
            overrides = parsedOverrides,
            reset = reset
        )
        return buildFaultsResponse()
    }

    private fun parseHttpFaultOverrides(overridesObj: JsonObject?): Map<String, FaultRegistry.HttpFaultOverride> {
        if (overridesObj == null || overridesObj.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, FaultRegistry.HttpFaultOverride>(overridesObj.size)
        for ((path, valueEl) in overridesObj) {
            val spec = valueEl as? JsonObject ?: continue
            val status = bodyInt(spec, "status_code") ?: bodyInt(spec, "status") ?: continue
            val delayMs = ((spec["delay_ms"] as? JsonPrimitive)?.longOrNull ?: 0L).coerceAtLeast(0L)
            val respBody = bodyStr(spec, "body")
            result[path] = FaultRegistry.HttpFaultOverride(statusCode = status, delayMs = delayMs, body = respBody)
        }
        return result
    }

    private fun buildFaultsResponse(): HttpFrameCodec.HttpResponse = okJson(
        buildJsonObject {
            put("clock_offset_ms", FaultRegistry.clockOffsetMs)
            put("offline_mode", FaultRegistry.offlineMode)
            put(
                "http_overrides",
                buildJsonObject {
                    for ((path, ov) in FaultRegistry.snapshotHttpOverrides()) {
                        put(
                            path,
                            buildJsonObject {
                                put("status_code", ov.statusCode)
                                put("delay_ms", ov.delayMs)
                                ov.body?.let { put("body", it) }
                            }
                        )
                    }
                }
            )
        }.toString()
    )

    internal fun buildStatusJson(): String {
        val preset = FlowDebuggerController.activePreset.value
        val violations = FlowDebuggerController.lastAuditReport.value?.touchTargetViolationsCount ?: -1
        val payload = DevServerStatusPayload(
            isOpen = FlowDebuggerController.isOpen.value,
            playbackState = FlowDebuggerController.playbackState.value.name.lowercase(),
            activePreset = ActivePresetPayload(
                id = preset.id,
                name = preset.name,
                currentStep = FlowDebuggerController.currentStepIndex.value,
                totalSteps = preset.steps.size
            ),
            delaySeconds = FlowDebuggerController.delaySeconds.value,
            activeScreen = FlowDebuggerController.activeScreenName.value,
            touchBoundsOverlay = FlowDebuggerController.isTouchTargetOverlayEnabled.value,
            layoutBoundsOverlay = FlowDebuggerController.isLayoutBoundsEnabled.value,
            lastAuditViolations = violations,
            lastError = FlowDebuggerController.lastError.value,
            isKeepScreenOn = FlowDebuggerController.isEngaged.value,
            activeScenario = FlowDebuggerController.activeScenario.value,
            activeStateToggles = FlowDebuggerController.stateToggles.value,
            activeStateExtras = FlowDebuggerController.stateExtras.value,
            minTouchTargetDp = FlowDebuggerController.minTouchTargetDp.value,
            isPullTabSuppressed = FlowDebuggerController.isPullTabSuppressed.value
        )
        return json.encodeToString(DevServerStatusPayload.serializer(), payload)
    }

    private inline fun okCommand(name: String, block: () -> Unit): HttpFrameCodec.HttpResponse {
        block()
        return okJson(buildJsonObject { put("ok", true); put("command", name) }.toString())
    }

    private fun parseBodyObject(body: String): JsonObject? {
        if (body.isBlank()) return null
        return runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
    }

    private fun bodyStr(obj: JsonObject?, key: String): String? =
        (obj?.get(key) as? JsonPrimitive)?.contentOrNull

    private fun bodyBool(obj: JsonObject?, key: String): Boolean? =
        (obj?.get(key) as? JsonPrimitive)?.booleanOrNull

    private fun bodyInt(obj: JsonObject?, key: String): Int? =
        (obj?.get(key) as? JsonPrimitive)?.intOrNull

    private fun okJson(body: String): HttpFrameCodec.HttpResponse =
        HttpFrameCodec.HttpResponse(200, "OK", body)

    private fun errorResponse(statusCode: Int, statusText: String, message: String): HttpFrameCodec.HttpResponse =
        HttpFrameCodec.HttpResponse(
            statusCode = statusCode,
            statusText = statusText,
            bodyJson = buildJsonObject { put("error", message) }.toString()
        )

    private fun statusTextFor(statusCode: Int): String = when (statusCode) {
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        408 -> "Request Timeout"
        413 -> "Payload Too Large"
        422 -> "Unprocessable Entity"
        431 -> "Request Header Fields Too Large"
        501 -> "Not Implemented"
        else -> "Internal Server Error"
    }

    internal fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        val maxLen = maxOf(a.length, b.length)
        var diff = a.length xor b.length
        for (i in 0 until maxLen) {
            val ca = if (i < a.length) a[i].code else 0
            val cb = if (i < b.length) b[i].code else 0
            diff = diff or (ca xor cb)
        }
        return diff == 0
    }

    private const val HEX_CHARS = "0123456789abcdef"

    internal fun formatHex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(HEX_CHARS[v ushr 4])
            out.append(HEX_CHARS[v and 0x0F])
        }
        return out.toString()
    }
}
