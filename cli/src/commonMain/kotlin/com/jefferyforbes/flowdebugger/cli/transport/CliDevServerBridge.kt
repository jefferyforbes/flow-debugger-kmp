package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles

/**
 * High-level command adapter bridging [FlowDebuggerCli] subcommands and [CrawlCommand] onto
 * a running `FlowDebuggerDevServer` across Desktop JVM and iOS Simulator targets.
 */
internal object CliDevServerBridge {

    fun requireEndpoint(device: String?, targetPackage: String?): DevServerClient.EndpointConfig? {
        val endpoint = DevServerClient.resolveEndpoint(device, targetPackage)
        if (endpoint == null) {
            FlowDebuggerCli.printError(
                "[-] Error: No active FlowDebuggerDevServer found. Start an app with enableDevServer=true " +
                    "or set FLOW_DEBUGGER_DEVSERVER_PORT / FLOW_DEBUGGER_DEVSERVER_TOKEN."
            )
        }
        return endpoint
    }

    fun tryResolveForSimctlOrDevServer(
        driverMode: String,
        device: String?,
        targetPackage: String?
    ): DevServerClient.EndpointConfig? = when (driverMode) {
        "devserver" -> requireEndpoint(device, targetPackage)
        "simctl" -> DevServerClient.resolveEndpoint(device, targetPackage)
        else -> null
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
        if (code == 0) println("[+] Successfully pushed manifest '$filePath' via DevServer.")
        return code
    }

    fun printStatus(device: String?, targetPackage: String?, asJson: Boolean): Int {
        val endpoint = requireEndpoint(device, targetPackage) ?: return 1
        val reply = DevServerClient.fetchStatusJson(endpoint)
        if (checkReply("status", reply) != 0) return 1
        if (asJson) {
            println(reply.body)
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
        if (code == 0) println("[+] State toggle applied via DevServer.")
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
        if (code == 0) println("[+] Active scenario updated via DevServer.")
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
        if (code == 0) println("[+] Step dispatched via DevServer.")
        return code
    }

    fun createCrawlRunnerIfRemoteDriver(
        driverMode: String,
        device: String?,
        targetPackage: String?
    ): AdbRunner? {
        val endpoint = tryResolveForSimctlOrDevServer(driverMode, device, targetPackage) ?: return null
        return DevServerAdbRunner(endpoint, simctlDevice = device, useSimctlScreenshots = driverMode == "simctl")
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
