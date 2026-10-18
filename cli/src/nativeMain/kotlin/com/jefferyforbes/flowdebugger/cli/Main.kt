@file:OptIn(
    ExperimentalForeignApi::class,
    ExperimentalNativeApi::class
)

package com.jefferyforbes.flowdebugger.cli

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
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
import platform.posix.pclose
import platform.posix.popen
import platform.posix.stderr
import platform.posix.system
import platform.posix.usleep
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.system.exitProcess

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

    val envSerial = platform.posix.getenv("ANDROID_SERIAL")?.toKString()
    if (!envSerial.isNullOrBlank()) return envSerial

    val (code, out) = executeShellCommand("adb devices")
    if (code == 0 && out.isNotBlank()) {
        val serials = CliPlatformUtils.parseDeviceSerials(out)
        return CliPlatformUtils.selectPreferredDevice(serials)
    }
    return null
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
    // 1. Check focused window/app
    val (code, out) = runAdb(listOf("shell", "dumpsys", "window"), device)
    if (code == 0 && out.isNotBlank()) {
        val lines = out.lines().filter { it.contains("mCurrentFocus") || it.contains("mFocusedApp") }
        val regex = Regex("""([a-zA-Z0-9_\.]+)[\/\.][a-zA-Z0-9_\.]+""")
        for (line in lines) {
            val match = regex.find(line)
            if (match != null) {
                val pkg = match.groupValues[1]
                if (!pkg.startsWith("com.android.") && !pkg.startsWith("com.google.android.")) {
                    return pkg
                }
            }
        }
    }

    // 2. Fallback to top resumed activity
    val (code2, out2) = runAdb(listOf("shell", "dumpsys", "activity", "activities"), device)
    if (code2 == 0 && out2.isNotBlank()) {
        val lines = out2.lines().filter { it.contains("ResumedActivity") }
        val regex = Regex("""([a-zA-Z0-9_\.]+)[\/\.][a-zA-Z0-9_\.]+""")
        for (line in lines) {
            val match = regex.find(line)
            if (match != null) {
                return match.groupValues[1]
            }
        }
    }

    return null
}

private fun triggerAudit(pkg: String, device: String? = null): Boolean {
    val (code, out) = runAdb(
        listOf("shell", "am", "broadcast", "-a", "com.jefferyforbes.flowdebugger.AUDIT_LAYOUT", "-p", pkg),
        device
    )
    if (code != 0 || !out.contains("Broadcast completed")) {
        runAdb(
            listOf("shell", "am", "broadcast", "-a", "com.tesco.says.flowdebugger.AUDIT_LAYOUT", "-p", pkg),
            device
        )
    }

    sleepMs(500)
    return true
}

private fun pullAuditJson(pkg: String, device: String? = null): String? {
    // Strategy 1: internal app storage via run-as
    val (code1, out1) = runAdb(listOf("shell", "run-as", pkg, "cat", "files/layout_audit.json"), device)
    if (code1 == 0 && out1.startsWith("{")) return out1

    // Strategy 2: external storage
    val (code2, out2) = runAdb(listOf("shell", "cat", "/sdcard/Android/data/$pkg/files/layout_audit.json"), device)
    if (code2 == 0 && out2.startsWith("{")) return out2

    // Strategy 3: /data/local/tmp
    val (code3, out3) = runAdb(listOf("shell", "cat", "/data/local/tmp/layout_audit.json"), device)
    if (code3 == 0 && out3.startsWith("{")) return out3

    // Strategy 4: logcat FLOW_DEBUGGER_AUDIT
    val (code4, out4) = runAdb(listOf("logcat", "-d", "-s", "FLOW_DEBUGGER_AUDIT:I"), device)
    if (code4 == 0 && out4.isNotBlank()) {
        val extracted = CliPlatformUtils.parseLogcatAuditOutput(out4)
        if (extracted != null) {
            return extracted
        }
    }

    return null
}

