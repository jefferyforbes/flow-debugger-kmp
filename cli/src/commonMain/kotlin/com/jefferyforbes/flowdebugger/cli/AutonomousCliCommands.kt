package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.audit.VisualDiffEngine
import com.jefferyforbes.flowdebugger.cli.codegen.JourneyTestExporter
import com.jefferyforbes.flowdebugger.cli.crawl.LazyScrollDriver
import com.jefferyforbes.flowdebugger.cli.parity.ParityCommand
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * CLI handlers for Wave 3 autonomous testing subcommands (`faults`, `parity`, `scroll-to`, `export-test`).
 */
internal object AutonomousCliCommands {

    fun dispatchEnv(device: String?, targetPackage: String?, args: List<String>): Int {
        val endpoint = CliDevServerBridge.requireEndpoint(device, targetPackage) ?: return 1
        val reset = args.contains("--reset")
        val recreate = args.contains("--recreate")
        val fontScale = flagValue(args, "--font-scale")?.toFloatOrNull()
        val darkMode = flagValue(args, "--dark")?.lowercase()?.toBooleanStrictOrNull()
        val rtl = flagValue(args, "--rtl")?.lowercase()?.toBooleanStrictOrNull()
        val orientation = flagValue(args, "--orientation")
        val reply = if (!reset && !recreate && fontScale == null && darkMode == null && rtl == null && orientation == null) {
            DevServerClient.fetchEnvJson(endpoint)
        } else {
            DevServerClient.configureEnv(
                endpoint,
                DevServerClient.EnvConfigRequest(fontScale, darkMode, rtl, orientation, recreate, reset)
            )
        }
        val rc = CliDevServerBridge.checkReply("env", reply)
        if (rc == 0) CliRuntime.writeStdoutLine(reply.body)
        return rc
    }

    fun dispatchEvents(device: String?, targetPackage: String?, args: List<String>): Int {
        val endpoint = CliDevServerBridge.requireEndpoint(device, targetPackage) ?: return 1
        val reply = if (args.contains("--clear")) {
            DevServerClient.clearEvents(endpoint)
        } else {
            val sinceSeq = flagValue(args, "--since-seq")?.toLongOrNull()
            val kind = flagValue(args, "--kind")
            val limit = flagValue(args, "--limit")?.toIntOrNull()
            DevServerClient.fetchEventsJson(endpoint, sinceSeq, kind, limit)
        }
        val rc = CliDevServerBridge.checkReply("events", reply)
        if (rc == 0) CliRuntime.writeStdoutLine(reply.body)
        return rc
    }

    private sealed interface StrictFlagResult {
        data object Absent : StrictFlagResult
        data class Present(val value: String) : StrictFlagResult
        data class MissingValue(val flag: String) : StrictFlagResult
    }

    private fun strictFlagValue(args: List<String>, flag: String): StrictFlagResult {
        val prefix = "$flag="
        var idx = 0
        while (idx < args.size) {
            val arg = args[idx]
            if (arg == flag) {
                return if (idx + 1 < args.size) {
                    StrictFlagResult.Present(args[idx + 1])
                } else {
                    StrictFlagResult.MissingValue(flag)
                }
            }
            if (arg.startsWith(prefix)) {
                return StrictFlagResult.Present(arg.substring(prefix.length))
            }
            idx++
        }
        return StrictFlagResult.Absent
    }

