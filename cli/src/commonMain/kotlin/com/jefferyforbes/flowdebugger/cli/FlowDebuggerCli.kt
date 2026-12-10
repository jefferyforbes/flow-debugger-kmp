package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.audit.AuditBaselineDiff
import com.jefferyforbes.flowdebugger.cli.audit.AuditReportFormatter
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationRenderer
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationResolver
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationSpec
import com.jefferyforbes.flowdebugger.cli.capture.CaptureCommandOptions
import com.jefferyforbes.flowdebugger.cli.compare.CompareCommand
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.AdbCaptureGuard
import com.jefferyforbes.flowdebugger.cli.adb.AdbTransportError
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlBaselineDiff
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlCommand
import com.jefferyforbes.flowdebugger.cli.ios.IosSimctlClient
import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile

internal object FlowDebuggerCli {
    internal const val DEFAULT_DEVICE_HOT_RELOAD_PATH = "/data/local/tmp/flows.json"
    internal val prettyParser = Json { prettyPrint = true; isLenient = true; ignoreUnknownKeys = true }

    @Volatile
    internal var resolvedDeviceSerialCache: String? = null
    @Volatile
    internal var hasResolvedDeviceSerial: Boolean = false
    @Volatile
    internal var driverModeOverride: String = AdbAuditClient.DRIVER_AUTO
    @Volatile
    internal var allowLogcatFallbackOverride: Boolean = true
    @Volatile
    internal var auditClientOverride: ((String?) -> AdbAuditClient)? = null

    internal fun printError(message: String) {
        CliRuntime.printStderr(message)
    }

    internal fun resolveTargetDevice(explicitDevice: String?): String? {
        if (!explicitDevice.isNullOrBlank()) return explicitDevice
        if (hasResolvedDeviceSerial) return resolvedDeviceSerialCache

        val envSerial = CliRuntime.getenv("ANDROID_SERIAL")
        if (!envSerial.isNullOrBlank()) {
            resolvedDeviceSerialCache = envSerial
            hasResolvedDeviceSerial = true
            return envSerial
        }

        val (code, out) = CliRuntime.captureProcess(listOf("adb", "devices"), mergeStderr = true)
        val detected = if (code == 0 && out.isNotBlank()) {
            CliPlatformUtils.selectPreferredDevice(CliPlatformUtils.parseDeviceSerials(out))
        } else {
            null
        }
        resolvedDeviceSerialCache = detected
        hasResolvedDeviceSerial = true
        return detected
    }

    internal fun runAdb(args: List<String>, device: String? = null): Pair<Int, String> {
        val targetDevice = resolveTargetDevice(device)
        val argv = buildList {
            add("adb")
            if (!targetDevice.isNullOrBlank()) {
                add("-s")
                add(targetDevice)
            }
            addAll(args)
        }
        return CliRuntime.captureProcess(argv, mergeStderr = true)
    }

    internal fun auditClientFor(device: String?): AdbAuditClient =
        auditClientOverride?.invoke(device) ?: AdbAuditClient(
            adb = Adb(resolveTargetDevice(device)),
            driverMode = driverModeOverride,
            allowLogcatFallback = allowLogcatFallbackOverride
        )

    internal fun getActivePackage(device: String? = null): String? =
        auditClientFor(device).resolveActivePackage()?.takeIf { CliPlatformUtils.isValidPackageName(it) }

    internal fun resolveValidatedPackage(explicitPackage: String?, device: String?): String? {
        if (!explicitPackage.isNullOrBlank()) {
            if (!CliPlatformUtils.isValidPackageName(explicitPackage)) {
                printError("[-] Error: Invalid Android package name '$explicitPackage'.")
                return null
            }
            return explicitPackage
        }
        val detected = getActivePackage(device)
        if (detected.isNullOrBlank()) {
            printError("[-] Error: Unable to detect active application package. Please specify --package.")
            return null
        }
        return detected
    }

    internal data class AuditCommandConfig(
        val asJson: Boolean,
        val outputPath: String?,
        val assertTouch: Boolean,
        val minTouchTargetDp: Int = 48,
        val assertDefects: Boolean = false,
        val baselinePath: String? = null,
        val format: String = if (asJson) "json" else "text"
    )

    internal fun cmdAudit(
        device: String?,
        explicitPackage: String?,
        config: AuditCommandConfig
    ): Int {
        if (driverModeOverride == "devserver") return cmdAuditDevServer(device, explicitPackage, config)
        if (driverModeOverride == "simctl") return cmdAuditSimctl(device, explicitPackage, config)
        if (driverModeOverride == AdbAuditClient.DRIVER_AUTO) {
            CliDevServerBridge.tryResolveForSimctlOrDevServer(driverModeOverride, device, explicitPackage)?.let { endpoint ->
                val reply = DevServerClient.fetchAuditJson(endpoint, config.minTouchTargetDp)
                if (CliDevServerBridge.checkReply("audit", reply) != 0) return 1
                return processAuditJson(reply.body, config)
            }
        }
        val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1

        val client = auditClientFor(device)
        val rawJson = client.captureAuditJson(pkg, config.minTouchTargetDp)
        if (rawJson.isNullOrBlank()) {
            val err = client.lastTransportError
            if (err is AdbTransportError.FlagSecureBlocked) {
                printError("[-] Blocked: ${err.message}")
                return 2
            }
            printError("[-] Error: Failed to retrieve layout audit JSON from device.")
            return 1
        }
        return processAuditJson(rawJson, config)
    }

    private fun cmdAuditDevServer(device: String?, explicitPackage: String?, config: AuditCommandConfig): Int {
        val endpoint = CliDevServerBridge.requireEndpoint(device, explicitPackage) ?: return 1
        val reply = DevServerClient.fetchAuditJson(endpoint, config.minTouchTargetDp)
        if (CliDevServerBridge.checkReply("audit", reply) != 0) return 1
        return processAuditJson(reply.body, config)
    }

    private fun cmdAuditSimctl(device: String?, explicitPackage: String?, config: AuditCommandConfig): Int {
        val bundleId = explicitPackage?.takeIf { it.isNotBlank() }
        if (bundleId == null || !CliPlatformUtils.isValidPackageName(bundleId)) {
            printError("[-] Error: iOS Simulator audit requires a valid bundle ID via '-p <bundle_id>'.")
            return 1
        }
        val endpoint = DevServerClient.resolveEndpoint(device, bundleId)
        if (endpoint != null) {
            val reply = DevServerClient.fetchAuditJson(endpoint, config.minTouchTargetDp)
            if (CliDevServerBridge.checkReply("audit", reply) != 0) return 1
            return processAuditJson(reply.body, config)
        }
        val rawJson = IosSimctlClient.fetchAuditJson(device, bundleId, config.minTouchTargetDp)
        if (rawJson.isNullOrBlank()) {
            printError("[-] Error: Failed to retrieve layout audit JSON from iOS simulator app '$bundleId'.")
            return 1
        }
        return processAuditJson(rawJson, config)
    }

