package com.jefferyforbes.flowdebugger.cli.compare

import com.jefferyforbes.flowdebugger.cli.compare.model.CompareSpec
import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.compare.compose.ComposeStage
import com.jefferyforbes.flowdebugger.cli.compare.record.JourneyRecorder
import com.jefferyforbes.flowdebugger.cli.compare.record.JourneyStepFailure
import com.jefferyforbes.flowdebugger.cli.compare.render.RenderStage

/** Dispatcher for: compare <record|render|compose|all> --config spec.json [--skip-record] [--serial X]. */
internal object CompareCommand {
    private val VALID_SUBCOMMANDS = setOf("record", "render", "compose", "all")

    private data class CompareCliOptions(
        val sub: String? = null,
        val config: String? = null,
        val serial: String? = null,
        val skipRecord: Boolean = false,
        val assertTouch: Boolean = false,
        val minTouchTarget: Int = 48
    )

    private class CompareOptionsState(
        var sub: String? = null,
        var config: String? = null,
        var serial: String? = null,
        var skipRecord: Boolean = false,
        var assertTouch: Boolean = false,
        var minTouchTarget: Int = 48
    ) {
        fun toOptions(): CompareCliOptions =
            CompareCliOptions(sub, config, serial, skipRecord, assertTouch, minTouchTarget)
    }

    private fun parsePlatformMinTouchTarget(platform: String?): Int? = when (platform?.trim()?.lowercase()) {
        "android" -> 48
        "ios" -> 44
        "desktop", "macos", "web" -> 24
        else -> null
    }

    private fun parseOptions(args: List<String>, deviceFromGlobal: String?): Pair<CompareCliOptions?, String?> {
        val state = CompareOptionsState(serial = deviceFromGlobal)
        var i = 0
        while (i < args.size) {
            val (advance, error) = parseOptionStep(args, i, state)
            if (error != null) return null to error
            i += advance
        }
        return state.toOptions() to null
    }

    private fun parseOptionStep(
        args: List<String>,
        index: Int,
        state: CompareOptionsState
    ): Pair<Int, String?> {
        val arg = args[index]
        return when (arg) {
            "--skip-record" -> {
                state.skipRecord = true
                1 to null
            }
            "--assert-touch" -> {
                state.assertTouch = true
                1 to null
            }
            "-c", "--config", "-s", "--serial", "--min-touch-target", "--target-dp", "-P", "--platform" ->
                parseValueFlagStep(arg, args, index, state)
            else -> 1 to applyPositionalOrUnknown(arg, state)
        }
    }

    private fun parseValueFlagStep(
        flag: String,
        args: List<String>,
        index: Int,
        state: CompareOptionsState
    ): Pair<Int, String?> {
        val raw = CliPlatformUtils.readNextFlagValue(args, index)
            ?: return 0 to missingFlagValueMessage(flag)
        val error = applyValueFlag(flag, raw, state)
        return 2 to error
    }

    private fun missingFlagValueMessage(flag: String): String = when (flag) {
        "-c", "--config" -> "Missing config file path after '$flag'."
        "-s", "--serial" -> "Missing device serial after '$flag'."
        "--min-touch-target", "--target-dp" -> "Missing minimum touch target dp value after '$flag'."
        else -> "Missing platform name after '$flag'."
    }

    private fun applyValueFlag(flag: String, raw: String, state: CompareOptionsState): String? = when (flag) {
        "-c", "--config" -> {
            state.config = raw
            null
        }
        "-s", "--serial" -> {
            state.serial = raw
            null
        }
        "--min-touch-target", "--target-dp" -> {
            val parsed = raw.toIntOrNull()?.takeIf { it > 0 }
                ?: return "Invalid minimum touch target dp '$raw'. Must be a positive integer."
            state.minTouchTarget = parsed
            null
        }
        else -> {
            val resolved = parsePlatformMinTouchTarget(raw)
                ?: return "Unknown platform '$raw'. Valid platforms are: android (48dp), ios (44dp), desktop/web (24dp)."
            state.minTouchTarget = resolved
            null
        }
    }