    fun dispatchFaults(device: String?, targetPackage: String?, args: List<String>): Int {
        val reset = args.contains("--reset")
        val persistFlag = args.contains("--persist")
        val noPersistFlag = args.contains("--no-persist")
        if (persistFlag && noPersistFlag) {
            FlowDebuggerCli.printError("[-] Error: Cannot combine --persist and --no-persist.")
            return 1
        }
        val consumeOnce = if (args.contains("--consume-once")) true else null
        if (noPersistFlag && consumeOnce == true) {
            FlowDebuggerCli.printError("[-] Error: Cannot combine --consume-once with --no-persist.")
            return 1
        }
        val persist: Boolean? = when {
            persistFlag || consumeOnce == true -> true
            noPersistFlag -> false
            else -> null
        }

        val offline = when (val raw = strictFlagValue(args, "--offline")) {
            StrictFlagResult.Absent -> null
            is StrictFlagResult.MissingValue -> {
                FlowDebuggerCli.printError("[-] Error: Missing value for --offline. Use true or false.")
                return 1
            }
            is StrictFlagResult.Present -> {
                raw.value.trim().lowercase().toBooleanStrictOrNull() ?: run {
                    FlowDebuggerCli.printError("[-] Error: Invalid --offline value '${raw.value}'. Use true or false.")
                    return 1
                }
            }
        }
        val clockOffset = when (val raw = strictFlagValue(args, "--clock-offset-ms")) {
            StrictFlagResult.Absent -> null
            is StrictFlagResult.MissingValue -> {
                FlowDebuggerCli.printError("[-] Error: Missing value for --clock-offset-ms. Use an integer.")
                return 1
            }
            is StrictFlagResult.Present -> {
                raw.value.trim().toLongOrNull() ?: run {
                    FlowDebuggerCli.printError("[-] Error: Invalid --clock-offset-ms value '${raw.value}'. Use an integer.")
                    return 1
                }
            }
        }
        val overrides = parseOverrideFlagsStrict(args) ?: run {
            if (args.any { it == "--override" || it.startsWith("--override=") }) {
                return 1
            }
            null
        }

        val endpoint = CliDevServerBridge.requireEndpoint(device, targetPackage) ?: return 1
        val reply = if (!reset && persist == null && consumeOnce == null && offline == null && clockOffset == null && overrides == null) {
            DevServerClient.fetchFaultsJson(endpoint)
        } else {
            DevServerClient.configureFaults(
                endpoint = endpoint,
                clockOffsetMs = clockOffset,
                offlineMode = offline,
                httpOverrides = overrides,
                reset = reset,
                persist = persist,
                consumeOnce = consumeOnce
            )
        }
        val rc = CliDevServerBridge.checkReply("faults", reply)
        if (rc == 0) CliRuntime.writeStdoutLine(reply.body)
        return rc
    }

    private fun parseOverrideFlagsStrict(args: List<String>): JsonObject? {
        val entries = mutableListOf<Pair<String, Pair<Int, Long>>>()
        var idx = 0
        while (idx < args.size) {
            val arg = args[idx]
            val rawSpec = when {
                arg == "--override" -> {
                    if (idx + 1 >= args.size) {
                        FlowDebuggerCli.printError("[-] Error: Missing value for --override.")
                        return null
                    }
                    idx += 2
                    args[idx - 1]
                }
                arg.startsWith("--override=") -> {
                    idx++
                    arg.substring("--override=".length)
                }
                else -> {
                    idx++
                    null
                }
            }
            if (rawSpec != null) {
                val parsed = parseSingleOverride(rawSpec)
                if (parsed == null) {
                    FlowDebuggerCli.printError("[-] Error: Invalid --override spec '$rawSpec'. Use 'path=status[:delay_ms]'.")
                    return null
                }
                entries.add(parsed)
            }
        }
        if (entries.isEmpty()) return null
        return buildJsonObject {
            for ((path, spec) in entries) {
                put(
                    path,
                    buildJsonObject {
                        put("status_code", spec.first)
                        put("delay_ms", spec.second)
                    }
                )
            }
        }
    }

    private fun parseSingleOverride(raw: String): Pair<String, Pair<Int, Long>>? {
        val eqIdx = raw.indexOf('=')
        if (eqIdx <= 0) return null
        val path = raw.substring(0, eqIdx).trim()
        if (path.isEmpty()) return null
        val rhs = raw.substring(eqIdx + 1).trim()
        val parts = rhs.split(':')
        if (parts.size > 2) return null
        val status = parts.firstOrNull()?.toIntOrNull()?.takeIf { it in 100..599 } ?: return null
        val delayRaw = parts.getOrNull(1)
        val delayMs = if (delayRaw != null) {
            delayRaw.toLongOrNull()?.takeIf { it >= 0L } ?: return null
        } else {
            0L
        }
        return path to (status to delayMs)
    }

