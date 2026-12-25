package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationSpec
import com.jefferyforbes.flowdebugger.cli.capture.CaptureCommandOptions
import com.jefferyforbes.flowdebugger.cli.compare.CompareCommand
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlBaselineDiff
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlCommand
import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlin.concurrent.Volatile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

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

    internal data class AuditCommandConfig(
        val asJson: Boolean,
        val outputPath: String?,
        val assertTouch: Boolean,
        val minTouchTargetDp: Int = 48,
        val assertDefects: Boolean = false,
        val baselinePath: String? = null,
        val format: String = if (asJson) "json" else "text"
    )

    internal data class OverlayCommandConfig(
        val state: String,
        val type: String,
        val minTouchTargetDp: Int = 48
    )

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

    internal fun JsonObject.strField(key: String, default: String): String =
        SafeJson.strOrNull(this[key]) ?: default

    internal fun JsonObject.intField(key: String, default: Int): Int =
        SafeJson.intOrNull(this[key]) ?: default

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

    // Delegating facades preserving existing internal call sites & unit test entry points
    internal fun cmdAudit(device: String?, explicitPackage: String?, config: AuditCommandConfig): Int =
        CliAuditHandler.cmdAudit(device, explicitPackage, config)

    internal fun processAuditJson(rawJson: String, config: AuditCommandConfig): Int =
        CliAuditHandler.processAuditJson(rawJson, config)

    internal fun formatHumanAuditLines(obj: JsonObject): List<String> =
        CliAuditHandler.formatHumanAuditLines(obj)

    internal fun printHumanAuditReport(obj: JsonObject) =
        CliAuditHandler.printHumanAuditReport(obj)

    internal fun printAuditViolationsList(obj: JsonObject, targetThreshold: Int = 48) =
        CliAuditHandler.printAuditViolationsList(obj, targetThreshold)

    internal fun printSingleViolationElement(elem: JsonObject) =
        CliAuditHandler.printSingleViolationElement(elem)

    internal fun saveAuditOutputIfRequested(outputPath: String?, formattedJson: String, asJson: Boolean): Boolean =
        CliAuditHandler.saveAuditOutputIfRequested(outputPath, formattedJson, asJson)

    internal fun cmdOverlay(device: String?, explicitPackage: String?, config: OverlayCommandConfig): Int =
        CliOverlayCaptureHandler.cmdOverlay(device, explicitPackage, config)

    internal fun queryOverlayStates(pkg: String, device: String?): Pair<Boolean, Boolean>? =
        CliOverlayCaptureHandler.queryOverlayStates(pkg, device)

    internal fun determineOverlayRestorationActions(priorStates: Pair<Boolean, Boolean>?): Pair<String, String>? =
        CliOverlayCaptureHandler.determineOverlayRestorationActions(priorStates)

    internal fun restoreOverlayStates(pkg: String, device: String?, priorStates: Pair<Boolean, Boolean>?) =
        CliOverlayCaptureHandler.restoreOverlayStates(pkg, device, priorStates)

    internal fun cmdCapture(device: String?, explicitPackage: String?, options: CaptureCommandOptions): Int =
        CliOverlayCaptureHandler.cmdCapture(device, explicitPackage, options)

    internal fun applyRequestedCaptureOverlays(pkg: String, device: String?, options: CaptureCommandOptions) =
        CliOverlayCaptureHandler.applyRequestedCaptureOverlays(pkg, device, options)

    internal fun finalizeCapturedScreenshot(pkg: String, device: String?, options: CaptureCommandOptions): Int =
        CliOverlayCaptureHandler.finalizeCapturedScreenshot(pkg, device, options)

    internal fun resolveAnnotationSpecAgainstDevice(
        pkg: String,
        device: String?,
        spec: CaptureAnnotationSpec,
        minTouchTargetDp: Int = 48
    ): CaptureAnnotationSpec =
        CliOverlayCaptureHandler.resolveAnnotationSpecAgainstDevice(pkg, device, spec, minTouchTargetDp)

    internal fun cmdPush(device: String?, explicitPackage: String?, filePath: String?): Int =
        CliPlaybackCommandHandler.cmdPush(device, explicitPackage, filePath)

    internal fun fetchStatusObject(pkg: String, device: String?): JsonObject? =
        CliPlaybackCommandHandler.fetchStatusObject(pkg, device)

    internal fun cmdStatus(device: String?, explicitPackage: String?, asJson: Boolean): Int =
        CliPlaybackCommandHandler.cmdStatus(device, explicitPackage, asJson)

    internal fun printFallbackStatus(pkg: String, asJson: Boolean) =
        CliPlaybackCommandHandler.printFallbackStatus(pkg, asJson)

    internal fun printHumanStatusReport(pkg: String, statusJson: String) =
        CliPlaybackCommandHandler.printHumanStatusReport(pkg, statusJson)

    internal fun formatParsedStatusLines(root: JsonObject): List<String> =
        CliPlaybackCommandHandler.formatParsedStatusLines(root)

    internal fun printParsedStatusFields(root: JsonObject) =
        CliPlaybackCommandHandler.printParsedStatusFields(root)

    internal fun dispatchAuditCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int =
        CliAuditHandler.dispatchAuditCommand(device, targetPackage, commandArgs)

    internal fun dispatchOverlayCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int =
        CliOverlayCaptureHandler.dispatchOverlayCommand(device, targetPackage, commandArgs)

    internal fun dispatchCaptureCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int =
        CliOverlayCaptureHandler.dispatchCaptureCommand(device, targetPackage, commandArgs)

    internal fun dispatchDelayCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int =
        CliPlaybackCommandHandler.dispatchDelayCommand(device, targetPackage, commandArgs)

    internal fun dispatchPresetCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int =
        CliPlaybackCommandHandler.dispatchPresetCommand(device, targetPackage, commandArgs)

    internal fun dispatchSimplePlaybackCommand(command: String, device: String?, targetPackage: String?): Int? =
        CliPlaybackCommandHandler.dispatchSimplePlaybackCommand(command, device, targetPackage)

    internal fun buildStateToggleBroadcastArgs(commandArgs: List<String>): List<String>? =
        BroadcastArgBuilders.buildStateToggleArgs(commandArgs)

    internal fun buildScenarioBroadcastArgs(commandArgs: List<String>): List<String>? =
        BroadcastArgBuilders.buildScenarioArgs(commandArgs)

    internal fun buildDispatchStepBroadcastArgs(commandArgs: List<String>): List<String>? =
        BroadcastArgBuilders.buildDispatchStepArgs(commandArgs)

    internal fun dispatchStateToggleCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int =
        CliPlaybackCommandHandler.dispatchStateToggleCommand(device, targetPackage, commandArgs)

    internal fun dispatchScenarioCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int =
        CliPlaybackCommandHandler.dispatchScenarioCommand(device, targetPackage, commandArgs)

    internal fun dispatchStepCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int =
        CliPlaybackCommandHandler.dispatchStepCommand(device, targetPackage, commandArgs)

    internal fun dispatchClearTogglesCommand(device: String?, targetPackage: String?): Int =
        CliPlaybackCommandHandler.dispatchClearTogglesCommand(device, targetPackage)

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
              doctor                 Evaluate app-registered diagnostics and HTTP/exception health
              restart                Cold-restart Android app, reconnect DevServer, and assert state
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
        "doctor" to "doctor",
        "restart" to "restart",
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
        "doctor" to { d, p, args -> DoctorCommand.run(d, p, args) },
        "restart" to { d, p, args -> RestartCommand.run(d, p, args) },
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
        val devServerRunner = CliDevServerBridge.createCrawlRunnerIfRemoteDriver(driverModeOverride, device, targetPackage)
        if (devServerRunner != null) {
            val resolvedPkg = resolveCrawlPackage(targetPackage, device) ?: "devserver.app"
            return CrawlCommand.runWithRunner(commandArgs, device, resolvedPkg, devServerRunner)
        }
        if (driverModeOverride == "devserver") return 1
        val effectiveDevice = resolveTargetDevice(device)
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
        if (driverModeOverride == "simctl") return null
        return DevServerClient.lastAndroidPackageFor(effectiveDevice)
            ?: effectiveDevice?.takeIf { it.isNotBlank() }?.let(::getActivePackage)
    }
}
