package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.inspector.CaptureFormat
import com.jefferyforbes.flowdebugger.inspector.PlatformScreenCapture
import com.jefferyforbes.flowdebugger.inspector.PlatformSettlementMonitor
import com.jefferyforbes.flowdebugger.inspector.ScreenCaptureOptions
import com.jefferyforbes.flowdebugger.inspector.ScreenCaptureOutcome
import com.jefferyforbes.flowdebugger.inspector.SemanticScreenSnapshotBuilder
import com.jefferyforbes.flowdebugger.model.ActAndSettleResult
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.SemanticScreenSnapshot
import com.jefferyforbes.flowdebugger.model.StepType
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
        handleConnectionFrameSuspend(readChunk, expectedToken).first

    internal suspend fun handleConnectionFrameSuspend(
        readChunk: (ByteArray) -> Int,
        expectedToken: String
    ): Pair<ByteArray, Boolean> {
        var keepAlive = false
        val response = when (val parsed = HttpFrameCodec.readRequest(readChunk)) {
            is HttpFrameCodec.ParseOutcome.Error -> errorResponse(parsed.statusCode, statusTextFor(parsed.statusCode), parsed.message)
            is HttpFrameCodec.ParseOutcome.Parsed -> {
                keepAlive = parsed.request.headers["connection"]?.lowercase() == "keep-alive"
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
                "GET /v1/screen" -> handleScreen(request.query)
                "GET /v1/waitForIdle" -> handleWaitForIdle(request.query)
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
            "GET /v1/screen" -> handleScreen(request.query)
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
            "GET /v1/capture" -> handleCaptureSync(request.query)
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

    private fun handleScreen(query: Map<String, String>): HttpFrameCodec.HttpResponse {
        val minTouch = resolveMinTouch(query)
        val interactiveOnly = query["interactive_only"]?.toBooleanStrictOrNull() ?: false
        return when (val outcome = PlatformDispatcher.auditLayoutOutcome(minTouch)) {
            is PlatformAuditOutcome.Supported -> {
                FlowDebuggerController.updateLastAuditReport(outcome.report)
                val fullSnapshot = SemanticScreenSnapshotBuilder.fromReport(outcome.report, interactiveOnly = false)
                FlowDebuggerController.cacheScreenSnapshot(minTouch, FlowDebuggerController.activeScreenName.value, fullSnapshot)
                val responseSnapshot = if (interactiveOnly) {
                    SemanticScreenSnapshotBuilder.fromReport(outcome.report, interactiveOnly = true)
                } else {
                    fullSnapshot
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
        val diffOnly: Boolean
    )

    private fun parseActPayload(request: HttpFrameCodec.HttpRequest): ParsedActPayload? {
        val bodyObj = parseBodyObject(request.body) ?: return null
        val stepElement = bodyObj["step"]
        val step = if (stepElement is JsonObject) {
            runCatching { json.decodeFromJsonElement(FlowStep.serializer(), stepElement) }.getOrNull()
        } else {
            runCatching { json.decodeFromString(FlowStep.serializer(), request.body) }.getOrNull()
        } ?: return null
        val timeoutMs = (bodyInt(bodyObj, "timeout_ms")?.toLong()
            ?: request.query["timeout_ms"]?.toLongOrNull()
            ?: 1_500L).coerceIn(50L, 3_500L)
        val minQuiet = (bodyInt(bodyObj, "min_quiet_frames")
            ?: request.query["min_quiet_frames"]?.toIntOrNull()
            ?: 2).coerceIn(1, 5)
        val minTouch = (bodyInt(bodyObj, "min_touch")
            ?: request.query["min_touch"]?.toIntOrNull()
            ?: FlowDebuggerController.minTouchTargetDp.value).coerceAtLeast(1)
        val diffOnly = (bodyObj["diff_only"] as? JsonPrimitive)?.booleanOrNull
            ?: request.query["diff_only"]?.toBooleanStrictOrNull()
            ?: false
        return ParsedActPayload(step, timeoutMs, minQuiet, minTouch, diffOnly)
    }

    private fun handleActSync(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val parsed = parseActPayload(request)
            ?: return errorResponse(400, "Bad Request", "Invalid FlowStep or act payload")
        return executeAct(parsed, settled = true)
    }

    private suspend fun handleWaitForIdle(query: Map<String, String>): HttpFrameCodec.HttpResponse {
        val timeoutMs = query["timeoutMs"]?.toLongOrNull()?.coerceIn(50L, 30_000L) ?: 5_000L
        val minQuietFrames = query["minQuietFrames"]?.toIntOrNull()?.coerceIn(1, 10) ?: 2
        val mark = kotlin.time.TimeSource.Monotonic.markNow()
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

    private suspend fun handleAct(
        request: HttpFrameCodec.HttpRequest,
        awaitSettlement: Boolean
    ): HttpFrameCodec.HttpResponse {
        val parsed = parseActPayload(request)
            ?: return errorResponse(400, "Bad Request", "Invalid FlowStep or act payload")
        val preSnapshot = captureSnapshotOrEmpty(parsed.minTouch)
        return when (val outcome = PlatformDispatcher.dispatchStepOutcome(parsed.step)) {
            PlatformDispatchOutcome.Dispatched -> {
                FlowDebuggerController.invalidateScreenSnapshotCache()
                val settled = if (awaitSettlement) {
                    PlatformSettlementMonitor.awaitSettled(parsed.timeoutMs, parsed.minQuietFrames)
                } else {
                    true
                }
                val postOutcome = PlatformDispatcher.auditLayoutOutcome(parsed.minTouch)
                buildActResponse(parsed.step.name, settled, preSnapshot, postOutcome, parsed.diffOnly)
            }
            is PlatformDispatchOutcome.Unsupported -> errorResponse(501, "Not Implemented", outcome.reason)
            is PlatformDispatchOutcome.Failed -> errorResponse(422, "Unprocessable Entity", outcome.reason)
        }
    }

    private fun executeAct(parsed: ParsedActPayload, settled: Boolean): HttpFrameCodec.HttpResponse {
        val preSnapshot = captureSnapshotOrEmpty(parsed.minTouch)
        return when (val outcome = PlatformDispatcher.dispatchStepOutcome(parsed.step)) {
            PlatformDispatchOutcome.Dispatched -> {
                FlowDebuggerController.invalidateScreenSnapshotCache()
                val postOutcome = PlatformDispatcher.auditLayoutOutcome(parsed.minTouch)
                buildActResponse(parsed.step.name, settled, preSnapshot, postOutcome, parsed.diffOnly)
            }
            is PlatformDispatchOutcome.Unsupported -> errorResponse(501, "Not Implemented", outcome.reason)
            is PlatformDispatchOutcome.Failed -> errorResponse(422, "Unprocessable Entity", outcome.reason)
        }
    }

    private data class ParsedBatchPayload(
        val steps: List<FlowStep>,
        val stopOnFailure: Boolean,
        val settleBetweenSteps: Boolean,
        val timeoutMs: Long,
        val minQuietFrames: Int,
        val minTouch: Int
    )

    private fun parseBatchPayload(request: HttpFrameCodec.HttpRequest): ParsedBatchPayload? {
        val bodyObj = parseBodyObject(request.body) ?: return null
        val stepsElement = bodyObj["steps"] as? JsonArray ?: return null
        if (stepsElement.isEmpty() || stepsElement.size > 20) return null
        val steps = stepsElement.mapNotNull { el ->
            if (el is JsonObject) runCatching { json.decodeFromJsonElement(FlowStep.serializer(), el) }.getOrNull()
            else null
        }
        if (steps.size != stepsElement.size) return null
        val stopOnFailure = (bodyObj["stop_on_failure"] as? JsonPrimitive)?.booleanOrNull ?: true
        val settleBetween = (bodyObj["settle_between_steps"] as? JsonPrimitive)?.booleanOrNull ?: true
        val timeoutMs = (bodyInt(bodyObj, "timeout_ms")?.toLong()
            ?: request.query["timeout_ms"]?.toLongOrNull()
            ?: 1_500L).coerceIn(50L, 3_500L)
        val minQuiet = (bodyInt(bodyObj, "min_quiet_frames")
            ?: request.query["min_quiet_frames"]?.toIntOrNull()
            ?: 2).coerceIn(1, 5)
        val minTouch = (bodyInt(bodyObj, "min_touch")
            ?: request.query["min_touch"]?.toIntOrNull()
            ?: FlowDebuggerController.minTouchTargetDp.value).coerceAtLeast(1)
        return ParsedBatchPayload(steps, stopOnFailure, settleBetween, timeoutMs, minQuiet, minTouch)
    }

    private fun handleActBatchSync(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val parsed = parseBatchPayload(request)
            ?: return errorResponse(400, "Bad Request", "Invalid batch payload (expected 1..20 steps)")
        val preSnapshot = captureSnapshotOrEmpty(parsed.minTouch)
        val stepResults = mutableListOf<JsonObject>()
        var allDispatched = true
        for ((index, step) in parsed.steps.withIndex()) {
            when (val outcome = PlatformDispatcher.dispatchStepOutcome(step)) {
                PlatformDispatchOutcome.Dispatched -> {
                    stepResults += buildJsonObject {
                        put("index", index)
                        put("name", step.name)
                        put("dispatched", true)
                        put("settled", true)
                    }
                }
                is PlatformDispatchOutcome.Unsupported -> {
                    allDispatched = false
                    stepResults += buildJsonObject {
                        put("index", index)
                        put("name", step.name)
                        put("dispatched", false)
                        put("error", outcome.reason)
                    }
                    if (parsed.stopOnFailure) break
                }
                is PlatformDispatchOutcome.Failed -> {
                    allDispatched = false
                    stepResults += buildJsonObject {
                        put("index", index)
                        put("name", step.name)
                        put("dispatched", false)
                        put("error", outcome.reason)
                    }
                    if (parsed.stopOnFailure) break
                }
            }
        }
        return buildBatchActResponse(parsed.steps.last().name, allDispatched, true, preSnapshot, stepResults, parsed.minTouch)
    }

    private suspend fun handleActBatch(
        request: HttpFrameCodec.HttpRequest,
        awaitSettlement: Boolean
    ): HttpFrameCodec.HttpResponse {
        val parsed = parseBatchPayload(request)
            ?: return errorResponse(400, "Bad Request", "Invalid batch payload (expected 1..20 steps)")
        val preSnapshot = captureSnapshotOrEmpty(parsed.minTouch)
        val stepResults = mutableListOf<JsonObject>()
        var allDispatched = true
        var lastSettled = true
        for ((index, step) in parsed.steps.withIndex()) {
            when (val outcome = PlatformDispatcher.dispatchStepOutcome(step)) {
                PlatformDispatchOutcome.Dispatched -> {
                    val shouldSettle = awaitSettlement && (parsed.settleBetweenSteps || index == parsed.steps.lastIndex)
                    val settled = if (shouldSettle) {
                        PlatformSettlementMonitor.awaitSettled(parsed.timeoutMs, parsed.minQuietFrames)
                    } else {
                        true
                    }
                    lastSettled = settled
                    stepResults += buildJsonObject {
                        put("index", index)
                        put("name", step.name)
                        put("dispatched", true)
                        put("settled", settled)
                    }
                }
                is PlatformDispatchOutcome.Unsupported -> {
                    allDispatched = false
                    lastSettled = false
                    stepResults += buildJsonObject {
                        put("index", index)
                        put("name", step.name)
                        put("dispatched", false)
                        put("error", outcome.reason)
                    }
                    if (parsed.stopOnFailure) break
                }
                is PlatformDispatchOutcome.Failed -> {
                    allDispatched = false
                    lastSettled = false
                    stepResults += buildJsonObject {
                        put("index", index)
                        put("name", step.name)
                        put("dispatched", false)
                        put("error", outcome.reason)
                    }
                    if (parsed.stopOnFailure) break
                }
            }
        }
        return buildBatchActResponse(parsed.steps.last().name, allDispatched, lastSettled, preSnapshot, stepResults, parsed.minTouch)
    }

    private fun buildBatchActResponse(
        lastStepName: String,
        allDispatched: Boolean,
        lastSettled: Boolean,
        preSnapshot: SemanticScreenSnapshot,
        stepResults: List<JsonObject>,
        minTouch: Int
    ): HttpFrameCodec.HttpResponse = when (val postOutcome = PlatformDispatcher.auditLayoutOutcome(minTouch)) {
        is PlatformAuditOutcome.Supported -> {
            FlowDebuggerController.updateLastAuditReport(postOutcome.report)
            val afterSnapshot = SemanticScreenSnapshotBuilder.fromReport(postOutcome.report)
            val actResult = SemanticScreenSnapshotBuilder.buildActResult(
                stepName = lastStepName,
                dispatched = allDispatched,
                settled = lastSettled,
                before = preSnapshot,
                after = afterSnapshot
            )
            val actObj = json.encodeToJsonElement(ActAndSettleResult.serializer(), actResult)
            okJson(
                buildJsonObject {
                    put("stepsExecuted", stepResults.size)
                    put("allDispatched", allDispatched)
                    put("settled", lastSettled)
                    put("stepResults", buildJsonArray { stepResults.forEach { add(it) } })
                    put("result", actObj)
                }.toString()
            )
        }
        is PlatformAuditOutcome.Unsupported -> errorResponse(501, "Not Implemented", postOutcome.reason)
        is PlatformAuditOutcome.Error -> errorResponse(500, "Internal Server Error", postOutcome.reason)
    }

    private fun buildActResponse(
        stepName: String,
        settled: Boolean,
        preSnapshot: SemanticScreenSnapshot,
        postOutcome: PlatformAuditOutcome,
        diffOnly: Boolean = false
    ): HttpFrameCodec.HttpResponse = when (postOutcome) {
        is PlatformAuditOutcome.Supported -> {
            FlowDebuggerController.updateLastAuditReport(postOutcome.report)
            val afterSnapshot = SemanticScreenSnapshotBuilder.fromReport(postOutcome.report)
            FlowDebuggerController.cacheScreenSnapshot(
                afterSnapshot.targetThresholdDp,
                FlowDebuggerController.activeScreenName.value,
                afterSnapshot
            )
            val result = SemanticScreenSnapshotBuilder.buildActResult(
                stepName = stepName,
                dispatched = true,
                settled = settled,
                before = preSnapshot,
                after = afterSnapshot,
                diffOnly = diffOnly
            )
            okJson(json.encodeToString(ActAndSettleResult.serializer(), result))
        }
        is PlatformAuditOutcome.Unsupported -> errorResponse(501, "Not Implemented", postOutcome.reason)
        is PlatformAuditOutcome.Error -> errorResponse(500, "Internal Server Error", postOutcome.reason)
    }

    private fun captureSnapshotOrEmpty(minTouch: Int): SemanticScreenSnapshot {
        FlowDebuggerController.getCachedScreenSnapshot(minTouch, FlowDebuggerController.activeScreenName.value)?.let {
            return it
        }
        return when (val outcome = PlatformDispatcher.auditLayoutOutcome(minTouch)) {
            is PlatformAuditOutcome.Supported -> SemanticScreenSnapshotBuilder.fromReport(outcome.report).also {
                FlowDebuggerController.cacheScreenSnapshot(minTouch, FlowDebuggerController.activeScreenName.value, it)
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
