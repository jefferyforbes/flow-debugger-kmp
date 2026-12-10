package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.ios.IosSimctlClient
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlinx.serialization.json.JsonObject

/**
 * Manifest push, status reporting, playback controls, scenario/toggle mutations, and step dispatch
 * handlers extracted from [FlowDebuggerCli].
 */
internal object CliPlaybackCommandHandler {

    private val SIMPLE_PLAYBACK_ACTIONS = mapOf(
        "play" to ("PLAY" to "Playback started"),
        "pause" to ("PAUSE" to "Playback paused"),
        "stop" to ("STOP" to "Playback stopped and reset to step 0"),
        "next" to ("STEP_NEXT" to "Advanced to next step"),
        "prev" to ("STEP_PREV" to "Returned to previous step"),
        "toggle" to ("TOGGLE" to "Flow debugger drawer toggled")
    )

    fun cmdPush(
        device: String?,
        explicitPackage: String?,
        filePath: String?
    ): Int {
        CliDevServerBridge.tryResolveForSimctlOrDevServer(
            FlowDebuggerCli.driverModeOverride,
            device,
            explicitPackage
        )?.let {
            return CliDevServerBridge.pushManifest(device, explicitPackage, filePath)
        }
        if (FlowDebuggerCli.driverModeOverride == "devserver" || FlowDebuggerCli.driverModeOverride == "simctl") {
            if (FlowDebuggerCli.driverModeOverride == "simctl") {
                FlowDebuggerCli.printError("[-] Error: iOS Simulator 'push' requires an active DevServer (init enableDevServer=true) and '-p <bundle_id>'.")
            }
            return 1
        }
        if (filePath.isNullOrBlank()) {
            FlowDebuggerCli.printError("[-] Error: Missing manifest file path. Usage: flow_debugger push <manifest-path>")
            return 1
        }

        val content = CompareFiles.read(filePath)
        if (content == null) {
            FlowDebuggerCli.printError("[-] Error: Unable to read file at '$filePath'.")
            return 1
        }

        val pkg = FlowDebuggerCli.resolveValidatedPackage(explicitPackage, device) ?: return 1

        val packageSpecificPath = "/data/local/tmp/flows_${pkg}.json"
        val (pushCode, pushOut) = FlowDebuggerCli.runAdb(listOf("push", filePath, packageSpecificPath), device)
        if (pushCode != 0) {
            FlowDebuggerCli.printError("[-] Error: Failed to push manifest '$filePath' to device: $pushOut")
            return 1
        }
        val (fallbackPushCode, fallbackPushOut) = FlowDebuggerCli.runAdb(
            listOf("push", filePath, FlowDebuggerCli.DEFAULT_DEVICE_HOT_RELOAD_PATH),
            device
        )
        if (fallbackPushCode != 0) {
            FlowDebuggerCli.printError("[!] Warning: Secondary push to '${FlowDebuggerCli.DEFAULT_DEVICE_HOT_RELOAD_PATH}' failed: $fallbackPushOut")
        }

        val code = FlowDebuggerCli.cmdBroadcast(
            actionName = "HOT_RELOAD",
            device = device,
            explicitPackage = pkg,
            extraArgs = listOf("--es", "file", packageSpecificPath)
        )
        if (code == 0) CliRuntime.writeStdoutLine("[+] Successfully pushed manifest '$filePath' to $pkg.")
        return code
    }

    fun fetchStatusObject(pkg: String, device: String?): JsonObject? {
        val json = FlowDebuggerCli.auditClientFor(device).fetchStatusJson(pkg) ?: return null
        return SafeJson.parseObjectOrNull(json)
    }

