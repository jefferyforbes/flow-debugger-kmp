package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationRenderer
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationResolver
import com.jefferyforbes.flowdebugger.cli.capture.CaptureCommandOptions
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * High-level command adapter bridging [FlowDebuggerCli] subcommands and [CrawlCommand] onto
 * a running `FlowDebuggerDevServer` across Desktop JVM and iOS Simulator targets.
 */
internal object CliDevServerBridge {

    fun requireEndpoint(
        device: String?,
        targetPackage: String?,
        constraint: TargetConstraint = TargetConstraint.ANY
    ): DevServerClient.EndpointConfig? {
        val endpoint = resolveConstrainedEndpoint(device, targetPackage, constraint)
        if (endpoint == null) {
            FlowDebuggerCli.printError(
                "[-] Error: No active FlowDebuggerDevServer found. Start an app with enableDevServer=true " +
                    "or set FLOW_DEBUGGER_DEVSERVER_PORT / FLOW_DEBUGGER_DEVSERVER_TOKEN."
            )
        }
        return endpoint
    }

    private fun resolveConstrainedEndpoint(
        device: String?,
        targetPackage: String?,
        constraint: TargetConstraint
    ): DevServerClient.EndpointConfig? {
        if (constraint != TargetConstraint.ANY) {
            return DevServerClient.resolveEndpoint(device, targetPackage, constraint)
        }
        if (!device.isNullOrBlank()) {
            val inferred = if (DevServerClient.isIosSimulatorDevice(device)) TargetConstraint.IOS_SIM else TargetConstraint.ANDROID
            return DevServerClient.resolveEndpoint(device, targetPackage, inferred)
        }
        DevServerClient.resolveFromEnvironment()?.let { return it }
        DevServerClient.resolveFromSimctlContainer(null, targetPackage)?.let { return it }
        DevServerClient.lookupWarmAndroidForward(null, targetPackage)?.let { return it }
        val inferred = if (hasConnectedAdbDevice()) TargetConstraint.ANDROID else TargetConstraint.ANY
        return DevServerClient.resolveEndpoint(null, targetPackage, inferred)
    }

    fun tryResolveForSimctlOrDevServer(
        driverMode: String,
        device: String?,
        targetPackage: String?,
        constraint: TargetConstraint = TargetConstraint.ANY
    ): DevServerClient.EndpointConfig? = when (driverMode) {
        "devserver" -> requireEndpoint(device, targetPackage, constraint)
        "simctl" -> DevServerClient.resolveEndpoint(
            device,
            targetPackage,
            if (constraint == TargetConstraint.ANY) TargetConstraint.IOS_SIM else constraint
        )
        "auto" -> DevServerClient.resolveAutoEndpoint(
            device = device,
            targetPackage = targetPackage,
            hasAdbDevice = { hasConnectedAdbDevice() }
        )
        else -> null
    }

    private fun hasConnectedAdbDevice(): Boolean {
        val (code, out) = CliRuntime.captureProcess(listOf("adb", "devices"), mergeStderr = true)
        if (code != 0) return false
        return out.lineSequence().drop(1).any { line ->
            val trimmed = line.trim()
            trimmed.isNotEmpty() && trimmed.endsWith("\tdevice")
        }
    }

    fun checkReply(label: String, reply: LoopbackHttpReply): Int {
        if (reply.statusCode in 200..299) return 0
        val detail = reply.error?.takeIf { it.isNotBlank() } ?: reply.body.trim().ifEmpty { "HTTP ${reply.statusCode}" }
        FlowDebuggerCli.printError("[-] Error: DevServer $label failed: $detail")
        return 1
    }

