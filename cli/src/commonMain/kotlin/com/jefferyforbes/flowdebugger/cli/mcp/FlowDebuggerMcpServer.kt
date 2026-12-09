package com.jefferyforbes.flowdebugger.cli.mcp

import com.jefferyforbes.flowdebugger.cli.CLI_VERSION
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.audit.VisualDiffEngine
import com.jefferyforbes.flowdebugger.cli.codegen.AgentSessionRecorder
import com.jefferyforbes.flowdebugger.cli.codegen.JourneyTestExporter
import com.jefferyforbes.flowdebugger.cli.parity.ParityCommand
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Native MCP (Model Context Protocol) JSON-RPC 2.0 stdio server (`flow_debugger mcp`)
 * exposing layout auditing, screenshot capture, overlay toggles, manifest hot-reload, and
 * UI step execution with strict 4 KB output bounding and `.artifacts/` spillover.
 */
internal object FlowDebuggerMcpServer {

    private const val PROTOCOL_VERSION = "2024-11-05"
    private const val MAX_INLINE_CHARS = 3600
    private const val MAX_INLINE_IMAGE_BYTES = 2 * 1024 * 1024
    internal const val MAX_FRAME_BYTES = 2 * 1024 * 1024
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private data class IncomingFrame(val payload: String, val contentLengthFramed: Boolean)

    private data class ToolExecutionResult(
        val ok: Boolean,
        val text: String,
        val inlinePngBase64: String? = null,
        val mimeType: String = "image/png"
    )

    fun serve(): Int {
        var spilloverSeq = 0
        while (true) {
            val frame = CliRuntime.readStdinLine()?.trim() ?: break
            if (frame.isEmpty()) continue
            val isHeaderBlock = isHeaderBlockLine(frame)
            val incoming = decodeIncomingFrame(frame, isHeaderBlock)
            if (incoming == null) {
                if (isHeaderBlock) {
                    emitResponse(errorResponse(null, -32700, "Invalid or truncated Content-Length frame"), contentLengthFramed = true)
                }
                continue
            }
            processRpcLine(incoming.payload, ++spilloverSeq, incoming.contentLengthFramed)
        }
        return 0
    }

    private fun isHeaderBlockLine(line: String): Boolean {
        if (line.startsWith("{") || line.startsWith("[")) return false
        val colonIdx = line.indexOf(':')
        if (colonIdx <= 0) return false
        return (0 until colonIdx).all { idx ->
            val ch = line[idx]
            ch.isLetterOrDigit() || ch == '-'
        }
    }

    private fun decodeIncomingFrame(firstLine: String, isHeaderBlock: Boolean): IncomingFrame? =
        if (isHeaderBlock) {
            readContentLengthBody(firstLine)?.let { IncomingFrame(it, contentLengthFramed = true) }
        } else {
            IncomingFrame(firstLine, contentLengthFramed = false)
        }

    private fun processRpcLine(requestLine: String, seq: Int, contentLengthFramed: Boolean) {
        val request = SafeJson.parseObjectOrNull(requestLine)
        if (request == null) {
            emitResponse(errorResponse(null, -32700, "Parse error"), contentLengthFramed)
            return
        }
        handleJsonRpcRequest(request, seq)?.let { emitResponse(it, contentLengthFramed) }
    }

    private fun emitResponse(response: String, contentLengthFramed: Boolean) {
        if (contentLengthFramed) {
            val byteLength = response.encodeToByteArray().size
            CliRuntime.writeStdoutRaw("Content-Length: $byteLength\r\n\r\n$response")
        } else {
            CliRuntime.writeStdoutLine(response)
        }
    }

    private fun readContentLengthBody(firstHeader: String): String? {
        val length = readContentLengthHeaderValue(firstHeader) ?: return null
        if (length <= 0) return null
        if (length > MAX_FRAME_BYTES) {
            drainOversizedBody(length)
            return null
        }
        val bytes = CliRuntime.readStdinBytes(length) ?: return null
        if (bytes.size < length) return null
        return bytes.decodeToString()
    }

    private fun drainOversizedBody(totalBytes: Int) {
        var remaining = totalBytes
        while (remaining > 0) {
            val chunkLen = minOf(remaining, 8192)
            val chunk = CliRuntime.readStdinBytes(chunkLen) ?: break
            if (chunk.isEmpty()) break
            remaining -= chunk.size
        }
    }

    private fun readContentLengthHeaderValue(firstHeader: String): Int? {
        var length: Int? = extractContentLengthIfPresent(firstHeader)
        while (true) {
            val line = CliRuntime.readStdinLine() ?: return null
            if (line.isBlank()) break
            extractContentLengthIfPresent(line)?.let { length = it }
        }
        return length?.takeIf { it > 0 }
    }

    private fun extractContentLengthIfPresent(headerLine: String): Int? =
        if (headerLine.startsWith("Content-Length:", ignoreCase = true)) {
            headerLine.substringAfter(':').trim().toIntOrNull()
        } else {
            null
        }

    internal fun handleJsonRpcRequest(request: JsonObject, seq: Int = 1): String? {
        val idElement = request["id"]
        val method = SafeJson.strOrNull(request["method"]).orEmpty()
        val params = SafeJson.objOrNull(request["params"])
        return when (method) {
            "initialize" -> successResponse(idElement, buildInitializeResult())
            "notifications/initialized", "notifications/cancelled" -> null
            "ping" -> successResponse(idElement, buildJsonObject {})
            "tools/list" -> successResponse(idElement, buildToolsListResult())
            "tools/call" -> successResponse(idElement, handleToolCall(params, seq))
            else -> if (idElement == null) null else errorResponse(idElement, -32601, "Method not found: $method")
        }
    }

    private fun buildInitializeResult(): JsonObject = buildJsonObject {
        put("protocolVersion", PROTOCOL_VERSION)
        put("capabilities", buildJsonObject { put("tools", buildJsonObject { put("listChanged", false) }) })
        put("serverInfo", buildJsonObject { put("name", "flow_debugger"); put("version", CLI_VERSION) })
    }

    private data class PropSpec(
        val name: String,
        val type: String = "string",
        val itemType: String? = null
    )