    fun cmdStatus(
        device: String?,
        explicitPackage: String?,
        asJson: Boolean
    ): Int {
        if (FlowDebuggerCli.driverModeOverride == "devserver") {
            return CliDevServerBridge.printStatus(device, explicitPackage, asJson)
        }
        if (FlowDebuggerCli.driverModeOverride == "simctl") {
            DevServerClient.resolveEndpoint(device, explicitPackage)?.let {
                return CliDevServerBridge.printStatus(device, explicitPackage, asJson)
            }
            FlowDebuggerCli.printError("[-] Error: iOS Simulator 'status' requires an active DevServer (init enableDevServer=true) and '-p <bundle_id>'.")
            return 1
        }
        if (FlowDebuggerCli.driverModeOverride == AdbAuditClient.DRIVER_AUTO) {
            CliDevServerBridge.tryResolveForSimctlOrDevServer(
                FlowDebuggerCli.driverModeOverride,
                device,
                explicitPackage
            )?.let {
                return CliDevServerBridge.printStatus(device, explicitPackage, asJson)
            }
        }
        val pkg = FlowDebuggerCli.resolveValidatedPackage(explicitPackage, device) ?: return 1
        val statusJson = FlowDebuggerCli.auditClientFor(device).fetchStatusJson(pkg)

        if (statusJson == null) {
            printFallbackStatus(pkg, asJson)
            return 0
        }

        if (asJson) {
            CliRuntime.writeStdoutLine(statusJson)
            return 0
        }

        printHumanStatusReport(pkg, statusJson)
        return 0
    }

    fun printFallbackStatus(pkg: String, asJson: Boolean) {
        if (asJson) {
            CliRuntime.writeStdoutLine("""{"package": "$pkg", "status": "running"}""")
        } else {
            CliRuntime.writeStdoutLine("Package $pkg is active on device, but did not report flow debugger state.")
        }
    }

    fun printHumanStatusReport(pkg: String, statusJson: String) {
        val root = SafeJson.parseObjectOrNull(statusJson)

        CliRuntime.writeStdoutLine("================================================================================")
        CliRuntime.writeStdoutLine(" FLOW DEBUGGER STATUS: $pkg")
        CliRuntime.writeStdoutLine("================================================================================")
        if (root != null) {
            printParsedStatusFields(root)
        } else {
            CliRuntime.writeStdoutLine(statusJson)
        }
        CliRuntime.writeStdoutLine("================================================================================")
    }

    fun formatParsedStatusLines(root: JsonObject): List<String> =
        StatusFormatter.formatParsedStatusLines(root)

    fun printParsedStatusFields(root: JsonObject) {
        formatParsedStatusLines(root).forEach { CliRuntime.writeStdoutLine(it) }
    }

