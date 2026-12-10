package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.AdbCaptureGuard
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationRenderer
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationResolver
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationSpec
import com.jefferyforbes.flowdebugger.cli.capture.CaptureCommandOptions
import com.jefferyforbes.flowdebugger.cli.ios.IosSimctlClient
import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient

/**
 * Overlay toggle and annotated screenshot capture command handlers extracted from [FlowDebuggerCli].
 */
internal object CliOverlayCaptureHandler {

    fun cmdOverlay(
        device: String?,
        explicitPackage: String?,
        config: FlowDebuggerCli.OverlayCommandConfig
    ): Int {
        if (FlowDebuggerCli.driverModeOverride == "devserver") {
            val endpoint = CliDevServerBridge.requireEndpoint(device, explicitPackage) ?: return 1
            return dispatchDevServerOverlay(endpoint, config)
        }
        if (FlowDebuggerCli.driverModeOverride == "simctl") {
            val code = IosSimctlClient.dispatchOverlay(device, config.type, config.state.lowercase() == "on")
            if (code == 0) {
                CliRuntime.writeStdoutLine("[+] Overlay '${config.type.lowercase()}' set to '${config.state.lowercase()}' on iOS simulator.")
            }
            return code
        }
        if (FlowDebuggerCli.driverModeOverride == AdbAuditClient.DRIVER_AUTO) {
            CliDevServerBridge.tryResolveForSimctlOrDevServer(
                FlowDebuggerCli.driverModeOverride,
                device,
                explicitPackage
            )?.let { endpoint ->
                return dispatchDevServerOverlay(endpoint, config)
            }
        }
        val pkg = FlowDebuggerCli.resolveValidatedPackage(explicitPackage, device) ?: return 1
        val normalizedState = config.state.lowercase()
        val normalizedType = config.type.lowercase()
        val exitStatus = dispatchOverlayBroadcasts(normalizedState.uppercase(), normalizedType, config.minTouchTargetDp, device, pkg)
        if (exitStatus == 0) {
            CliRuntime.writeStdoutLine("[+] Overlay '$normalizedType' set to '$normalizedState' for $pkg.")
        }
        return exitStatus
    }

    private fun dispatchOverlayBroadcasts(
        stateUpper: String,
        normalizedType: String,
        minTouchTargetDp: Int,
        device: String?,
        pkg: String
    ): Int {
        var exitStatus = 0
        if (normalizedType in listOf("bounds", "all") &&
            FlowDebuggerCli.cmdBroadcast("LAYOUT_BOUNDS_$stateUpper", device, pkg) != 0
        ) {
            exitStatus = 1
        }
        if (normalizedType in listOf("touch", "all")) {
            val extraArgs = if (minTouchTargetDp != 48) {
                listOf("--ei", "min_touch_target", minTouchTargetDp.toString())
            } else {
                emptyList()
            }
            if (FlowDebuggerCli.cmdBroadcast("TOUCH_BOUNDS_$stateUpper", device, pkg, extraArgs) != 0) exitStatus = 1
        }
        return exitStatus
    }

    fun queryOverlayStates(pkg: String, device: String?): Pair<Boolean, Boolean>? {
        val statusObj = FlowDebuggerCli.fetchStatusObject(pkg, device) ?: return null
        val layoutOn = SafeJson.boolOrNull(statusObj["layoutBoundsOverlay"]) ?: false
        val touchOn = SafeJson.boolOrNull(statusObj["touchBoundsOverlay"]) ?: false
        return Pair(layoutOn, touchOn)
    }

    fun determineOverlayRestorationActions(priorStates: Pair<Boolean, Boolean>?): Pair<String, String>? {
        val (priorLayoutOn, priorTouchOn) = priorStates ?: return null
        val layoutAction = if (priorLayoutOn) "LAYOUT_BOUNDS_ON" else "LAYOUT_BOUNDS_OFF"
        val touchAction = if (priorTouchOn) "TOUCH_BOUNDS_ON" else "TOUCH_BOUNDS_OFF"
        return Pair(layoutAction, touchAction)
    }