    internal fun processAuditJson(rawJson: String, config: AuditCommandConfig): Int {
        val obj = SafeJson.parseObjectOrNull(rawJson) ?: run {
            printError("[-] Error: Malformed audit JSON received.")
            return 1
        }
        val baselineDiff = if (config.baselinePath != null) {
            computeBaselineDiffIfRequested(obj, config.baselinePath) ?: return 1
        } else {
            null
        }
        val effectiveFormat = resolveEffectiveAuditFormat(config)
        val formattedOutput = AuditReportFormatter.format(obj, effectiveFormat, baselineDiff)
        emitAuditOutput(obj, baselineDiff, effectiveFormat, formattedOutput)

        if (!saveAuditOutputIfRequested(config.outputPath, formattedOutput, config.asJson || effectiveFormat != "text")) {
            return 1
        }
        return evaluateAuditAssertions(obj, baselineDiff, config)
    }

    private fun resolveEffectiveAuditFormat(config: AuditCommandConfig): String =
        if (config.asJson && config.format == "text") "json" else config.format.lowercase()

    private fun emitAuditOutput(
        obj: JsonObject,
        baselineDiff: AuditBaselineDiff.DiffSummary?,
        effectiveFormat: String,
        formattedOutput: String
    ) {
        if (effectiveFormat != "text") {
            CliRuntime.writeStdoutLine(formattedOutput)
            return
        }
        printHumanAuditReport(obj)
        baselineDiff?.let { diff ->
            AuditReportFormatter.formatBaselineDeltaLines(diff).forEach { CliRuntime.writeStdoutLine(it) }
        }
    }

    private fun computeBaselineDiffIfRequested(
        current: JsonObject,
        baselinePath: String?
    ): AuditBaselineDiff.DiffSummary? {
        if (baselinePath.isNullOrBlank()) return null
        val baselineRaw = CompareFiles.read(baselinePath)
        if (baselineRaw == null) {
            printError("[-] Error: Unable to read baseline audit JSON at '$baselinePath'.")
            return null
        }
        val baselineObj = SafeJson.parseObjectOrNull(baselineRaw)
        if (baselineObj == null) {
            printError("[-] Error: Malformed baseline JSON at '$baselinePath'.")
            return null
        }
        return AuditBaselineDiff.compare(baselineObj, current)
    }

    private fun evaluateAuditAssertions(
        obj: JsonObject,
        baselineDiff: AuditBaselineDiff.DiffSummary?,
        config: AuditCommandConfig
    ): Int {
        if (baselineDiff != null) {
            return if (hasBaselineRegressionFailure(baselineDiff, config)) 1 else 0
        }
        return if (hasDirectAuditFailure(obj, config)) 1 else 0
    }

    private fun hasBaselineRegressionFailure(
        diff: AuditBaselineDiff.DiffSummary,
        config: AuditCommandConfig
    ): Boolean = (config.assertTouch && diff.hasTouchRegressions) ||
        (config.assertDefects && diff.hasDefectRegressions)

    private fun hasDirectAuditFailure(obj: JsonObject, config: AuditCommandConfig): Boolean {
        val touchFail = config.assertTouch && obj.intField("touch_target_violations_count", 0) > 0
        val defectFail = config.assertDefects && obj.intField("layout_issues_count", 0) > 0
        return touchFail || defectFail
    }

    internal fun JsonObject.strField(key: String, default: String): String {
        return SafeJson.strOrNull(this[key]) ?: default
    }

    internal fun JsonObject.intField(key: String, default: Int): Int {
        return SafeJson.intOrNull(this[key]) ?: default
    }

    internal fun formatHumanAuditLines(obj: JsonObject): List<String> = buildList {
        val activity = obj.strField("activity", "Unknown Activity")
        val density = SafeJson.doubleOrNull(obj["density"]) ?: 1.0
        val screenWidth = obj.intField("screen_width_dp", 0)
        val screenHeight = obj.intField("screen_height_dp", 0)
        val totalViews = obj.intField("total_views_inspected", 0)
        val totalInteractive = obj.intField("total_interactive_elements", 0)
        val targetThreshold = obj.intField("target_threshold_dp", 48)
        val violations = obj.intField("touch_target_violations_count", 0)
        val auditSource = obj.strField("audit_source", "flow-debugger-sdk")
        val defectCount = obj.intField("layout_issues_count", 0)

        add("================================================================================")
        add(" SCREEN LAYOUT AUDIT: $activity")
        add("================================================================================")
        add("Density: ${density}x | Screen: ${screenWidth}x${screenHeight} dp | Target: ${targetThreshold}x${targetThreshold} dp | Source: $auditSource")
        add("Total Views Inspected:       $totalViews")
        add("Interactive Elements Found:  $totalInteractive")
        val statusColor = if (violations == 0) "\u001B[92m" else "\u001B[91m"
        add("Touch Target (<${targetThreshold}dp) Issues: $statusColor$violations\u001B[0m")
        add("Layout & Accessibility Defects: $defectCount")
        add("--------------------------------------------------------------------------------")

        SafeJson.arrayOrNull(obj["defects"])?.takeIf { it.isNotEmpty() }?.let { defects ->
            add("LAYOUT & ACCESSIBILITY DEFECTS:")
            for (item in defects) {
                val d = SafeJson.objOrNull(item) ?: continue
                add(" [DEFECT:${d.strField("type", "defect")}] ${d.strField("element_id", "unknown")}: ${d.strField("message", "")}")
            }
            add("--------------------------------------------------------------------------------")
        }
    }

    internal fun printHumanAuditReport(obj: JsonObject) {
        val targetThreshold = obj.intField("target_threshold_dp", 48)
        val violations = obj.intField("touch_target_violations_count", 0)
        formatHumanAuditLines(obj).forEach { CliRuntime.writeStdoutLine(it) }
        if (violations > 0) {
            printAuditViolationsList(obj, targetThreshold)
        } else {
            CliRuntime.writeStdoutLine("All interactive components satisfy the ${targetThreshold}x${targetThreshold}dp minimum touch target boundary!")
            CliRuntime.writeStdoutLine("--------------------------------------------------------------------------------")
        }
    }

    internal fun printAuditViolationsList(obj: JsonObject, targetThreshold: Int = 48) {
        CliRuntime.writeStdoutLine("VIOLATING TOUCH TARGETS (<${targetThreshold}dp):")
        val elements = SafeJson.arrayOrNull(obj["interactive_elements"])
        elements?.forEach { item ->
            SafeJson.objOrNull(item)?.let { printSingleViolationElement(it) }
        }
        CliRuntime.writeStdoutLine("--------------------------------------------------------------------------------")
    }

    internal fun printSingleViolationElement(elem: JsonObject) {
        val passes = SafeJson.boolOrNull(elem["passes_48dp"]) ?: true
        if (passes) return
        val id = elem.strField("id", "unknown")
        val className = elem.strField("class", "unknown")
        val w = elem.intField("width_dp", 0)
        val h = elem.intField("height_dp", 0)
        val deficit = SafeJson.objOrNull(elem["deficit_dp"])
        val wDef = deficit?.intField("width_deficit", 0) ?: 0
        val hDef = deficit?.intField("height_deficit", 0) ?: 0
        CliRuntime.writeStdoutLine(" [FAIL] ID: $id ($className)")
        CliRuntime.writeStdoutLine("        Dimensions: ${w}x${h} dp  |  Deficit: W=${wDef}dp, H=${hDef}dp")
        val remediation = SafeJson.strOrNull(elem["suggested_remediation"])
        if (!remediation.isNullOrBlank()) {
            CliRuntime.writeStdoutLine("        Remediation: $remediation")
        }
    }