    private fun applyPositionalOrUnknown(arg: String, state: CompareOptionsState): String? {
        if (arg.startsWith("-")) return "Unknown compare option '$arg'."
        if (state.sub != null) return "Unexpected positional argument '$arg'."
        if (arg !in VALID_SUBCOMMANDS) return "Unknown compare subcommand '$arg'."
        state.sub = arg
        return null
    }

    fun run(
        args: List<String>,
        deviceFromGlobal: String?,
        deviceResolver: (String?) -> String? = { it }
    ): Int {
        if (args.isEmpty() || args.contains("-h") || args.contains("--help")) {
            printUsage()
            return 0
        }
        val options = parseAndValidateOptions(args, deviceFromGlobal) ?: return 1
        val effectiveOptions = resolveSerialIfRecording(options, deviceResolver)
        return executeStages(effectiveOptions)
    }

    private fun parseAndValidateOptions(args: List<String>, deviceFromGlobal: String?): CompareCliOptions? {
        val (options, error) = parseOptions(args, deviceFromGlobal)
        if (error != null || options == null) {
            println("[-] Error: ${error ?: "Invalid compare options."}")
            printUsage()
            return null
        }
        if (options.sub == null || options.config == null) {
            println("[-] Error: Missing subcommand or --config spec.json")
            printUsage()
            return null
        }
        return options
    }

    private fun resolveSerialIfRecording(
        options: CompareCliOptions,
        deviceResolver: (String?) -> String?
    ): CompareCliOptions {
        val needsDevice = options.sub == "record" || (options.sub == "all" && !options.skipRecord)
        return if (needsDevice) options.copy(serial = deviceResolver(options.serial)) else options
    }

    fun printUsage() {
        println("""
            Usage: flow_debugger compare <record|render|compose|all> --config <spec.json> [options]

            Stages:
              record                 Capture device screenshots/recordings per step
              render                 Render base canvas and per-step transparent overlays
              compose                Synthesize side-by-side MP4 comparison video via FFmpeg
              all                    Run full end-to-end comparison pipeline

            Options:
              -c, --config <file>    Path to comparison spec JSON (required)
              -s, --serial <serial>  Target ADB device serial (overrides global / spec serial)
              --skip-record          Skip ADB recording in 'all' stage (use existing frames)
              --assert-touch         Fail immediately if touch target violations occur
              --min-touch-target <dp> Minimum touch target threshold in dp (default: 48)
              -P, --platform <name>  Platform preset: 'android' (48dp), 'ios' (44dp), 'desktop'/'web' (24dp)
              -h, --help             Display this help message
        """.trimIndent())
    }

    private fun executeStages(options: CompareCliOptions): Int {
        return try {
            val spec = CompareSpec.load(options.config!!, options.serial)
            runSelectedStages(spec, options)
            println("[SUCCESS] Pipeline step complete.")
            0
        } catch (e: JourneyStepFailure) {
            println("[-] compare step failed [${e.kind}]: ${e.message}")
            if (e.kind == JourneyStepFailure.FailureKind.OCCLUDED || e.kind == JourneyStepFailure.FailureKind.INPUT_REJECTED) 2 else 1
        } catch (e: Exception) {
            println("[-] compare failed: ${e.message}")
            1
        }
    }

    private fun runSelectedStages(spec: CompareSpec, options: CompareCliOptions) {
        val sub = options.sub
        if (sub == "record" || (sub == "all" && !options.skipRecord)) {
            JourneyRecorder.run(spec, listOf("baseline", "refreshed"), options.assertTouch, options.minTouchTarget)
        }
        if (sub == "render" || sub == "all") {
            RenderStage.run(spec)
        }
        if (sub == "compose" || sub == "all") {
            ComposeStage.run(spec)
        }
    }
}