private fun cmdAudit(
    device: String?,
    explicitPackage: String?,
    asJson: Boolean,
    outputPath: String?,
    assertTouch: Boolean
): Int {
    val pkg = explicitPackage ?: getActivePackage(device)
    if (pkg.isNullOrBlank()) {
        printError("[-] Error: Unable to detect active application package. Please specify --package.")
        return 1
    }

    triggerAudit(pkg, device)
    val rawJson = pullAuditJson(pkg, device)

    if (rawJson.isNullOrBlank()) {
        printError("[-] Error: Failed to retrieve layout audit JSON from device.")
        return 1
    }

    val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }
    val prettyParser = Json { prettyPrint = true; isLenient = true; ignoreUnknownKeys = true }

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
        val activity = obj["activity"]?.jsonPrimitive?.content ?: "Unknown Activity"
        val density = obj["density"]?.jsonPrimitive?.doubleOrNull ?: 1.0
        val screenWidth = obj["screen_width_dp"]?.jsonPrimitive?.intOrNull ?: 0
        val screenHeight = obj["screen_height_dp"]?.jsonPrimitive?.intOrNull ?: 0
        val totalViews = obj["total_views_inspected"]?.jsonPrimitive?.intOrNull ?: 0
        val totalInteractive = obj["total_interactive_elements"]?.jsonPrimitive?.intOrNull ?: 0
        val violations = obj["touch_target_violations_count"]?.jsonPrimitive?.intOrNull ?: 0

        println("================================================================================")
        println(" SCREEN LAYOUT AUDIT: $activity")
        println("================================================================================")
        println("Density: ${density}x | Screen: ${screenWidth}x${screenHeight} dp")
        println("Total Views Inspected:       $totalViews")
        println("Interactive Elements Found:  $totalInteractive")
        val statusColor = if (violations == 0) "\u001B[92m" else "\u001B[91m"
        println("Touch Target (<48dp) Issues: $statusColor$violations\u001B[0m")
        println("--------------------------------------------------------------------------------")

        if (violations > 0) {
            println("VIOLATING TOUCH TARGETS (<48dp):")
            val elements = obj["interactive_elements"]?.jsonArray
            elements?.forEach { item ->
                val elem = item.jsonObject
                val passes = elem["passes_48dp"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
                if (!passes) {
                    val id = elem["id"]?.jsonPrimitive?.content ?: "unknown"
                    val className = elem["class"]?.jsonPrimitive?.content ?: "unknown"
                    val w = elem["width_dp"]?.jsonPrimitive?.intOrNull ?: 0
                    val h = elem["height_dp"]?.jsonPrimitive?.intOrNull ?: 0
                    val deficit = elem["deficit_dp"]?.jsonObject
                    val wDef = deficit?.get("width_deficit")?.jsonPrimitive?.intOrNull ?: 0
                    val hDef = deficit?.get("height_deficit")?.jsonPrimitive?.intOrNull ?: 0
                    println(" [FAIL] ID: $id ($className)")
                    println("        Dimensions: ${w}x${h} dp  |  Deficit: W=${wDef}dp, H=${hDef}dp")
                }
            }
            println("--------------------------------------------------------------------------------")
        } else {
            println("All interactive components satisfy the 48x48dp minimum touch target boundary!")
            println("--------------------------------------------------------------------------------")
        }
    }

    if (!outputPath.isNullOrBlank()) {
        if (writeTextFile(outputPath, formattedJson)) {
            if (!asJson) {
                println("[+] Audit JSON saved to: $outputPath")
            }
        } else {
            printError("[-] Error: Failed to write audit JSON to: $outputPath")
            return 1
        }
    }

    val violationCount = obj["touch_target_violations_count"]?.jsonPrimitive?.intOrNull ?: 0
    if (assertTouch && violationCount > 0) {
        return 1
    }

    return 0
}

