package com.jefferyforbes.flowdebugger.cli.mcp

import com.jefferyforbes.flowdebugger.cli.CLI_VERSION
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.json.Json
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

    private fun buildToolsListResult(): JsonObject = buildJsonObject {
        put(
            "tools",
            buildJsonArray {
                add(toolDef("fd_status", "Query active screen, preset, overlays, and scenario state", listOf("driver", "device", "package")))
                add(toolDef("fd_screen", "Fetch compact semantic screen snapshot with actionable UiSelectors", listOf("driver", "device", "package", "min_touch_target", "interactive_only")))
                add(toolDef("fd_wait_for_idle", "Wait deterministically for Compose recomposition and frame settlement", listOf("driver", "device", "package", "timeout_ms", "min_quiet_frames")))
                add(toolDef("observe_screen", "Observe interactive UI nodes and active defects bounded to <= 4 KB", listOf("driver", "device", "package", "min_touch_target", "compact")))
                add(toolDef("run_journey", "Execute a multi-step action batch with settlement between steps", listOf("driver", "device", "package", "steps", "stop_on_failure")))
                add(toolDef("assert_invariants", "Assert touch-target, clipping, and overlap invariants in one call", listOf("driver", "device", "package", "min_touch_target")))
                add(toolDef("fd_act", "Execute a UI action step (or steps_json batch), await frame settlement, and return screen diff", listOf("driver", "device", "package", "step_json", "steps_json", "timeout_ms", "min_quiet_frames", "min_touch_target", "stop_on_failure", "settle_between_steps", "diff_only")))
                add(toolDef("fd_audit", "Run layout, touch-target, and accessibility audit (supports baseline diff & format)", listOf("driver", "device", "package", "min_touch_target", "baseline", "format")))
                add(toolDef("fd_overlay", "Toggle layout bounds or touch-target overlays", listOf("driver", "device", "package", "state", "type")))
                add(toolDef("fd_capture", "Capture annotated layout screenshot (set inline_image=true for MCP image content; supports scale & format=png|webp|jpeg)", listOf("driver", "device", "package", "output_path", "banner", "inline_image", "scale", "format", "quality")))
                add(toolDef("fd_push_manifest", "Hot-reload FlowManifest JSON to running target", listOf("driver", "device", "package", "manifest_path")))
                add(toolDef("fd_dispatch_step", "Execute a FlowStep JSON action (tap, input, scroll, assert)", listOf("driver", "device", "package", "step_json")))
                add(toolDef("fd_playback", "Control journey playback (play, pause, stop, next, prev, toggle, preset, delay)", listOf("driver", "device", "package", "action", "preset_id", "delay_seconds")))
                add(toolDef("fd_scenario", "Set or clear active scenario and state toggles", listOf("driver", "device", "package", "scenario", "key", "value", "reset")))
                add(toolDef("fd_crawl", "Run autonomous UI semantics crawler and return state graph & violations (supports baseline diff, transition retries, & format)", listOf("driver", "device", "package", "max_states", "max_depth", "strength", "min_touch_target", "assert_touch", "bundle_dir", "baseline", "format", "assert_regressions", "transition_retries", "summary_out", "sarif_out")))
            }
        )
    }

    private fun toolDef(name: String, description: String, propNames: List<String>): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        put(
            "inputSchema",
            buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        for (prop in propNames) {
                            put(prop, buildJsonObject { put("type", "string") })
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

        return when (name) {
            "fd_status" -> toResult(executeViaDevServerOrCli("status", driver, device, pkg, listOf("--json")))
            "fd_screen" -> toResult(executeScreenTool(driver, device, pkg, args))
            "fd_wait_for_idle" -> toResult(executeWaitForIdleTool(driver, device, pkg, args))
            "observe_screen" -> toResult(executeObserveScreenTool(driver, device, pkg, args))
            "run_journey" -> toResult(executeRunJourneyTool(driver, device, pkg, args))
            "assert_invariants" -> toResult(executeAssertInvariantsTool(driver, device, pkg, args, seq))
            "fd_act" -> toResult(executeActTool(driver, device, pkg, args))
            "fd_audit" -> toResult(executeAuditTool(driver, device, pkg, args, seq))
            "fd_overlay" -> toResult(executeOverlayTool(driver, device, pkg, args))
            "fd_capture" -> executeCaptureTool(driver, device, pkg, args, seq)
            "fd_push_manifest" -> toResult(executePushManifestTool(driver, device, pkg, args))
            "fd_dispatch_step" -> toResult(executeDispatchStepTool(driver, device, pkg, args))
            "fd_playback" -> toResult(executePlaybackTool(driver, device, pkg, args))
            "fd_scenario" -> toResult(executeScenarioTool(driver, device, pkg, args))
            "fd_crawl" -> toResult(executeCrawlTool(driver, device, pkg, args, seq))
            else -> ToolExecutionResult(false, "Unknown MCP tool '$name'")
        }
    }

    private fun toResult(pair: Pair<Boolean, String>): ToolExecutionResult =
        ToolExecutionResult(pair.first, pair.second)

    private fun executeScreenTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val cmdArgs = mutableListOf<String>()
        SafeJson.strOrNull(args["min_touch_target"])?.let { cmdArgs.addAll(listOf("--min-touch-target", it)) }
        val minTouch = SafeJson.strOrNull(args["min_touch_target"])?.toIntOrNull()?.takeIf { it > 0 } ?: 48
        val interactiveOnly = SafeJson.strOrNull(args["interactive_only"])?.lowercase() == "true"
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        if (endpoint != null) {
            val reply = DevServerClient.fetchScreenJson(endpoint, minTouch, interactiveOnly)
            return (reply.statusCode in 200..299) to (reply.error ?: reply.body)
        }
        if (driver == "devserver") return false to "No active DevServer endpoint found"
        return executeCliTool("screen", driver, device, pkg, cmdArgs)
    }

    private fun executeWaitForIdleTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val timeoutMs = SafeJson.strOrNull(args["timeout_ms"])?.toLongOrNull() ?: 5_000L
        val minQuiet = SafeJson.strOrNull(args["min_quiet_frames"])?.toIntOrNull() ?: 2
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
            ?: return false to "No active DevServer endpoint found"
        val reply = DevServerClient.waitForIdle(endpoint, timeoutMs, minQuiet)
        return (reply.statusCode in 200..299) to (reply.error ?: reply.body)
    }

    private fun executeObserveScreenTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val minTouch = SafeJson.strOrNull(args["min_touch_target"])?.toIntOrNull()?.takeIf { it > 0 } ?: 48
        val compact = SafeJson.strOrNull(args["compact"])?.lowercase() != "false"
        val (ok, raw) = executeScreenTool(driver, device, pkg, JsonObject(args + ("interactive_only" to JsonPrimitive(compact))))
        if (!ok) return false to raw
        val bounded = if (raw.length > 4096) raw.take(4060) + "\n... [truncated to 4KB]" else raw
        return true to bounded
    }

    private fun executeRunJourneyTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
            ?: return false to "No active DevServer endpoint found"
        val stepsElement = args["steps"] ?: return false to "Missing required 'steps' array"
        val stopOnFailure = SafeJson.strOrNull(args["stop_on_failure"])?.lowercase() != "false"
        val payload = buildJsonObject {
            put("steps", stepsElement)
            put("stop_on_failure", stopOnFailure)
            put("settle_between_steps", true)
        }.toString()
        val reply = DevServerClient.execute(endpoint.port, "POST", "/v1/act/batch", endpoint.token, payload)
        return (reply.statusCode in 200..299) to (reply.error ?: reply.body)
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
        val bounded = if (raw.length > 4096) raw.take(4060) + "\n... [truncated to 4KB]" else raw
        return true to bounded
    }

    private fun executeActTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val stepsJson = SafeJson.strOrNull(args["steps_json"])?.takeIf { it.isNotBlank() }
        val stepJson = SafeJson.strOrNull(args["step_json"])?.takeIf { it.isNotBlank() }
        if (stepsJson == null && stepJson == null) {
            return false to "Missing required argument 'step_json' or 'steps_json'"
        }
        val timeoutMs = SafeJson.strOrNull(args["timeout_ms"])?.toLongOrNull() ?: 1_500L
        val quietFrames = SafeJson.strOrNull(args["min_quiet_frames"])?.toIntOrNull() ?: 2
        val minTouch = SafeJson.strOrNull(args["min_touch_target"])?.toIntOrNull()?.takeIf { it > 0 }
        val diffOnly = SafeJson.strOrNull(args["diff_only"])?.lowercase() == "true"
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        if (endpoint != null) {
            val reply = if (stepsJson != null) {
                val stopOnFailure = SafeJson.strOrNull(args["stop_on_failure"])?.lowercase() != "false"
                val settleBetween = SafeJson.strOrNull(args["settle_between_steps"])?.lowercase() != "false"
                DevServerClient.dispatchActBatchJson(endpoint, stepsJson, timeoutMs, quietFrames, minTouch, stopOnFailure, settleBetween)
            } else {
                DevServerClient.dispatchActJson(endpoint, stepJson!!, timeoutMs, quietFrames, minTouch, diffOnly)
            }
            return (reply.statusCode in 200..299) to (reply.error ?: reply.body)
        }
        if (driver == "devserver") return false to "No active DevServer endpoint found"
        if (stepsJson != null) {
            val arr = SafeJson.parseArrayOrNull(stepsJson)
                ?: return false to "Invalid JSON array in 'steps_json'"
            var lastResult: Pair<Boolean, String> = true to "No steps executed"
            for (el in arr) {
                val cmdArgs = mutableListOf(el.toString(), "--timeout-ms", timeoutMs.toString(), "--min-quiet-frames", quietFrames.toString())
                if (minTouch != null) cmdArgs.addAll(listOf("--min-touch-target", minTouch.toString()))
                lastResult = executeCliTool("act", driver, device, pkg, cmdArgs)
                if (!lastResult.first) return lastResult
            }
            return lastResult
        }
        val cmdArgs = mutableListOf(stepJson!!, "--timeout-ms", timeoutMs.toString(), "--min-quiet-frames", quietFrames.toString())
        if (minTouch != null) cmdArgs.addAll(listOf("--min-touch-target", minTouch.toString()))
        return executeCliTool("act", driver, device, pkg, cmdArgs)
    }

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
            else -> false to "Unsupported playback action '$action'"
        }
    }

    private fun executeScenarioTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val reset = SafeJson.strOrNull(args["reset"])?.lowercase() == "true"
        val scenario = SafeJson.strOrNull(args["scenario"])?.takeIf { it.isNotBlank() }
        val key = SafeJson.strOrNull(args["key"])?.takeIf { it.isNotBlank() }
        val value = SafeJson.strOrNull(args["value"])
        val (command, cmdArgs) = resolveScenarioCommand(reset, scenario, key, value)
            ?: return false to "Provide 'scenario', 'key'+'value', or 'reset=true'"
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

    @OptIn(ExperimentalEncodingApi::class)
    private fun executeCaptureTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject,
        seq: Int
    ): ToolExecutionResult {
        val explicitOutPath = SafeJson.strOrNull(args["output_path"])?.takeIf { it.isNotBlank() }
        val wantInline = SafeJson.strOrNull(args["inline_image"])?.lowercase() == "true"
        val scale = SafeJson.strOrNull(args["scale"])?.toFloatOrNull()
        val format = SafeJson.strOrNull(args["format"])?.trim()?.lowercase()
        val quality = SafeJson.strOrNull(args["quality"])?.toIntOrNull()
        val banner = SafeJson.strOrNull(args["banner"])

        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        if (endpoint != null && banner == null && endpoint.platform != "ios") {
            val reply = DevServerClient.capturePng(
                endpoint = endpoint,
                bounds = true,
                touch = true,
                keepOverlays = false,
                minTouchTargetDp = 48,
                keepPullTab = false,
                scale = scale,
                format = format,
                quality = quality
            )
            if (reply.statusCode in 200..299) {
                val obj = SafeJson.parseObjectOrNull(reply.body)
                val base64 = SafeJson.strOrNull(obj?.get("data"))
                val mimeType = SafeJson.strOrNull(obj?.get("mime_type")) ?: "image/png"
                val ext = SafeJson.strOrNull(obj?.get("format")) ?: "png"
                if (!base64.isNullOrBlank()) {
                    val outPath = explicitOutPath ?: if (!wantInline) ".artifacts/flow-debugger/mcp_capture_$seq.$ext" else null
                    val decoded = runCatching { Base64.decode(base64) }.getOrNull()
                    if (outPath != null && decoded != null) {
                        CompareFiles.mkdirs(".artifacts/flow-debugger")
                        CliRuntime.writeFileBytes(outPath, decoded)
                    }
                    val inlineData = if (wantInline && decoded != null && decoded.size <= MAX_INLINE_IMAGE_BYTES) base64 else null
                    val text = if (outPath != null) "Captured $ext screenshot at $outPath (${decoded?.size ?: 0} bytes)" else "Captured $ext screenshot (${decoded?.size ?: 0} bytes)"
                    return ToolExecutionResult(true, text, inlineData, mimeType)
                }
            }
        }
        if (driver == "devserver") return ToolExecutionResult(false, "No active DevServer endpoint found")

        val outPath = explicitOutPath ?: ".artifacts/flow-debugger/mcp_capture_$seq.png"
        val cmdArgs = mutableListOf("-o", outPath)
        banner?.let { cmdArgs.addAll(listOf("-b", it)) }
        val (ok, msg) = executeCliTool("capture", driver, device, pkg, cmdArgs)
        val pngBase64 = if (ok && wantInline) {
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