    fun dispatchVisualDiff(args: List<String>): Int {
        val positionals = collectVisualDiffPositionals(args)
        if (positionals.size < 2) {
            FlowDebuggerCli.printError("[-] Error: visual-diff requires <baseline-image> <candidate-image> [--threshold 0.985] [--assert].")
            return 1
        }
        val threshold = flagValue(args, "--threshold")?.toDoubleOrNull()?.coerceIn(0.0, 1.0)
            ?: VisualDiffEngine.DEFAULT_SSIM_THRESHOLD
        val result = VisualDiffEngine.compareImages(positionals[0], positionals[1], threshold)
        CliRuntime.writeStdoutLine(VisualDiffEngine.formatJson(result))
        return if ((args.contains("--assert") && !result.passed) || result.error != null) 1 else 0
    }

    private fun collectVisualDiffPositionals(args: List<String>): List<String> {
        val positionals = mutableListOf<String>()
        var idx = 0
        while (idx < args.size) {
            val token = args[idx]
            idx += when {
                token == "--threshold" && idx + 1 < args.size -> 2
                token.startsWith("-") -> 1
                else -> {
                    positionals += token
                    1
                }
            }
        }
        return positionals
    }

    fun dispatchParity(args: List<String>): Int {
        val (epA, epB) = parseParityEndpoints(args) ?: return 1
        val manifestPath = flagValue(args, "--manifest")
        val stepsJsonRaw = flagValue(args, "--steps-json")
        if (manifestPath != null || stepsJsonRaw != null) {
            return dispatchLockstepParity(epA, epB, manifestPath, stepsJsonRaw, args)
        }
        val minTouch = flagValue(args, "--min-touch-target")?.toIntOrNull()?.takeIf { it > 0 } ?: 48
        val diff = ParityCommand.compareEndpoints(epA, epB, minTouch)
        CliRuntime.writeStdoutLine(diff.reportJson)
        return if (args.contains("--assert") && !diff.inSync) 1 else 0
    }

    private fun parseParityEndpoints(
        args: List<String>
    ): Pair<DevServerClient.EndpointConfig, DevServerClient.EndpointConfig>? {
        val portA = flagValue(args, "--port-a")?.toIntOrNull()
        val portB = flagValue(args, "--port-b")?.toIntOrNull()
        if (portA == null || portB == null || portA <= 0 || portB <= 0) {
            FlowDebuggerCli.printError("[-] Error: parity requires --port-a <port> and --port-b <port>.")
            return null
        }
        val epA = DevServerClient.EndpointConfig(portA, flagValue(args, "--token-a").orEmpty(), "endpoint_a")
        val epB = DevServerClient.EndpointConfig(portB, flagValue(args, "--token-b").orEmpty(), "endpoint_b")
        return epA to epB
    }

    private fun dispatchLockstepParity(
        epA: DevServerClient.EndpointConfig,
        epB: DevServerClient.EndpointConfig,
        manifestPath: String?,
        stepsJsonRaw: String?,
        args: List<String>
    ): Int {
        val steps = resolveLockstepSteps(manifestPath, stepsJsonRaw) ?: return 1
        val minTouchA = flagValue(args, "--min-touch-a")?.toIntOrNull()?.takeIf { it > 0 } ?: 48
        val minTouchB = flagValue(args, "--min-touch-b")?.toIntOrNull()?.takeIf { it > 0 } ?: 44
        val result = ParityCommand.compareJourneyLockstep(epA, epB, steps, minTouchA, minTouchB)
        CliRuntime.writeStdoutLine(result.reportJson)
        return if (args.contains("--assert") && !result.inSync) 1 else 0
    }