private fun cmdOverlay(
    device: String?,
    explicitPackage: String?,
    state: String,
    type: String
): Int {
    val pkg = explicitPackage ?: getActivePackage(device) ?: run {
        printError("[-] Error: Unable to detect active application package.")
        return 1
    }

    val normalizedState = state.lowercase()
    val normalizedType = type.lowercase()
    val stateUpper = normalizedState.uppercase()

    if (normalizedType in listOf("bounds", "all")) {
        val act = "com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_$stateUpper"
        runAdb(listOf("shell", "am", "broadcast", "-a", act, "-p", pkg), device)
    }

    if (normalizedType in listOf("touch", "all")) {
        val act = "com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_$stateUpper"
        runAdb(listOf("shell", "am", "broadcast", "-a", act, "-p", pkg), device)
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
    val pkg = explicitPackage ?: getActivePackage(device) ?: run {
        printError("[-] Error: Unable to detect active application package.")
        return 1
    }

    val primaryAction = "com.jefferyforbes.flowdebugger.$actionName"
    val fallbackAction = "com.tesco.says.flowdebugger.$actionName"

    val baseArgs = mutableListOf("shell", "am", "broadcast", "-a", primaryAction, "-p", pkg)
    baseArgs.addAll(extraArgs)
    val (code, out) = runAdb(baseArgs, device)

    if (code != 0 || !out.contains("Broadcast completed")) {
        val fallbackArgs = mutableListOf("shell", "am", "broadcast", "-a", fallbackAction, "-p", pkg)
        fallbackArgs.addAll(extraArgs)
        runAdb(fallbackArgs, device)
    }

    if (successMessage != null) {
        println(successMessage)
    }
    return 0
}

private fun cmdCapture(
    device: String?,
    explicitPackage: String?,
    outputPath: String,
    keepOverlays: Boolean
): Int {
    val pkg = explicitPackage ?: getActivePackage(device) ?: run {
        printError("[-] Error: Unable to detect active application package.")
        return 1
    }

    runAdb(listOf("shell", "am", "broadcast", "-a", "com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_ON", "-p", pkg), device)
    runAdb(listOf("shell", "am", "broadcast", "-a", "com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_ON", "-p", pkg), device)
    sleepMs(500)

    val tempDevicePath = "/sdcard/flow_debugger_capture.png"
    val (capCode, capOut) = runAdb(listOf("shell", "screencap", "-p", tempDevicePath), device)
    val pullResult = if (capCode == 0) {
        runAdb(listOf("pull", tempDevicePath, outputPath), device)
    } else {
        Pair(capCode, capOut)
    }
    runAdb(listOf("shell", "rm", "-f", tempDevicePath), device)

    val status = if (pullResult.first == 0) 0 else 1
    if (status == 0) {
        println("[+] Annotated layout screenshot captured: $outputPath")
    } else {
        printError("[-] Error capturing screenshot (status: ${pullResult.first})")
    }

    if (!keepOverlays) {
        runAdb(listOf("shell", "am", "broadcast", "-a", "com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_OFF", "-p", pkg), device)
        runAdb(listOf("shell", "am", "broadcast", "-a", "com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_OFF", "-p", pkg), device)
    }

    return status
}

private const val DEFAULT_DEVICE_HOT_RELOAD_PATH = "/data/local/tmp/flows.json"

private fun cmdPush(
    device: String?,
    explicitPackage: String?,
    filePath: String?
): Int {
    if (filePath.isNullOrBlank()) {
        printError("[-] Error: Missing manifest file path. Usage: audit_layout push <manifest-path>")
        return 1
    }

    val content = readTextFile(filePath)
    if (content == null) {
        printError("[-] Error: Unable to read file at '$filePath'.")
        return 1
    }

    val pkg = explicitPackage ?: getActivePackage(device) ?: run {
        printError("[-] Error: Unable to detect active application package. Please specify --package.")
        return 1
    }

    val packageSpecificPath = "/data/local/tmp/flows_${pkg}.json"
    val (pushCode, pushOut) = runAdb(listOf("push", filePath, packageSpecificPath), device)
    if (pushCode != 0) {
        printError("[-] Error: Failed to push manifest '$filePath' to device: $pushOut")
        return 1
    }
    // Also push to default path for backwards compatibility
    runAdb(listOf("push", filePath, DEFAULT_DEVICE_HOT_RELOAD_PATH), device)

    return cmdBroadcast(
        actionName = "HOT_RELOAD",
        device = device,
        explicitPackage = pkg,
        extraArgs = listOf("--es", "file", packageSpecificPath),
        successMessage = "[+] Successfully pushed manifest '$filePath' to $pkg."
    )
}

private fun cmdStatus(
    device: String?,
    explicitPackage: String?,
    asJson: Boolean
): Int {
    val pkg = explicitPackage ?: getActivePackage(device)
    if (pkg.isNullOrBlank()) {
        printError("[-] Error: Unable to detect active application package. Please specify --package.")
        return 1
    }

    val primaryAction = "com.jefferyforbes.flowdebugger.STATUS"
    val fallbackAction = "com.tesco.says.flowdebugger.STATUS"
    val (code, out) = runAdb(listOf("shell", "am", "broadcast", "-a", primaryAction, "-p", pkg), device)
    if (code != 0 || !out.contains("Broadcast completed")) {
        runAdb(listOf("shell", "am", "broadcast", "-a", fallbackAction, "-p", pkg), device)
    }

    sleepMs(300)

    val (logCode, logOut) = runAdb(listOf("logcat", "-d", "-s", "FLOW_DEBUGGER_STATUS:I"), device)
    val statusJson = if (logCode == 0 && logOut.isNotBlank()) {
        val lines = logOut.lines().filter { it.contains("FLOW_DEBUGGER_STATUS:") }
            .map { it.substringAfter("FLOW_DEBUGGER_STATUS:") }
        val raw = lines.joinToString("\n").trim()
        CliPlatformUtils.extractLastJsonPayload(raw)
    } else {
        null
    }

    if (statusJson != null) {
        if (asJson) {
            println(statusJson)
        } else {
            val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }
            val root = try {
                jsonParser.parseToJsonElement(statusJson).jsonObject
            } catch (_: Exception) {
                null
            }

            println("================================================================================")
            println(" FLOW DEBUGGER STATUS: $pkg")
            println("================================================================================")
            if (root != null) {
                val isOpen = root["isOpen"]?.jsonPrimitive?.content ?: "unknown"
                val playbackState = root["playbackState"]?.jsonPrimitive?.content ?: "unknown"
                val activeScreen = root["activeScreen"]?.jsonPrimitive?.content ?: "unknown"
                val delaySeconds = root["delaySeconds"]?.jsonPrimitive?.intOrNull ?: 3
                val touchBounds = root["touchBoundsOverlay"]?.jsonPrimitive?.content ?: "false"
                val layoutBounds = root["layoutBoundsOverlay"]?.jsonPrimitive?.content ?: "false"
                val violations = root["lastAuditViolations"]?.jsonPrimitive?.intOrNull ?: -1

                val presetObj = root["activePreset"]?.jsonObject
                val presetName = presetObj?.get("name")?.jsonPrimitive?.content ?: "Unknown"
                val presetId = presetObj?.get("id")?.jsonPrimitive?.content ?: "Unknown"
                val currentStep = (presetObj?.get("currentStep")?.jsonPrimitive?.intOrNull ?: 0) + 1
                val totalSteps = presetObj?.get("totalSteps")?.jsonPrimitive?.intOrNull ?: 0

                println("Active Screen:          $activeScreen")
                println("Drawer Open:            $isOpen")
                println("Playback State:         $playbackState")
                println("Active Preset:          $presetName ($presetId)")
                println("Current Step:           Step $currentStep of $totalSteps")
                println("Delay Interval:         ${delaySeconds}s")
                println("Touch Bounds Overlay:   $touchBounds")
                println("Layout Bounds Overlay:  $layoutBounds")
                if (violations >= 0) {
                    println("Last Audit Violations:  $violations")
                }
            } else {
                println(statusJson)
            }
            println("================================================================================")
        }
    } else {
        if (asJson) {
            println("""{"package": "$pkg", "status": "running"}""")
        } else {
            println("Package $pkg is active on device, but did not report flow debugger state.")
        }
    }
    return 0
}