    fun restoreOverlayStates(pkg: String, device: String?, priorStates: Pair<Boolean, Boolean>?) {
        val (layoutAction, touchAction) = determineOverlayRestorationActions(priorStates) ?: return
        if (FlowDebuggerCli.cmdBroadcast(layoutAction, device, pkg) != 0) {
            FlowDebuggerCli.printError("[!] Warning: Failed to restore layout bounds overlay for $pkg")
        }
        if (FlowDebuggerCli.cmdBroadcast(touchAction, device, pkg) != 0) {
            FlowDebuggerCli.printError("[!] Warning: Failed to restore touch bounds overlay for $pkg")
        }
    }

    private fun dispatchDevServerOverlay(
        endpoint: DevServerClient.EndpointConfig,
        config: FlowDebuggerCli.OverlayCommandConfig
    ): Int {
        val reply = DevServerClient.dispatchOverlay(
            endpoint,
            config.type,
            config.state.lowercase() == "on",
            config.minTouchTargetDp
        )
        val code = CliDevServerBridge.checkReply("overlay", reply)
        if (code == 0) CliRuntime.writeStdoutLine("[+] Overlay '${config.type.lowercase()}' set to '${config.state.lowercase()}' via DevServer.")
        return code
    }

    fun cmdCapture(
        device: String?,
        explicitPackage: String?,
        options: CaptureCommandOptions
    ): Int {
        dispatchRemoteCapture(device, explicitPackage, options)?.let { return it }
        val pkg = FlowDebuggerCli.resolveValidatedPackage(explicitPackage, device) ?: return 1
        val priorStates = if (!options.keepOverlays) queryOverlayStates(pkg, device) else null
        val auditClient = FlowDebuggerCli.auditClientFor(device)

        return AdbCaptureGuard.withSuppressedPullTab(
            adbClient = auditClient,
            pkg = pkg,
            suppress = !options.keepPullTab
        ) {
            applyRequestedCaptureOverlays(pkg, device, options)
            executeAdbCaptureAndFinalize(pkg, device, options, priorStates)
        }
    }

    private fun dispatchRemoteCapture(
        device: String?,
        explicitPackage: String?,
        options: CaptureCommandOptions
    ): Int? {
        if (FlowDebuggerCli.driverModeOverride == "devserver") {
            val endpoint = CliDevServerBridge.requireEndpoint(device, explicitPackage) ?: return 1
            return CliDevServerBridge.captureScreenshot(endpoint, options)
        }
        if (FlowDebuggerCli.driverModeOverride == "simctl") {
            return IosSimctlClient.captureAndAnnotate(device, explicitPackage, options)
        }
        if (FlowDebuggerCli.driverModeOverride != AdbAuditClient.DRIVER_AUTO) return null
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(
            FlowDebuggerCli.driverModeOverride,
            device,
            explicitPackage
        ) ?: return null
        return if (endpoint.platform == "ios") {
            IosSimctlClient.captureAndAnnotate(device, explicitPackage, options)
        } else {
            CliDevServerBridge.captureScreenshot(endpoint, options)
        }
    }

    private fun executeAdbCaptureAndFinalize(
        pkg: String,
        device: String?,
        options: CaptureCommandOptions,
        priorStates: Pair<Boolean, Boolean>?
    ): Int {
        val tempDevicePath = "/sdcard/flow_debugger_capture_${CliRuntime.processId()}.png"
        return try {
            val (capCode, capOut) = FlowDebuggerCli.runAdb(listOf("shell", "screencap", "-p", tempDevicePath), device)
            val pullResult = if (capCode == 0) {
                FlowDebuggerCli.runAdb(listOf("pull", tempDevicePath, options.outputPath), device)
            } else {
                Pair(capCode, capOut)
            }
            if (pullResult.first == 0) {
                finalizeCapturedScreenshot(pkg, device, options)
            } else {
                FlowDebuggerCli.printError("[-] Error capturing screenshot (status: ${pullResult.first})")
                1
            }
        } finally {
            FlowDebuggerCli.runAdb(listOf("shell", "rm", "-f", tempDevicePath), device)
            if (!options.keepOverlays) {
                restoreOverlayStates(pkg, device, priorStates)
            }
        }
    }

