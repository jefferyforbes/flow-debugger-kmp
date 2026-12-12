package com.jefferyforbes.flowdebugger.cli.mcp

import com.jefferyforbes.flowdebugger.cli.CLI_VERSION
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.platform.CliArtifactPaths
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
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
    internal const val MAX_FRAME_BYTES = 2 * 1024 * 1024
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private data class IncomingFrame(val payload: String, val contentLengthFramed: Boolean)

    internal data class ToolExecutionResult(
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

    private fun isHeaderBlockLine(line: String): Boolean =
        line.startsWith("Content-Length:", ignoreCase = true) ||
            line.startsWith("Content-Type:", ignoreCase = true)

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
            "tools/list" -> successResponse(idElement, McpToolCatalog.buildToolsListResult())
            "tools/call" -> successResponse(idElement, handleToolCall(params, seq))
            else -> if (idElement == null) null else errorResponse(idElement, -32601, "Method not found: $method")
        }
    }

    private fun buildInitializeResult(): JsonObject = buildJsonObject {
        put("protocolVersion", PROTOCOL_VERSION)
        put("capabilities", buildJsonObject { put("tools", buildJsonObject { put("listChanged", false) }) })
        put("serverInfo", buildJsonObject { put("name", "flow_debugger"); put("version", CLI_VERSION) })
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
        "fd_screen" -> McpObservationHandlers.executeScreenTool(driver, device, pkg, args)
        "fd_events" -> toResult(McpObservationHandlers.executeEventsTool(driver, device, pkg, args))
        "fd_wait_for_idle" -> McpObservationHandlers.executeWaitForIdleTool(driver, device, pkg, args)
        "observe_screen" -> McpObservationHandlers.executeObserveScreenTool(driver, device, pkg, args)
        "assert_invariants" -> toResult(McpObservationHandlers.executeAssertInvariantsTool(driver, device, pkg, args, seq))
        "fd_audit" -> toResult(McpObservationHandlers.executeAuditTool(driver, device, pkg, args, seq))
        "fd_parity" -> toResult(McpObservationHandlers.executeParityTool(args))
        "fd_capture" -> McpCaptureHandlers.executeCaptureTool(driver, device, pkg, args, seq)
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
        "run_journey" -> McpActionHandlers.executeRunJourneyTool(driver, device, pkg, args)
        "fd_act" -> McpActionHandlers.executeActTool(driver, device, pkg, args)
        "fd_env" -> toResult(McpActionHandlers.executeEnvTool(driver, device, pkg, args))
        "fd_overlay" -> toResult(McpActionHandlers.executeOverlayTool(driver, device, pkg, args))
        "fd_push_manifest" -> toResult(McpActionHandlers.executePushManifestTool(driver, device, pkg, args))
        "fd_dispatch_step" -> toResult(McpActionHandlers.executeDispatchStepTool(driver, device, pkg, args))
        "fd_playback" -> toResult(McpActionHandlers.executePlaybackTool(driver, device, pkg, args))
        "fd_scenario" -> toResult(McpActionHandlers.executeScenarioTool(driver, device, pkg, args))
        "fd_crawl" -> toResult(McpActionHandlers.executeCrawlTool(driver, device, pkg, args, seq))
        else -> null
    }

    internal fun toResult(pair: Pair<Boolean, String>): ToolExecutionResult =
        ToolExecutionResult(pair.first, pair.second)

    private fun executeViaDevServerOrCli(
        command: String,
        driver: String,
        device: String?,
        pkg: String?,
        cmdArgs: List<String>
    ): Pair<Boolean, String> {
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        if ((driver == "devserver" || driver == "auto" || driver == "simctl") && endpoint != null && command == "status") {
            val reply = DevServerClient.fetchStatusJson(endpoint)
            return (reply.statusCode in 200..299) to (reply.error ?: reply.body)
        }
        return executeCliTool(command, driver, device, pkg, cmdArgs)
    }

    internal fun executeCliTool(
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
        CliArtifactPaths.ensureBaseDir()
        val safeToolName = sanitizeSpilloverToolName(toolName)
        val spillPath = CliArtifactPaths.mcpFile("${safeToolName}_$seq.txt")
        val wrote = CompareFiles.write(spillPath, text)
        val preview = text.take(MAX_INLINE_CHARS - 200)
        val note = if (wrote) "full payload saved to $spillPath" else "spillover write failed"
        return "$preview\n...\n[Truncated ${text.length} chars -> $note]"
    }

    private fun sanitizeSpilloverToolName(toolName: String): String =
        toolName
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_')
            .take(64)
            .ifEmpty { "tool" }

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
