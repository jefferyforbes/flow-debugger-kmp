package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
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

    internal fun handleRawBytes(readChunk: (ByteArray) -> Int, expectedToken: String): ByteArray {
        val response = when (val parsed = HttpFrameCodec.readRequest(readChunk)) {
            is HttpFrameCodec.ParseOutcome.Error -> errorResponse(parsed.statusCode, statusTextFor(parsed.statusCode), parsed.message)
            is HttpFrameCodec.ParseOutcome.Parsed -> handleRequest(parsed.request, expectedToken)
        }
        return HttpFrameCodec.formatResponse(response)
    }

    internal fun handleRequest(
        request: HttpFrameCodec.HttpRequest,
        expectedToken: String
    ): HttpFrameCodec.HttpResponse {
        if (request.method == "GET" && request.path == "/v1/health") {
            return handleHealth()
        }
        val providedToken = request.headers["x-flowdebugger-token"].orEmpty()
        if (!constantTimeEquals(providedToken, expectedToken)) {
            return errorResponse(401, "Unauthorized", "Missing or invalid X-FlowDebugger-Token")
        }
        return dispatchAuthenticatedRoute(request)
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
        val requested = query["min_touch"]?.toIntOrNull()?.takeIf { it > 0 }
        val minTouch = requested ?: FlowDebuggerController.minTouchTargetDp.value
        val outcome = PlatformDispatcher.auditLayoutOutcome(minTouch)
        return when (outcome) {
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
}
