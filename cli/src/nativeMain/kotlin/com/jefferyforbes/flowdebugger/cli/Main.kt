@file:OptIn(
    ExperimentalForeignApi::class,
    ExperimentalNativeApi::class
)

package com.jefferyforbes.flowdebugger.cli

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationRenderer
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationResolver
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationSpec
import com.jefferyforbes.flowdebugger.cli.capture.CaptureCommandOptions
import com.jefferyforbes.flowdebugger.cli.compare.CompareCommand
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fgets
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.getenv
import platform.posix.pclose
import platform.posix.popen
import platform.posix.stderr
import platform.posix.usleep
import kotlin.experimental.ExperimentalNativeApi
import kotlin.system.exitProcess

private const val ACTION_PREFIX = "com.jefferyforbes.flowdebugger."
private const val DEFAULT_DEVICE_HOT_RELOAD_PATH = "/data/local/tmp/flows.json"
private val COMPONENT_PACKAGE_REGEX = Regex("""([a-zA-Z0-9_\.]+)[\/\.][a-zA-Z0-9_\.]+""")
private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }
private val prettyParser = Json { prettyPrint = true; isLenient = true; ignoreUnknownKeys = true }

private var resolvedDeviceSerialCache: String? = null
private var hasResolvedDeviceSerial: Boolean = false

private fun printError(message: String) {
    fputs("$message\n", stderr)
    fflush(stderr)
}

private fun executeShellCommand(cmd: String): Pair<Int, String> {
    val fp = popen("$cmd 2>&1", "r") ?: return Pair(-1, "")
    val output = StringBuilder()
    memScoped {
        val buffer = allocArray<ByteVar>(4096)
        while (true) {
            val line = fgets(buffer, 4096, fp) ?: break
            output.append(line.toKString())
        }
    }
    val status = pclose(fp)
    val exitCode = CliPlatformUtils.computeExitCode(status)
    return Pair(exitCode, output.toString().trim())
}

private fun resolveTargetDevice(explicitDevice: String?): String? {
    if (!explicitDevice.isNullOrBlank()) return explicitDevice
    if (hasResolvedDeviceSerial) return resolvedDeviceSerialCache

    val envSerial = getenv("ANDROID_SERIAL")?.toKString()
    if (!envSerial.isNullOrBlank()) {
        resolvedDeviceSerialCache = envSerial
        hasResolvedDeviceSerial = true
        return envSerial
    }

    val (code, out) = executeShellCommand("adb devices")
    val detected = if (code == 0 && out.isNotBlank()) {
        CliPlatformUtils.selectPreferredDevice(CliPlatformUtils.parseDeviceSerials(out))
    } else {
        null
    }
    resolvedDeviceSerialCache = detected
    hasResolvedDeviceSerial = true
    return detected
}

private fun runAdb(args: List<String>, device: String? = null): Pair<Int, String> {
    val targetDevice = resolveTargetDevice(device)
    val cmdParts = mutableListOf("adb")
    if (!targetDevice.isNullOrBlank()) {
        cmdParts.add("-s")
        cmdParts.add(targetDevice)
    }
    cmdParts.addAll(args)
    val cmdLine = cmdParts.joinToString(" ") { CliPlatformUtils.escapeShellArg(it) }
    return executeShellCommand(cmdLine)
}

private fun sleepMs(ms: Long) {
    usleep((ms * 1000).toUInt())
}

private fun writeTextFile(path: String, content: String): Boolean {
    val fp = fopen(path, "w") ?: return false
    return try {
        fputs(content, fp) >= 0
    } finally {
        fclose(fp)
    }
}

private fun readTextFile(path: String): String? {
    val fp = fopen(path, "r") ?: return null
    val sb = StringBuilder()
    try {
        memScoped {
            val buffer = allocArray<ByteVar>(4096)
            while (true) {
                val line = fgets(buffer, 4096, fp) ?: break
                sb.append(line.toKString())
            }
        }
    } finally {
        fclose(fp)
    }
    return sb.toString()
}