    private fun resolveLockstepSteps(manifestPath: String?, stepsJsonRaw: String?): List<String>? {
        val steps = if (manifestPath != null) {
            val content = CompareFiles.read(manifestPath)
            if (content == null) {
                FlowDebuggerCli.printError("[-] Error: Unable to read manifest '$manifestPath'.")
                return null
            }
            ParityCommand.extractStepJsonsFromManifest(content)
        } else {
            SafeJson.parseArrayOrNull(stepsJsonRaw.orEmpty()).orEmpty()
                .mapNotNull { SafeJson.objOrNull(it)?.toString() }
        }
        if (steps.isEmpty()) {
            FlowDebuggerCli.printError("[-] Error: No steps found for lockstep parity replay.")
            return null
        }
        return steps
    }

    fun dispatchScrollTo(device: String?, targetPackage: String?, args: List<String>): Int {
        val endpoint = CliDevServerBridge.requireEndpoint(device, targetPackage) ?: return 1
        val targetTag = flagValue(args, "--tag")
        val targetText = flagValue(args, "--text")
        val targetId = flagValue(args, "--id")
        if (targetTag.isNullOrBlank() && targetText.isNullOrBlank() && targetId.isNullOrBlank()) {
            FlowDebuggerCli.printError("[-] Error: scroll-to requires --tag, --text, or --id.")
            return 1
        }
        val direction = flagValue(args, "--direction") ?: "down"
        val maxScrolls = flagValue(args, "--max-scrolls")?.toIntOrNull()?.coerceIn(1, 50) ?: 10
        val minTouch = flagValue(args, "--min-touch-target")?.toIntOrNull()?.takeIf { it > 0 } ?: 48
        val container = flagValue(args, "--container")
        val result = LazyScrollDriver.scrollTo(
            endpoint = endpoint,
            minTouchTargetDp = minTouch,
            maxScrolls = maxScrolls,
            direction = direction,
            containerTag = container
        ) { node -> matchesTarget(node, targetTag, targetText, targetId) }
        val summary = buildJsonObject {
            put("found", result.found)
            put("scrolls_performed", result.scrollsPerformed)
            put("visited_count", result.visitedNodeKeys.size)
        }.toString()
        CliRuntime.writeStdoutLine(summary)
        return if (result.found) 0 else 1
    }

    private fun matchesTarget(
        node: JsonObject,
        tag: String?,
        text: String?,
        id: String?
    ): Boolean {
        val nodeTag = SafeJson.strOrNull(node["test_tag"]) ?: SafeJson.strOrNull(node["testTag"])
        val nodeText = SafeJson.strOrNull(node["text"]) ?: SafeJson.strOrNull(node["content_desc"])
        val nodeId = SafeJson.strOrNull(node["id"])
        if (tag != null && nodeTag == tag) return true
        if (id != null && nodeId == id) return true
        if (text != null && nodeText?.contains(text, ignoreCase = true) == true) return true
        return false
    }

    fun dispatchExportTest(args: List<String>): Int {
        val manifestPath = flagValue(args, "--flow") ?: args.firstOrNull { !it.startsWith("-") }
        if (manifestPath.isNullOrBlank()) {
            FlowDebuggerCli.printError("[-] Error: Missing flow manifest path. Usage: flow_debugger export-test <flow.json> [--name TestName] [-o out.kt]")
            return 1
        }
        val raw = CompareFiles.read(manifestPath)
        if (raw == null) {
            FlowDebuggerCli.printError("[-] Error: Unable to read manifest at '$manifestPath'.")
            return 1
        }
        val testName = flagValue(args, "--name") ?: "ExportedJourney"
        val code = JourneyTestExporter.exportFromFlowManifest(testName, raw)
        val outPath = flagValue(args, "-o") ?: flagValue(args, "--output")
        if (!outPath.isNullOrBlank()) {
            if (!CompareFiles.write(outPath, code)) {
                FlowDebuggerCli.printError("[-] Error: Failed writing test to '$outPath'.")
                return 1
            }
            CliRuntime.writeStdoutLine("[+] Exported ComposeUiTest to $outPath")
        } else {
            CliRuntime.writeStdoutLine(code)
        }
        return 0
    }

    private fun flagValue(args: List<String>, name: String): String? {
        for (i in 0 until args.size - 1) {
            if (args[i] == name) return args[i + 1]
        }
        return null
    }
}