    fun pushManifest(device: String?, targetPackage: String?, filePath: String?): Int {
        if (filePath.isNullOrBlank()) {
            FlowDebuggerCli.printError("[-] Error: Missing manifest file path. Usage: flow_debugger push <manifest-path>")
            return 1
        }
        val content = CompareFiles.read(filePath)
        if (content == null) {
            FlowDebuggerCli.printError("[-] Error: Unable to read file at '$filePath'.")
            return 1
        }
        val endpoint = requireEndpoint(device, targetPackage) ?: return 1
        val code = checkReply("manifest push", DevServerClient.pushManifest(endpoint, content))
        if (code == 0) CliRuntime.writeStdoutLine("[+] Successfully pushed manifest '$filePath' via DevServer.")
        return code
    }

    fun printStatus(device: String?, targetPackage: String?, asJson: Boolean): Int {
        val endpoint = requireEndpoint(device, targetPackage) ?: return 1
        val reply = DevServerClient.fetchStatusJson(endpoint)
        if (checkReply("status", reply) != 0) return 1
        if (asJson) {
            CliRuntime.writeStdoutLine(reply.body)
        } else {
            FlowDebuggerCli.printHumanStatusReport("devserver:${endpoint.platform}", reply.body)
        }
        return 0
    }

    fun dispatchStateToggle(endpoint: DevServerClient.EndpointConfig, args: List<String>): Int {
        val reset = args.contains("--reset")
        val kv = extractKeyAndValue(args)
        if (!reset && kv == null) {
            FlowDebuggerCli.printError("[-] Error: Missing key/value for state toggle.")
            return 1
        }
        val code = checkReply(
            "state-toggle",
            DevServerClient.dispatchStateToggle(endpoint, kv?.first, kv?.second, reset)
        )
        if (code == 0) CliRuntime.writeStdoutLine("[+] State toggle applied via DevServer.")
        return code
    }

    fun dispatchScenario(endpoint: DevServerClient.EndpointConfig, args: List<String>): Int {
        val reset = args.contains("--reset")
        val scenario = args.firstOrNull { !it.startsWith("-") }
        if (!reset && scenario.isNullOrBlank()) {
            FlowDebuggerCli.printError("[-] Error: Missing scenario ID.")
            return 1
        }
        val code = checkReply("scenario", DevServerClient.dispatchScenario(endpoint, scenario, reset))
        if (code == 0) CliRuntime.writeStdoutLine("[+] Active scenario updated via DevServer.")
        return code
    }

    fun dispatchStep(endpoint: DevServerClient.EndpointConfig, args: List<String>): Int {
        val rawStep = args.firstOrNull { !it.startsWith("-") }
            ?: run {
                val idx = args.indexOf("--step")
                if (idx >= 0 && idx + 1 < args.size) args[idx + 1] else null
            }
        if (rawStep.isNullOrBlank()) {
            FlowDebuggerCli.printError("[-] Error: Missing step JSON payload.")
            return 1
        }
        val code = checkReply("dispatch-step", DevServerClient.dispatchStepJson(endpoint, rawStep))
        if (code == 0) CliRuntime.writeStdoutLine("[+] Step dispatched via DevServer.")
        return code
    }

    fun printScreen(endpoint: DevServerClient.EndpointConfig, minTouchTargetDp: Int): Int {
        val reply = DevServerClient.fetchScreenJson(endpoint, minTouchTargetDp)
        val code = checkReply("screen", reply)
        if (code == 0) CliRuntime.writeStdoutLine(reply.body)
        return code
    }