private fun getActivePackage(device: String? = null): String? {
    val focusedPkg = extractPackageFromWindowDump(device)
    if (focusedPkg != null && CliPlatformUtils.isValidPackageName(focusedPkg)) {
        return focusedPkg
    }
    val resumedPkg = extractPackageFromActivityDump(device)
    if (resumedPkg != null && CliPlatformUtils.isValidPackageName(resumedPkg)) {
        return resumedPkg
    }
    return null
}

private fun extractPackageFromWindowDump(device: String?): String? {
    val (code, out) = runAdb(listOf("shell", "dumpsys", "window"), device)
    if (code != 0 || out.isBlank()) return null
    for (line in out.lines()) {
        if (!line.contains("mCurrentFocus") && !line.contains("mFocusedApp")) continue
        val pkg = COMPONENT_PACKAGE_REGEX.find(line)?.groupValues?.get(1) ?: continue
        if (!pkg.startsWith("com.android.") && !pkg.startsWith("com.google.android.")) {
            return pkg
        }
    }
    return null
}

private fun extractPackageFromActivityDump(device: String?): String? {
    val (code, out) = runAdb(listOf("shell", "dumpsys", "activity", "activities"), device)
    if (code != 0 || out.isBlank()) return null
    for (line in out.lines()) {
        if (!line.contains("ResumedActivity")) continue
        val pkg = COMPONENT_PACKAGE_REGEX.find(line)?.groupValues?.get(1)
        if (pkg != null) return pkg
    }
    return null
}

