package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.EnvOverrideState
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerEnvOverride
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Shared HTTP/JSON router for Flow Debugger's embedded loopback DevServer across Desktop,
 * iOS Simulator, and Android targets. Delegates domain endpoint handling to focused
 * internal handlers ([DevServerActHandler], [DevServerCaptureHandler], [DevServerWaitHandler],
 * and [DevServerConfigHandler]).
 */
object DevServerRouter {

    internal val json = Json {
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

    private val SIMPLE_PLAYBACK_ROUTES = setOf("play", "pause", "stop", "next", "prev", "toggle")
    private const val HEX_CHARS = "0123456789abcdef"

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
                "GET /v1/screen" -> DevServerActHandler.handleScreen(request.query, awaitOverlayRedraw = true)
                "GET /v1/waitForIdle" -> DevServerWaitHandler.handleWaitForIdle(request.query)
                "POST /v1/wait" -> DevServerWaitHandler.handleWait(request, allowPolling = true)
                "POST /v1/act" -> DevServerActHandler.handleAct(request, awaitSettlement = true)
                "POST /v1/act/batch" -> DevServerActHandler.handleActBatch(request, awaitSettlement = true)
                "GET /v1/capture" -> DevServerCaptureHandler.handleCapture(request.query, awaitOverlayRedraw = true)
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

    internal fun parseBodyObject(body: String): JsonObject? {
        if (body.isBlank()) return null
        return runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
    }

    internal fun bodyStr(obj: JsonObject?, key: String): String? =
        (obj?.get(key) as? JsonPrimitive)?.contentOrNull

    internal fun bodyBool(obj: JsonObject?, key: String): Boolean? =
        (obj?.get(key) as? JsonPrimitive)?.booleanOrNull

    internal fun bodyInt(obj: JsonObject?, key: String): Int? =
        (obj?.get(key) as? JsonPrimitive)?.intOrNull

    internal fun okJson(body: String): HttpFrameCodec.HttpResponse =
        HttpFrameCodec.HttpResponse(200, "OK", body)

    internal fun errorResponse(statusCode: Int, statusText: String, message: String): HttpFrameCodec.HttpResponse =
        HttpFrameCodec.HttpResponse(
            statusCode = statusCode,
            statusText = statusText,
            bodyJson = buildJsonObject { put("error", message) }.toString()
        )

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

    internal fun formatHex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(HEX_CHARS[v ushr 4])
            out.append(HEX_CHARS[v and 0x0F])
        }
        return out.toString()
    }

    private fun formatUnhandledThrowable(t: Throwable): String {
        val typeName = t::class.simpleName ?: "Throwable"
        val message = t.message ?: "Unhandled DevServer exception"
        val topFrames = t.stackTraceToString().lineSequence().take(25).joinToString("\n")
        return "$typeName: $message\n$topFrames"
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

    private fun dispatchAuthenticatedRoute(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val key = "${request.method} ${request.path}"
        if (request.method == "POST" && request.path.startsWith("/v1/playback/")) {
            val action = request.path.removePrefix("/v1/playback/")
            if (action in SIMPLE_PLAYBACK_ROUTES) return dispatchPlaybackSlug(action)
        }
        return when (key) {
            "GET /v1/status" -> okJson(buildStatusJson())
            "GET /v1/audit" -> DevServerActHandler.handleAudit(request.query)
            "GET /v1/screen" -> DevServerActHandler.handleScreenSync(request.query)
            "POST /v1/manifest" -> DevServerConfigHandler.handleManifest(request.body)
            "POST /v1/step" -> DevServerConfigHandler.handleStep(request.body)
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
            "POST /v1/preset" -> DevServerConfigHandler.handlePreset(request)
            "POST /v1/delay" -> DevServerConfigHandler.handleDelay(request)
            "POST /v1/overlay" -> DevServerConfigHandler.handleOverlay(request)
            "POST /v1/scenario" -> DevServerConfigHandler.handleScenario(request)
            "POST /v1/state-toggle" -> DevServerConfigHandler.handleStateToggle(request)
            "POST /v1/act" -> DevServerActHandler.handleActSync(request)
            "POST /v1/act/batch" -> DevServerActHandler.handleActBatchSync(request)
            "POST /v1/wait" -> DevServerWaitHandler.handleWaitSync(request)
            "GET /v1/capture" -> DevServerCaptureHandler.handleCaptureSync(request.query)
            else -> dispatchObservabilityRoute(key, request)
        }

    private fun dispatchObservabilityRoute(key: String, request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse =
        when (key) {
            "GET /v1/faults" -> DevServerConfigHandler.buildFaultsResponse()
            "POST /v1/faults" -> DevServerConfigHandler.handleFaults(request)
            "GET /v1/events" -> DevServerConfigHandler.handleEvents(request.query)
            "POST /v1/events/clear" -> okCommand("clear_events") { TelemetryRingBuffer.clear() }
            "GET /v1/env" -> okJson(json.encodeToString(EnvOverrideState.serializer(), FlowDebuggerEnvOverride.current()))
            "POST /v1/env" -> DevServerConfigHandler.handleEnv(request)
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

    private inline fun okCommand(name: String, block: () -> Unit): HttpFrameCodec.HttpResponse {
        block()
        return okJson(buildJsonObject { put("ok", true); put("command", name) }.toString())
    }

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
}
