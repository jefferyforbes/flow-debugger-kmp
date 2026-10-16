#!/usr/bin/env kotlin
@file:DependsOn("org.json:json:20240303")

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

data class AdbResult(val exitCode: Int, val stdout: String, val stderr: String)

fun runAdb(args: List<String>, device: String? = null): AdbResult {
    val cmd = mutableListOf("adb")
    if (!device.isNullOrBlank()) {
        cmd.addAll(listOf("-s", device))
    }
    cmd.addAll(args)

    return try {
        val process = ProcessBuilder(cmd)
            .redirectErrorStream(false)
            .start()

        val stdout = process.inputStream.bufferedReader().readText().trim()
        val stderr = process.errorStream.bufferedReader().readText().trim()
        val finished = process.waitFor(15, TimeUnit.SECONDS)
        val exitCode = if (finished) process.exitValue() else -1
        AdbResult(exitCode, stdout, stderr)
    } catch (e: Exception) {
        AdbResult(-1, "", e.message ?: "Failed to execute adb")
    }
}

fun getActivePackage(device: String? = null): String? {
    // 1. Check focused window/app
    val focusRes = runAdb(listOf("shell", "dumpsys", "window"), device)
    if (focusRes.exitCode == 0 && focusRes.stdout.isNotBlank()) {
        val lines = focusRes.stdout.lines().filter { it.contains("mCurrentFocus") || it.contains("mFocusedApp") }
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

    // 2. Fallback to top resumed activity in activity stack
    val activityRes = runAdb(listOf("shell", "dumpsys", "activity", "activities"), device)
    if (activityRes.exitCode == 0 && activityRes.stdout.isNotBlank()) {
        val lines = activityRes.stdout.lines().filter { it.contains("ResumedActivity") }
        val regex = Regex("""([a-zA-Z0-9_\.]+)[\/\.][a-zA-Z0-9_\.]+""")
        for (line in lines) {
            val match = regex.find(line)
            if (match != null) {
                return match.groupValues[1]
            }
        }
    }

    return "com.jefferyforbes.relay"
}

fun triggerAudit(pkg: String, device: String? = null): Boolean {
    // Clear existing logcat buffer for FLOW_DEBUGGER_AUDIT
    runAdb(listOf("logcat", "-c"), device)

    // Broadcast AUDIT_LAYOUT to package
    val actions = listOf(
        "com.jefferyforbes.flowdebugger.AUDIT_LAYOUT",
        "com.jefferyforbes.flowdebugger.ACTION",
        "com.tesco.says.flowdebugger.AUDIT_LAYOUT",
        "com.tesco.says.action.AUDIT_LAYOUT",
        "com.tesco.says.action.FLOW_DEBUGGER"
    )
    for (action in actions) {
        if (action in listOf("com.jefferyforbes.flowdebugger.ACTION", "com.tesco.says.action.FLOW_DEBUGGER")) {
            runAdb(listOf("shell", "am", "broadcast", "-a", action, "--es", "action", "audit_layout", "-p", pkg), device)
        } else {
            runAdb(listOf("shell", "am", "broadcast", "-a", action, "-p", pkg), device)
        }
    }

    Thread.sleep(500)
    return true
}

fun pullAuditJson(pkg: String, device: String? = null): JSONObject? {
    // Strategy 1: Pull from internal app storage via run-as
    val res1 = runAdb(listOf("shell", "run-as", pkg, "cat", "files/layout_audit.json"), device)
    if (res1.exitCode == 0 && res1.stdout.startsWith("{")) {
        try {
            return JSONObject(res1.stdout)
        } catch (_: Exception) {}
    }

    // Strategy 2: Pull from external storage
    val res2 = runAdb(listOf("shell", "cat", "/sdcard/Android/data/$pkg/files/layout_audit.json"), device)
    if (res2.exitCode == 0 && res2.stdout.startsWith("{")) {
        try {
            return JSONObject(res2.stdout)
        } catch (_: Exception) {}
    }

    // Strategy 3: Pull from /data/local/tmp/layout_audit.json
    val res3 = runAdb(listOf("shell", "cat", "/data/local/tmp/layout_audit.json"), device)
    if (res3.exitCode == 0 && res3.stdout.startsWith("{")) {
        try {
            return JSONObject(res3.stdout)
        } catch (_: Exception) {}
    }

    // Strategy 4: Extract from logcat tag FLOW_DEBUGGER_AUDIT
    val res4 = runAdb(listOf("logcat", "-d", "-s", "FLOW_DEBUGGER_AUDIT:I"), device)
    if (res4.exitCode == 0 && res4.stdout.isNotBlank()) {
        val lines = mutableListOf<String>()
        for (line in res4.stdout.lines()) {
            if (line.contains("FLOW_DEBUGGER_AUDIT:")) {
                lines.add(line.substringAfter("FLOW_DEBUGGER_AUDIT:"))
            }
        }
        val rawJson = lines.joinToString("\n").trim()
        val firstBrace = rawJson.indexOf('{')
        val lastBrace = rawJson.lastIndexOf('}')
        if (firstBrace != -1 && lastBrace != -1 && lastBrace > firstBrace) {
            try {
                return JSONObject(rawJson.substring(firstBrace, lastBrace + 1))
            } catch (_: Exception) {}
        }
    }

    return null
}

fun cmdAudit(
    device: String?,
    explicitPackage: String?,
    asJson: Boolean,
    outputPath: String?,
    assertTouch: Boolean
): Int {
    val pkg = explicitPackage ?: getActivePackage(device)
    if (pkg.isNullOrBlank()) {
        System.err.println("[-] Error: Unable to detect active application package. Please specify --package.")
        return 1
    }

    triggerAudit(pkg, device)
    val data = pullAuditJson(pkg, device)

    if (data == null) {
        System.err.println("[-] Error: Failed to retrieve layout audit JSON from device.")
        return 1
    }

    if (asJson) {
        println(data.toString(2))
    } else {
        val activity = data.optString("activity", "Unknown Activity")
        val density = data.optDouble("density", 1.0)
        val screenWidth = data.optInt("screen_width_dp", 0)
        val screenHeight = data.optInt("screen_height_dp", 0)
        val totalViews = data.optInt("total_views_inspected", 0)
        val totalInteractive = data.optInt("total_interactive_elements", 0)
        val violations = data.optInt("touch_target_violations_count", 0)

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
            val elements = data.optJSONArray("interactive_elements") ?: JSONArray()
            for (i in 0 until elements.length()) {
                val elem = elements.optJSONObject(i) ?: continue
                if (!elem.optBoolean("passes_48dp", true)) {
                    val id = elem.optString("id", "unknown")
                    val className = elem.optString("class", "unknown")
                    val w = elem.optInt("width_dp", 0)
                    val h = elem.optInt("height_dp", 0)
                    val deficit = elem.optJSONObject("deficit_dp")
                    val wDef = deficit?.optInt("width_deficit", 0) ?: 0
                    val hDef = deficit?.optInt("height_deficit", 0) ?: 0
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
        File(outputPath).writeText(data.toString(2))
        println("[+] Audit JSON saved to: $outputPath")
    }

    if (assertTouch && data.optInt("touch_target_violations_count", 0) > 0) {
        return 1
    }

    return 0
}

fun cmdOverlay(
    device: String?,
    explicitPackage: String?,
    state: String,
    type: String
): Int {
    val pkg = explicitPackage ?: getActivePackage(device) ?: run {
        System.err.println("[-] Error: Unable to detect active application package.")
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

fun cmdCapture(
    device: String?,
    explicitPackage: String?,
    outputPath: String,
    keepOverlays: Boolean
): Int {
    val pkg = explicitPackage ?: getActivePackage(device) ?: run {
        System.err.println("[-] Error: Unable to detect active application package.")
        return 1
    }

    // Turn overlays ON
    runAdb(listOf("shell", "am", "broadcast", "-a", "com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_ON", "-p", pkg), device)
    runAdb(listOf("shell", "am", "broadcast", "-a", "com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_ON", "-p", pkg), device)
    Thread.sleep(500)

    // Capture screenshot via adb exec-out screencap -p
    val cmd = mutableListOf("adb")
    if (!device.isNullOrBlank()) {
        cmd.addAll(listOf("-s", device))
    }
    cmd.addAll(listOf("exec-out", "screencap", "-p"))

    val process = ProcessBuilder(cmd).start()
    val outputFile = File(outputPath)
    FileOutputStream(outputFile).use { out ->
        process.inputStream.copyTo(out)
    }
    val exitCode = process.waitFor()

    if (exitCode == 0 && outputFile.length() > 0) {
        println("[+] Annotated layout screenshot captured: $outputPath")
    } else {
        System.err.println("[-] Error capturing screenshot: ${process.errorStream.bufferedReader().readText()}")
        return 1
    }

    // Revert overlays unless keeping
    if (!keepOverlays) {
        runAdb(listOf("shell", "am", "broadcast", "-a", "com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_OFF", "-p", pkg), device)
        runAdb(listOf("shell", "am", "broadcast", "-a", "com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_OFF", "-p", pkg), device)
    }

    return 0
}

fun printUsage() {
    println("""
        Usage: audit_layout.main.kts [options] <command> [command-options]

        Commands:
          audit       Run layout & touch target audit on current screen
          overlay     Toggle or set visual inspection overlays (on/off)
          capture     Enable overlays, capture annotated screenshot, and revert

        Global Options:
          -s, --device <serial>   Specific adb device serial
          -p, --package <pkg>     Target package name (auto-detected if omitted)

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

fun runCli(rawArgs: List<String>): Int {
    if (rawArgs.isEmpty() || rawArgs.contains("-h") || rawArgs.contains("--help")) {
        printUsage()
        return 0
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
        System.err.println("[-] Error: No command specified.")
        printUsage()
        return 1
    }

    return when (command.lowercase()) {
        "audit" -> {
            var asJson = false
            var outputPath: String? = null
            var assertTouch = false

            var cIdx = 0
            while (cIdx < commandArgs.size) {
                when (val cArg = commandArgs[cIdx]) {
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
        else -> {
            System.err.println("[-] Error: Unknown command '$command'.")
            printUsage()
            1
        }
    }
}

exitProcess(runCli(args.toList()))