    fun applyRequestedCaptureOverlays(
        pkg: String,
        device: String?,
        options: CaptureCommandOptions
    ) {
        val boundsAction = if (options.enableBoundsOverlay) "LAYOUT_BOUNDS_ON" else "LAYOUT_BOUNDS_OFF"
        val touchExtras = if (options.enableTouchOverlay && options.minTouchTargetDp != 48) {
            listOf("--ei", "min_touch_target", options.minTouchTargetDp.toString())
        } else {
            emptyList()
        }
        val touchAction = if (options.enableTouchOverlay) "TOUCH_BOUNDS_ON" else "TOUCH_BOUNDS_OFF"
        if (FlowDebuggerCli.cmdBroadcast(boundsAction, device, pkg) != 0 ||
            FlowDebuggerCli.cmdBroadcast(touchAction, device, pkg, touchExtras) != 0
        ) {
            FlowDebuggerCli.printError("[!] Warning: Capture overlay broadcast failed for $pkg")
        }
        CliRuntime.sleepMs(350)
    }

    fun finalizeCapturedScreenshot(
        pkg: String,
        device: String?,
        options: CaptureCommandOptions
    ): Int {
        if (options.annotationSpec.hasAnnotations()) {
            val resolvedSpec = resolveAnnotationSpecAgainstDevice(pkg, device, options.annotationSpec, options.minTouchTargetDp)
            if (!CaptureAnnotationRenderer.renderOntoImage(options.outputPath, resolvedSpec)) {
                FlowDebuggerCli.printError("[-] Error rendering custom annotations onto ${options.outputPath}")
                return 1
            }
        }
        CliRuntime.writeStdoutLine("[+] Annotated layout screenshot captured: ${options.outputPath}")
        return 0
    }

    fun resolveAnnotationSpecAgainstDevice(
        pkg: String,
        device: String?,
        spec: CaptureAnnotationSpec,
        minTouchTargetDp: Int = 48
    ): CaptureAnnotationSpec {
        val needsTargetLookup = spec.highlights.any { it.box == null && !it.target.isNullOrBlank() }
        val auditObj = if (needsTargetLookup) {
            FlowDebuggerCli.auditClientFor(device).captureAuditJson(pkg, minTouchTargetDp)?.let { raw ->
                SafeJson.parseObjectOrNull(raw)
            }
        } else {
            null
        }
        val resolvedHighlights = CaptureAnnotationResolver.resolveHighlights(spec.highlights, auditObj)
        return spec.copy(highlights = resolvedHighlights)
    }

    fun dispatchOverlayCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val typeRes = FlowDebuggerCli.extractOptionFlagValue(
            commandArgs,
            "-t",
            "--type",
            "Missing overlay type. Expected 'bounds', 'touch', or 'all'"
        )
        if (typeRes.second != null) {
            FlowDebuggerCli.printError("[-] Error: ${typeRes.second}")
            return 1
        }
        val type = (typeRes.first ?: "all").lowercase()
        val state = FlowDebuggerCli.extractFirstPositionalArg(
            commandArgs,
            setOf("-t", "--type", "--min-touch-target", "--target-dp", "-P", "--platform")
        )?.lowercase() ?: "on"

        if (state !in listOf("on", "off")) {
            FlowDebuggerCli.printError("[-] Error: Invalid overlay state '$state'. Expected 'on' or 'off'.")
            return 1
        }
        if (type !in listOf("bounds", "touch", "all")) {
            FlowDebuggerCli.printError("[-] Error: Invalid overlay type '$type'. Expected 'bounds', 'touch', or 'all'.")
            return 1
        }

        val (minTouchTarget, touchErr) = FlowDebuggerCli.resolveMinTouchTarget(commandArgs)
        if (touchErr != null) {
            FlowDebuggerCli.printError("[-] Error: $touchErr")
            return 1
        }

        return cmdOverlay(
            device = device,
            explicitPackage = targetPackage,
            config = FlowDebuggerCli.OverlayCommandConfig(state, type, minTouchTarget ?: 48)
        )
    }

    fun dispatchCaptureCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val (options, error) = CaptureCommandOptions.fromCliArgs(commandArgs)
        if (error != null || options == null) {
            FlowDebuggerCli.printError("[-] Error: ${error ?: "Invalid capture options."}")
            return 1
        }
        return cmdCapture(device, targetPackage, options)
    }
}