private fun resolveValidatedPackage(explicitPackage: String?, device: String?): String? {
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

private fun clearStaleAuditArtifacts(pkg: String, device: String?) {
    runAdb(listOf("logcat", "-c"), device)
    runAdb(listOf("shell", "run-as", pkg, "rm", "-f", "files/layout_audit.json"), device)
    runAdb(listOf("shell", "rm", "-f", "/sdcard/Android/data/$pkg/files/layout_audit.json", "/data/local/tmp/layout_audit.json"), device)
}

private fun triggerAudit(pkg: String, device: String? = null, minTouchTargetDp: Int = 48) {
    clearStaleAuditArtifacts(pkg, device)
    val args = mutableListOf("shell", "am", "broadcast", "-a", "${ACTION_PREFIX}AUDIT_LAYOUT", "-p", pkg)
    if (minTouchTargetDp != 48) {
        args.addAll(listOf("--ei", "min_touch_target", minTouchTargetDp.toString()))
    }
    runAdb(args, device)
}

private fun pullAuditJsonOnce(pkg: String, device: String? = null): String? {
    return readValidJsonFromAdb(listOf("shell", "run-as", pkg, "cat", "files/layout_audit.json"), device)
        ?: readValidJsonFromAdb(listOf("shell", "cat", "/sdcard/Android/data/$pkg/files/layout_audit.json"), device)
        ?: readValidJsonFromAdb(listOf("shell", "cat", "/data/local/tmp/layout_audit.json"), device)
        ?: readAuditJsonFromLogcat(device)
}

private fun readValidJsonFromAdb(adbArgs: List<String>, device: String?): String? {
    val (code, out) = runAdb(adbArgs, device)
    return if (code == 0 && isCompleteJsonObject(out)) out else null
}

private fun readAuditJsonFromLogcat(device: String?): String? {
    val (code, out) = runAdb(listOf("logcat", "-d", "-s", "FLOW_DEBUGGER_AUDIT:I"), device)
    if (code != 0 || out.isBlank()) return null
    val extracted = CliPlatformUtils.parseLogcatAuditOutput(out) ?: return null
    return if (isCompleteJsonObject(extracted)) extracted else null
}

private fun isCompleteJsonObject(candidate: String): Boolean {
    val trimmed = candidate.trim()
    if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return false
    return try {
        jsonParser.parseToJsonElement(trimmed)
        true
    } catch (_: Exception) {
        false
    }
}

private fun pollAuditJson(pkg: String, device: String?, maxAttempts: Int = 20, intervalMs: Long = 50): String? {
    repeat(maxAttempts) {
        sleepMs(intervalMs)
        val json = pullAuditJsonOnce(pkg, device)
        if (json != null) return json
    }
    return null
}

private fun cmdAudit(
    device: String?,
    explicitPackage: String?,
    asJson: Boolean,
    outputPath: String?,
    assertTouch: Boolean,
    minTouchTargetDp: Int = 48
): Int {
    val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1

    triggerAudit(pkg, device, minTouchTargetDp)
    val rawJson = pollAuditJson(pkg, device)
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

    if (asJson) {
        println(formattedJson)
    } else {
        printHumanAuditReport(obj)
    }

    if (!saveAuditOutputIfRequested(outputPath, formattedJson, asJson)) {
        return 1
    }

    val violationCount = obj.intField("touch_target_violations_count", 0)
    return if (assertTouch && violationCount > 0) 1 else 0
}

private fun JsonObject.strField(key: String, default: String): String {
    return this[key]?.jsonPrimitive?.content ?: default
}

private fun JsonObject.intField(key: String, default: Int): Int {
    return this[key]?.jsonPrimitive?.intOrNull ?: default
}

private fun printHumanAuditReport(obj: JsonObject) {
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

private fun printAuditViolationsList(obj: JsonObject, targetThreshold: Int = 48) {
    println("VIOLATING TOUCH TARGETS (<${targetThreshold}dp):")
    val elements = obj["interactive_elements"]?.jsonArray
    elements?.forEach { item ->
        printSingleViolationElement(item.jsonObject)
    }
    println("--------------------------------------------------------------------------------")
}

private fun printSingleViolationElement(elem: JsonObject) {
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

private fun saveAuditOutputIfRequested(outputPath: String?, formattedJson: String, asJson: Boolean): Boolean {
    if (outputPath.isNullOrBlank()) return true
    return if (writeTextFile(outputPath, formattedJson)) {
        if (!asJson) {
            println("[+] Audit JSON saved to: $outputPath")
        }
        true
    } else {
        printError("[-] Error: Failed to write audit JSON to: $outputPath")
        false
    }
}

private fun cmdOverlay(
    device: String?,
    explicitPackage: String?,
    state: String,
    type: String,
    minTouchTargetDp: Int = 48
): Int {
    val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1

    val normalizedState = state.lowercase()
    val normalizedType = type.lowercase()
    val stateUpper = normalizedState.uppercase()

    if (normalizedType in listOf("bounds", "all")) {
        cmdBroadcast("LAYOUT_BOUNDS_$stateUpper", device, pkg)
    }

    if (normalizedType in listOf("touch", "all")) {
        val extraArgs = if (minTouchTargetDp != 48) {
            listOf("--ei", "min_touch_target", minTouchTargetDp.toString())
        } else {
            emptyList()
        }
        cmdBroadcast("TOUCH_BOUNDS_$stateUpper", device, pkg, extraArgs)
    }

    println("[+] Overlay '$normalizedType' set to '$normalizedState' for $pkg.")
    return 0
}

private fun cmdBroadcast(
    actionName: String,
    device: String?,
    explicitPackage: String?,
    extraArgs: List<String> = emptyList(),
    successMessage: String? = null
): Int {
    val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1
    val primaryAction = "$ACTION_PREFIX$actionName"
    val baseArgs = mutableListOf("shell", "am", "broadcast", "-a", primaryAction, "-p", pkg)
    baseArgs.addAll(extraArgs)
    runAdb(baseArgs, device)

    if (successMessage != null) {
        println(successMessage)
    }
    return 0
}

private fun queryOverlayStates(pkg: String, device: String?): Pair<Boolean, Boolean>? {
    val statusObj = fetchStatusObject(pkg, device) ?: return null
    val layoutOn = statusObj.strField("layoutBoundsOverlay", "false").toBooleanStrictOrNull() ?: false
    val touchOn = statusObj.strField("touchBoundsOverlay", "false").toBooleanStrictOrNull() ?: false
    return Pair(layoutOn, touchOn)
}

private fun restoreOverlayStates(pkg: String, device: String?, priorStates: Pair<Boolean, Boolean>?) {
    val (priorLayoutOn, priorTouchOn) = priorStates ?: Pair(false, false)
    if (!priorLayoutOn) {
        cmdBroadcast("LAYOUT_BOUNDS_OFF", device, pkg)
    }
    if (!priorTouchOn) {
        cmdBroadcast("TOUCH_BOUNDS_OFF", device, pkg)
    }
}

private fun cmdCapture(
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

private fun applyRequestedCaptureOverlays(
    pkg: String,
    device: String?,
    options: CaptureCommandOptions
) {
    cmdBroadcast(if (options.enableBoundsOverlay) "LAYOUT_BOUNDS_ON" else "LAYOUT_BOUNDS_OFF", device, pkg)
    cmdBroadcast(if (options.enableTouchOverlay) "TOUCH_BOUNDS_ON" else "TOUCH_BOUNDS_OFF", device, pkg)
    sleepMs(350)
}

private fun finalizeCapturedScreenshot(
    pkg: String,
    device: String?,
    options: CaptureCommandOptions
): Int {
    if (options.annotationSpec.hasAnnotations()) {
        val resolvedSpec = resolveAnnotationSpecAgainstDevice(pkg, device, options.annotationSpec)
        if (!CaptureAnnotationRenderer.renderOntoImage(options.outputPath, resolvedSpec)) {
            printError("[-] Error rendering custom annotations onto ${options.outputPath}")
            return 1
        }
    }
    println("[+] Annotated layout screenshot captured: ${options.outputPath}")
    return 0
}

private fun resolveAnnotationSpecAgainstDevice(
    pkg: String,
    device: String?,
    spec: CaptureAnnotationSpec
): CaptureAnnotationSpec {
    val needsTargetLookup = spec.highlights.any { it.box == null && !it.target.isNullOrBlank() }
    val auditObj = if (needsTargetLookup) {
        triggerAudit(pkg, device)
        pollAuditJson(pkg, device)?.let { raw ->
            runCatching { jsonParser.parseToJsonElement(raw).jsonObject }.getOrNull()
        }
    } else {
        null
    }
    val resolvedHighlights = CaptureAnnotationResolver.resolveHighlights(spec.highlights, auditObj)
    return spec.copy(highlights = resolvedHighlights)
}

private fun cmdPush(
    device: String?,
    explicitPackage: String?,
    filePath: String?
): Int {
    if (filePath.isNullOrBlank()) {
        printError("[-] Error: Missing manifest file path. Usage: flow_debugger push <manifest-path>")
        return 1
    }

    val content = readTextFile(filePath)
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
    runAdb(listOf("push", filePath, DEFAULT_DEVICE_HOT_RELOAD_PATH), device)

    return cmdBroadcast(
        actionName = "HOT_RELOAD",
        device = device,
        explicitPackage = pkg,
        extraArgs = listOf("--es", "file", packageSpecificPath),
        successMessage = "[+] Successfully pushed manifest '$filePath' to $pkg."
    )
}

private fun fetchStatusJson(pkg: String, device: String?): String? {
    runAdb(listOf("logcat", "-c"), device)
    runAdb(listOf("shell", "am", "broadcast", "-a", "${ACTION_PREFIX}STATUS", "-p", pkg), device)

    repeat(10) {
        sleepMs(50)
        val (logCode, logOut) = runAdb(listOf("logcat", "-d", "-s", "FLOW_DEBUGGER_STATUS:I"), device)
        if (logCode == 0 && logOut.isNotBlank()) {
            val raw = logOut.lines()
                .filter { it.contains("FLOW_DEBUGGER_STATUS:") }
                .joinToString("\n") { it.substringAfter("FLOW_DEBUGGER_STATUS:") }
                .trim()
            val payload = CliPlatformUtils.extractLastJsonPayload(raw)
            if (payload != null && isCompleteJsonObject(payload)) {
                return payload
            }
        }
    }
    return null
}

private fun fetchStatusObject(pkg: String, device: String?): JsonObject? {
    val json = fetchStatusJson(pkg, device) ?: return null
    return try {
        jsonParser.parseToJsonElement(json).jsonObject
    } catch (_: Exception) {
        null
    }
}

private fun cmdStatus(
    device: String?,
    explicitPackage: String?,
    asJson: Boolean
): Int {
    val pkg = resolveValidatedPackage(explicitPackage, device) ?: return 1
    val statusJson = fetchStatusJson(pkg, device)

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

private fun printFallbackStatus(pkg: String, asJson: Boolean) {
    if (asJson) {
        println("""{"package": "$pkg", "status": "running"}""")
    } else {
        println("Package $pkg is active on device, but did not report flow debugger state.")
    }
}

private fun printHumanStatusReport(pkg: String, statusJson: String) {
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

private fun printParsedStatusFields(root: JsonObject) {
    val presetObj = root["activePreset"]?.jsonObject
    val presetName = presetObj?.strField("name", "Unknown") ?: "Unknown"
    val presetId = presetObj?.strField("id", "Unknown") ?: "Unknown"
    val currentStepZeroBased = presetObj?.intField("currentStep", 0) ?: 0
    val totalSteps = presetObj?.intField("totalSteps", 0) ?: 0
    val stepLabel = CliPlatformUtils.formatStepProgressLabel(currentStepZeroBased, totalSteps)

    println("Active Screen:          ${root.strField("activeScreen", "unknown")}")
    println("Drawer Open:            ${root.strField("isOpen", "unknown")}")
    println("Playback State:         ${root.strField("playbackState", "unknown")}")
    println("Keep Screen Awake:      ${root.strField("isKeepScreenOn", "false")}")
    println("Active Preset:          $presetName ($presetId)")
    println("Current Step:           $stepLabel")
    println("Delay Interval:         ${root.intField("delaySeconds", 3)}s")
    println("Touch Bounds Overlay:   ${root.strField("touchBoundsOverlay", "false")}")
    println("Layout Bounds Overlay:  ${root.strField("layoutBoundsOverlay", "false")}")
    val violations = root.intField("lastAuditViolations", -1)
    if (violations >= 0) {
        println("Last Audit Violations:  $violations")
    }
}

private fun printUsage() {
    println("""
        Usage: flow_debugger [options] <command> [command-options]

        Inspection Commands:
          audit                  Run layout & touch target audit on current screen
          overlay                Toggle or set visual inspection overlays (on/off)
          capture                Enable overlays, capture annotated screenshot, and revert
          status                 Query flow debugger status and active journey state
          compare                Side-by-side visual comparison pipeline (record, render, compose)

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
          --no-touch              Disable 48dp touch target overlay during capture
          --no-overlays, --clean  Disable both automatic overlays during capture
          -b, --banner <spec>     Render header/footer banner ("Title|Subtitle" or "Tag|Title|Subtitle|Badge")
          --highlight <spec>      Add highlight box ("x1,y1,x2,y2:Label:#Color:top|bottom" or "view_id:Label:#Color")
          --callout <spec>        Add callout card ("Title|Badge|#Color|Description")
          -a, --annotations <f>   Load banner, highlights, and callouts from JSON file
    """.trimIndent())
}

private fun dispatchAuditCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
    val outputRes = extractOptionFlagValue(commandArgs, "-o", "--output", "Missing output file path")
    if (outputRes.second != null) {
        printError("[-] Error: ${outputRes.second}")
        return 1
    }

    val minTouchTargetRes = extractOptionFlagValue(commandArgs, "--target-dp", "--min-touch-target", "Missing minimum touch target dp value")
    if (minTouchTargetRes.second != null) {
        printError("[-] Error: ${minTouchTargetRes.second}")
        return 1
    }

    val platformRes = extractOptionFlagValue(commandArgs, "-P", "--platform", "Missing platform name")
    if (platformRes.second != null) {
        printError("[-] Error: ${platformRes.second}")
        return 1
    }

    var minTouchTarget = 48
    if (minTouchTargetRes.first != null) {
        val parsed = minTouchTargetRes.first?.toIntOrNull()
        if (parsed == null || parsed <= 0) {
            printError("[-] Error: Invalid minimum touch target dp '${minTouchTargetRes.first}'. Must be a positive integer.")
            return 1
        }
        minTouchTarget = parsed
    } else if (platformRes.first != null) {
        val p = platformRes.first!!.trim().lowercase()
        minTouchTarget = when (p) {
            "ios" -> 44
            "desktop", "macos", "web" -> 24
            "android" -> 48
            else -> {
                printError("[-] Error: Unknown platform '$p'. Valid platforms are: android (48dp), ios (44dp), desktop/web (24dp).")
                return 1
            }
        }
    }

    val asJson = commandArgs.contains("--json")
    val assertTouch = commandArgs.contains("--assert-touch")
    return cmdAudit(device, targetPackage, asJson, outputRes.first, assertTouch, minTouchTarget)
}

private fun dispatchOverlayCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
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

    val minTouchTargetRes = extractOptionFlagValue(commandArgs, "--target-dp", "--min-touch-target", "Missing minimum touch target dp value")
    if (minTouchTargetRes.second != null) {
        printError("[-] Error: ${minTouchTargetRes.second}")
        return 1
    }
    val platformRes = extractOptionFlagValue(commandArgs, "-P", "--platform", "Missing platform name")
    if (platformRes.second != null) {
        printError("[-] Error: ${platformRes.second}")
        return 1
    }

    var minTouchTarget = 48
    if (minTouchTargetRes.first != null) {
        val parsed = minTouchTargetRes.first?.toIntOrNull()
        if (parsed != null && parsed > 0) minTouchTarget = parsed
    } else if (platformRes.first != null) {
        minTouchTarget = when (platformRes.first!!.trim().lowercase()) {
            "ios" -> 44
            "desktop", "macos", "web" -> 24
            else -> 48
        }
    }

    return cmdOverlay(device, targetPackage, state, type, minTouchTarget)
}

private fun dispatchCaptureCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
    val (options, error) = CaptureCommandOptions.fromCliArgs(commandArgs)
    if (error != null || options == null) {
        printError("[-] Error: ${error ?: "Invalid capture options."}")
        return 1
    }
    return cmdCapture(device, targetPackage, options)
}

private fun extractOptionFlagValue(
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

private fun extractFirstPositionalArg(args: List<String>, flagsWithValue: Set<String>): String? {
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

private fun dispatchDelayCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
    val rawDelay = commandArgs.firstOrNull { !it.startsWith("-") }
    val sec = rawDelay?.toIntOrNull()
    if (sec == null || sec <= 0) {
        printError("[-] Error: Invalid or missing delay value. Usage: flow_debugger delay <positive-seconds>")
        return 1
    }
    return cmdBroadcast(
        actionName = "SET_DELAY",
        device = device,
        explicitPackage = targetPackage,
        extraArgs = listOf("--ei", "delay", sec.toString()),
        successMessage = "[+] Playback delay set to ${sec}s for ${targetPackage ?: "active app"}."
    )
}

private fun dispatchPresetCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
    val presetId = commandArgs.firstOrNull { !it.startsWith("-") }
    if (presetId.isNullOrBlank()) {
        printError("[-] Error: Missing preset ID. Usage: flow_debugger preset <preset_id> [--play]")
        return 1
    }
    val autoPlay = commandArgs.contains("--play")
    val actionVal = if (autoPlay) "play" else "load"
    val extraArgs = listOf("--es", "preset", presetId, "--es", "action", actionVal)
    return cmdBroadcast(
        actionName = "ACTION",
        device = device,
        explicitPackage = targetPackage,
        extraArgs = extraArgs,
        successMessage = "[+] Loaded preset '$presetId'${if (autoPlay) " and started playback" else ""} for ${targetPackage ?: "active app"}."
    )
}

private fun dispatchSimplePlaybackCommand(command: String, device: String?, targetPackage: String?): Int? {
    val label = targetPackage ?: "active app"
    return when (command) {
        "play" -> cmdBroadcast("PLAY", device, targetPackage, successMessage = "[+] Playback started for $label.")
        "pause" -> cmdBroadcast("PAUSE", device, targetPackage, successMessage = "[+] Playback paused for $label.")
        "stop" -> cmdBroadcast("STOP", device, targetPackage, successMessage = "[+] Playback stopped and reset to step 0 for $label.")
        "next" -> cmdBroadcast("STEP_NEXT", device, targetPackage, successMessage = "[+] Advanced to next step for $label.")
        "prev" -> cmdBroadcast("STEP_PREV", device, targetPackage, successMessage = "[+] Returned to previous step for $label.")
        "toggle" -> cmdBroadcast("TOGGLE", device, targetPackage, successMessage = "[+] Flow debugger drawer toggled for $label.")
        else -> null
    }
}

private fun dispatchCommand(
    command: String,
    device: String?,
    targetPackage: String?,
    commandArgs: List<String>
): Int {
    val normalized = command.lowercase()
    dispatchSimplePlaybackCommand(normalized, device, targetPackage)?.let { return it }

    return when (normalized) {
        "audit" -> dispatchAuditCommand(device, targetPackage, commandArgs)
        "overlay" -> dispatchOverlayCommand(device, targetPackage, commandArgs)
        "capture" -> dispatchCaptureCommand(device, targetPackage, commandArgs)
        "delay" -> dispatchDelayCommand(device, targetPackage, commandArgs)
        "preset" -> dispatchPresetCommand(device, targetPackage, commandArgs)
        "push" -> cmdPush(device, targetPackage, commandArgs.firstOrNull { !it.startsWith("-") })
        "status" -> cmdStatus(device, targetPackage, commandArgs.contains("--json"))
        "compare" -> CompareCommand.run(commandArgs, device)
        else -> {
            printError("[-] Error: Unknown command '$command'.")
            printUsage()
            1
        }
    }
}

/**
 * Entry point for the standalone Kotlin/Native Flow Debugger & Layout Auditor CLI.
 */
fun main(args: Array<String>) {
    val rawArgs = args.toList()
    if (rawArgs.contains("-v") || rawArgs.contains("--version")) {
        println("flow_debugger 1.0.2")
        exitProcess(0)
    }

    val hasHelpFlag = rawArgs.contains("-h") || rawArgs.contains("--help")
    if (rawArgs.isEmpty() || (hasHelpFlag && !rawArgs.contains("compare"))) {
        printUsage()
        exitProcess(0)
    }

    val parsed = CliPlatformUtils.parseGlobalCliArgs(rawArgs)
    if (parsed.error != null) {
        printError("[-] Error: ${parsed.error}")
        exitProcess(1)
    }

    val command = parsed.command
    if (command == null) {
        printError("[-] Error: No command specified.")
        printUsage()
        exitProcess(1)
    }

    val exitCode = dispatchCommand(command, parsed.device, parsed.targetPackage, parsed.commandArgs)
    exitProcess(exitCode)
}
