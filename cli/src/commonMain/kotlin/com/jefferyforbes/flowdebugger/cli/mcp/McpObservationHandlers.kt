package com.jefferyforbes.flowdebugger.cli.mcp

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.audit.VisualDiffEngine
import com.jefferyforbes.flowdebugger.cli.codegen.AgentSessionRecorder
import com.jefferyforbes.flowdebugger.cli.parity.ParityCommand
import com.jefferyforbes.flowdebugger.cli.platform.CliArtifactPaths
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Observation, audit, telemetry, wait, and parity handlers for [FlowDebuggerMcpServer].
 */
internal object McpObservationHandlers {

    fun executeScreenTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): FlowDebuggerMcpServer.ToolExecutionResult {
        val cmdArgs = mutableListOf<String>()
        McpArgs.int(args, "min_touch_target")?.let { cmdArgs.addAll(listOf("--min-touch-target", it.toString())) }
        val minTouch = McpArgs.int(args, "min_touch_target")?.takeIf { it > 0 } ?: 48
        val interactiveOnly = McpArgs.isTruthy(args["interactive_only"])
        val includeScreenshot = McpArgs.isTruthy(args["include_screenshot"])
        val scale = McpArgs.float(args, "scale")
        val format = SafeJson.strOrNull(args["format"])?.trim()?.lowercase()
        val quality = McpArgs.int(args, "quality")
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
            val result = McpCaptureHandlers.extractReplyWithOptionalImage(
                reply.statusCode in 200..299,
                reply.error ?: reply.body
            )
            if (result.ok) AgentSessionRecorder.indexScreenRefs(result.text)
            return result
        }
        if (driver == "devserver") {
            return FlowDebuggerMcpServer.ToolExecutionResult(false, "No active DevServer endpoint found")
        }
        val cliResult = FlowDebuggerMcpServer.toResult(
            FlowDebuggerMcpServer.executeCliTool("screen", driver, device, pkg, cmdArgs)
        )
        if (cliResult.ok) AgentSessionRecorder.indexScreenRefs(cliResult.text)
        return cliResult
    }

    fun executeWaitForIdleTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): FlowDebuggerMcpServer.ToolExecutionResult {
        val timeoutMs = McpArgs.long(args, "timeout_ms") ?: 5_000L
        val minQuiet = McpArgs.int(args, "min_quiet_frames") ?: 2
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
            ?: return FlowDebuggerMcpServer.ToolExecutionResult(false, "No active DevServer endpoint found")
        val text = SafeJson.strOrNull(args["text"])?.takeIf { it.isNotBlank() }
        val goneText = SafeJson.strOrNull(args["gone_text"])?.takeIf { it.isNotBlank() }
        val testTag = SafeJson.strOrNull(args["test_tag"])?.takeIf { it.isNotBlank() }
        val resourceId = SafeJson.strOrNull(args["resource_id"])?.takeIf { it.isNotBlank() }
        val contentDesc = SafeJson.strOrNull(args["content_desc"])?.takeIf { it.isNotBlank() }
        val activity = SafeJson.strOrNull(args["activity"])?.takeIf { it.isNotBlank() }
        val screenChanged = McpArgs.isTruthy(args["screen_changed"])
        val settled = McpArgs.isTruthy(args["settled"])
        val hasCondition = listOf(text, goneText, testTag, resourceId, contentDesc, activity).any { it != null } ||
            screenChanged || settled
        if (!hasCondition) {
            val reply = DevServerClient.waitForIdle(endpoint, timeoutMs, minQuiet)
            return FlowDebuggerMcpServer.ToolExecutionResult(reply.statusCode in 200..299, reply.error ?: reply.body)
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
                exactText = McpArgs.isTruthy(args["exact_text"]),
                screenChanged = screenChanged,
                sinceFingerprint = SafeJson.strOrNull(args["since_fingerprint"])?.takeIf { it.isNotBlank() },
                settled = settled,
                timeoutMs = timeoutMs,
                pollIntervalMs = McpArgs.long(args, "poll_interval_ms") ?: 100L,
                minTouchTargetDp = McpArgs.int(args, "min_touch_target")?.takeIf { it > 0 } ?: 48,
                interactiveOnly = McpArgs.isTruthy(args["interactive_only"]),
                includeScreenshot = McpArgs.isTruthy(args["include_screenshot"]),
                scale = McpArgs.float(args, "scale"),
                format = SafeJson.strOrNull(args["format"]),
                quality = McpArgs.int(args, "quality")
            )
        )
        return McpCaptureHandlers.extractReplyWithOptionalImage(
            reply.statusCode in 200..299,
            reply.error ?: reply.body
        )
    }

    fun executeObserveScreenTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): FlowDebuggerMcpServer.ToolExecutionResult {
        val compact = SafeJson.strOrNull(args["compact"])?.lowercase() != "false" &&
            SafeJson.boolOrNull(args["compact"]) != false
        val result = executeScreenTool(driver, device, pkg, JsonObject(args + ("interactive_only" to JsonPrimitive(compact))))
        if (!result.ok) return result
        val bounded = if (result.text.length > 4096) result.text.take(4060) + "\n... [truncated to 4KB]" else result.text
        return result.copy(text = bounded)
    }

    fun executeAssertInvariantsTool(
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

    fun executeAuditTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject,
        seq: Int
    ): Pair<Boolean, String> {
        val baselineImage = SafeJson.strOrNull(args["baseline_image"])?.takeIf { it.isNotBlank() }
        val candidateImage = SafeJson.strOrNull(args["candidate_image"])?.takeIf { it.isNotBlank() }
        if (baselineImage != null && candidateImage != null) {
            val threshold = McpArgs.double(args, "visual_threshold") ?: VisualDiffEngine.DEFAULT_SSIM_THRESHOLD
            val diff = VisualDiffEngine.compareImages(baselineImage, candidateImage, threshold)
            return diff.passed to VisualDiffEngine.formatJson(diff)
        }
        val cmdArgs = mutableListOf("--format", SafeJson.strOrNull(args["format"]) ?: "json")
        McpArgs.int(args, "min_touch_target")?.let { cmdArgs.addAll(listOf("--min-touch-target", it.toString())) }
        SafeJson.strOrNull(args["baseline"])?.let { cmdArgs.addAll(listOf("--baseline", it)) }
        val outPath = CliArtifactPaths.mcpFile("mcp_audit_$seq.json")
        CliArtifactPaths.ensureBaseDir()
        CliRuntime.removeFile(outPath)
        cmdArgs.addAll(listOf("-o", outPath))
        val (ok, msg) = FlowDebuggerMcpServer.executeCliTool("audit", driver, device, pkg, cmdArgs)
        val reportText = if (CliRuntime.fileExists(outPath)) CompareFiles.read(outPath) else null
        return ok to (reportText ?: msg)
    }

    fun executeEventsTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject
    ): Pair<Boolean, String> {
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
            ?: return false to "No active DevServer endpoint found for telemetry events"
        val reply = if (McpArgs.isTruthy(args["clear"])) {
            DevServerClient.clearEvents(endpoint)
        } else {
            DevServerClient.fetchEventsJson(
                endpoint = endpoint,
                sinceSeq = McpArgs.long(args, "since_seq"),
                kind = SafeJson.strOrNull(args["kind"]),
                limit = McpArgs.int(args, "limit")
            )
        }
        return (reply.statusCode in 200..299) to (reply.error ?: reply.body)
    }

    fun executeParityTool(args: JsonObject): Pair<Boolean, String> {
        val portA = McpArgs.int(args, "port_a")
        val portB = McpArgs.int(args, "port_b")
        if (portA == null || portB == null || portA <= 0 || portB <= 0) {
            return false to "Missing required integer arguments 'port_a' and 'port_b'"
        }
        val epA = DevServerClient.EndpointConfig(portA, SafeJson.strOrNull(args["token_a"]).orEmpty(), "endpoint_a")
        val epB = DevServerClient.EndpointConfig(portB, SafeJson.strOrNull(args["token_b"]).orEmpty(), "endpoint_b")
        val assertSync = McpArgs.isTruthy(args["assert"])
        val manifestPath = SafeJson.strOrNull(args["manifest_path"])?.takeIf { it.isNotBlank() }
        val stepsJson = SafeJson.strOrNull(args["steps_json"])?.takeIf { it.isNotBlank() }
        if (manifestPath != null || stepsJson != null) {
            return executeLockstepParityTool(epA, epB, manifestPath, stepsJson, args, assertSync)
        }
        val diff = ParityCommand.compareEndpoints(epA, epB, McpArgs.int(args, "min_touch_a") ?: 48)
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
            minTouchA = McpArgs.int(args, "min_touch_a") ?: 48,
            minTouchB = McpArgs.int(args, "min_touch_b") ?: 44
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
}
