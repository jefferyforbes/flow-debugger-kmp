package com.jefferyforbes.flowdebugger.cli.mcp

import com.jefferyforbes.flowdebugger.cli.CLI_VERSION
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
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
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    fun serve(): Int {
        var spilloverSeq = 0
        while (true) {
            val frame = CliRuntime.readStdinLine()?.trim() ?: break
            if (frame.isEmpty()) continue
            val requestLine = decodeIncomingFrame(frame) ?: continue
            processRpcLine(requestLine, ++spilloverSeq)
        }
        return 0
    }

    private fun decodeIncomingFrame(firstLine: String): String? =
        if (firstLine.startsWith("Content-Length:", ignoreCase = true)) {
            readContentLengthBody(firstLine)
        } else {
            firstLine
        }

    private fun processRpcLine(requestLine: String, seq: Int) {
        val request = SafeJson.parseObjectOrNull(requestLine)
        if (request == null) {
            CliRuntime.writeStdoutLine(errorResponse(null, -32700, "Parse error"))
            return
        }
        handleJsonRpcRequest(request, seq)?.let { CliRuntime.writeStdoutLine(it) }
    }

    private fun readContentLengthBody(firstHeader: String): String? {
        val length = readContentLengthHeaderValue(firstHeader) ?: return null
        val sb = StringBuilder()
        while (sb.length < length) {
            val line = CliRuntime.readStdinLine() ?: break
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(line)
        }
        return sb.toString()
    }

    private fun readContentLengthHeaderValue(firstHeader: String): Int? {
        var length = firstHeader.substringAfter(':').trim().toIntOrNull() ?: 0
        while (true) {
            val line = CliRuntime.readStdinLine() ?: return null
            if (line.isBlank()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                length = line.substringAfter(':').trim().toIntOrNull() ?: length
            }
        }
        return length.takeIf { it > 0 }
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
                add(toolDef("fd_audit", "Run layout, touch-target, and accessibility audit (supports baseline diff & format)", listOf("driver", "device", "package", "min_touch_target", "baseline", "format")))
                add(toolDef("fd_overlay", "Toggle layout bounds or touch-target overlays", listOf("driver", "device", "package", "state", "type")))
                add(toolDef("fd_capture", "Capture annotated layout screenshot PNG", listOf("driver", "device", "package", "output_path", "banner")))
                add(toolDef("fd_push_manifest", "Hot-reload FlowManifest JSON to running target", listOf("driver", "device", "package", "manifest_path")))
                add(toolDef("fd_dispatch_step", "Execute a FlowStep JSON action (tap, input, scroll, assert)", listOf("driver", "device", "package", "step_json")))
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
        val (ok, output) = executeTool(toolName, args, seq)
        val boundedText = boundWithSpillover(toolName, seq, output)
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
                }
            )
            put("isError", !ok)
        }
    }

    private fun executeTool(name: String, args: JsonObject, seq: Int): Pair<Boolean, String> {
        val driver = SafeJson.strOrNull(args["driver"])?.takeIf { it.isNotBlank() } ?: "auto"
        val device = SafeJson.strOrNull(args["device"])?.takeIf { it.isNotBlank() }
        val pkg = SafeJson.strOrNull(args["package"])?.takeIf { it.isNotBlank() }

        return when (name) {
            "fd_status" -> executeViaDevServerOrCli("status", driver, device, pkg, listOf("--json"))
            "fd_audit" -> executeAuditTool(driver, device, pkg, args, seq)
            "fd_overlay" -> executeOverlayTool(driver, device, pkg, args)
            "fd_capture" -> executeCaptureTool(driver, device, pkg, args, seq)
            "fd_push_manifest" -> executePushManifestTool(driver, device, pkg, args)
            "fd_dispatch_step" -> executeDispatchStepTool(driver, device, pkg, args)
            else -> false to "Unknown MCP tool '$name'"
        }
    }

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
        cmdArgs.addAll(listOf("-o", outPath))
        val (ok, msg) = executeCliTool("audit", driver, device, pkg, cmdArgs)
        return ok to (CompareFiles.read(outPath) ?: msg)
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

    private fun executeCaptureTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject,
        seq: Int
    ): Pair<Boolean, String> {
        val outPath = SafeJson.strOrNull(args["output_path"]) ?: ".artifacts/flow-debugger/mcp_capture_$seq.png"
        val cmdArgs = mutableListOf("-o", outPath)
        SafeJson.strOrNull(args["banner"])?.let { cmdArgs.addAll(listOf("-b", it)) }
        val (ok, msg) = executeCliTool("capture", driver, device, pkg, cmdArgs)
        return ok to if (ok) "Captured screenshot at $outPath\n$msg" else msg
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
        val endpoint = DevServerClient.resolveEndpoint(device, pkg)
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
        val endpoint = DevServerClient.resolveEndpoint(device, pkg)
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
        val prev = FlowDebuggerCli.driverModeOverride
        FlowDebuggerCli.driverModeOverride = driver
        return try {
            val code = FlowDebuggerCli.dispatchCommand(command, device, pkg, cmdArgs)
            (code == 0) to "Command '$command' exited with code $code."
        } finally {
            FlowDebuggerCli.driverModeOverride = prev
        }
    }

    internal fun boundWithSpillover(toolName: String, seq: Int, text: String): String {
        if (text.length <= MAX_INLINE_CHARS) return text
        CompareFiles.mkdirs(".artifacts/flow-debugger")
        val spillPath = ".artifacts/flow-debugger/${toolName}_$seq.txt"
        CompareFiles.write(spillPath, text)
        val preview = text.take(MAX_INLINE_CHARS - 200)
        return "$preview\n...\n[Truncated ${text.length} chars -> full payload saved to $spillPath]"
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