    private fun buildToolsListResult(): JsonObject = buildJsonObject {
        put(
            "tools",
            buildJsonArray {
                add(typedToolDef("fd_status", "Query active screen, preset, overlays, and scenario state", strProps("driver", "device", "package")))
                add(
                    typedToolDef(
                        "fd_screen",
                        "Fetch compact semantic screen snapshot with actionable UiSelectors",
                        strProps("driver", "device", "package", "format") + listOf(
                            PropSpec("min_touch_target", "integer"),
                            PropSpec("interactive_only", "boolean"),
                            PropSpec("include_screenshot", "boolean"),
                            PropSpec("scale", "number"),
                            PropSpec("quality", "integer")
                        )
                    )
                )
                add(
                    typedToolDef(
                        "fd_wait_for_idle",
                        "Wait deterministically for Compose settlement or screen/element conditions",
                        strProps(
                            "driver", "device", "package", "text", "gone_text", "test_tag",
                            "resource_id", "content_desc", "activity", "since_fingerprint", "format"
                        ) + listOf(
                            PropSpec("timeout_ms", "integer"),
                            PropSpec("min_quiet_frames", "integer"),
                            PropSpec("poll_interval_ms", "integer"),
                            PropSpec("min_touch_target", "integer"),
                            PropSpec("exact_text", "boolean"),
                            PropSpec("screen_changed", "boolean"),
                            PropSpec("settled", "boolean"),
                            PropSpec("interactive_only", "boolean"),
                            PropSpec("include_screenshot", "boolean"),
                            PropSpec("scale", "number"),
                            PropSpec("quality", "integer")
                        )
                    )
                )
                add(
                    typedToolDef(
                        "fd_events",
                        "Query or clear in-process causal telemetry events (http, exception, navigation, frame_metrics, breadcrumb)",
                        strProps("driver", "device", "package", "kind") + listOf(
                            PropSpec("since_seq", "integer"),
                            PropSpec("limit", "integer"),
                            PropSpec("clear", "boolean")
                        )
                    )
                )
                add(
                    typedToolDef(
                        "fd_env",
                        "Query or mutate runtime environment overrides (font_scale, dark_mode, rtl, orientation, recreate, reset)",
                        strProps("driver", "device", "package", "orientation") + listOf(
                            PropSpec("font_scale", "number"),
                            PropSpec("dark_mode", "boolean"),
                            PropSpec("rtl", "boolean"),
                            PropSpec("recreate", "boolean"),
                            PropSpec("reset", "boolean")
                        )
                    )
                )
                add(
                    typedToolDef(
                        "fd_parity",
                        "Compare two DevServer endpoints (static screen or lockstep journey replay across Android/iOS/Desktop)",
                        strProps("token_a", "token_b", "manifest_path", "steps_json") + listOf(
                            PropSpec("port_a", "integer"),
                            PropSpec("port_b", "integer"),
                            PropSpec("min_touch_a", "integer"),
                            PropSpec("min_touch_b", "integer"),
                            PropSpec("assert", "boolean")
                        )
                    )
                )
                add(
                    typedToolDef(
                        "fd_act",
                        "Execute a UI action step (step_json, steps_json, or ref/element_id), await frame settlement, and return screen diff",
                        strProps(
                            "driver", "device", "package", "step_json", "steps_json",
                            "ref", "element_id", "action", "input_text", "direction", "format"
                        ) + listOf(
                            PropSpec("timeout_ms", "integer"),
                            PropSpec("min_quiet_frames", "integer"),
                            PropSpec("min_touch_target", "integer"),
                            PropSpec("stop_on_failure", "boolean"),
                            PropSpec("settle_between_steps", "boolean"),
                            PropSpec("diff_only", "boolean"),
                            PropSpec("include_screenshot", "boolean"),
                            PropSpec("include_events", "boolean"),
                            PropSpec("scale", "number"),
                            PropSpec("quality", "integer")
                        )
                    )
                )
                add(typedToolDef("fd_audit", "Run layout, touch-target, accessibility, and optional SSIM visual diff audit (supports baseline diff, baseline_image, & format)", strProps("driver", "device", "package", "min_touch_target", "baseline", "baseline_image", "candidate_image", "format") + listOf(PropSpec("visual_threshold", "number"))))
                add(typedToolDef("fd_overlay", "Toggle layout bounds or touch-target overlays", strProps("driver", "device", "package", "state", "type")))
                add(typedToolDef("fd_capture", "Capture annotated layout screenshot (set inline_image=true for MCP image content; supports scale & format=png|webp|jpeg)", strProps("driver", "device", "package", "output_path", "banner", "inline_image", "scale", "format", "quality")))
                add(typedToolDef("fd_push_manifest", "Hot-reload FlowManifest JSON to running target", strProps("driver", "device", "package", "manifest_path")))
                add(typedToolDef("fd_dispatch_step", "Execute a FlowStep JSON action (tap, input, scroll, assert)", strProps("driver", "device", "package", "step_json")))
                add(typedToolDef("fd_playback", "Control journey playback and session recording/test graduation (play, pause, stop, next, prev, toggle, preset, delay, record_start, record_stop, export_test)", strProps("driver", "device", "package", "action", "preset_id", "delay_seconds", "test_name", "format", "output_path")))
                add(
                    typedToolDef(
                        "fd_scenario",
                        "Set or clear active scenario, state toggles, and DevServer fault injection (offline, clock_offset_ms, http_overrides_json)",
                        strProps("driver", "device", "package", "scenario", "key", "value", "http_overrides_json") + listOf(
                            PropSpec("reset", "boolean"),
                            PropSpec("offline", "boolean"),
                            PropSpec("clock_offset_ms", "integer")
                        )
                    )
                )
                add(typedToolDef("fd_crawl", "Run autonomous UI semantics crawler and return state graph & violations (supports baseline diff, fault/config matrix, transition retries, & format)", strProps("driver", "device", "package", "max_states", "max_depth", "strength", "min_touch_target", "assert_touch", "bundle_dir", "baseline", "format", "assert_regressions", "transition_retries", "summary_out", "sarif_out", "fault_matrix", "config_matrix")))
            }
        )
    }

    private fun strProps(vararg names: String): List<PropSpec> = names.map { PropSpec(it, "string") }

