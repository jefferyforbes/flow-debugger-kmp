package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.controller.EnvOverrideStore
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.diagnostics.DiagnosticsRegistry
import com.jefferyforbes.flowdebugger.diagnostics.DiagnosticsReport
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.faults.FaultRegistry
import com.jefferyforbes.flowdebugger.model.EnvOverrideState
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEvent
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Handles configuration, playback-adjacent control, telemetry, environment, and fault
 * injection endpoints for [DevServerRouter].
 */
internal object DevServerConfigHandler {

    private sealed interface FaultOverrideParseOutcome {
        data class Valid(val overrides: Map<String, FaultRegistry.HttpFaultOverride>) : FaultOverrideParseOutcome
        data class Invalid(val errorMessage: String) : FaultOverrideParseOutcome
    }

    fun handleManifest(body: String): HttpFrameCodec.HttpResponse {
        if (body.isBlank()) {
            return DevServerRouter.errorResponse(400, "Bad Request", "Manifest body must not be empty")
        }
        val loaded = FlowDebuggerController.loadManifestJson(body)
        if (!loaded) {
            val err = FlowDebuggerController.lastError.value ?: "Invalid manifest JSON"
            return DevServerRouter.errorResponse(400, "Bad Request", err)
        }
        return DevServerRouter.okJson(
            buildJsonObject {
                put("loaded", true)
                put("presets", FlowDebuggerController.allPresets.value.size)
                put("active_preset_id", FlowDebuggerController.activePreset.value.id)
            }.toString()
        )
    }

    fun handleStep(body: String): HttpFrameCodec.HttpResponse {
        val step = runCatching { DevServerRouter.json.decodeFromString(FlowStep.serializer(), body) }.getOrNull()
            ?: return DevServerRouter.errorResponse(400, "Bad Request", "Invalid FlowStep JSON body")
        return when (val outcome = PlatformDispatcher.dispatchStepOutcome(step)) {
            PlatformDispatchOutcome.Dispatched -> DevServerRouter.okJson(
                buildJsonObject {
                    put("dispatched", true)
                    put("step", step.name)
                }.toString()
            )
            is PlatformDispatchOutcome.Unsupported -> DevServerRouter.errorResponse(501, "Not Implemented", outcome.reason)
            is PlatformDispatchOutcome.Failed -> DevServerRouter.errorResponse(422, "Unprocessable Entity", outcome.reason)
        }
    }