    internal fun saveAuditOutputIfRequested(outputPath: String?, formattedJson: String, asJson: Boolean): Boolean {
        if (outputPath.isNullOrBlank()) return true
        return if (CompareFiles.write(outputPath, formattedJson)) {
            if (!asJson) {
                CliRuntime.writeStdoutLine("[+] Audit JSON saved to: $outputPath")
            }
            true
        } else {
            printError("[-] Error: Failed to write audit JSON to: $outputPath")
            false
        }
    }

    internal data class OverlayCommandConfig(
        val state: String,
        val type: String,
        val minTouchTargetDp: Int = 48
    )

    internal fun cmdOverlay(
        device: String?,
        explicitPackage: String?,
        config: OverlayCommandConfig
    ): Int {
        if (driverModeOverride == "devserver") {
            val endpoint = CliDevServerBridge.requireEndpoint(device, explicitPackage) ?: return 1
            return dispatchDevServerOverlay(endpoint, config)
        }
        if (driverModeOverride == "simctl") {
            val code = IosSimctlClient.dispatchOverlay(device, config.type, config.state.lowercase() == "on")
            if (code == 0) {
                CliRuntime.writeStdoutLine("[+] Overlay '${config.type.lowercase()}' set to '${config.state.lowercase()}' on iOS simulator.")
            }
            return code
        }
        if (driverModeOverride == AdbAuditClient.DRIVER_AUTO) {
            CliDevServerBridge.tryResolveForSimctlOrDevServer(driverModeOverride, device, explicitPackage)?.let { endpoint ->
                return dispatchDevServerOverlay(endpoint, config)
            }
        }
        val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1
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
        if (normalizedType in listOf("bounds", "all") && cmdBroadcast("LAYOUT_BOUNDS_$stateUpper", device, pkg) != 0) {
            exitStatus = 1
        }
        if (normalizedType in listOf("touch", "all")) {
            val extraArgs = if (minTouchTargetDp != 48) {
                listOf("--ei", "min_touch_target", minTouchTargetDp.toString())
            } else {
                emptyList()
            }
            if (cmdBroadcast("TOUCH_BOUNDS_$stateUpper", device, pkg, extraArgs) != 0) exitStatus = 1
        }
        return exitStatus
    }

    internal fun cmdBroadcast(
        actionName: String,
        device: String?,
        explicitPackage: String?,
        extraArgs: List<String> = emptyList()
    ): Int {
        val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1
        val result = auditClientFor(device).sendActionBroadcast(pkg, actionName, extraArgs)
        if (result.exitCode != 0) {
            printError("[-] Error: Broadcast '$actionName' for $pkg failed (exit=${result.exitCode}): ${result.stdout.trim()}")
            return 1
        }
        return 0
    }

    internal fun queryOverlayStates(pkg: String, device: String?): Pair<Boolean, Boolean>? {
        val statusObj = fetchStatusObject(pkg, device) ?: return null
        val layoutOn = SafeJson.boolOrNull(statusObj["layoutBoundsOverlay"]) ?: false
        val touchOn = SafeJson.boolOrNull(statusObj["touchBoundsOverlay"]) ?: false
        return Pair(layoutOn, touchOn)
    }

    internal fun determineOverlayRestorationActions(priorStates: Pair<Boolean, Boolean>?): Pair<String, String>? {
        val (priorLayoutOn, priorTouchOn) = priorStates ?: return null
        val layoutAction = if (priorLayoutOn) "LAYOUT_BOUNDS_ON" else "LAYOUT_BOUNDS_OFF"
        val touchAction = if (priorTouchOn) "TOUCH_BOUNDS_ON" else "TOUCH_BOUNDS_OFF"
        return Pair(layoutAction, touchAction)
    }

    internal fun restoreOverlayStates(pkg: String, device: String?, priorStates: Pair<Boolean, Boolean>?) {
        val (layoutAction, touchAction) = determineOverlayRestorationActions(priorStates) ?: return
        if (cmdBroadcast(layoutAction, device, pkg) != 0) {
            printError("[!] Warning: Failed to restore layout bounds overlay for $pkg")
        }
        if (cmdBroadcast(touchAction, device, pkg) != 0) {
            printError("[!] Warning: Failed to restore touch bounds overlay for $pkg")
        }
    }