    private fun typedToolDef(name: String, description: String, props: List<PropSpec>): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        put(
            "inputSchema",
            buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        for (prop in props) {
                            put(
                                prop.name,
                                buildJsonObject {
                                    put("type", prop.type)
                                    if (prop.itemType != null) {
                                        put("items", buildJsonObject { put("type", prop.itemType) })
                                    }
                                }
                            )
                        }
                    }
                )
            }
        )
    }

    private fun handleToolCall(params: JsonObject?, seq: Int): JsonObject {
        val toolName = SafeJson.strOrNull(params?.get("name")).orEmpty()
        val args = SafeJson.objOrNull(params?.get("arguments")) ?: buildJsonObject {}
        val result = executeTool(toolName, args, seq)
        val boundedText = boundWithSpillover(toolName, seq, result.text)
        return buildJsonObject {
            put(
                "content",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", boundedText)
                        }
                    )
                    if (result.inlinePngBase64 != null) {
                        add(
                            buildJsonObject {
                                put("type", "image")
                                put("data", result.inlinePngBase64)
                                put("mimeType", result.mimeType)
                            }
                        )
                    }
                }
            )
            put("isError", !result.ok)
        }
    }

    private fun executeTool(name: String, args: JsonObject, seq: Int): ToolExecutionResult {
        val driver = SafeJson.strOrNull(args["driver"])?.takeIf { it.isNotBlank() } ?: "auto"
        val device = SafeJson.strOrNull(args["device"])?.takeIf { it.isNotBlank() }
        val pkg = SafeJson.strOrNull(args["package"])?.takeIf { it.isNotBlank() }
        return executeObservationTool(name, driver, device, pkg, args, seq)
            ?: executeControlTool(name, driver, device, pkg, args, seq)
            ?: ToolExecutionResult(false, "Unknown MCP tool '$name'")
    }

    private fun executeObservationTool(
        name: String,
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject,
        seq: Int
    ): ToolExecutionResult? = when (name) {
        "fd_status" -> toResult(executeViaDevServerOrCli("status", driver, device, pkg, listOf("--json")))
        "fd_screen" -> executeScreenTool(driver, device, pkg, args)
        "fd_events" -> toResult(executeEventsTool(driver, device, pkg, args))
        "fd_wait_for_idle" -> executeWaitForIdleTool(driver, device, pkg, args)
        "observe_screen" -> executeObserveScreenTool(driver, device, pkg, args)
        "assert_invariants" -> toResult(executeAssertInvariantsTool(driver, device, pkg, args, seq))
        "fd_audit" -> toResult(executeAuditTool(driver, device, pkg, args, seq))
        "fd_parity" -> toResult(executeParityTool(args))
        "fd_capture" -> executeCaptureTool(driver, device, pkg, args, seq)
        else -> null
    }

    private fun executeControlTool(
        name: String,
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject,
        seq: Int
    ): ToolExecutionResult? = when (name) {
        "run_journey" -> executeRunJourneyTool(driver, device, pkg, args)
        "fd_act" -> executeActTool(driver, device, pkg, args)
        "fd_env" -> toResult(executeEnvTool(driver, device, pkg, args))
        "fd_overlay" -> toResult(executeOverlayTool(driver, device, pkg, args))
        "fd_push_manifest" -> toResult(executePushManifestTool(driver, device, pkg, args))
        "fd_dispatch_step" -> toResult(executeDispatchStepTool(driver, device, pkg, args))
        "fd_playback" -> toResult(executePlaybackTool(driver, device, pkg, args))
        "fd_scenario" -> toResult(executeScenarioTool(driver, device, pkg, args))
        "fd_crawl" -> toResult(executeCrawlTool(driver, device, pkg, args, seq))
        else -> null
    }

    private fun toResult(pair: Pair<Boolean, String>): ToolExecutionResult =
        ToolExecutionResult(pair.first, pair.second)

    private fun executeScreenTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): ToolExecutionResult {
        val cmdArgs = mutableListOf<String>()
        intArg(args, "min_touch_target")?.let { cmdArgs.addAll(listOf("--min-touch-target", it.toString())) }
        val minTouch = intArg(args, "min_touch_target")?.takeIf { it > 0 } ?: 48
        val interactiveOnly = isTruthyArg(args["interactive_only"])
        val includeScreenshot = isTruthyArg(args["include_screenshot"])
        val scale = floatArg(args, "scale")
        val format = SafeJson.strOrNull(args["format"])?.trim()?.lowercase()
        val quality = intArg(args, "quality")
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        if (endpoint != null) {
            val reply = DevServerClient.fetchScreenJson(
                endpoint = endpoint,
                minTouchTargetDp = minTouch,
                options = DevServerClient.ScreenOptions(
                    interactiveOnly = interactiveOnly,
                    includeScreenshot = includeScreenshot,
                    scale = scale,
                    format = format,
                    quality = quality
                )
            )
            return extractReplyWithOptionalImage(reply.statusCode in 200..299, reply.error ?: reply.body)
        }
        if (driver == "devserver") return ToolExecutionResult(false, "No active DevServer endpoint found")
        return toResult(executeCliTool("screen", driver, device, pkg, cmdArgs))
    }

    private fun executeWaitForIdleTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): ToolExecutionResult {
        val timeoutMs = longArg(args, "timeout_ms") ?: 5_000L
        val minQuiet = intArg(args, "min_quiet_frames") ?: 2
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
            ?: return ToolExecutionResult(false, "No active DevServer endpoint found")
        val text = SafeJson.strOrNull(args["text"])?.takeIf { it.isNotBlank() }
        val goneText = SafeJson.strOrNull(args["gone_text"])?.takeIf { it.isNotBlank() }
        val testTag = SafeJson.strOrNull(args["test_tag"])?.takeIf { it.isNotBlank() }
        val resourceId = SafeJson.strOrNull(args["resource_id"])?.takeIf { it.isNotBlank() }
        val contentDesc = SafeJson.strOrNull(args["content_desc"])?.takeIf { it.isNotBlank() }
        val activity = SafeJson.strOrNull(args["activity"])?.takeIf { it.isNotBlank() }
        val screenChanged = isTruthyArg(args["screen_changed"])
        val settled = isTruthyArg(args["settled"])
        val hasCondition = listOf(text, goneText, testTag, resourceId, contentDesc, activity).any { it != null } ||
            screenChanged || settled
        if (!hasCondition) {
            val reply = DevServerClient.waitForIdle(endpoint, timeoutMs, minQuiet)
            return ToolExecutionResult(reply.statusCode in 200..299, reply.error ?: reply.body)
        }
        val reply = DevServerClient.waitForCondition(
            endpoint = endpoint,
            request = DevServerClient.WaitConditionRequest(
                text = text,
                goneText = goneText,
                testTag = testTag,
                resourceId = resourceId,
                contentDesc = contentDesc,
                activity = activity,
                exactText = isTruthyArg(args["exact_text"]),
                screenChanged = screenChanged,
                sinceFingerprint = SafeJson.strOrNull(args["since_fingerprint"])?.takeIf { it.isNotBlank() },
                settled = settled,
                timeoutMs = timeoutMs,
                pollIntervalMs = longArg(args, "poll_interval_ms") ?: 100L,
                minTouchTargetDp = intArg(args, "min_touch_target")?.takeIf { it > 0 } ?: 48,
                interactiveOnly = isTruthyArg(args["interactive_only"]),
                includeScreenshot = isTruthyArg(args["include_screenshot"]),
                scale = floatArg(args, "scale"),
                format = SafeJson.strOrNull(args["format"]),
                quality = intArg(args, "quality")
            )
        )
        return extractReplyWithOptionalImage(reply.statusCode in 200..299, reply.error ?: reply.body)
    }

    private fun executeObserveScreenTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): ToolExecutionResult {
        val compact = SafeJson.strOrNull(args["compact"])?.lowercase() != "false" &&
            SafeJson.boolOrNull(args["compact"]) != false
        val result = executeScreenTool(driver, device, pkg, JsonObject(args + ("interactive_only" to JsonPrimitive(compact))))
        if (!result.ok) return result
        val bounded = if (result.text.length > 4096) result.text.take(4060) + "\n... [truncated to 4KB]" else result.text
        return result.copy(text = bounded)
    }

    private fun executeRunJourneyTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): ToolExecutionResult {
        val stepsArray = SafeJson.arrayOrNull(args["steps"])
            ?: SafeJson.strOrNull(args["steps"])?.let { SafeJson.parseArrayOrNull(it) }
            ?: return ToolExecutionResult(false, "Missing or invalid 'steps' JSON array")
        val stopOnFailure = SafeJson.boolOrNull(args["stop_on_failure"])
            ?: (SafeJson.strOrNull(args["stop_on_failure"])?.lowercase() != "false")
        val settleBetween = SafeJson.boolOrNull(args["settle_between_steps"])
            ?: (SafeJson.strOrNull(args["settle_between_steps"])?.lowercase() != "false")
        val timeoutMs = longArg(args, "timeout_ms") ?: 1_500L
        val quietFrames = intArg(args, "min_quiet_frames") ?: 2
        val minTouch = intArg(args, "min_touch_target")?.takeIf { it > 0 }
        val diffOnly = isTruthyArg(args["diff_only"])
        val includeScreenshot = isTruthyArg(args["include_screenshot"])
        val scale = floatArg(args, "scale")
        val format = SafeJson.strOrNull(args["format"])
        val quality = intArg(args, "quality")

        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        if (endpoint != null) {
            val reply = DevServerClient.dispatchActBatchJson(
                endpoint = endpoint,
                stepsJson = stepsArray.toString(),
                options = DevServerClient.ActBatchOptions(
                    stopOnFailure = stopOnFailure,
                    settleBetweenSteps = settleBetween,
                    act = DevServerClient.ActOptions(
                        timeoutMs = timeoutMs,
                        minQuietFrames = quietFrames,
                        minTouchTargetDp = minTouch,
                        diffOnly = diffOnly,
                        includeScreenshot = includeScreenshot,
                        scale = scale,
                        format = format,
                        quality = quality
                    )
                )
            )
            return extractReplyWithOptionalImage(reply.statusCode in 200..299, reply.error ?: reply.body)
        }
        if (driver == "devserver") return ToolExecutionResult(false, "No active DevServer endpoint found")
        return executeCliStepBatch(
            CliStepBatchRequest(driver, device, pkg, stepsArray, timeoutMs, quietFrames, minTouch, stopOnFailure)
        )
    }

    private data class CliStepBatchRequest(
        val driver: String,
        val device: String?,
        val pkg: String?,
        val stepsArray: JsonArray,
        val timeoutMs: Long,
        val quietFrames: Int,
        val minTouch: Int?,
        val stopOnFailure: Boolean
    )

    private fun executeCliStepBatch(request: CliStepBatchRequest): ToolExecutionResult {
        var lastResult: Pair<Boolean, String> = true to "No steps executed"
        for (el in request.stepsArray) {
            val cmdArgs = mutableListOf(
                el.toString(),
                "--timeout-ms", request.timeoutMs.toString(),
                "--min-quiet-frames", request.quietFrames.toString()
            )
            if (request.minTouch != null) cmdArgs.addAll(listOf("--min-touch-target", request.minTouch.toString()))
            lastResult = executeCliTool("act", request.driver, request.device, request.pkg, cmdArgs)
            if (!lastResult.first && request.stopOnFailure) return toResult(lastResult)
        }
        return toResult(lastResult)
    }

    private fun executeAssertInvariantsTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject,
        seq: Int
    ): Pair<Boolean, String> {
        val (ok, raw) = executeAuditTool(driver, device, pkg, args, seq)
        if (!ok) return false to raw
        val obj = SafeJson.parseObjectOrNull(raw) ?: return false to truncateToolPayload(raw)
        val touchViolations = SafeJson.intOrNull(obj["touch_target_violations_count"]) ?: 0
        val layoutIssues = SafeJson.intOrNull(obj["layout_issues_count"]) ?: 0
        val passed = touchViolations == 0 && layoutIssues == 0
        val summary = formatInvariantsSummary(obj, passed, touchViolations, layoutIssues)
        return passed to truncateToolPayload(summary)
    }

    private fun formatInvariantsSummary(
        obj: JsonObject,
        passed: Boolean,
        touchViolations: Int,
        layoutIssues: Int
    ): String {
        val failingElements = collectFailingTouchElements(obj)
        return buildJsonObject {
            put("passed", passed)
            put("activity", SafeJson.strOrNull(obj["activity"]) ?: "Unknown")
            put("touch_target_violations_count", touchViolations)
            put("layout_issues_count", layoutIssues)
            put("violations", failingElements)
            SafeJson.arrayOrNull(obj["defects"])?.let { put("defects", it) }
        }.toString()
    }

    private fun collectFailingTouchElements(obj: JsonObject): JsonArray = buildJsonArray {
        SafeJson.arrayOrNull(obj["interactive_elements"]).orEmpty()
            .mapNotNull { SafeJson.objOrNull(it) }
            .filter { SafeJson.boolOrNull(it["passes_48dp"]) == false }
            .forEach { add(it) }
    }

    private fun truncateToolPayload(text: String): String =
        if (text.length > 4096) text.take(4060) + "\n... [truncated to 4KB]" else text

    private fun executeActTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): ToolExecutionResult {
        val stepsJson = SafeJson.strOrNull(args["steps_json"])?.takeIf { it.isNotBlank() }
        val stepJson = resolveActStepPayload(args)
        if (stepsJson == null && stepJson == null) {
            return ToolExecutionResult(false, "Missing required argument 'step_json', 'steps_json', 'ref', or 'element_id'")
        }
        stepJson?.let { AgentSessionRecorder.recordStepJson(it) }
        val opts = parseActOptions(args)
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        if (endpoint != null) {
            return executeDevServerAct(endpoint, stepJson, stepsJson, opts)
        }
        if (driver == "devserver") return ToolExecutionResult(false, "No active DevServer endpoint found")
        if (stepsJson != null) {
            val arr = SafeJson.parseArrayOrNull(stepsJson)
                ?: return ToolExecutionResult(false, "Invalid JSON array in 'steps_json'")
            return executeCliStepBatch(
                CliStepBatchRequest(driver, device, pkg, arr, opts.timeoutMs, opts.quietFrames, opts.minTouch, stopOnFailure = true)
            )
        }
        val cmdArgs = mutableListOf(stepJson!!, "--timeout-ms", opts.timeoutMs.toString(), "--min-quiet-frames", opts.quietFrames.toString())
        opts.minTouch?.let { cmdArgs.addAll(listOf("--min-touch-target", it.toString())) }
        return toResult(executeCliTool("act", driver, device, pkg, cmdArgs))
    }

    private data class ActCallOptions(
        val timeoutMs: Long,
        val quietFrames: Int,
        val minTouch: Int?,
        val stopOnFailure: Boolean,
        val settleBetween: Boolean,
        val diffOnly: Boolean,
        val includeScreenshot: Boolean,
        val includeEvents: Boolean,
        val scale: Float?,
        val format: String?,
        val quality: Int?
    )

    private fun parseActOptions(args: JsonObject): ActCallOptions = ActCallOptions(
        timeoutMs = longArg(args, "timeout_ms") ?: 1_500L,
        quietFrames = intArg(args, "min_quiet_frames") ?: 2,
        minTouch = intArg(args, "min_touch_target")?.takeIf { it > 0 },
        stopOnFailure = SafeJson.boolOrNull(args["stop_on_failure"])
            ?: (SafeJson.strOrNull(args["stop_on_failure"])?.lowercase() != "false"),
        settleBetween = SafeJson.boolOrNull(args["settle_between_steps"])
            ?: (SafeJson.strOrNull(args["settle_between_steps"])?.lowercase() != "false"),
        diffOnly = isTruthyArg(args["diff_only"]),
        includeScreenshot = isTruthyArg(args["include_screenshot"]),
        includeEvents = isTruthyArg(args["include_events"]),
        scale = floatArg(args, "scale"),
        format = SafeJson.strOrNull(args["format"]),
        quality = intArg(args, "quality")
    )

    private fun executeDevServerAct(
        endpoint: DevServerClient.EndpointConfig,
        stepJson: String?,
        stepsJson: String?,
        opts: ActCallOptions
    ): ToolExecutionResult {
        val actOpts = DevServerClient.ActOptions(
            timeoutMs = opts.timeoutMs,
            minQuietFrames = opts.quietFrames,
            minTouchTargetDp = opts.minTouch,
            diffOnly = opts.diffOnly,
            includeScreenshot = opts.includeScreenshot,
            scale = opts.scale,
            format = opts.format,
            quality = opts.quality,
            includeEvents = opts.includeEvents
        )
        val reply = if (stepsJson != null) {
            DevServerClient.dispatchActBatchJson(
                endpoint,
                stepsJson,
                DevServerClient.ActBatchOptions(opts.stopOnFailure, opts.settleBetween, actOpts)
            )
        } else {
            DevServerClient.dispatchActJson(endpoint, stepJson!!, actOpts)
        }
        return extractReplyWithOptionalImage(reply.statusCode in 200..299, reply.error ?: reply.body)
    }

    private fun executeParityTool(args: JsonObject): Pair<Boolean, String> {
        val portA = intArg(args, "port_a")
        val portB = intArg(args, "port_b")
        if (portA == null || portB == null || portA <= 0 || portB <= 0) {
            return false to "Missing required integer arguments 'port_a' and 'port_b'"
        }
        val epA = DevServerClient.EndpointConfig(portA, SafeJson.strOrNull(args["token_a"]).orEmpty(), "endpoint_a")
        val epB = DevServerClient.EndpointConfig(portB, SafeJson.strOrNull(args["token_b"]).orEmpty(), "endpoint_b")
        val assertSync = isTruthyArg(args["assert"])
        val manifestPath = SafeJson.strOrNull(args["manifest_path"])?.takeIf { it.isNotBlank() }
        val stepsJson = SafeJson.strOrNull(args["steps_json"])?.takeIf { it.isNotBlank() }
        if (manifestPath != null || stepsJson != null) {
            return executeLockstepParityTool(epA, epB, manifestPath, stepsJson, args, assertSync)
        }
        val diff = ParityCommand.compareEndpoints(epA, epB, intArg(args, "min_touch_a") ?: 48)
        return (!assertSync || diff.inSync) to diff.reportJson
    }

    private fun executeLockstepParityTool(
        epA: DevServerClient.EndpointConfig,
        epB: DevServerClient.EndpointConfig,
        manifestPath: String?,
        stepsJson: String?,
        args: JsonObject,
        assertSync: Boolean
    ): Pair<Boolean, String> {
        val steps = resolveMcpLockstepSteps(manifestPath, stepsJson)
            ?: return false to "Unable to resolve lockstep parity steps from manifest_path or steps_json"
        val result = ParityCommand.compareJourneyLockstep(
            epA, epB, steps,
            minTouchA = intArg(args, "min_touch_a") ?: 48,
            minTouchB = intArg(args, "min_touch_b") ?: 44
        )
        return (!assertSync || result.inSync) to result.reportJson
    }

    private fun resolveMcpLockstepSteps(manifestPath: String?, stepsJson: String?): List<String>? {
        val steps = if (manifestPath != null) {
            val raw = CompareFiles.read(manifestPath) ?: return null
            ParityCommand.extractStepJsonsFromManifest(raw)
        } else {
            SafeJson.parseArrayOrNull(stepsJson.orEmpty()).orEmpty().mapNotNull { SafeJson.objOrNull(it)?.toString() }
        }
        return steps.takeIf { it.isNotEmpty() }
    }

    private fun executeEnvTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
            ?: return false to "No active DevServer endpoint found for env override"
        val reset = isTruthyArg(args["reset"])
        val recreate = isTruthyArg(args["recreate"])
        val fontScale = floatArg(args, "font_scale")
        val darkMode = SafeJson.boolOrNull(args["dark_mode"])
        val rtl = SafeJson.boolOrNull(args["rtl"])
        val orientation = SafeJson.strOrNull(args["orientation"])
        val reply = if (!reset && !recreate && fontScale == null && darkMode == null && rtl == null && orientation == null) {
            DevServerClient.fetchEnvJson(endpoint)
        } else {
            DevServerClient.configureEnv(
                endpoint,
                DevServerClient.EnvConfigRequest(fontScale, darkMode, rtl, orientation, recreate, reset)
            )
        }
        return (reply.statusCode in 200..299) to (reply.error ?: reply.body)
    }

    private fun executeEventsTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
            ?: return false to "No active DevServer endpoint found for telemetry events"
        val reply = if (isTruthyArg(args["clear"])) {
            DevServerClient.clearEvents(endpoint)
        } else {
            DevServerClient.fetchEventsJson(
                endpoint = endpoint,
                sinceSeq = longArg(args, "since_seq"),
                kind = SafeJson.strOrNull(args["kind"]),
                limit = intArg(args, "limit")
            )
        }
        return (reply.statusCode in 200..299) to (reply.error ?: reply.body)
    }

    private fun resolveActStepPayload(args: JsonObject): String? {
        SafeJson.strOrNull(args["step_json"])?.takeIf { it.isNotBlank() }?.let { return it }
        val ref = SafeJson.strOrNull(args["ref"])?.takeIf { it.isNotBlank() }
        val elementId = SafeJson.strOrNull(args["element_id"])?.takeIf { it.isNotBlank() }
        if (ref == null && elementId == null) return null
        return buildJsonObject {
            ref?.let { put("ref", it) }
            elementId?.let { put("element_id", it) }
            SafeJson.strOrNull(args["action"])?.takeIf { it.isNotBlank() }?.let { put("action", it) }
            SafeJson.strOrNull(args["input_text"])?.let { put("input_text", it) }
            SafeJson.strOrNull(args["direction"])?.takeIf { it.isNotBlank() }?.let { put("direction", it) }
        }.toString()
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun extractReplyWithOptionalImage(ok: Boolean, body: String): ToolExecutionResult {
        val obj = SafeJson.parseObjectOrNull(body) ?: return ToolExecutionResult(ok, body)
        val b64 = SafeJson.strOrNull(obj["screenshot_base64"])?.takeIf { it.isNotBlank() }
            ?: return ToolExecutionResult(ok, body)
        val mime = SafeJson.strOrNull(obj["screenshot_mime_type"]) ?: "image/png"
        val stripped = JsonObject(obj.filterKeys { it != "screenshot_base64" } + ("screenshot_attached" to JsonPrimitive(true))).toString()
        val decodedLen = runCatching { Base64.decode(b64).size }.getOrDefault(0)
        val validB64 = if (decodedLen in 1..MAX_INLINE_IMAGE_BYTES) b64 else null
        return ToolExecutionResult(ok, stripped, validB64, mime)
    }

    private fun intArg(args: JsonObject, key: String): Int? =
        SafeJson.intOrNull(args[key]) ?: SafeJson.strOrNull(args[key])?.toIntOrNull()

    private fun longArg(args: JsonObject, key: String): Long? =
        SafeJson.longOrNull(args[key]) ?: SafeJson.strOrNull(args[key])?.toLongOrNull()

    private fun floatArg(args: JsonObject, key: String): Float? =
        SafeJson.doubleOrNull(args[key])?.toFloat() ?: SafeJson.strOrNull(args[key])?.toFloatOrNull()

    private fun executePlaybackTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val action = SafeJson.strOrNull(args["action"])?.trim()?.lowercase()
            ?: return false to "Missing required argument 'action'"
        return when (action) {
            "play", "pause", "stop", "next", "prev", "toggle" ->
                executeCliTool(action, driver, device, pkg, emptyList())
            "preset" -> {
                val presetId = SafeJson.strOrNull(args["preset_id"])
                    ?: return false to "Missing required argument 'preset_id' for preset action"
                executeCliTool("preset", driver, device, pkg, listOf(presetId, "--play"))
            }
            "delay" -> {
                val seconds = SafeJson.strOrNull(args["delay_seconds"])
                    ?: return false to "Missing required argument 'delay_seconds' for delay action"
                executeCliTool("delay", driver, device, pkg, listOf(seconds))
            }
            "record_start" -> {
                AgentSessionRecorder.start(clearExisting = true)
                true to """{"recording":true,"recorded_steps":0}"""
            }
            "record_stop" -> {
                val recorded = AgentSessionRecorder.stop()
                true to """{"recording":false,"recorded_steps":${recorded.size}}"""
            }
            "export_test" -> exportRecordedSession(args, pkg)
            else -> false to "Unsupported playback action '$action'"
        }
    }

    private fun exportRecordedSession(args: JsonObject, pkg: String?): Pair<Boolean, String> {
        val steps = AgentSessionRecorder.snapshot()
        if (steps.isEmpty()) return false to "No recorded steps to export (call fd_playback action=record_start first)"
        val testName = SafeJson.strOrNull(args["test_name"])?.takeIf { it.isNotBlank() } ?: "RecordedJourney"
        val format = SafeJson.strOrNull(args["format"])?.trim()?.lowercase() ?: "compose"
        val rendered = if (format == "manifest") {
            JourneyTestExporter.exportFlowManifest(testName, steps, appId = pkg ?: "com.example.app")
        } else {
            JourneyTestExporter.exportComposeUiTest(testName, steps)
        }
        val outPath = SafeJson.strOrNull(args["output_path"])?.takeIf { it.isNotBlank() }
        if (outPath != null) {
            CompareFiles.write(outPath, rendered)
        }
        return true to rendered
    }

    private data class ScenarioFaultParams(
        val offline: Boolean?,
        val clockOffsetMs: Long?,
        val overridesObj: JsonObject?,
    ) {
        val hasAny: Boolean get() = offline != null || clockOffsetMs != null || overridesObj != null
    }

    private fun parseScenarioFaultParams(args: JsonObject): ScenarioFaultParams {
        val offline = SafeJson.boolOrNull(args["offline"])
            ?: SafeJson.strOrNull(args["offline"])?.trim()?.lowercase()?.toBooleanStrictOrNull()
        val clockOffsetMs = longArg(args, "clock_offset_ms")
        val overridesObj = SafeJson.objOrNull(args["http_overrides_json"])
            ?: SafeJson.strOrNull(args["http_overrides_json"])?.let { SafeJson.parseObjectOrNull(it) }
        return ScenarioFaultParams(offline, clockOffsetMs, overridesObj)
    }

    private fun applyScenarioFaults(
        driver: String,
        device: String?,
        pkg: String?,
        faults: ScenarioFaultParams,
        reset: Boolean
    ): Pair<Boolean, String>? {
        if (!faults.hasAny) {
            if (reset) {
                CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)?.let { endpoint ->
                    DevServerClient.configureFaults(endpoint, reset = true)
                }
            }
            return null
        }
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
            ?: return false to "Fault injection requires an active DevServer endpoint"
        val faultReply = DevServerClient.configureFaults(
            endpoint,
            faults.clockOffsetMs,
            faults.offline,
            faults.overridesObj,
            reset
        )
        return if (faultReply.statusCode in 200..299) true to faultReply.body else false to (faultReply.error ?: faultReply.body)
    }

    private fun executeScenarioTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val reset = isTruthyArg(args["reset"])
        val scenario = SafeJson.strOrNull(args["scenario"])?.takeIf { it.isNotBlank() }
        val key = SafeJson.strOrNull(args["key"])?.takeIf { it.isNotBlank() }
        val value = SafeJson.strOrNull(args["value"])
        val faultResult = applyScenarioFaults(driver, device, pkg, parseScenarioFaultParams(args), reset)
        if (faultResult != null && (!faultResult.first || (scenario == null && key == null))) {
            return faultResult
        }
        val (command, cmdArgs) = resolveScenarioCommand(reset, scenario, key, value)
            ?: return false to "Provide 'scenario', 'key'+'value', fault params, or 'reset=true'"
        return executeCliTool(command, driver, device, pkg, cmdArgs)
    }

    private fun resolveScenarioCommand(
        reset: Boolean,
        scenario: String?,
        key: String?,
        value: String?
    ): Pair<String, List<String>>? {
        if (key != null) {
            return if (value != null) "state-toggle" to appendResetFlag(listOf(key, value), reset) else null
        }
        if (scenario != null) return "scenario" to appendResetFlag(listOf(scenario), reset)
        return if (reset) "clear-toggles" to emptyList() else null
    }

    private fun appendResetFlag(base: List<String>, reset: Boolean): List<String> =
        if (reset) base + "--reset" else base

    private fun executeCrawlTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject,
        seq: Int
    ): Pair<Boolean, String> {
        val outPath = ".artifacts/flow-debugger/mcp_crawl_$seq.json"
        CompareFiles.mkdirs(".artifacts/flow-debugger")
        CliRuntime.removeFile(outPath)
        val cmdArgs = mutableListOf("-o", outPath)
        SafeJson.strOrNull(args["max_states"])?.let { cmdArgs.addAll(listOf("--max-states", it)) }
        SafeJson.strOrNull(args["max_depth"])?.let { cmdArgs.addAll(listOf("--max-depth", it)) }
        SafeJson.strOrNull(args["strength"])?.let { cmdArgs.addAll(listOf("--strength", it)) }
        SafeJson.strOrNull(args["min_touch_target"])?.let { cmdArgs.addAll(listOf("--min-touch-target", it)) }
        SafeJson.strOrNull(args["bundle_dir"])?.let { cmdArgs.addAll(listOf("--bundle-dir", it)) }
        SafeJson.strOrNull(args["baseline"])?.let { cmdArgs.addAll(listOf("--baseline", it)) }
        SafeJson.strOrNull(args["format"])?.let { cmdArgs.addAll(listOf("--format", it)) }
        val transitionRetriesArg = SafeJson.strOrNull(args["transition_retries"])
            ?: SafeJson.intOrNull(args["transition_retries"])?.toString()
        transitionRetriesArg?.let { cmdArgs.addAll(listOf("--transition-retries", it)) }
        SafeJson.strOrNull(args["summary_out"])?.let { cmdArgs.addAll(listOf("--summary-out", it)) }
        SafeJson.strOrNull(args["sarif_out"])?.let { cmdArgs.addAll(listOf("--sarif-out", it)) }
        SafeJson.strOrNull(args["fault_matrix"])?.let { cmdArgs.addAll(listOf("--fault-matrix", it)) }
        SafeJson.strOrNull(args["config_matrix"])?.let { cmdArgs.addAll(listOf("--config-matrix", it)) }
        if (isTruthyArg(args["assert_touch"])) cmdArgs.add("--assert-touch")
        if (isTruthyArg(args["assert_regressions"])) cmdArgs.add("--assert-regressions")
        val (ok, msg) = executeCliTool("crawl", driver, device, pkg, cmdArgs)
        val graphPreview = if (CliRuntime.fileExists(outPath)) "Crawl artifact saved: $outPath\n$msg" else msg
        return ok to graphPreview
    }

    private fun isTruthyArg(element: JsonElement?): Boolean =
        SafeJson.boolOrNull(element) == true || SafeJson.strOrNull(element)?.trim()?.lowercase() == "true"

    private fun executeAuditTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject,
        seq: Int
    ): Pair<Boolean, String> {
        val baselineImage = SafeJson.strOrNull(args["baseline_image"])?.takeIf { it.isNotBlank() }
        val candidateImage = SafeJson.strOrNull(args["candidate_image"])?.takeIf { it.isNotBlank() }
        if (baselineImage != null && candidateImage != null) {
            val threshold = SafeJson.doubleOrNull(args["visual_threshold"]) ?: VisualDiffEngine.DEFAULT_SSIM_THRESHOLD
            val diff = VisualDiffEngine.compareImages(baselineImage, candidateImage, threshold)
            return diff.passed to VisualDiffEngine.formatJson(diff)
        }
        val cmdArgs = mutableListOf("--format", SafeJson.strOrNull(args["format"]) ?: "json")
        SafeJson.strOrNull(args["min_touch_target"])?.let { cmdArgs.addAll(listOf("--min-touch-target", it)) }
        SafeJson.strOrNull(args["baseline"])?.let { cmdArgs.addAll(listOf("--baseline", it)) }
        val outPath = ".artifacts/flow-debugger/mcp_audit_$seq.json"
        CompareFiles.mkdirs(".artifacts/flow-debugger")
        CliRuntime.removeFile(outPath)
        cmdArgs.addAll(listOf("-o", outPath))
        val (ok, msg) = executeCliTool("audit", driver, device, pkg, cmdArgs)
        val reportText = if (CliRuntime.fileExists(outPath)) CompareFiles.read(outPath) else null
        return ok to (reportText ?: msg)
    }

    private fun executeOverlayTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val state = SafeJson.strOrNull(args["state"]) ?: "on"
        val type = SafeJson.strOrNull(args["type"]) ?: "all"
        return executeCliTool("overlay", driver, device, pkg, listOf(state, "--type", type))
    }

    private data class CaptureToolArgs(
        val explicitOutPath: String?,
        val wantInline: Boolean,
        val scale: Float?,
        val format: String?,
        val quality: Int?,
        val banner: String?
    )

    private fun parseCaptureToolArgs(args: JsonObject): CaptureToolArgs = CaptureToolArgs(
        explicitOutPath = SafeJson.strOrNull(args["output_path"])?.takeIf { it.isNotBlank() },
        wantInline = isTruthyArg(args["inline_image"]),
        scale = floatArg(args, "scale"),
        format = SafeJson.strOrNull(args["format"])?.trim()?.lowercase(),
        quality = intArg(args, "quality"),
        banner = SafeJson.strOrNull(args["banner"])
    )

    private fun executeCaptureTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject,
        seq: Int
    ): ToolExecutionResult {
        val capArgs = parseCaptureToolArgs(args)
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        if (endpoint != null && capArgs.banner == null && endpoint.platform != "ios") {
            tryCaptureViaDevServer(endpoint, capArgs, seq)?.let { return it }
        }
        if (driver == "devserver") return ToolExecutionResult(false, "No active DevServer endpoint found")
        return captureViaCliFallback(driver, device, pkg, capArgs, seq)
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun tryCaptureViaDevServer(
        endpoint: DevServerClient.EndpointConfig,
        capArgs: CaptureToolArgs,
        seq: Int
    ): ToolExecutionResult? {
        val reply = DevServerClient.capturePng(
            endpoint = endpoint,
            options = DevServerClient.CaptureOptions(
                bounds = true,
                touch = true,
                keepOverlays = false,
                minTouchTargetDp = 48,
                keepPullTab = false,
                scale = capArgs.scale,
                format = capArgs.format,
                quality = capArgs.quality
            )
        )
        if (reply.statusCode !in 200..299) return null
        val obj = SafeJson.parseObjectOrNull(reply.body) ?: return null
        val base64 = SafeJson.strOrNull(obj["data"])?.takeIf { it.isNotBlank() } ?: return null
        return buildCaptureSuccessResult(obj, base64, capArgs, seq)
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun buildCaptureSuccessResult(
        obj: JsonObject,
        base64: String,
        capArgs: CaptureToolArgs,
        seq: Int
    ): ToolExecutionResult {
        val mimeType = SafeJson.strOrNull(obj["mime_type"]) ?: "image/png"
        val ext = SafeJson.strOrNull(obj["format"]) ?: "png"
        val outPath = resolveCaptureOutPath(capArgs, seq, ext)
        val decoded = runCatching { Base64.decode(base64) }.getOrNull()
        writeDecodedCaptureIfNeeded(outPath, decoded)
        val inlineData = selectInlineCaptureData(capArgs.wantInline, decoded, base64)
        val location = outPath?.let { " at $it" }.orEmpty()
        return ToolExecutionResult(true, "Captured $ext screenshot$location (${decoded?.size ?: 0} bytes)", inlineData, mimeType)
    }

    private fun resolveCaptureOutPath(capArgs: CaptureToolArgs, seq: Int, ext: String): String? =
        capArgs.explicitOutPath ?: ".artifacts/flow-debugger/mcp_capture_$seq.$ext".takeIf { !capArgs.wantInline }

    private fun writeDecodedCaptureIfNeeded(outPath: String?, decoded: ByteArray?) {
        if (outPath == null || decoded == null) return
        CompareFiles.mkdirs(".artifacts/flow-debugger")
        CliRuntime.writeFileBytes(outPath, decoded)
    }

    private fun selectInlineCaptureData(wantInline: Boolean, decoded: ByteArray?, base64: String): String? =
        if (wantInline && decoded != null && decoded.size <= MAX_INLINE_IMAGE_BYTES) base64 else null

    @OptIn(ExperimentalEncodingApi::class)
    private fun captureViaCliFallback(
        driver: String,
        device: String?,
        pkg: String?,
        capArgs: CaptureToolArgs,
        seq: Int
    ): ToolExecutionResult {
        val outPath = capArgs.explicitOutPath ?: ".artifacts/flow-debugger/mcp_capture_$seq.png"
        val cmdArgs = mutableListOf("-o", outPath)
        capArgs.banner?.let { cmdArgs.addAll(listOf("-b", it)) }
        val (ok, msg) = executeCliTool("capture", driver, device, pkg, cmdArgs)
        val pngBase64 = if (ok && capArgs.wantInline) {
            CliRuntime.readFileBytes(outPath)
                ?.takeIf { it.isNotEmpty() && it.size <= MAX_INLINE_IMAGE_BYTES }
                ?.let { Base64.encode(it) }
        } else {
            null
        }
        val text = if (ok) "Captured screenshot at $outPath\n$msg" else msg
        return ToolExecutionResult(ok, text, pngBase64)
    }

    private fun executePushManifestTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val path = SafeJson.strOrNull(args["manifest_path"])
            ?: return false to "Missing required argument 'manifest_path'"
        return executeCliTool("push", driver, device, pkg, listOf(path))
    }

    private fun executeDispatchStepTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val stepJson = SafeJson.strOrNull(args["step_json"])
            ?: return false to "Missing required argument 'step_json'"
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        if (driver != "devserver" && (driver != "auto" || endpoint == null)) {
            return executeCliTool("dispatch-step", driver, device, pkg, listOf(stepJson))
        }
        val targetEndpoint = endpoint ?: return false to "No active DevServer endpoint found"
        val reply = DevServerClient.dispatchStepJson(targetEndpoint, stepJson)
        return (reply.statusCode in 200..299) to (reply.error ?: reply.body)
    }

    private fun executeViaDevServerOrCli(
        command: String,
        driver: String,
        device: String?,
        pkg: String?,
        cmdArgs: List<String>
    ): Pair<Boolean, String> {
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        if ((driver == "devserver" || driver == "auto") && endpoint != null && command == "status") {
            val reply = DevServerClient.fetchStatusJson(endpoint)
            return (reply.statusCode in 200..299) to (reply.error ?: reply.body)
        }
        return executeCliTool(command, driver, device, pkg, cmdArgs)
    }

    private fun executeCliTool(
        command: String,
        driver: String,
        device: String?,
        pkg: String?,
        cmdArgs: List<String>
    ): Pair<Boolean, String> {
        val prevDriver = FlowDebuggerCli.driverModeOverride
        val prevStdout = CliRuntime.stdoutWriterOverride
        val captured = StringBuilder()
        FlowDebuggerCli.driverModeOverride = driver
        CliRuntime.stdoutWriterOverride = { chunk ->
            if (captured.isNotEmpty() && !captured.endsWith("\n")) captured.append('\n')
            captured.append(chunk)
        }
        return try {
            val code = FlowDebuggerCli.dispatchCommand(command, device, pkg, cmdArgs)
            val output = captured.toString().trim()
            val summary = if (output.isNotEmpty()) output else "Command '$command' exited with code $code."
            (code == 0) to summary
        } finally {
            CliRuntime.stdoutWriterOverride = prevStdout
            FlowDebuggerCli.driverModeOverride = prevDriver
        }
    }

    internal fun boundWithSpillover(toolName: String, seq: Int, text: String): String {
        if (text.length <= MAX_INLINE_CHARS) return text
        CompareFiles.mkdirs(".artifacts/flow-debugger")
        val spillPath = ".artifacts/flow-debugger/${toolName}_$seq.txt"
        val wrote = CompareFiles.write(spillPath, text)
        val preview = text.take(MAX_INLINE_CHARS - 200)
        val note = if (wrote) "full payload saved to $spillPath" else "spillover write failed"
        return "$preview\n...\n[Truncated ${text.length} chars -> $note]"
    }

    private fun successResponse(id: JsonElement?, result: JsonObject): String =
        json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("jsonrpc", "2.0")
                if (id != null) put("id", id) else put("id", JsonPrimitive(null as String?))
                put("result", result)
            }
        )

    private fun errorResponse(id: JsonElement?, code: Int, message: String): String =
        json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("jsonrpc", "2.0")
                if (id != null) put("id", id) else put("id", JsonPrimitive(null as String?))
                put("error", buildJsonObject { put("code", code); put("message", message) })
            }
        )
}