    fun actAndSettle(
        endpoint: DevServerClient.EndpointConfig,
        rawStep: String,
        timeoutMs: Long = 1_500L,
        minQuietFrames: Int = 2,
        minTouchTargetDp: Int? = null
    ): Int {
        val reply = DevServerClient.dispatchActJson(
            endpoint,
            rawStep,
            DevServerClient.ActOptions(
                timeoutMs = timeoutMs,
                minQuietFrames = minQuietFrames,
                minTouchTargetDp = minTouchTargetDp
            )
        )
        val code = checkReply("act", reply)
        if (code == 0) CliRuntime.writeStdoutLine(reply.body)
        return code
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun captureScreenshot(
        endpoint: DevServerClient.EndpointConfig,
        options: CaptureCommandOptions
    ): Int {
        val reply = DevServerClient.capturePng(
            endpoint = endpoint,
            options = DevServerClient.CaptureOptions(
                bounds = options.enableBoundsOverlay,
                touch = options.enableTouchOverlay,
                keepOverlays = options.keepOverlays,
                minTouchTargetDp = options.minTouchTargetDp,
                keepPullTab = options.keepPullTab
            )
        )
        if (checkReply("capture", reply) != 0) return 1
        val obj = SafeJson.parseObjectOrNull(reply.body)
        val base64 = SafeJson.strOrNull(obj?.get("data"))
        if (base64.isNullOrBlank()) {
            FlowDebuggerCli.printError("[-] Error: DevServer capture response missing base64 image data.")
            return 1
        }
        val pngBytes = runCatching { Base64.decode(base64) }.getOrNull()
        if (pngBytes == null || pngBytes.isEmpty()) {
            FlowDebuggerCli.printError("[-] Error: DevServer capture returned invalid base64 PNG payload.")
            return 1
        }
        if (!CliRuntime.writeFileBytes(options.outputPath, pngBytes)) {
            FlowDebuggerCli.printError("[-] Error: Failed to write captured screenshot to '${options.outputPath}'.")
            return 1
        }
        if (options.annotationSpec.hasAnnotations()) {
            val resolved = resolveDevServerAnnotations(endpoint, options)
            if (!CaptureAnnotationRenderer.renderOntoImage(options.outputPath, resolved)) {
                FlowDebuggerCli.printError("[-] Error rendering custom annotations onto ${options.outputPath}")
                return 1
            }
        }
        CliRuntime.writeStdoutLine("[+] Annotated layout screenshot captured: ${options.outputPath}")
        return 0
    }

    private fun resolveDevServerAnnotations(
        endpoint: DevServerClient.EndpointConfig,
        options: CaptureCommandOptions
    ) = if (options.annotationSpec.highlights.any { it.box == null && !it.target.isNullOrBlank() }) {
        val auditObj = DevServerClient.fetchAuditJson(endpoint, options.minTouchTargetDp)
            .takeIf { it.statusCode in 200..299 }
            ?.let { SafeJson.parseObjectOrNull(it.body) }
        options.annotationSpec.copy(
            highlights = CaptureAnnotationResolver.resolveHighlights(options.annotationSpec.highlights, auditObj)
        )
    } else {
        options.annotationSpec
    }

    fun createCrawlRunnerIfRemoteDriver(
        driverMode: String,
        device: String?,
        targetPackage: String?
    ): AdbRunner? {
        val endpoint = tryResolveForSimctlOrDevServer(driverMode, device, targetPackage) ?: return null
        val hostFallback = if (endpoint.platform == "android" && driverMode != "simctl") Adb(device) else null
        return DevServerAdbRunner(
            endpoint = endpoint,
            simctlDevice = device,
            useSimctlScreenshots = driverMode == "simctl",
            hostAdbFallback = hostFallback
        )
    }

    private fun extractKeyAndValue(args: List<String>): Pair<String, String>? {
        val positionals = args.filter { !it.startsWith("-") && it != "--reset" }
        val keyFlag = valueAfterFlag(args, "--key", "-k")
        val valFlag = valueAfterFlag(args, "--value", "-v")
        if (!keyFlag.isNullOrBlank() && valFlag != null) return keyFlag to valFlag
        val first = positionals.firstOrNull() ?: return null
        return if ('=' in first) {
            first.substringBefore('=') to first.substringAfter('=')
        } else {
            val second = positionals.getOrNull(1) ?: return null
            first to second
        }
    }

    private fun valueAfterFlag(args: List<String>, long: String, short: String): String? {
        for (i in 0 until args.size - 1) {
            if (args[i] == long || args[i] == short) return args[i + 1]
        }
        return null
    }
}