    private fun dispatchDevServerOverlay(endpoint: DevServerClient.EndpointConfig, config: OverlayCommandConfig): Int {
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

    internal fun cmdCapture(
        device: String?,
        explicitPackage: String?,
        options: CaptureCommandOptions
    ): Int {
        dispatchRemoteCapture(device, explicitPackage, options)?.let { return it }
        val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1
        val priorStates = if (!options.keepOverlays) queryOverlayStates(pkg, device) else null
        val auditClient = auditClientFor(device)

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
        if (driverModeOverride == "devserver") {
            val endpoint = CliDevServerBridge.requireEndpoint(device, explicitPackage) ?: return 1
            return CliDevServerBridge.captureScreenshot(endpoint, options)
        }
        if (driverModeOverride == "simctl") {
            return IosSimctlClient.captureAndAnnotate(device, explicitPackage, options)
        }
        if (driverModeOverride != AdbAuditClient.DRIVER_AUTO) return null
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driverModeOverride, device, explicitPackage)
            ?: return null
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
            val (capCode, capOut) = runAdb(listOf("shell", "screencap", "-p", tempDevicePath), device)
            val pullResult = if (capCode == 0) {
                runAdb(listOf("pull", tempDevicePath, options.outputPath), device)
            } else {
                Pair(capCode, capOut)
            }
            if (pullResult.first == 0) {
                finalizeCapturedScreenshot(pkg, device, options)
            } else {
                printError("[-] Error capturing screenshot (status: ${pullResult.first})")
                1
            }
        } finally {
            runAdb(listOf("shell", "rm", "-f", tempDevicePath), device)
            if (!options.keepOverlays) {
                restoreOverlayStates(pkg, device, priorStates)
            }
        }
    }

    internal fun applyRequestedCaptureOverlays(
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
        if (cmdBroadcast(boundsAction, device, pkg) != 0 || cmdBroadcast(touchAction, device, pkg, touchExtras) != 0) {
            printError("[!] Warning: Capture overlay broadcast failed for $pkg")
        }
        CliRuntime.sleepMs(350)
    }

    internal fun finalizeCapturedScreenshot(
        pkg: String,
        device: String?,
        options: CaptureCommandOptions
    ): Int {
        if (options.annotationSpec.hasAnnotations()) {
            val resolvedSpec = resolveAnnotationSpecAgainstDevice(pkg, device, options.annotationSpec, options.minTouchTargetDp)
            if (!CaptureAnnotationRenderer.renderOntoImage(options.outputPath, resolvedSpec)) {
                printError("[-] Error rendering custom annotations onto ${options.outputPath}")
                return 1
            }
        }
        CliRuntime.writeStdoutLine("[+] Annotated layout screenshot captured: ${options.outputPath}")
        return 0
    }

    internal fun resolveAnnotationSpecAgainstDevice(
        pkg: String,
        device: String?,
        spec: CaptureAnnotationSpec,
        minTouchTargetDp: Int = 48
    ): CaptureAnnotationSpec {
        val needsTargetLookup = spec.highlights.any { it.box == null && !it.target.isNullOrBlank() }
        val auditObj = if (needsTargetLookup) {
            auditClientFor(device).captureAuditJson(pkg, minTouchTargetDp)?.let { raw ->
                SafeJson.parseObjectOrNull(raw)
            }
        } else {
            null
        }
        val resolvedHighlights = CaptureAnnotationResolver.resolveHighlights(spec.highlights, auditObj)
        return spec.copy(highlights = resolvedHighlights)
    }

    internal fun cmdPush(
        device: String?,
        explicitPackage: String?,
        filePath: String?
    ): Int {
        CliDevServerBridge.tryResolveForSimctlOrDevServer(driverModeOverride, device, explicitPackage)?.let {
            return CliDevServerBridge.pushManifest(device, explicitPackage, filePath)
        }
        if (driverModeOverride == "devserver" || driverModeOverride == "simctl") {
            if (driverModeOverride == "simctl") {
                printError("[-] Error: iOS Simulator 'push' requires an active DevServer (init enableDevServer=true) and '-p <bundle_id>'.")
            }
            return 1
        }
        if (filePath.isNullOrBlank()) {
            printError("[-] Error: Missing manifest file path. Usage: flow_debugger push <manifest-path>")
            return 1
        }

        val content = CompareFiles.read(filePath)
        if (content == null) {
            printError("[-] Error: Unable to read file at '$filePath'.")
            return 1
        }

        val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1

        val packageSpecificPath = "/data/local/tmp/flows_${pkg}.json"
        val (pushCode, pushOut) = runAdb(listOf("push", filePath, packageSpecificPath), device)
        if (pushCode != 0) {
            printError("[-] Error: Failed to push manifest '$filePath' to device: $pushOut")
            return 1
        }
        val (fallbackPushCode, fallbackPushOut) = runAdb(listOf("push", filePath, DEFAULT_DEVICE_HOT_RELOAD_PATH), device)
        if (fallbackPushCode != 0) {
            printError("[!] Warning: Secondary push to '$DEFAULT_DEVICE_HOT_RELOAD_PATH' failed: $fallbackPushOut")
        }

        val code = cmdBroadcast(
            actionName = "HOT_RELOAD",
            device = device,
            explicitPackage = pkg,
            extraArgs = listOf("--es", "file", packageSpecificPath)
        )
        if (code == 0) CliRuntime.writeStdoutLine("[+] Successfully pushed manifest '$filePath' to $pkg.")
        return code
    }

    internal fun fetchStatusObject(pkg: String, device: String?): JsonObject? {
        val json = auditClientFor(device).fetchStatusJson(pkg) ?: return null
        return SafeJson.parseObjectOrNull(json)
    }

    internal fun cmdStatus(
        device: String?,
        explicitPackage: String?,
        asJson: Boolean
    ): Int {
        if (driverModeOverride == "devserver") {
            return CliDevServerBridge.printStatus(device, explicitPackage, asJson)
        }
        if (driverModeOverride == "simctl") {
            DevServerClient.resolveEndpoint(device, explicitPackage)?.let {
                return CliDevServerBridge.printStatus(device, explicitPackage, asJson)
            }
            printError("[-] Error: iOS Simulator 'status' requires an active DevServer (init enableDevServer=true) and '-p <bundle_id>'.")
            return 1
        }
        if (driverModeOverride == AdbAuditClient.DRIVER_AUTO) {
            CliDevServerBridge.tryResolveForSimctlOrDevServer(driverModeOverride, device, explicitPackage)?.let {
                return CliDevServerBridge.printStatus(device, explicitPackage, asJson)
            }
        }
        val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1
        val statusJson = auditClientFor(device).fetchStatusJson(pkg)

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

    internal fun printFallbackStatus(pkg: String, asJson: Boolean) {
        if (asJson) {
            CliRuntime.writeStdoutLine("""{"package": "$pkg", "status": "running"}""")
        } else {
            CliRuntime.writeStdoutLine("Package $pkg is active on device, but did not report flow debugger state.")
        }
    }

    internal fun printHumanStatusReport(pkg: String, statusJson: String) {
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

    internal fun formatParsedStatusLines(root: JsonObject): List<String> =
        StatusFormatter.formatParsedStatusLines(root)

    internal fun printParsedStatusFields(root: JsonObject) {
        formatParsedStatusLines(root).forEach { CliRuntime.writeStdoutLine(it) }
    }

    internal fun printUsage() {
        CliRuntime.writeStdoutLine("""
            Usage: flow_debugger [options] <command> [command-options]
    
            Inspection Commands:
              audit                  Run layout & touch target audit on current screen
              screen                 Fetch compact semantic screen tree with actionable selectors
              act <step-json>        Dispatch step, await frame settlement, and return screen diff
              overlay                Toggle or set visual inspection overlays (on/off)
              capture                Enable overlays, capture annotated screenshot, and revert
              status                 Query flow debugger status and active journey state
              compare                Side-by-side visual comparison pipeline (record, render, compose)
              crawl                  Autonomous UI semantics crawler and 3-way combinatorial explorer
              faults                 Configure or reset DevServer network/clock fault injection rules
              events                 Query or clear in-process causal telemetry events
              env                    Query or mutate runtime environment overrides (font/dark/rtl)
              parity                 Compare two DevServer endpoints (static or lockstep journey)
              visual-diff            Compute SSIM visual similarity between two PNG screenshots
              scroll-to              Iteratively scroll until target semantic node is visible
              export-test            Export recorded session/manifest to Compose UI test or FlowManifest
              mcp                    Run native MCP (Model Context Protocol) JSON-RPC stdio server
    
            Journey Playback Commands:
              play                   Start automated journey playback
              pause                  Pause automated journey playback
              stop                   Stop playback and reset flow to Step 0
              next                   Advance to next journey step
              prev                   Step back to previous journey step
              toggle                 Toggle slide-out debugger drawer
              preset <id> [--play]   Load journey preset by ID (optionally start playback)
              delay <seconds>        Set playback interval in seconds
              push <manifest-path>   Push flow manifest JSON via ADB or DevServer transfer
              state-toggle <k> <v>   Set scenario boolean toggle or extra state
              scenario <scenario_id> Set active flow scenario
              dispatch-step <json>   Dispatch single step action to runtime
              clear-toggles          Clear active scenario and all state toggles
    
            Global Options:
              -s, --device <serial>   Specific adb device serial or iOS Simulator UDID
              -p, --package <pkg>     Target package name / iOS bundle ID (auto-detected if omitted)
              --driver <mode>         Transport/driver: 'auto', 'sdk', 'uiautomator', 'simctl', 'devserver'
              --allow-logcat-fallback Enable cursor-bounded logcat fallback (default)
              --no-logcat-fallback    Disable logcat fallback for strict isolated polling
              -v, --version           Print CLI version and exit
    
            Compare Options:
              compare <stage> --config <spec.json> [--skip-record] [--serial <serial>] [--assert-touch]
              Stages: record, render, compose, all
    
            Audit Options:
              --json                  Print raw JSON output (shortcut for --format json)
              --format <fmt>          Output format: 'text' (default), 'json', 'sarif', 'junit', 'markdown'
              --baseline <path>       Baseline audit JSON for regression-only CI assertions
              -o, --output <path>     Save formatted audit report to file
              --assert-touch          Exit with code 1 if touch target violations (or regressions) exist
              --assert-defects        Exit with code 1 if layout defects (or regressions) exist
              --min-touch-target <dp> Minimum touch target threshold in dp (default: 48)
              -P, --platform <name>   Platform preset: 'android' (48dp), 'ios' (44dp), 'desktop'/'web' (24dp)
    
            Overlay Options:
              state                   'on' or 'off'
              -t, --type <type>       'bounds', 'touch', or 'all' (default: all)
              --min-touch-target <dp> Minimum touch target threshold in dp for touch overlay
              -P, --platform <name>   Platform preset for touch overlay (android, ios, desktop)
    
            Capture Options:
              -o, --output <path>     Output PNG path (default: screen_layout_audit.png)
              --keep-overlays         Keep overlays visible after capture
              --no-bounds             Disable layout bounds overlay during capture
              --no-touch              Disable touch target overlay during capture
              --no-overlays, --clean  Disable both automatic overlays during capture
              --min-touch-target <dp> Minimum touch target threshold in dp (default: 48)
              -P, --platform <name>   Platform preset: 'android' (48dp), 'ios' (44dp), 'desktop'/'web' (24dp)
              -b, --banner <spec>     Render header/footer banner ("Title|Subtitle" or "Tag|Title|Subtitle|Badge")
              --highlight <spec>      Add highlight box ("x1,y1,x2,y2:Label:#Color:top|bottom" or "view_id:Label:#Color")
              --callout <spec>        Add callout card ("Title|Badge|#Color|Description")
              -a, --annotations <f>   Load banner, highlights, and callouts from JSON file
    
            Crawl Options:
              --max-depth <n>         Maximum navigation depth (default: 10)
              --max-states <n>        Maximum unique states to discover (default: 30)
              --t-way <2|3>           Combinatorial interaction testing strength (default: 3)
              --matrix <path>         JSON file specifying combinatorial parameter matrix
              --fault-matrix <spec>   Run post-crawl fault profiles (e.g. offline,500,slow)
              --config-matrix <spec>  Run post-crawl env matrix cells (e.g. dark,rtl,font=1.5)
              --assert-touch          Exit with code 1 if <48dp violations found (or new violations with --baseline)
              --assert-regressions    Exit with code 1 if baseline diff finds unreachable screens, dead ends, or new violations
              --baseline <path>       Compare crawl graph against a previous CrawlResult JSON (or {"crawl":...} envelope)
              --format <fmt>          Output format: text (default), json, sarif, junit, markdown
              --json                  Alias for --format json
              --transition-retries <n> Retry transient transition flakes up to N times (default: 1, 0 disables)
              --min-touch-target <dp> Minimum touch target threshold in dp (default: 48)
              -P, --platform <name>   Platform preset for touch threshold (android, ios, desktop)
              -o, --output <path>     Save crawl output (JSON/envelope in text mode; formatted report otherwise)
              --summary-out <path>    Also write a Markdown PR/CI summary report to <path>
              --sarif-out <path>      Also write a SARIF 2.1.0 report to <path>
              --bundle-dir <path>     Directory for crash/ANR/touch reproducer bundles (default: .artifacts/flow-debugger/reproducers)
        """.trimIndent())
    }

    internal fun resolveMinTouchTarget(commandArgs: List<String>): Pair<Int?, String?> {
        val minTouchTargetRes = extractOptionFlagValue(commandArgs, "--target-dp", "--min-touch-target", "Missing minimum touch target dp value")
        if (minTouchTargetRes.second != null) return null to minTouchTargetRes.second
    
        val platformRes = extractOptionFlagValue(commandArgs, "-P", "--platform", "Missing platform name")
        if (platformRes.second != null) return null to platformRes.second
    
        if (minTouchTargetRes.first != null) {
            val parsed = minTouchTargetRes.first?.toIntOrNull()
            if (parsed == null || parsed <= 0) {
                return null to "Invalid minimum touch target dp '${minTouchTargetRes.first}'. Must be a positive integer."
            }
            return parsed to null
        }
    
        if (platformRes.first != null) {
            val p = platformRes.first!!.trim().lowercase()
            val target = when (p) {
                "ios" -> 44
                "desktop", "macos", "web" -> 24
                "android" -> 48
                else -> return null to "Unknown platform '$p'. Valid platforms are: android (48dp), ios (44dp), desktop/web (24dp)."
            }
            return target to null
        }
    
        return 48 to null
    }
    
    internal fun dispatchAuditCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val outputRes = extractOptionFlagValue(commandArgs, "-o", "--output", "Missing output file path")
        if (outputRes.second != null) {
            printError("[-] Error: ${outputRes.second}")
            return 1
        }
        val baselineRes = extractOptionFlagValue(commandArgs, "--baseline", "--baseline", "Missing baseline file path")
        if (baselineRes.second != null) {
            printError("[-] Error: ${baselineRes.second}")
            return 1
        }
        val formatRes = extractOptionFlagValue(commandArgs, "--format", "--format", "Missing report format")
        if (formatRes.second != null) {
            printError("[-] Error: ${formatRes.second}")
            return 1
        }
        val rawFormat = (formatRes.first ?: if (commandArgs.contains("--json")) "json" else "text").lowercase()
        if (rawFormat !in AuditReportFormatter.VALID_FORMATS) {
            printError("[-] Error: Invalid format '$rawFormat' (expected: text, json, sarif, junit, markdown).")
            return 1
        }

        val (minTouchTarget, touchErr) = resolveMinTouchTarget(commandArgs)
        if (touchErr != null) {
            printError("[-] Error: $touchErr")
            return 1
        }

        return cmdAudit(
            device = device,
            explicitPackage = targetPackage,
            config = AuditCommandConfig(
                asJson = commandArgs.contains("--json") || rawFormat == "json",
                outputPath = outputRes.first,
                assertTouch = commandArgs.contains("--assert-touch"),
                minTouchTargetDp = minTouchTarget ?: 48,
                assertDefects = commandArgs.contains("--assert-defects"),
                baselinePath = baselineRes.first,
                format = rawFormat
            )
        )
    }
    
    internal fun dispatchOverlayCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val typeRes = extractOptionFlagValue(commandArgs, "-t", "--type", "Missing overlay type. Expected 'bounds', 'touch', or 'all'")
        if (typeRes.second != null) {
            printError("[-] Error: ${typeRes.second}")
            return 1
        }
        val type = (typeRes.first ?: "all").lowercase()
        val state = extractFirstPositionalArg(commandArgs, setOf("-t", "--type", "--min-touch-target", "--target-dp", "-P", "--platform"))?.lowercase() ?: "on"
    
        if (state !in listOf("on", "off")) {
            printError("[-] Error: Invalid overlay state '$state'. Expected 'on' or 'off'.")
            return 1
        }
        if (type !in listOf("bounds", "touch", "all")) {
            printError("[-] Error: Invalid overlay type '$type'. Expected 'bounds', 'touch', or 'all'.")
            return 1
        }
    
        val (minTouchTarget, touchErr) = resolveMinTouchTarget(commandArgs)
        if (touchErr != null) {
            printError("[-] Error: $touchErr")
            return 1
        }
    
        return cmdOverlay(
            device = device,
            explicitPackage = targetPackage,
            config = OverlayCommandConfig(state, type, minTouchTarget ?: 48)
        )
    }
    
    internal fun dispatchCaptureCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val (options, error) = CaptureCommandOptions.fromCliArgs(commandArgs)
        if (error != null || options == null) {
            printError("[-] Error: ${error ?: "Invalid capture options."}")
            return 1
        }
        return cmdCapture(device, targetPackage, options)
    }
    
    internal fun extractOptionFlagValue(
        args: List<String>,
        shortFlag: String,
        longFlag: String,
        errorPrefix: String
    ): Pair<String?, String?> {
        var idx = 0
        var result: String? = null
        while (idx < args.size) {
            val arg = args[idx]
            if (arg == shortFlag || arg == longFlag) {
                val valStr = CliPlatformUtils.readNextFlagValue(args, idx)
                    ?: return Pair(null, "$errorPrefix after '$arg'.")
                result = valStr
                idx += 2
            } else {
                idx++
            }
        }
        return Pair(result, null)
    }
    
    internal fun extractFirstPositionalArg(args: List<String>, flagsWithValue: Set<String>): String? {
        var idx = 0
        while (idx < args.size) {
            val arg = args[idx]
            if (arg in flagsWithValue) {
                idx += 2
            } else if (!arg.startsWith("-")) {
                return arg
            } else {
                idx++
            }
        }
        return null
    }
    
    internal fun dispatchDelayCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val sec = commandArgs.firstOrNull { !it.startsWith("-") }?.toIntOrNull()?.takeIf { it > 0 } ?: run {
            printError("[-] Error: Invalid or missing delay value. Usage: flow_debugger delay <positive-seconds>")
            return 1
        }
        if (driverModeOverride == "devserver") return dispatchDevServerDelay(device, targetPackage, sec)
        if (driverModeOverride == "simctl") return dispatchSimctlDelay(device, sec)
        val code = cmdBroadcast("SET_DELAY", device, targetPackage, listOf("--ei", "delay", sec.toString()))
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
    
    internal fun dispatchPresetCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val presetId = commandArgs.firstOrNull { !it.startsWith("-") }
        if (presetId.isNullOrBlank()) {
            printError("[-] Error: Missing preset ID. Usage: flow_debugger preset <preset_id> [--play]")
            return 1
        }
        val autoPlay = commandArgs.contains("--play")
        if (driverModeOverride == "devserver") return dispatchDevServerPreset(device, targetPackage, presetId, autoPlay)
        if (driverModeOverride == "simctl") return dispatchSimctlPreset(device, presetId, autoPlay)
        val actionVal = if (autoPlay) "play" else "load"
        val extraArgs = listOf("--es", "preset", presetId, "--es", "action", actionVal)
        val code = cmdBroadcast("ACTION", device, targetPackage, extraArgs)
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
    
    private val SIMPLE_PLAYBACK_ACTIONS = mapOf(
        "play" to ("PLAY" to "Playback started"),
        "pause" to ("PAUSE" to "Playback paused"),
        "stop" to ("STOP" to "Playback stopped and reset to step 0"),
        "next" to ("STEP_NEXT" to "Advanced to next step"),
        "prev" to ("STEP_PREV" to "Returned to previous step"),
        "toggle" to ("TOGGLE" to "Flow debugger drawer toggled")
    )

    internal fun dispatchSimplePlaybackCommand(command: String, device: String?, targetPackage: String?): Int? {
        val (action, verb) = SIMPLE_PLAYBACK_ACTIONS[command] ?: return null
        val label = targetPackage ?: "active app"
        val message = "[+] $verb for $label."
        return when (driverModeOverride) {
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
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driverModeOverride, device, targetPackage)
            ?: return dispatchSimpleAdbPlayback(action, device, targetPackage, message)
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
        val code = cmdBroadcast(action, device, targetPackage)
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
    
    internal fun buildStateToggleBroadcastArgs(commandArgs: List<String>): List<String>? =
        BroadcastArgBuilders.buildStateToggleArgs(commandArgs)

    internal fun buildScenarioBroadcastArgs(commandArgs: List<String>): List<String>? =
        BroadcastArgBuilders.buildScenarioArgs(commandArgs)

    internal fun buildDispatchStepBroadcastArgs(commandArgs: List<String>): List<String>? =
        BroadcastArgBuilders.buildDispatchStepArgs(commandArgs)
    
    private val COMMAND_ROUTES = mapOf(
        "play" to "playback",
        "pause" to "playback",
        "stop" to "playback",
        "next" to "playback",
        "prev" to "playback",
        "toggle" to "playback",
        "audit" to "audit",
        "screen" to "screen",
        "act" to "act",
        "overlay" to "overlay",
        "capture" to "capture",
        "delay" to "delay",
        "preset" to "preset",
        "push" to "push",
        "status" to "status",
        "compare" to "compare",
        "crawl" to "crawl",
        "explore" to "crawl",
        "mcp" to "mcp",
        "state-toggle" to "state_toggle",
        "state_toggle" to "state_toggle",
        "state_toggles" to "state_toggle",
        "scenario" to "scenario",
        "dispatch-step" to "dispatch_step",
        "dispatch_step" to "dispatch_step",
        "clear-toggles" to "clear_toggles",
        "clear_toggles" to "clear_toggles",
        "faults" to "faults",
        "events" to "events",
        "env" to "env",
        "parity" to "parity",
        "visual-diff" to "visual_diff",
        "visual_diff" to "visual_diff",
        "scroll-to" to "scroll_to",
        "scroll_to" to "scroll_to",
        "export-test" to "export_test",
        "export_test" to "export_test"
    )

    internal fun resolveCommandRoute(command: String): String? =
        COMMAND_ROUTES[command.lowercase()]
    
    internal fun dispatchStateToggleCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        CliDevServerBridge.tryResolveForSimctlOrDevServer(driverModeOverride, device, targetPackage)?.let { endpoint ->
            return CliDevServerBridge.dispatchStateToggle(endpoint, commandArgs)
        }
        if (driverModeOverride == "devserver") return 1
        val extraArgs = buildStateToggleBroadcastArgs(commandArgs)
        if (extraArgs == null) {
            printError("[-] Error: Missing key/value for state toggle. Usage: flow_debugger state-toggle <key> <value> [--reset]")
            return 1
        }
        val code = cmdBroadcast(
            actionName = "STATE_TOGGLE",
            device = device,
            explicitPackage = targetPackage,
            extraArgs = extraArgs
        )
        if (code == 0) CliRuntime.writeStdoutLine("[+] State toggle applied to ${targetPackage ?: "active app"}.")
        return code
    }
    
    internal fun dispatchScenarioCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        CliDevServerBridge.tryResolveForSimctlOrDevServer(driverModeOverride, device, targetPackage)?.let { endpoint ->
            return CliDevServerBridge.dispatchScenario(endpoint, commandArgs)
        }
        if (driverModeOverride == "devserver") return 1
        val extraArgs = buildScenarioBroadcastArgs(commandArgs)
        if (extraArgs == null) {
            printError("[-] Error: Missing scenario ID. Usage: flow_debugger scenario <scenario_id> [--reset]")
            return 1
        }
        val code = cmdBroadcast(
            actionName = "SCENARIO",
            device = device,
            explicitPackage = targetPackage,
            extraArgs = extraArgs
        )
        if (code == 0) CliRuntime.writeStdoutLine("[+] Active scenario updated for ${targetPackage ?: "active app"}.")
        return code
    }
    
    internal fun dispatchStepCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        CliDevServerBridge.tryResolveForSimctlOrDevServer(driverModeOverride, device, targetPackage)?.let { endpoint ->
            return CliDevServerBridge.dispatchStep(endpoint, commandArgs)
        }
        if (driverModeOverride == "devserver") return 1
        val extraArgs = buildDispatchStepBroadcastArgs(commandArgs)
        if (extraArgs == null) {
            printError("[-] Error: Missing step payload. Usage: flow_debugger dispatch-step '<step_json>' OR --step '<json>'")
            return 1
        }
        val code = cmdBroadcast(
            actionName = "DISPATCH_STEP",
            device = device,
            explicitPackage = targetPackage,
            extraArgs = extraArgs
        )
        if (code == 0) CliRuntime.writeStdoutLine("[+] Step dispatched to ${targetPackage ?: "active app"}.")
        return code
    }
    
    internal fun dispatchClearTogglesCommand(device: String?, targetPackage: String?): Int {
        if (driverModeOverride == "devserver") {
            val endpoint = CliDevServerBridge.requireEndpoint(device, targetPackage) ?: return 1
            val code = CliDevServerBridge.checkReply("clear-toggles", DevServerClient.dispatchSimplePlayback(endpoint, "clear_toggles"))
            if (code == 0) CliRuntime.writeStdoutLine("[+] State toggles and scenario cleared via DevServer.")
            return code
        }
        if (driverModeOverride == "simctl") {
            val code = IosSimctlClient.dispatchSimpleCommand(device, "clear-toggles")
            if (code == 0) CliRuntime.writeStdoutLine("[+] State toggles and scenario cleared on iOS simulator.")
            return code
        }
        val code = cmdBroadcast(
            actionName = "CLEAR_TOGGLES",
            device = device,
            explicitPackage = targetPackage
        )
        if (code == 0) CliRuntime.writeStdoutLine("[+] State toggles and scenario cleared for ${targetPackage ?: "active app"}.")
        return code
    }
    
    private val ALL_GLOBAL_FLAGS = setOf("-s", "--device", "-p", "--package")

    internal fun findStrayGlobalFlag(route: String, commandArgs: List<String>): String? {
        val allowPostCommandShortS = route == "scenario" || route == "compare"
        val skipTriples = route == "state_toggle" || route == "dispatch_step"
        var i = 0
        while (i < commandArgs.size) {
            val arg = commandArgs[i]
            if (skipTriples && isAdbExtraTripleStart(commandArgs, i)) {
                i += 3
            } else if (isDisallowedGlobalFlag(allowPostCommandShortS, arg)) {
                return arg
            } else {
                i++
            }
        }
        return null
    }

    private fun isDisallowedGlobalFlag(allowPostCommandShortS: Boolean, arg: String): Boolean {
        val isGlobalFlag = arg in ALL_GLOBAL_FLAGS ||
            arg.startsWith("--device=") ||
            arg.startsWith("--package=")
        if (!isGlobalFlag) return false
        return !(allowPostCommandShortS && arg == "-s")
    }

    private fun isAdbExtraTripleStart(commandArgs: List<String>, idx: Int): Boolean {
        val arg = commandArgs[idx]
        if (arg != "--es" && arg != "--ez" && arg != "--ei") return false
        if (idx + 2 >= commandArgs.size) return false
        val valueArg = commandArgs[idx + 2]
        if (valueArg == "--device" || valueArg == "--package" ||
            valueArg.startsWith("--device=") || valueArg.startsWith("--package=")
        ) {
            return false
        }
        if ((valueArg == "-s" || valueArg == "-p") &&
            idx + 3 < commandArgs.size &&
            !commandArgs[idx + 3].startsWith("-")
        ) {
            return false
        }
        return true
    }

    internal fun dispatchCommand(
        command: String,
        device: String?,
        targetPackage: String?,
        commandArgs: List<String>
    ): Int {
        val normalized = command.lowercase()
        val route = resolveCommandRoute(normalized)
        if (route == null) {
            printError("[-] Error: Unknown command '$command'.")
            printUsage()
            return 1
        }
        val (filteredArgs, transportErr) = extractAndApplyTransportFlags(route, commandArgs)
        if (transportErr != null) {
            printError("[-] Error: $transportErr")
            return 1
        }
        val prevDriver = driverModeOverride
        val prevLogcat = allowLogcatFallbackOverride
        driverModeOverride = filteredArgs.driver ?: prevDriver
        allowLogcatFallbackOverride = filteredArgs.allowLogcat ?: prevLogcat
        return try {
            val stray = findStrayGlobalFlag(route, filteredArgs.remaining)
            if (stray != null) {
                printError("[-] Error: Global option '$stray' must be placed before '$command' (e.g., flow_debugger $stray <value> $command ...).")
                return 1
            }
            dispatchSimplePlaybackCommand(normalized, device, targetPackage)?.let { return it }
            dispatchRoutedCommand(route, device, targetPackage, filteredArgs.remaining)
        } finally {
            driverModeOverride = prevDriver
            allowLogcatFallbackOverride = prevLogcat
        }
    }

    private data class FilteredTransportArgs(
        val remaining: List<String>,
        val driver: String? = null,
        val allowLogcat: Boolean? = null
    )

    private class TransportParseState(size: Int) {
        val out = ArrayList<String>(size)
        var driver: String? = null
        var allowLogcat: Boolean? = null
    }

    private fun extractAndApplyTransportFlags(route: String, commandArgs: List<String>): Pair<FilteredTransportArgs, String?> {
        val state = TransportParseState(commandArgs.size)
        val skipTriples = route == "state_toggle" || route == "dispatch_step"
        var i = 0
        while (i < commandArgs.size) {
            val (step, err) = consumeTransportToken(commandArgs, i, skipTriples, state)
            if (err != null) return FilteredTransportArgs(emptyList()) to err
            i += step
        }
        return FilteredTransportArgs(state.out, state.driver, state.allowLogcat) to null
    }

    private fun consumeTransportToken(
        commandArgs: List<String>,
        index: Int,
        skipTriples: Boolean,
        state: TransportParseState
    ): Pair<Int, String?> {
        if (skipTriples && isAdbExtraTripleStart(commandArgs, index)) {
            state.out.add(commandArgs[index])
            state.out.add(commandArgs[index + 1])
            state.out.add(commandArgs[index + 2])
            return 3 to null
        }
        val parsedDriver = parseDriverArgAt(commandArgs, index)
        if (parsedDriver != null) {
            val (stepAdvance, value, err) = parsedDriver
            if (err != null) return stepAdvance to err
            if (state.driver != null) return stepAdvance to "Duplicate '--driver' flag."
            state.driver = value
            return stepAdvance to null
        }
        when (val arg = commandArgs[index]) {
            "--allow-logcat-fallback" -> state.allowLogcat = true
            "--no-logcat-fallback" -> state.allowLogcat = false
            else -> state.out.add(arg)
        }
        return 1 to null
    }

    private fun parseDriverArgAt(commandArgs: List<String>, idx: Int): Triple<Int, String?, String?>? {
        val arg = commandArgs[idx]
        if (arg == "--driver") {
            val v = CliPlatformUtils.readNextFlagValue(commandArgs, idx)?.trim()?.lowercase()
                ?: return Triple(2, null, "Missing value after '--driver'.")
            return if (v in VALID_DRIVER_MODES) Triple(2, v, null)
            else Triple(2, null, "Invalid driver '$v' (expected: auto, sdk, uiautomator, simctl, devserver).")
        }
        if (arg.startsWith("--driver=")) {
            val v = arg.substringAfter('=').trim().lowercase()
            return if (v in VALID_DRIVER_MODES) Triple(1, v, null)
            else Triple(1, null, "Invalid driver '$v' (expected: auto, sdk, uiautomator, simctl, devserver).")
        }
        return null
    }

    private val VALID_DRIVER_MODES = setOf("auto", "sdk", "uiautomator", "simctl", "devserver")

    private fun dispatchRoutedCommand(
        route: String,
        device: String?,
        targetPackage: String?,
        commandArgs: List<String>
    ): Int {
        val handler: ((String?, String?, List<String>) -> Int) = ROUTED_HANDLERS[route] ?: return 1
        return handler(device, targetPackage, commandArgs)
    }

    internal val routedCommandNames: Set<String>
        get() = ROUTED_HANDLERS.keys

    private val ROUTED_HANDLERS: Map<String, (String?, String?, List<String>) -> Int> = mapOf(
        "audit" to { d, p, args -> dispatchAuditCommand(d, p, args) },
        "screen" to { d, p, args -> dispatchScreenCommand(d, p, args) },
        "act" to { d, p, args -> dispatchActCommand(d, p, args) },
        "overlay" to { d, p, args -> dispatchOverlayCommand(d, p, args) },
        "capture" to { d, p, args -> dispatchCaptureCommand(d, p, args) },
        "delay" to { d, p, args -> dispatchDelayCommand(d, p, args) },
        "preset" to { d, p, args -> dispatchPresetCommand(d, p, args) },
        "push" to { d, p, args -> cmdPush(d, p, args.firstOrNull { !it.startsWith("-") }) },
        "status" to { d, p, args -> cmdStatus(d, p, args.contains("--json")) },
        "compare" to { d, _, args -> CompareCommand.run(args, d, ::resolveTargetDevice) },
        "crawl" to { d, p, args -> dispatchCrawlCommand(d, p, args) },
        "mcp" to { _, _, _ -> FlowDebuggerMcpServer.serve() },
        "state_toggle" to { d, p, args -> dispatchStateToggleCommand(d, p, args) },
        "scenario" to { d, p, args -> dispatchScenarioCommand(d, p, args) },
        "dispatch_step" to { d, p, args -> dispatchStepCommand(d, p, args) },
        "clear_toggles" to { d, p, _ -> dispatchClearTogglesCommand(d, p) },
        "faults" to { d, p, args -> AutonomousCliCommands.dispatchFaults(d, p, args) },
        "events" to { d, p, args -> AutonomousCliCommands.dispatchEvents(d, p, args) },
        "env" to { d, p, args -> AutonomousCliCommands.dispatchEnv(d, p, args) },
        "parity" to { _, _, args -> AutonomousCliCommands.dispatchParity(args) },
        "visual_diff" to { _, _, args -> AutonomousCliCommands.dispatchVisualDiff(args) },
        "scroll_to" to { d, p, args -> AutonomousCliCommands.dispatchScrollTo(d, p, args) },
        "export_test" to { _, _, args -> AutonomousCliCommands.dispatchExportTest(args) }
    )

    internal fun dispatchScreenCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val (minTouchTarget, touchErr) = resolveMinTouchTarget(commandArgs)
        if (touchErr != null) {
            printError("[-] Error: $touchErr")
            return 1
        }
        val threshold = minTouchTarget ?: 48
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driverModeOverride, device, targetPackage)
        if (endpoint != null) {
            return CliDevServerBridge.printScreen(endpoint, threshold)
        }
        if (driverModeOverride == "devserver") return 1
        return cmdAudit(
            device = device,
            explicitPackage = targetPackage,
            config = AuditCommandConfig(asJson = true, outputPath = null, assertTouch = false, minTouchTargetDp = threshold, format = "json")
        )
    }

    internal fun dispatchActCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val timeoutRes = extractOptionFlagValue(commandArgs, "-t", "--timeout-ms", "Missing timeout ms")
        if (timeoutRes.second != null) {
            printError("[-] Error: ${timeoutRes.second}")
            return 1
        }
        val quietRes = extractOptionFlagValue(commandArgs, "-q", "--min-quiet-frames", "Missing quiet frames count")
        if (quietRes.second != null) {
            printError("[-] Error: ${quietRes.second}")
            return 1
        }
        val (minTouchTarget, touchErr) = resolveMinTouchTarget(commandArgs)
        if (touchErr != null) {
            printError("[-] Error: $touchErr")
            return 1
        }
        val rawStep = extractFirstPositionalArg(
            commandArgs,
            setOf("-t", "--timeout-ms", "-q", "--min-quiet-frames", "--min-touch-target", "--target-dp", "-P", "--platform", "-S", "--step")
        ) ?: extractOptionFlagValue(commandArgs, "-S", "--step", "Missing step JSON").first
        if (rawStep.isNullOrBlank()) {
            printError("[-] Error: Missing step JSON payload. Usage: flow_debugger act '<step_json>'")
            return 1
        }
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driverModeOverride, device, targetPackage)
        if (endpoint != null) {
            return CliDevServerBridge.actAndSettle(
                endpoint = endpoint,
                rawStep = rawStep,
                timeoutMs = timeoutRes.first?.toLongOrNull() ?: 1_500L,
                minQuietFrames = quietRes.first?.toIntOrNull() ?: 2,
                minTouchTargetDp = minTouchTarget
            )
        }
        if (driverModeOverride == "devserver") return 1
        return dispatchStepCommand(device, targetPackage, listOf(rawStep))
    }

    private fun dispatchCrawlCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val (config, parseError) = CrawlCommand.parseCrawlArgs(commandArgs)
        if (parseError != null || config == null) {
            printError("[-] Error: ${parseError ?: "Invalid crawl options."}")
            return 1
        }
        if (!validateCrawlBaseline(config.baselinePath)) return 1
        val effectiveDevice = resolveTargetDevice(device)
        val resolvedPkg = resolveCrawlPackage(targetPackage, effectiveDevice)
        val devServerRunner = CliDevServerBridge.createCrawlRunnerIfRemoteDriver(driverModeOverride, effectiveDevice, resolvedPkg)
        if (devServerRunner != null) {
            return CrawlCommand.runWithRunner(commandArgs, effectiveDevice, resolvedPkg ?: "devserver.app", devServerRunner)
        }
        if (driverModeOverride == "devserver") return 1
        return CrawlCommand.run(commandArgs, effectiveDevice, resolveValidatedPackage(targetPackage, effectiveDevice))
    }

    private fun validateCrawlBaseline(baselinePath: String?): Boolean {
        if (baselinePath == null) return true
        val (_, baselineErr) = CrawlBaselineDiff.loadBaseline(baselinePath)
        if (baselineErr != null) {
            printError("[-] Error: $baselineErr")
            return false
        }
        return true
    }

    private fun resolveCrawlPackage(targetPackage: String?, effectiveDevice: String?): String? {
        val explicit = targetPackage?.takeIf { it.isNotBlank() }
        if (explicit != null) return explicit
        if (driverModeOverride == "simctl" || effectiveDevice.isNullOrBlank()) return null
        return getActivePackage(effectiveDevice)
    }
}