private fun printUsage() {
    println("""
        Usage: audit_layout [options] <command> [command-options]

        Inspection Commands:
          audit                  Run layout & touch target audit on current screen
          overlay                Toggle or set visual inspection overlays (on/off)
          capture                Enable overlays, capture annotated screenshot, and revert
          status                 Query flow debugger status and active journey state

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

        Audit Options:
          --json                  Print raw JSON output
          -o, --output <path>     Save JSON report to file
          --assert-touch          Exit with code 1 if <48dp violations exist

        Overlay Options:
          state                   'on' or 'off'
          -t, --type <type>       'bounds', 'touch', or 'all' (default: all)

        Capture Options:
          -o, --output <path>     Output PNG path (default: screen_layout_audit.png)
          --keep-overlays         Keep overlays visible after capture
    """.trimIndent())
}

fun main(args: Array<String>) {
    val rawArgs = args.toList()
    if (rawArgs.contains("-v") || rawArgs.contains("--version")) {
        println("audit_layout 1.0.1")
        exitProcess(0)
    }

    if (rawArgs.isEmpty() || rawArgs.contains("-h") || rawArgs.contains("--help")) {
        printUsage()
        exitProcess(0)
    }

    var device: String? = null
    var targetPackage: String? = null
    var command: String? = null
    val commandArgs = mutableListOf<String>()

    var idx = 0
    while (idx < rawArgs.size) {
        val arg = rawArgs[idx]
        when {
            (arg == "-s" || arg == "--device") && idx + 1 < rawArgs.size -> {
                device = rawArgs[++idx]
            }
            (arg == "-p" || arg == "--package") && idx + 1 < rawArgs.size -> {
                targetPackage = rawArgs[++idx]
            }
            command == null && !arg.startsWith("-") -> {
                command = arg
            }
            else -> {
                commandArgs.add(arg)
            }
        }
        idx++
    }

    if (command == null) {
        printError("[-] Error: No command specified.")
        printUsage()
        exitProcess(1)
    }

    val exitCode = when (command.lowercase()) {
        "audit" -> {
            var asJson = false
            var outputPath: String? = null
            var assertTouch = false

            var cIdx = 0
            while (cIdx < commandArgs.size) {
                when (commandArgs[cIdx]) {
                    "--json" -> asJson = true
                    "--assert-touch" -> assertTouch = true
                    "-o", "--output" -> {
                        if (cIdx + 1 < commandArgs.size) {
                            outputPath = commandArgs[++cIdx]
                        }
                    }
                }
                cIdx++
            }
            cmdAudit(device, targetPackage, asJson, outputPath, assertTouch)
        }
        "overlay" -> {
            val state = commandArgs.firstOrNull { it.lowercase() in listOf("on", "off") } ?: "on"
            var type = "all"
            var cIdx = 0
            while (cIdx < commandArgs.size) {
                if ((commandArgs[cIdx] == "-t" || commandArgs[cIdx] == "--type") && cIdx + 1 < commandArgs.size) {
                    type = commandArgs[++cIdx]
                }
                cIdx++
            }
            cmdOverlay(device, targetPackage, state, type)
        }
        "capture" -> {
            var outputPath = "screen_layout_audit.png"
            var keepOverlays = false
            var cIdx = 0
            while (cIdx < commandArgs.size) {
                when (commandArgs[cIdx]) {
                    "--keep-overlays" -> keepOverlays = true
                    "-o", "--output" -> {
                        if (cIdx + 1 < commandArgs.size) {
                            outputPath = commandArgs[++cIdx]
                        }
                    }
                }
                cIdx++
            }
            cmdCapture(device, targetPackage, outputPath, keepOverlays)
        }
        "play" -> {
            cmdBroadcast(
                actionName = "PLAY",
                device = device,
                explicitPackage = targetPackage,
                successMessage = "[+] Playback started for ${targetPackage ?: "active app"}."
            )
        }
        "pause" -> {
            cmdBroadcast(
                actionName = "PAUSE",
                device = device,
                explicitPackage = targetPackage,
                successMessage = "[+] Playback paused for ${targetPackage ?: "active app"}."
            )
        }
        "stop" -> {
            cmdBroadcast(
                actionName = "STOP",
                device = device,
                explicitPackage = targetPackage,
                successMessage = "[+] Playback stopped and reset to step 0 for ${targetPackage ?: "active app"}."
            )
        }
        "next" -> {
            cmdBroadcast(
                actionName = "STEP_NEXT",
                device = device,
                explicitPackage = targetPackage,
                successMessage = "[+] Advanced to next step for ${targetPackage ?: "active app"}."
            )
        }
        "prev" -> {
            cmdBroadcast(
                actionName = "STEP_PREV",
                device = device,
                explicitPackage = targetPackage,
                successMessage = "[+] Returned to previous step for ${targetPackage ?: "active app"}."
            )
        }
        "toggle" -> {
            cmdBroadcast(
                actionName = "TOGGLE",
                device = device,
                explicitPackage = targetPackage,
                successMessage = "[+] Flow debugger drawer toggled for ${targetPackage ?: "active app"}."
            )
        }
        "delay" -> {
            val sec = commandArgs.firstOrNull { it.toIntOrNull() != null }?.toInt() ?: 3
            cmdBroadcast(
                actionName = "SET_DELAY",
                device = device,
                explicitPackage = targetPackage,
                extraArgs = listOf("--ei", "delay", sec.toString()),
                successMessage = "[+] Playback delay set to ${sec}s for ${targetPackage ?: "active app"}."
            )
        }
        "preset" -> {
            val presetId = commandArgs.firstOrNull { !it.startsWith("-") }
            if (presetId.isNullOrBlank()) {
                printError("[-] Error: Missing preset ID. Usage: audit_layout preset <preset_id> [--play]")
                1
            } else {
                val autoPlay = commandArgs.contains("--play")
                val actionVal = if (autoPlay) "play" else "load"
                val extraArgs = listOf("--es", "preset", presetId, "--es", "action", actionVal)
                cmdBroadcast(
                    actionName = "ACTION",
                    device = device,
                    explicitPackage = targetPackage,
                    extraArgs = extraArgs,
                    successMessage = "[+] Loaded preset '$presetId'${if (autoPlay) " and started playback" else ""} for ${targetPackage ?: "active app"}."
                )
            }
        }
        "push" -> {
            val filePath = commandArgs.firstOrNull { !it.startsWith("-") }
            cmdPush(device, targetPackage, filePath)
        }
        "status" -> {
            val asJson = commandArgs.contains("--json")
            cmdStatus(device, targetPackage, asJson)
        }
        else -> {
            printError("[-] Error: Unknown command '$command'.")
            printUsage()
            1
        }
    }

    exitProcess(exitCode)
}