    fun dispatchDelayCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val sec = commandArgs.firstOrNull { !it.startsWith("-") }?.toIntOrNull()?.takeIf { it > 0 } ?: run {
            FlowDebuggerCli.printError("[-] Error: Invalid or missing delay value. Usage: flow_debugger delay <positive-seconds>")
            return 1
        }
        if (FlowDebuggerCli.driverModeOverride == "devserver") return dispatchDevServerDelay(device, targetPackage, sec)
        if (FlowDebuggerCli.driverModeOverride == "simctl") return dispatchSimctlDelay(device, sec)
        val code = FlowDebuggerCli.cmdBroadcast("SET_DELAY", device, targetPackage, listOf("--ei", "delay", sec.toString()))
        if (code == 0) CliRuntime.writeStdoutLine("[+] Playback delay set to ${sec}s for ${targetPackage ?: "active app"}.")
        return code
    }

    private fun dispatchDevServerDelay(device: String?, targetPackage: String?, sec: Int): Int {
        val endpoint = CliDevServerBridge.requireEndpoint(device, targetPackage) ?: return 1
        val code = CliDevServerBridge.checkReply("delay", DevServerClient.dispatchDelay(endpoint, sec))
        if (code == 0) CliRuntime.writeStdoutLine("[+] Playback delay set to ${sec}s via DevServer.")
        return code
    }

    private fun dispatchSimctlDelay(device: String?, sec: Int): Int {
        val code = IosSimctlClient.dispatchDelay(device, sec)
        if (code == 0) CliRuntime.writeStdoutLine("[+] Playback delay set to ${sec}s on iOS simulator.")
        return code
    }

    fun dispatchPresetCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val presetId = commandArgs.firstOrNull { !it.startsWith("-") }
        if (presetId.isNullOrBlank()) {
            FlowDebuggerCli.printError("[-] Error: Missing preset ID. Usage: flow_debugger preset <preset_id> [--play]")
            return 1
        }
        val autoPlay = commandArgs.contains("--play")
        if (FlowDebuggerCli.driverModeOverride == "devserver") return dispatchDevServerPreset(device, targetPackage, presetId, autoPlay)
        if (FlowDebuggerCli.driverModeOverride == "simctl") return dispatchSimctlPreset(device, presetId, autoPlay)
        val actionVal = if (autoPlay) "play" else "load"
        val extraArgs = listOf("--es", "preset", presetId, "--es", "action", actionVal)
        val code = FlowDebuggerCli.cmdBroadcast("ACTION", device, targetPackage, extraArgs)
        if (code == 0) {
            val suffix = if (autoPlay) " and started playback" else ""
            CliRuntime.writeStdoutLine("[+] Loaded preset '$presetId'$suffix for ${targetPackage ?: "active app"}.")
        }
        return code
    }

    private fun dispatchDevServerPreset(
        device: String?,
        targetPackage: String?,
        presetId: String,
        autoPlay: Boolean
    ): Int {
        val endpoint = CliDevServerBridge.requireEndpoint(device, targetPackage) ?: return 1
        val code = CliDevServerBridge.checkReply("preset", DevServerClient.dispatchPreset(endpoint, presetId, autoPlay))
        if (code == 0) CliRuntime.writeStdoutLine("[+] Loaded preset '$presetId' via DevServer.")
        return code
    }

    private fun dispatchSimctlPreset(device: String?, presetId: String, autoPlay: Boolean): Int {
        val code = IosSimctlClient.dispatchPreset(device, presetId, autoPlay)
        if (code == 0) {
            val suffix = if (autoPlay) " and started playback" else ""
            CliRuntime.writeStdoutLine("[+] Loaded preset '$presetId'$suffix on iOS simulator.")
        }
        return code
    }

    fun dispatchSimplePlaybackCommand(command: String, device: String?, targetPackage: String?): Int? {
        val (action, verb) = SIMPLE_PLAYBACK_ACTIONS[command] ?: return null
        val label = targetPackage ?: "active app"
        val message = "[+] $verb for $label."
        return when (FlowDebuggerCli.driverModeOverride) {
            "devserver" -> dispatchSimpleDevServerPlayback(command, device, targetPackage, message)
            "simctl" -> dispatchSimpleSimctlPlayback(command, device, message)
            AdbAuditClient.DRIVER_AUTO -> dispatchSimpleAutoPlayback(command, action, device, targetPackage, message)
            else -> dispatchSimpleAdbPlayback(action, device, targetPackage, message)
        }
    }

    private fun dispatchSimpleAutoPlayback(
        command: String,
        action: String,
        device: String?,
        targetPackage: String?,
        message: String
    ): Int {
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(
            FlowDebuggerCli.driverModeOverride,
            device,
            targetPackage
        ) ?: return dispatchSimpleAdbPlayback(action, device, targetPackage, message)
        val code = CliDevServerBridge.checkReply(command, DevServerClient.dispatchSimplePlayback(endpoint, command))
        if (code == 0) CliRuntime.writeStdoutLine(message)
        return code
    }

    private fun dispatchSimpleAdbPlayback(
        action: String,
        device: String?,
        targetPackage: String?,
        message: String
    ): Int {
        val code = FlowDebuggerCli.cmdBroadcast(action, device, targetPackage)
        if (code == 0) CliRuntime.writeStdoutLine(message)
        return code
    }

    private fun dispatchSimpleDevServerPlayback(
        command: String,
        device: String?,
        targetPackage: String?,
        message: String
    ): Int {
        val endpoint = CliDevServerBridge.requireEndpoint(device, targetPackage) ?: return 1
        val code = CliDevServerBridge.checkReply(command, DevServerClient.dispatchSimplePlayback(endpoint, command))
        if (code == 0) CliRuntime.writeStdoutLine(message)
        return code
    }

    private fun dispatchSimpleSimctlPlayback(command: String, device: String?, message: String): Int {
        val code = IosSimctlClient.dispatchSimpleCommand(device, command)
        if (code == 0) CliRuntime.writeStdoutLine(message)
        return code
    }

    fun dispatchStateToggleCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        CliDevServerBridge.tryResolveForSimctlOrDevServer(
            FlowDebuggerCli.driverModeOverride,
            device,
            targetPackage
        )?.let { endpoint ->
            return CliDevServerBridge.dispatchStateToggle(endpoint, commandArgs)
        }
        if (FlowDebuggerCli.driverModeOverride == "devserver") return 1
        val extraArgs = FlowDebuggerCli.buildStateToggleBroadcastArgs(commandArgs)
        if (extraArgs == null) {
            FlowDebuggerCli.printError("[-] Error: Missing key/value for state toggle. Usage: flow_debugger state-toggle <key> <value> [--reset]")
            return 1
        }
        val code = FlowDebuggerCli.cmdBroadcast(
            actionName = "STATE_TOGGLE",
            device = device,
            explicitPackage = targetPackage,
            extraArgs = extraArgs
        )
        if (code == 0) CliRuntime.writeStdoutLine("[+] State toggle applied to ${targetPackage ?: "active app"}.")
        return code
    }

    fun dispatchScenarioCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        CliDevServerBridge.tryResolveForSimctlOrDevServer(
            FlowDebuggerCli.driverModeOverride,
            device,
            targetPackage
        )?.let { endpoint ->
            return CliDevServerBridge.dispatchScenario(endpoint, commandArgs)
        }
        if (FlowDebuggerCli.driverModeOverride == "devserver") return 1
        val extraArgs = FlowDebuggerCli.buildScenarioBroadcastArgs(commandArgs)
        if (extraArgs == null) {
            FlowDebuggerCli.printError("[-] Error: Missing scenario ID. Usage: flow_debugger scenario <scenario_id> [--reset]")
            return 1
        }
        val code = FlowDebuggerCli.cmdBroadcast(
            actionName = "SCENARIO",
            device = device,
            explicitPackage = targetPackage,
            extraArgs = extraArgs
        )
        if (code == 0) CliRuntime.writeStdoutLine("[+] Active scenario updated for ${targetPackage ?: "active app"}.")
        return code
    }

    fun dispatchStepCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        CliDevServerBridge.tryResolveForSimctlOrDevServer(
            FlowDebuggerCli.driverModeOverride,
            device,
            targetPackage
        )?.let { endpoint ->
            return CliDevServerBridge.dispatchStep(endpoint, commandArgs)
        }
        if (FlowDebuggerCli.driverModeOverride == "devserver") return 1
        val extraArgs = FlowDebuggerCli.buildDispatchStepBroadcastArgs(commandArgs)
        if (extraArgs == null) {
            FlowDebuggerCli.printError("[-] Error: Missing step payload. Usage: flow_debugger dispatch-step '<step_json>' OR --step '<json>'")
            return 1
        }
        val code = FlowDebuggerCli.cmdBroadcast(
            actionName = "DISPATCH_STEP",
            device = device,
            explicitPackage = targetPackage,
            extraArgs = extraArgs
        )
        if (code == 0) CliRuntime.writeStdoutLine("[+] Step dispatched to ${targetPackage ?: "active app"}.")
        return code
    }

    fun dispatchClearTogglesCommand(device: String?, targetPackage: String?): Int {
        if (FlowDebuggerCli.driverModeOverride == "devserver") {
            val endpoint = CliDevServerBridge.requireEndpoint(device, targetPackage) ?: return 1
            val code = CliDevServerBridge.checkReply("clear-toggles", DevServerClient.dispatchSimplePlayback(endpoint, "clear_toggles"))
            if (code == 0) CliRuntime.writeStdoutLine("[+] State toggles and scenario cleared via DevServer.")
            return code
        }
        if (FlowDebuggerCli.driverModeOverride == "simctl") {
            val code = IosSimctlClient.dispatchSimpleCommand(device, "clear-toggles")
            if (code == 0) CliRuntime.writeStdoutLine("[+] State toggles and scenario cleared on iOS simulator.")
            return code
        }
        val code = FlowDebuggerCli.cmdBroadcast(
            actionName = "CLEAR_TOGGLES",
            device = device,
            explicitPackage = targetPackage
        )
        if (code == 0) CliRuntime.writeStdoutLine("[+] State toggles and scenario cleared for ${targetPackage ?: "active app"}.")
        return code
    }
}