    fun handlePreset(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = DevServerRouter.parseBodyObject(request.body)
        val id = DevServerRouter.bodyStr(bodyObj, "id") ?: request.query["id"]
        if (id.isNullOrBlank()) {
            return DevServerRouter.errorResponse(400, "Bad Request", "Missing preset 'id'")
        }
        val preset = FlowDebuggerController.allPresets.value.firstOrNull { it.id.equals(id, ignoreCase = true) }
            ?: return DevServerRouter.errorResponse(404, "Not Found", "Preset '$id' not found")
        val play = DevServerRouter.bodyBool(bodyObj, "play") ?: request.query["play"]?.toBooleanStrictOrNull() ?: false
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = !play)
        if (play) FlowDebuggerController.play()
        return DevServerRouter.okJson(buildJsonObject { put("preset", preset.id); put("playing", play) }.toString())
    }

    fun handleDelay(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = DevServerRouter.parseBodyObject(request.body)
        val seconds = DevServerRouter.bodyInt(bodyObj, "seconds") ?: request.query["seconds"]?.toIntOrNull()
        if (seconds == null || seconds <= 0) {
            return DevServerRouter.errorResponse(400, "Bad Request", "Positive 'seconds' required")
        }
        FlowDebuggerController.setDelaySeconds(seconds)
        return DevServerRouter.okJson(buildJsonObject { put("delay_seconds", seconds) }.toString())
    }

    fun handleOverlay(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = DevServerRouter.parseBodyObject(request.body)
        val minTouch = DevServerRouter.bodyInt(bodyObj, "min_touch") ?: request.query["min_touch"]?.toIntOrNull()
        if (minTouch != null && minTouch > 0) {
            FlowDebuggerController.setMinTouchTargetDp(minTouch)
        }
        val bounds = DevServerRouter.bodyBool(bodyObj, "bounds") ?: request.query["bounds"]?.toBooleanStrictOrNull()
        val touch = DevServerRouter.bodyBool(bodyObj, "touch") ?: request.query["touch"]?.toBooleanStrictOrNull()
        if (bounds == null && touch == null && minTouch == null) {
            return DevServerRouter.errorResponse(400, "Bad Request", "Provide 'bounds', 'touch', or 'min_touch'")
        }
        bounds?.let { FlowDebuggerController.setLayoutBoundsEnabled(it) }
        touch?.let { FlowDebuggerController.setTouchTargetOverlayEnabled(it) }
        return DevServerRouter.okJson(
            buildJsonObject {
                put("bounds", FlowDebuggerController.isLayoutBoundsEnabled.value)
                put("touch", FlowDebuggerController.isTouchTargetOverlayEnabled.value)
            }.toString()
        )
    }

    fun handleScenario(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = DevServerRouter.parseBodyObject(request.body)
        val reset = DevServerRouter.bodyBool(bodyObj, "reset") ?: request.query["reset"]?.toBooleanStrictOrNull() ?: false
        val scenario = DevServerRouter.bodyStr(bodyObj, "scenario") ?: request.query["scenario"]
        if (!reset && scenario.isNullOrBlank()) {
            return DevServerRouter.errorResponse(400, "Bad Request", "Provide 'scenario' or 'reset=true'")
        }
        if (reset) {
            FlowDebuggerController.clearScenarioState()
        } else if (!scenario.isNullOrBlank()) {
            FlowDebuggerController.updateScenarioState(scenarioId = scenario)
        }
        return DevServerRouter.okJson(buildJsonObject { put("scenario", FlowDebuggerController.activeScenario.value ?: "") }.toString())
    }

    fun handleStateToggle(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = DevServerRouter.parseBodyObject(request.body)
        val reset = DevServerRouter.bodyBool(bodyObj, "reset") ?: request.query["reset"]?.toBooleanStrictOrNull() ?: false
        if (reset) {
            FlowDebuggerController.clearScenarioState()
            return DevServerRouter.okJson("""{"reset":true}""")
        }
        val key = DevServerRouter.bodyStr(bodyObj, "key") ?: request.query["key"]
        val rawValue = DevServerRouter.bodyStr(bodyObj, "value")
            ?: DevServerRouter.bodyBool(bodyObj, "value")?.toString()
            ?: request.query["value"]
        if (key.isNullOrBlank() || rawValue == null) {
            return DevServerRouter.errorResponse(400, "Bad Request", "Provide 'key' and 'value' (or 'reset=true')")
        }
        val boolVal = rawValue.lowercase().toBooleanStrictOrNull()
        if (boolVal != null) {
            FlowDebuggerController.updateScenarioState(toggles = mapOf(key to boolVal))
        } else {
            FlowDebuggerController.updateScenarioState(extras = mapOf(key to rawValue))
        }
        return DevServerRouter.okJson(buildJsonObject { put("key", key); put("value", rawValue) }.toString())
    }

    fun handleEvents(query: Map<String, String>): HttpFrameCodec.HttpResponse {
        val sinceSeq = query["since_seq"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val rawKind = query["kind"]?.takeIf { it.isNotBlank() }
        val kind = if (rawKind != null) {
            TelemetryRingBuffer.parseKindOrNull(rawKind)
                ?: return DevServerRouter.errorResponse(400, "Bad Request", "Unknown telemetry event kind '$rawKind'")
        } else {
            null
        }
        val limit = query["limit"]?.toIntOrNull()?.coerceIn(1, TelemetryRingBuffer.DEFAULT_CAPACITY) ?: 50
        val events = TelemetryRingBuffer.query(sinceSeq = sinceSeq, kind = kind, limit = limit)
        val payload = buildJsonObject {
            put("latest_seq", TelemetryRingBuffer.latestSeq())
            put("count", events.size)
            put("events", buildJsonArray {
                events.forEach { add(DevServerRouter.json.encodeToJsonElement(TelemetryEvent.serializer(), it)) }
            })
        }.toString()
        return DevServerRouter.okJson(payload)
    }

    fun handleEnv(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = DevServerRouter.parseBodyObject(request.body)
        val reset = DevServerRouter.bodyBool(bodyObj, "reset") ?: false
        val base = if (reset) EnvOverrideState() else EnvOverrideStore.current()
        val fontScale = (bodyObj?.get("font_scale") as? JsonPrimitive)?.contentOrNull?.toFloatOrNull()
        val darkMode = DevServerRouter.bodyBool(bodyObj, "dark_mode")
        val rtl = DevServerRouter.bodyBool(bodyObj, "rtl")
        val orientation = DevServerRouter.bodyStr(bodyObj, "orientation")
        val recreate = DevServerRouter.bodyBool(bodyObj, "recreate") ?: false
        val next = EnvOverrideState(
            fontScale = fontScale ?: base.fontScale,
            darkMode = darkMode ?: base.darkMode,
            rtl = rtl ?: base.rtl,
            orientation = orientation ?: base.orientation
        )
        PlatformDispatcher.applyEnvOverride(next, recreate = recreate)
        FlowDebuggerController.invalidateScreenSnapshotCache()
        return buildEnvResponse(EnvOverrideStore.current(), recreate)
    }

    fun handleFaults(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val bodyObj = DevServerRouter.parseBodyObject(request.body)
        val reset = DevServerRouter.bodyBool(bodyObj, "reset") ?: request.query["reset"]?.toBooleanStrictOrNull() ?: false
        val persist = DevServerRouter.bodyBool(bodyObj, "persist") ?: request.query["persist"]?.toBooleanStrictOrNull()
        val consumeOnce = DevServerRouter.bodyBool(bodyObj, "consume_once") ?: request.query["consume_once"]?.toBooleanStrictOrNull()
        if (persist == false && consumeOnce == true) {
            return DevServerRouter.errorResponse(400, "Bad Request", "'consume_once=true' cannot be combined with 'persist=false'")
        }
        val requestsPersist = persist == true || consumeOnce == true
        if (requestsPersist && !FaultRegistry.hasPersistenceStore()) {
            return DevServerRouter.errorResponse(501, "Not Implemented", "Fault persistence is not configured on this platform")
        }
        val clockOffset = (bodyObj?.get("clock_offset_ms") as? JsonPrimitive)?.longOrNull
            ?: request.query["clock_offset_ms"]?.toLongOrNull()
        val offline = DevServerRouter.bodyBool(bodyObj, "offline_mode")
            ?: DevServerRouter.bodyBool(bodyObj, "offline")
            ?: request.query["offline"]?.toBooleanStrictOrNull()
        val overridesObj = bodyObj?.get("http_overrides") as? JsonObject
        val parsedOverrides = when (val parsed = parseHttpFaultOverrides(overridesObj)) {
            is FaultOverrideParseOutcome.Valid -> parsed.overrides
            is FaultOverrideParseOutcome.Invalid ->
                return DevServerRouter.errorResponse(400, "Bad Request", parsed.errorMessage)
        }
        val persistedOk = FaultRegistry.configure(
            clockOffsetMs = clockOffset,
            offlineMode = offline,
            overrides = parsedOverrides,
            reset = reset,
            persist = persist,
            consumeOnce = consumeOnce
        )
        if (requestsPersist && !persistedOk) {
            return DevServerRouter.errorResponse(500, "Internal Server Error", "Failed to persist fault configuration")
        }
        return buildFaultsResponse()
    }

    fun handleDiagnostics(): HttpFrameCodec.HttpResponse {
        val report = DiagnosticsRegistry.evaluate()
        return DevServerRouter.okJson(DevServerRouter.json.encodeToString(DiagnosticsReport.serializer(), report))
    }

    fun buildFaultsResponse(): HttpFrameCodec.HttpResponse = DevServerRouter.okJson(
        buildJsonObject {
            put("clock_offset_ms", FaultRegistry.clockOffsetMs)
            put("offline_mode", FaultRegistry.offlineMode)
            put("persisted", FaultRegistry.persistedAcrossRestart)
            put("consume_once", FaultRegistry.consumeOnce)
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

    private fun parseHttpFaultOverrides(overridesObj: JsonObject?): FaultOverrideParseOutcome {
        if (overridesObj == null || overridesObj.isEmpty()) {
            return FaultOverrideParseOutcome.Valid(emptyMap())
        }
        val result = LinkedHashMap<String, FaultRegistry.HttpFaultOverride>(overridesObj.size)
        for ((path, valueEl) in overridesObj) {
            val spec = valueEl as? JsonObject ?: continue
            val status = DevServerRouter.bodyInt(spec, "status_code") ?: DevServerRouter.bodyInt(spec, "status") ?: continue
            if (status !in 100..599) {
                return FaultOverrideParseOutcome.Invalid(
                    "Invalid HTTP fault status_code '$status' for '$path' (must be 100..599)"
                )
            }
            val delayMs = ((spec["delay_ms"] as? JsonPrimitive)?.longOrNull ?: 0L).coerceAtLeast(0L)
            val respBody = DevServerRouter.bodyStr(spec, "body")
            result[path] = FaultRegistry.HttpFaultOverride(statusCode = status, delayMs = delayMs, body = respBody)
        }
        return FaultOverrideParseOutcome.Valid(result)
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
        return DevServerRouter.okJson(payload)
    }
}
