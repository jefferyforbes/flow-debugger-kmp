package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationRenderer
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationResolver
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationSpec
import com.jefferyforbes.flowdebugger.cli.capture.CaptureCommandOptions
import com.jefferyforbes.flowdebugger.cli.compare.CompareCommand
import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.record.Adb
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlCommand
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal object FlowDebuggerCli {
    internal const val DEFAULT_DEVICE_HOT_RELOAD_PATH = "/data/local/tmp/flows.json"
    internal val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }
    internal val prettyParser = Json { prettyPrint = true; isLenient = true; ignoreUnknownKeys = true }

    internal var resolvedDeviceSerialCache: String? = null
    internal var hasResolvedDeviceSerial: Boolean = false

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
        AdbAuditClient(Adb(resolveTargetDevice(device)))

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
        val minTouchTargetDp: Int = 48
    )

    internal fun cmdAudit(
        device: String?,
        explicitPackage: String?,
        config: AuditCommandConfig
    ): Int {
        val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1

        val rawJson = auditClientFor(device).captureAuditJson(pkg, config.minTouchTargetDp)
        if (rawJson.isNullOrBlank()) {
            printError("[-] Error: Failed to retrieve layout audit JSON from device.")
            return 1
        }

        val rootElement: JsonElement = try {
            jsonParser.parseToJsonElement(rawJson)
        } catch (e: Exception) {
            printError("[-] Error: Malformed audit JSON received: ${e.message}")
            return 1
        }

        val obj = rootElement.jsonObject
        val formattedJson = prettyParser.encodeToString(JsonElement.serializer(), rootElement)

        if (config.asJson) {
            println(formattedJson)
        } else {
            printHumanAuditReport(obj)
        }

        if (!saveAuditOutputIfRequested(config.outputPath, formattedJson, config.asJson)) {
            return 1
        }

        val violationCount = obj.intField("touch_target_violations_count", 0)
        return if (config.assertTouch && violationCount > 0) 1 else 0
    }

    internal fun JsonObject.strField(key: String, default: String): String {
        return this[key]?.jsonPrimitive?.content ?: default
    }

    internal fun JsonObject.intField(key: String, default: Int): Int {
        return this[key]?.jsonPrimitive?.intOrNull ?: default
    }

    internal fun printHumanAuditReport(obj: JsonObject) {
        val activity = obj.strField("activity", "Unknown Activity")
        val density = obj["density"]?.jsonPrimitive?.doubleOrNull ?: 1.0
        val screenWidth = obj.intField("screen_width_dp", 0)
        val screenHeight = obj.intField("screen_height_dp", 0)
        val totalViews = obj.intField("total_views_inspected", 0)
        val totalInteractive = obj.intField("total_interactive_elements", 0)
        val targetThreshold = obj.intField("target_threshold_dp", 48)
        val violations = obj.intField("touch_target_violations_count", 0)

        println("================================================================================")
        println(" SCREEN LAYOUT AUDIT: $activity")
        println("================================================================================")
        println("Density: ${density}x | Screen: ${screenWidth}x${screenHeight} dp | Target: ${targetThreshold}x${targetThreshold} dp")
        println("Total Views Inspected:       $totalViews")
        println("Interactive Elements Found:  $totalInteractive")
        val statusColor = if (violations == 0) "\u001B[92m" else "\u001B[91m"
        println("Touch Target (<${targetThreshold}dp) Issues: $statusColor$violations\u001B[0m")
        println("--------------------------------------------------------------------------------")

        if (violations > 0) {
            printAuditViolationsList(obj, targetThreshold)
        } else {
            println("All interactive components satisfy the ${targetThreshold}x${targetThreshold}dp minimum touch target boundary!")
            println("--------------------------------------------------------------------------------")
        }
    }

    internal fun printAuditViolationsList(obj: JsonObject, targetThreshold: Int = 48) {
        println("VIOLATING TOUCH TARGETS (<${targetThreshold}dp):")
        val elements = obj["interactive_elements"]?.jsonArray
        elements?.forEach { item ->
            printSingleViolationElement(item.jsonObject)
        }
        println("--------------------------------------------------------------------------------")
    }

    internal fun printSingleViolationElement(elem: JsonObject) {
        val passes = elem["passes_48dp"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
        if (passes) return
        val id = elem.strField("id", "unknown")
        val className = elem.strField("class", "unknown")
        val w = elem.intField("width_dp", 0)
        val h = elem.intField("height_dp", 0)
        val deficit = elem["deficit_dp"]?.jsonObject
        val wDef = deficit?.intField("width_deficit", 0) ?: 0
        val hDef = deficit?.intField("height_deficit", 0) ?: 0
        println(" [FAIL] ID: $id ($className)")
        println("        Dimensions: ${w}x${h} dp  |  Deficit: W=${wDef}dp, H=${hDef}dp")
        val remediation = elem["suggested_remediation"]?.jsonPrimitive?.content
        if (!remediation.isNullOrBlank()) {
            println("        Remediation: $remediation")
        }
    }

    internal fun saveAuditOutputIfRequested(outputPath: String?, formattedJson: String, asJson: Boolean): Boolean {
        if (outputPath.isNullOrBlank()) return true
        return if (CompareFiles.write(outputPath, formattedJson)) {
            if (!asJson) {
                println("[+] Audit JSON saved to: $outputPath")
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
        val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1

        val normalizedState = config.state.lowercase()
        val normalizedType = config.type.lowercase()
        val stateUpper = normalizedState.uppercase()
        var exitStatus = 0

        if (normalizedType in listOf("bounds", "all")) {
            if (cmdBroadcast("LAYOUT_BOUNDS_$stateUpper", device, pkg) != 0) exitStatus = 1
        }

        if (normalizedType in listOf("touch", "all")) {
            val extraArgs = if (config.minTouchTargetDp != 48) {
                listOf("--ei", "min_touch_target", config.minTouchTargetDp.toString())
            } else {
                emptyList()
            }
            if (cmdBroadcast("TOUCH_BOUNDS_$stateUpper", device, pkg, extraArgs) != 0) exitStatus = 1
        }

        if (exitStatus == 0) {
            println("[+] Overlay '$normalizedType' set to '$normalizedState' for $pkg.")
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
        val layoutOn = statusObj.strField("layoutBoundsOverlay", "false").toBooleanStrictOrNull() ?: false
        val touchOn = statusObj.strField("touchBoundsOverlay", "false").toBooleanStrictOrNull() ?: false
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

    internal fun cmdCapture(
        device: String?,
        explicitPackage: String?,
        options: CaptureCommandOptions
    ): Int {
        val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1
        val priorStates = if (!options.keepOverlays) queryOverlayStates(pkg, device) else null

        applyRequestedCaptureOverlays(pkg, device, options)

        val tempDevicePath = "/sdcard/flow_debugger_capture.png"
        val status = try {
            val (capCode, capOut) = runAdb(listOf("shell", "screencap", "-p", tempDevicePath), device)
            val pullResult = if (capCode == 0) {
                runAdb(listOf("pull", tempDevicePath, options.outputPath), device)
            } else {
                Pair(capCode, capOut)
            }
            runAdb(listOf("shell", "rm", "-f", tempDevicePath), device)
            if (pullResult.first == 0) {
                finalizeCapturedScreenshot(pkg, device, options)
            } else {
                printError("[-] Error capturing screenshot (status: ${pullResult.first})")
                1
            }
        } finally {
            if (!options.keepOverlays) {
                restoreOverlayStates(pkg, device, priorStates)
            }
        }
        return status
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
        println("[+] Annotated layout screenshot captured: ${options.outputPath}")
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
                try {
                    jsonParser.parseToJsonElement(raw).jsonObject
                } catch (_: SerializationException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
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
        if (code == 0) println("[+] Successfully pushed manifest '$filePath' to $pkg.")
        return code
    }

    internal fun fetchStatusObject(pkg: String, device: String?): JsonObject? {
        val json = auditClientFor(device).fetchStatusJson(pkg) ?: return null
        return try {
            jsonParser.parseToJsonElement(json).jsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    internal fun cmdStatus(
        device: String?,
        explicitPackage: String?,
        asJson: Boolean
    ): Int {
        val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1
        val statusJson = auditClientFor(device).fetchStatusJson(pkg)

        if (statusJson == null) {
            printFallbackStatus(pkg, asJson)
            return 0
        }

        if (asJson) {
            println(statusJson)
            return 0
        }

        printHumanStatusReport(pkg, statusJson)
        return 0
    }

    internal fun printFallbackStatus(pkg: String, asJson: Boolean) {
        if (asJson) {
            println("""{"package": "$pkg", "status": "running"}""")
        } else {
            println("Package $pkg is active on device, but did not report flow debugger state.")
        }
    }

    internal fun printHumanStatusReport(pkg: String, statusJson: String) {
        val root = try {
            jsonParser.parseToJsonElement(statusJson).jsonObject
        } catch (_: Exception) {
            null
        }

        println("================================================================================")
        println(" FLOW DEBUGGER STATUS: $pkg")
        println("================================================================================")
        if (root != null) {
            printParsedStatusFields(root)
        } else {
            println(statusJson)
        }
        println("================================================================================")
    }

    internal fun formatParsedStatusLines(root: JsonObject): List<String> {
        val lines = mutableListOf<String>()
        val presetObj = root["activePreset"]?.jsonObject
        val presetName = presetObj?.strField("name", "Unknown") ?: "Unknown"
        val presetId = presetObj?.strField("id", "Unknown") ?: "Unknown"
        val currentStepZeroBased = presetObj?.intField("currentStep", 0) ?: 0
        val totalSteps = presetObj?.intField("totalSteps", 0) ?: 0
        val stepLabel = CliPlatformUtils.formatStepProgressLabel(currentStepZeroBased, totalSteps)

        lines.add("Active Screen:          ${root.strField("activeScreen", "unknown")}")
        lines.add("Drawer Open:            ${root.strField("isOpen", "unknown")}")
        lines.add("Playback State:         ${root.strField("playbackState", "unknown")}")
        lines.add("Keep Screen Awake:      ${root.strField("isKeepScreenOn", "false")}")
        lines.add("Active Preset:          $presetName ($presetId)")
        lines.add("Current Step:           $stepLabel")
        lines.add("Delay Interval:         ${root.intField("delaySeconds", 3)}s")
        lines.add("Touch Bounds Overlay:   ${root.strField("touchBoundsOverlay", "false")}")
        lines.add("Layout Bounds Overlay:  ${root.strField("layoutBoundsOverlay", "false")}")

        val violations = root.intField("lastAuditViolations", -1)
        if (violations >= 0) {
            lines.add("Last Audit Violations:  $violations")
        }

        val activeScenario = root["activeScenario"]?.jsonPrimitive?.contentOrNull
        if (!activeScenario.isNullOrBlank()) {
            lines.add("Active Scenario:        $activeScenario")
        }

        val toggles = root["activeStateToggles"]?.jsonObject
        if (toggles != null && toggles.isNotEmpty()) {
            val togglesStr = toggles.entries.joinToString(", ") { "${it.key}=${it.value.jsonPrimitive.content}" }
            lines.add("Active State Toggles:   $togglesStr")
        }

        val extras = root["activeStateExtras"]?.jsonObject
        if (extras != null && extras.isNotEmpty()) {
            val extrasStr = extras.entries.joinToString(", ") { "${it.key}=${it.value.jsonPrimitive.content}" }
            lines.add("Active State Extras:    $extrasStr")
        }

        val lastError = root["lastError"]?.jsonPrimitive?.contentOrNull
        if (!lastError.isNullOrBlank()) {
            lines.add("Last Error:             $lastError")
        }

        return lines
    }

    internal fun printParsedStatusFields(root: JsonObject) {
        formatParsedStatusLines(root).forEach { println(it) }
    }

    internal fun printUsage() {
        println("""
            Usage: flow_debugger [options] <command> [command-options]
    
            Inspection Commands:
              audit                  Run layout & touch target audit on current screen
              overlay                Toggle or set visual inspection overlays (on/off)
              capture                Enable overlays, capture annotated screenshot, and revert
              status                 Query flow debugger status and active journey state
              compare                Side-by-side visual comparison pipeline (record, render, compose)
              crawl                  Autonomous UI semantics crawler and 3-way combinatorial explorer
    
            Journey Playback Commands:
              play                   Start automated journey playback
              pause                  Pause automated journey playback
              stop                   Stop playback and reset flow to Step 0
              next                   Advance to next journey step
              prev                   Step back to previous journey step
              toggle                 Toggle slide-out debugger drawer
              preset <id> [--play]   Load journey preset by ID (optionally start playback)
              delay <seconds>        Set playback interval in seconds
              push <manifest-path>   Push flow manifest JSON to device via ADB file transfer
              state-toggle <k> <v>   Set scenario boolean toggle or extra state
              scenario <scenario_id> Set active flow scenario
              dispatch-step <json>   Dispatch single step action to runtime
              clear-toggles          Clear active scenario and all state toggles
    
            Global Options:
              -s, --device <serial>   Specific adb device serial
              -p, --package <pkg>     Target package name (auto-detected if omitted)
              -v, --version           Print CLI version and exit
    
            Compare Options:
              compare <stage> --config <spec.json> [--skip-record] [--serial <serial>] [--assert-touch]
              Stages: record, render, compose, all
    
            Audit Options:
              --json                  Print raw JSON output
              -o, --output <path>     Save JSON report to file
              --assert-touch          Exit with code 1 if touch target violations exist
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
              --assert-touch          Exit with code 1 if <48dp violations found
              --min-touch-target <dp> Minimum touch target threshold in dp (default: 48)
              -P, --platform <name>   Platform preset for touch threshold (android, ios, desktop)
              -o, --output <path>     Save discovered state graph JSON and Mermaid diagram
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
    
        val (minTouchTarget, touchErr) = resolveMinTouchTarget(commandArgs)
        if (touchErr != null) {
            printError("[-] Error: $touchErr")
            return 1
        }
    
        return cmdAudit(
            device = device,
            explicitPackage = targetPackage,
            config = AuditCommandConfig(
                asJson = commandArgs.contains("--json"),
                outputPath = outputRes.first,
                assertTouch = commandArgs.contains("--assert-touch"),
                minTouchTargetDp = minTouchTarget ?: 48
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
        val rawDelay = commandArgs.firstOrNull { !it.startsWith("-") }
        val sec = rawDelay?.toIntOrNull()
        if (sec == null || sec <= 0) {
            printError("[-] Error: Invalid or missing delay value. Usage: flow_debugger delay <positive-seconds>")
            return 1
        }
        val code = cmdBroadcast(
            actionName = "SET_DELAY",
            device = device,
            explicitPackage = targetPackage,
            extraArgs = listOf("--ei", "delay", sec.toString())
        )
        if (code == 0) println("[+] Playback delay set to ${sec}s for ${targetPackage ?: "active app"}.")
        return code
    }
    
    internal fun dispatchPresetCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val presetId = commandArgs.firstOrNull { !it.startsWith("-") }
        if (presetId.isNullOrBlank()) {
            printError("[-] Error: Missing preset ID. Usage: flow_debugger preset <preset_id> [--play]")
            return 1
        }
        val autoPlay = commandArgs.contains("--play")
        val actionVal = if (autoPlay) "play" else "load"
        val extraArgs = listOf("--es", "preset", presetId, "--es", "action", actionVal)
        val code = cmdBroadcast(
            actionName = "ACTION",
            device = device,
            explicitPackage = targetPackage,
            extraArgs = extraArgs
        )
        if (code == 0) {
            println("[+] Loaded preset '$presetId'${if (autoPlay) " and started playback" else ""} for ${targetPackage ?: "active app"}.")
        }
        return code
    }
    
    internal fun dispatchSimplePlaybackCommand(command: String, device: String?, targetPackage: String?): Int? {
        val label = targetPackage ?: "active app"
        val (action, message) = when (command) {
            "play" -> "PLAY" to "[+] Playback started for $label."
            "pause" -> "PAUSE" to "[+] Playback paused for $label."
            "stop" -> "STOP" to "[+] Playback stopped and reset to step 0 for $label."
            "next" -> "STEP_NEXT" to "[+] Advanced to next step for $label."
            "prev" -> "STEP_PREV" to "[+] Returned to previous step for $label."
            "toggle" -> "TOGGLE" to "[+] Flow debugger drawer toggled for $label."
            else -> return null
        }
        val code = cmdBroadcast(action, device, targetPackage)
        if (code == 0) println(message)
        return code
    }
    
    internal fun buildStateToggleBroadcastArgs(commandArgs: List<String>): List<String>? {
        if (commandArgs.isEmpty()) return null
        if (commandArgs.any { it == "--es" || it == "--ez" || it == "--ei" }) {
            return commandArgs
        }
        var key: String? = null
        var value: String? = null
        val reset = commandArgs.contains("--reset")
    
        var i = 0
        val positional = mutableListOf<String>()
        while (i < commandArgs.size) {
            val arg = commandArgs[i]
            when (arg) {
                "--reset" -> i++
                "--key", "-k" -> {
                    if (i + 1 < commandArgs.size) { key = commandArgs[i + 1]; i += 2 } else i++
                }
                "--value", "-v" -> {
                    if (i + 1 < commandArgs.size) { value = commandArgs[i + 1]; i += 2 } else i++
                }
                else -> {
                    if (!arg.startsWith("-")) {
                        positional.add(arg)
                    }
                    i++
                }
            }
        }
    
        if (key == null && positional.isNotEmpty()) {
            val first = positional[0]
            if (first.contains("=")) {
                key = first.substringBefore("=")
                value = first.substringAfter("=")
            } else {
                key = first
                if (positional.size > 1 && value == null) {
                    value = positional[1]
                }
            }
        }
    
        if (key.isNullOrBlank()) return null
        val extraArgs = mutableListOf<String>()
        if (value != null) {
            val boolVal = value.toBooleanStrictOrNull()
            if (boolVal != null) {
                extraArgs.addAll(listOf("--es", "toggle_key", key, "--ez", "toggle_value", boolVal.toString()))
            } else {
                extraArgs.addAll(listOf("--es", "state_key", key, "--es", "state_value", value))
            }
        } else {
            extraArgs.addAll(listOf("--es", "toggle_key", key, "--ez", "toggle_value", "true"))
        }
        if (reset) {
            extraArgs.addAll(listOf("--ez", "reset_existing", "true"))
        }
        return extraArgs
    }
    
    internal fun buildScenarioBroadcastArgs(commandArgs: List<String>): List<String>? {
        val flagIdx = commandArgs.indexOfFirst { it == "--scenario" || it == "-s" }
        val scenarioId = if (flagIdx >= 0) {
            CliPlatformUtils.readNextFlagValue(commandArgs, flagIdx) ?: return null
        } else {
            commandArgs.firstOrNull { !it.startsWith("-") }
        }
        if (scenarioId.isNullOrBlank()) return null
        val reset = commandArgs.contains("--reset")
        val extraArgs = mutableListOf("--es", "scenario", scenarioId)
        if (reset) {
            extraArgs.addAll(listOf("--ez", "reset_existing", "true"))
        }
        return extraArgs
    }
    
    internal fun buildDispatchStepBroadcastArgs(commandArgs: List<String>): List<String>? {
        if (commandArgs.isEmpty()) return null
        val first = commandArgs.firstOrNull { !it.startsWith("-") }
        if (first != null && first.trimStart().startsWith("{")) {
            return listOf("--es", "step", first)
        }
        val stepIdx = commandArgs.indexOf("--step")
        if (stepIdx >= 0 && stepIdx + 1 < commandArgs.size) {
            return listOf("--es", "step", commandArgs[stepIdx + 1])
        }
        if (commandArgs.any { it == "--es" || it == "--ez" || it == "--ei" }) {
            return commandArgs
        }
        val out = mutableListOf<String>()
        var i = 0
        while (i < commandArgs.size) {
            val arg = commandArgs[i]
            when (arg) {
                "--type", "--step_type" -> {
                    if (i + 1 < commandArgs.size) {
                        out.addAll(listOf("--es", "step_type", commandArgs[i + 1]))
                        i += 2
                    } else i++
                }
                "--target" -> {
                    if (i + 1 < commandArgs.size) {
                        out.addAll(listOf("--es", "target", commandArgs[i + 1]))
                        i += 2
                    } else i++
                }
                "--name" -> {
                    if (i + 1 < commandArgs.size) {
                        out.addAll(listOf("--es", "name", commandArgs[i + 1]))
                        i += 2
                    } else i++
                }
                else -> {
                    out.add(arg)
                    i++
                }
            }
        }
        return if (out.isNotEmpty()) out else null
    }
    
    internal fun resolveCommandRoute(command: String): String? {
        val normalized = command.lowercase()
        return when (normalized) {
            "play", "pause", "stop", "next", "prev", "toggle" -> "playback"
            "audit" -> "audit"
            "overlay" -> "overlay"
            "capture" -> "capture"
            "delay" -> "delay"
            "preset" -> "preset"
            "push" -> "push"
            "status" -> "status"
            "compare" -> "compare"
            "crawl", "explore" -> "crawl"
            "state-toggle", "state_toggle", "state_toggles" -> "state_toggle"
            "scenario" -> "scenario"
            "dispatch-step", "dispatch_step" -> "dispatch_step"
            "clear-toggles", "clear_toggles" -> "clear_toggles"
            else -> null
        }
    }
    
    internal fun dispatchStateToggleCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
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
        if (code == 0) println("[+] State toggle applied to ${targetPackage ?: "active app"}.")
        return code
    }
    
    internal fun dispatchScenarioCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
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
        if (code == 0) println("[+] Active scenario updated for ${targetPackage ?: "active app"}.")
        return code
    }
    
    internal fun dispatchStepCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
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
        if (code == 0) println("[+] Step dispatched to ${targetPackage ?: "active app"}.")
        return code
    }
    
    internal fun dispatchClearTogglesCommand(device: String?, targetPackage: String?): Int {
        val code = cmdBroadcast(
            actionName = "CLEAR_TOGGLES",
            device = device,
            explicitPackage = targetPackage
        )
        if (code == 0) println("[+] State toggles and scenario cleared for ${targetPackage ?: "active app"}.")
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
        if (route != null) {
            val stray = findStrayGlobalFlag(route, commandArgs)
            if (stray != null) {
                printError("[-] Error: Global option '$stray' must be placed before '$command' (e.g., flow_debugger $stray <value> $command ...).")
                return 1
            }
        }
        dispatchSimplePlaybackCommand(normalized, device, targetPackage)?.let { return it }

        return when (route) {
            "audit" -> dispatchAuditCommand(device, targetPackage, commandArgs)
            "overlay" -> dispatchOverlayCommand(device, targetPackage, commandArgs)
            "capture" -> dispatchCaptureCommand(device, targetPackage, commandArgs)
            "delay" -> dispatchDelayCommand(device, targetPackage, commandArgs)
            "preset" -> dispatchPresetCommand(device, targetPackage, commandArgs)
            "push" -> cmdPush(device, targetPackage, commandArgs.firstOrNull { !it.startsWith("-") })
            "status" -> cmdStatus(device, targetPackage, commandArgs.contains("--json"))
            "compare" -> CompareCommand.run(commandArgs, resolveTargetDevice(device))
            "crawl" -> CrawlCommand.run(commandArgs, resolveTargetDevice(device), resolveValidatedPackage(targetPackage, device))
            "state_toggle" -> dispatchStateToggleCommand(device, targetPackage, commandArgs)
            "scenario" -> dispatchScenarioCommand(device, targetPackage, commandArgs)
            "dispatch_step" -> dispatchStepCommand(device, targetPackage, commandArgs)
            "clear_toggles" -> dispatchClearTogglesCommand(device, targetPackage)
            else -> {
                printError("[-] Error: Unknown command '$command'.")
                printUsage()
                1
            }
        }
    }
}
