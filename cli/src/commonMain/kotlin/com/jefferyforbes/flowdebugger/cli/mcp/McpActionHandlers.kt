package com.jefferyforbes.flowdebugger.cli.mcp

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.codegen.AgentSessionRecorder
import com.jefferyforbes.flowdebugger.cli.codegen.JourneyTestExporter
import com.jefferyforbes.flowdebugger.cli.platform.CliArtifactPaths
import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Action, journey, environment, playback, scenario/fault, manifest, and crawl handlers
 * for [FlowDebuggerMcpServer].
 */
internal object McpActionHandlers {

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

    private data class ScenarioFaultParams(
        val offline: Boolean?,
        val clockOffsetMs: Long?,
        val overridesObj: JsonObject?,
    ) {
        val hasAny: Boolean get() = offline != null || clockOffsetMs != null || overridesObj != null
    }

    fun executeRunJourneyTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): FlowDebuggerMcpServer.ToolExecutionResult {
        val stepsArray = SafeJson.arrayOrNull(args["steps"])
            ?: SafeJson.strOrNull(args["steps"])?.let { SafeJson.parseArrayOrNull(it) }
            ?: return FlowDebuggerMcpServer.ToolExecutionResult(false, "Missing or invalid 'steps' JSON array")
        val stopOnFailure = SafeJson.boolOrNull(args["stop_on_failure"])
            ?: (SafeJson.strOrNull(args["stop_on_failure"])?.lowercase() != "false")
        val settleBetween = SafeJson.boolOrNull(args["settle_between_steps"])
            ?: (SafeJson.strOrNull(args["settle_between_steps"])?.lowercase() != "false")
        val timeoutMs = McpArgs.long(args, "timeout_ms") ?: 1_500L
        val quietFrames = McpArgs.int(args, "min_quiet_frames") ?: 2
        val minTouch = McpArgs.int(args, "min_touch_target")?.takeIf { it > 0 }
        val diffOnly = McpArgs.isTruthy(args["diff_only"])
        val includeScreenshot = McpArgs.isTruthy(args["include_screenshot"])
        val scale = McpArgs.float(args, "scale")
        val format = SafeJson.strOrNull(args["format"])
        val quality = McpArgs.int(args, "quality")

        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        val result = when {
            endpoint != null -> {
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
                McpCaptureHandlers.extractReplyWithOptionalImage(
                    reply.statusCode in 200..299,
                    reply.error ?: reply.body
                )
            }
            driver == "devserver" -> FlowDebuggerMcpServer.ToolExecutionResult(false, "No active DevServer endpoint found")
            else -> executeCliStepBatch(
                CliStepBatchRequest(driver, device, pkg, stepsArray, timeoutMs, quietFrames, minTouch, stopOnFailure)
            )
        }
        return recordJourneyResult(stepsArray, result)
    }

    fun executeActTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): FlowDebuggerMcpServer.ToolExecutionResult {
        val stepsJson = SafeJson.strOrNull(args["steps_json"])?.takeIf { it.isNotBlank() }
        val stepJson = resolveActStepPayload(args)
        if (stepsJson == null && stepJson == null) {
            return FlowDebuggerMcpServer.ToolExecutionResult(
                false,
                "Missing required argument 'step_json', 'steps_json', 'ref', or 'element_id'"
            )
        }
        val opts = parseActOptions(args)
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        val result = when {
            endpoint != null -> executeDevServerAct(endpoint, stepJson, stepsJson, opts)
            driver == "devserver" -> FlowDebuggerMcpServer.ToolExecutionResult(false, "No active DevServer endpoint found")
            stepsJson != null -> {
                val arr = SafeJson.parseArrayOrNull(stepsJson)
                    ?: return FlowDebuggerMcpServer.ToolExecutionResult(false, "Invalid JSON array in 'steps_json'")
                executeCliStepBatch(
                    CliStepBatchRequest(driver, device, pkg, arr, opts.timeoutMs, opts.quietFrames, opts.minTouch, stopOnFailure = true)
                )
            }
            else -> {
                val cmdArgs = mutableListOf(
                    stepJson!!,
                    "--timeout-ms", opts.timeoutMs.toString(),
                    "--min-quiet-frames", opts.quietFrames.toString()
                )
                opts.minTouch?.let { cmdArgs.addAll(listOf("--min-touch-target", it.toString())) }
                FlowDebuggerMcpServer.toResult(FlowDebuggerMcpServer.executeCliTool("act", driver, device, pkg, cmdArgs))
            }
        }
        if (result.ok) {
            if (stepsJson != null) {
                AgentSessionRecorder.recordBatchJson(stepsJson)
            } else if (stepJson != null) {
                AgentSessionRecorder.recordStepJson(stepJson)
            }
            AgentSessionRecorder.indexScreenRefs(result.text)
        }
        return result
    }

    fun executeEnvTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
            ?: return false to "No active DevServer endpoint found for env override"
        val reset = McpArgs.isTruthy(args["reset"])
        val recreate = McpArgs.isTruthy(args["recreate"])
        val fontScale = McpArgs.float(args, "font_scale")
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

    fun executeOverlayTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val state = SafeJson.strOrNull(args["state"]) ?: "on"
        val type = SafeJson.strOrNull(args["type"]) ?: "all"
        return FlowDebuggerMcpServer.executeCliTool("overlay", driver, device, pkg, listOf(state, "--type", type))
    }

    fun executePlaybackTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val action = SafeJson.strOrNull(args["action"])?.trim()?.lowercase()
            ?: return false to "Missing required argument 'action'"
        return when (action) {
            "play", "pause", "stop", "next", "prev", "toggle" ->
                FlowDebuggerMcpServer.executeCliTool(action, driver, device, pkg, emptyList())
            "preset" -> {
                val presetId = SafeJson.strOrNull(args["preset_id"])
                    ?: return false to "Missing required argument 'preset_id' for preset action"
                FlowDebuggerMcpServer.executeCliTool("preset", driver, device, pkg, listOf(presetId, "--play"))
            }
            "delay" -> {
                val seconds = McpArgs.int(args, "delay_seconds")?.toString()
                    ?: return false to "Missing required argument 'delay_seconds' for delay action"
                FlowDebuggerMcpServer.executeCliTool("delay", driver, device, pkg, listOf(seconds))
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

    fun executeScenarioTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val reset = McpArgs.isTruthy(args["reset"])
        val scenario = SafeJson.strOrNull(args["scenario"])?.takeIf { it.isNotBlank() }
        val key = SafeJson.strOrNull(args["key"])?.takeIf { it.isNotBlank() }
        val value = SafeJson.strOrNull(args["value"])
        val faultResult = applyScenarioFaults(driver, device, pkg, parseScenarioFaultParams(args), reset)
        if (faultResult != null && (!faultResult.first || (scenario == null && key == null))) {
            return faultResult
        }
        val (command, cmdArgs) = resolveScenarioCommand(reset, scenario, key, value)
            ?: return false to "Provide 'scenario', 'key'+'value', fault params, or 'reset=true'"
        return FlowDebuggerMcpServer.executeCliTool(command, driver, device, pkg, cmdArgs)
    }

    fun executeCrawlTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject,
        seq: Int
    ): Pair<Boolean, String> {
        val outPath = CliArtifactPaths.mcpFile("mcp_crawl_$seq.json")
        CliArtifactPaths.ensureBaseDir()
        CliRuntime.removeFile(outPath)
        val cmdArgs = mutableListOf("-o", outPath)
        McpArgs.int(args, "max_states")?.let { cmdArgs.addAll(listOf("--max-states", it.toString())) }
        McpArgs.int(args, "max_depth")?.let { cmdArgs.addAll(listOf("--max-depth", it.toString())) }
        McpArgs.int(args, "strength")?.let { cmdArgs.addAll(listOf("--strength", it.toString())) }
        McpArgs.int(args, "min_touch_target")?.let { cmdArgs.addAll(listOf("--min-touch-target", it.toString())) }
        SafeJson.strOrNull(args["bundle_dir"])?.let { cmdArgs.addAll(listOf("--bundle-dir", it)) }
        SafeJson.strOrNull(args["baseline"])?.let { cmdArgs.addAll(listOf("--baseline", it)) }
        SafeJson.strOrNull(args["format"])?.let { cmdArgs.addAll(listOf("--format", it)) }
        McpArgs.int(args, "transition_retries")?.let { cmdArgs.addAll(listOf("--transition-retries", it.toString())) }
        SafeJson.strOrNull(args["summary_out"])?.let { cmdArgs.addAll(listOf("--summary-out", it)) }
        SafeJson.strOrNull(args["sarif_out"])?.let { cmdArgs.addAll(listOf("--sarif-out", it)) }
        SafeJson.strOrNull(args["fault_matrix"])?.let { cmdArgs.addAll(listOf("--fault-matrix", it)) }
        SafeJson.strOrNull(args["config_matrix"])?.let { cmdArgs.addAll(listOf("--config-matrix", it)) }
        if (McpArgs.isTruthy(args["assert_touch"])) cmdArgs.add("--assert-touch")
        if (McpArgs.isTruthy(args["assert_regressions"])) cmdArgs.add("--assert-regressions")
        val (ok, msg) = FlowDebuggerMcpServer.executeCliTool("crawl", driver, device, pkg, cmdArgs)
        val graphPreview = if (CliRuntime.fileExists(outPath)) "Crawl artifact saved: $outPath\n$msg" else msg
        return ok to graphPreview
    }

    fun executePushManifestTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val path = SafeJson.strOrNull(args["manifest_path"])
            ?: return false to "Missing required argument 'manifest_path'"
        return FlowDebuggerMcpServer.executeCliTool("push", driver, device, pkg, listOf(path))
    }

    fun executeDispatchStepTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val stepJson = SafeJson.strOrNull(args["step_json"])
            ?: return false to "Missing required argument 'step_json'"
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        val result = if (driver != "devserver" && (driver != "auto" || endpoint == null)) {
            FlowDebuggerMcpServer.executeCliTool("dispatch-step", driver, device, pkg, listOf(stepJson))
        } else {
            val targetEndpoint = endpoint ?: return false to "No active DevServer endpoint found"
            val reply = DevServerClient.dispatchStepJson(targetEndpoint, stepJson)
            (reply.statusCode in 200..299) to (reply.error ?: reply.body)
        }
        if (result.first) {
            AgentSessionRecorder.recordStepJson(stepJson)
        }
        return result
    }

    private fun recordJourneyResult(
        stepsArray: JsonArray,
        result: FlowDebuggerMcpServer.ToolExecutionResult
    ): FlowDebuggerMcpServer.ToolExecutionResult {
        if (result.ok) {
            AgentSessionRecorder.recordBatchJson(stepsArray.toString())
            AgentSessionRecorder.indexScreenRefs(result.text)
        }
        return result
    }

    private fun executeCliStepBatch(request: CliStepBatchRequest): FlowDebuggerMcpServer.ToolExecutionResult {
        var lastResult: Pair<Boolean, String> = true to "No steps executed"
        for (el in request.stepsArray) {
            val cmdArgs = mutableListOf(
                el.toString(),
                "--timeout-ms", request.timeoutMs.toString(),
                "--min-quiet-frames", request.quietFrames.toString()
            )
            if (request.minTouch != null) cmdArgs.addAll(listOf("--min-touch-target", request.minTouch.toString()))
            lastResult = FlowDebuggerMcpServer.executeCliTool("act", request.driver, request.device, request.pkg, cmdArgs)
            if (!lastResult.first && request.stopOnFailure) return FlowDebuggerMcpServer.toResult(lastResult)
        }
        return FlowDebuggerMcpServer.toResult(lastResult)
    }

    private fun parseActOptions(args: JsonObject): ActCallOptions = ActCallOptions(
        timeoutMs = McpArgs.long(args, "timeout_ms") ?: 1_500L,
        quietFrames = McpArgs.int(args, "min_quiet_frames") ?: 2,
        minTouch = McpArgs.int(args, "min_touch_target")?.takeIf { it > 0 },
        stopOnFailure = SafeJson.boolOrNull(args["stop_on_failure"])
            ?: (SafeJson.strOrNull(args["stop_on_failure"])?.lowercase() != "false"),
        settleBetween = SafeJson.boolOrNull(args["settle_between_steps"])
            ?: (SafeJson.strOrNull(args["settle_between_steps"])?.lowercase() != "false"),
        diffOnly = McpArgs.isTruthy(args["diff_only"]),
        includeScreenshot = McpArgs.isTruthy(args["include_screenshot"]),
        includeEvents = McpArgs.isTruthy(args["include_events"]),
        scale = McpArgs.float(args, "scale"),
        format = SafeJson.strOrNull(args["format"]),
        quality = McpArgs.int(args, "quality")
    )

    private fun executeDevServerAct(
        endpoint: DevServerClient.EndpointConfig,
        stepJson: String?,
        stepsJson: String?,
        opts: ActCallOptions
    ): FlowDebuggerMcpServer.ToolExecutionResult {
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
        return McpCaptureHandlers.extractReplyWithOptionalImage(
            reply.statusCode in 200..299,
            reply.error ?: reply.body
        )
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
            val (wrote, writeErr) = McpFileWriter.writeText(outPath, rendered)
            if (!wrote) return false to (writeErr ?: "Failed to export test to '$outPath'")
        }
        return true to rendered
    }

    private fun parseScenarioFaultParams(args: JsonObject): ScenarioFaultParams {
        val offline = SafeJson.boolOrNull(args["offline"])
            ?: SafeJson.strOrNull(args["offline"])?.trim()?.lowercase()?.toBooleanStrictOrNull()
        val clockOffsetMs = McpArgs.long(args, "clock_offset_ms")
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
}
