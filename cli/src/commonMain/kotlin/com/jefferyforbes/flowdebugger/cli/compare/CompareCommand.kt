package com.jefferyforbes.flowdebugger.cli.compare

import com.jefferyforbes.flowdebugger.cli.compare.model.CompareSpec
import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.compare.compose.ComposeStage
import com.jefferyforbes.flowdebugger.cli.compare.record.JourneyRecorder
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

    private fun parsePlatformMinTouchTarget(platform: String?): Int? = when (platform?.trim()?.lowercase()) {
        "android" -> 48
        "ios" -> 44
        "desktop", "macos", "web" -> 24
        else -> null
    }

    private fun parseOptions(args: List<String>, deviceFromGlobal: String?): Pair<CompareCliOptions?, String?> {
        var sub: String? = null
        var config: String? = null
        var serial: String? = deviceFromGlobal
        var skipRecord = false
        var assertTouch = false
        var minTouchTarget = 48

        var i = 0
        while (i < args.size) {
            when (val arg = args[i]) {
                "-c", "--config" -> {
                    val value = CliPlatformUtils.readNextFlagValue(args, i)
                        ?: return null to "Missing config file path after '$arg'."
                    config = value
                    i += 2
                }
                "-s", "--serial" -> {
                    val value = CliPlatformUtils.readNextFlagValue(args, i)
                        ?: return null to "Missing device serial after '$arg'."
                    serial = value
                    i += 2
                }
                "--skip-record" -> {
                    skipRecord = true
                    i++
                }
                "--assert-touch" -> {
                    assertTouch = true
                    i++
                }
                "--min-touch-target", "--target-dp" -> {
                    val raw = CliPlatformUtils.readNextFlagValue(args, i)
                        ?: return null to "Missing minimum touch target dp value after '$arg'."
                    val parsed = raw.toIntOrNull()
                    if (parsed == null || parsed <= 0) {
                        return null to "Invalid minimum touch target dp '$raw'. Must be a positive integer."
                    }
                    minTouchTarget = parsed
                    i += 2
                }
                "-P", "--platform" -> {
                    val raw = CliPlatformUtils.readNextFlagValue(args, i)
                        ?: return null to "Missing platform name after '$arg'."
                    val resolved = parsePlatformMinTouchTarget(raw)
                        ?: return null to "Unknown platform '$raw'. Valid platforms are: android (48dp), ios (44dp), desktop/web (24dp)."
                    minTouchTarget = resolved
                    i += 2
                }
                else -> {
                    if (arg.startsWith("-")) {
                        return null to "Unknown compare option '$arg'."
                    }
                    if (sub == null) {
                        if (arg !in VALID_SUBCOMMANDS) {
                            return null to "Unknown compare subcommand '$arg'."
                        }
                        sub = arg
                    } else {
                        return null to "Unexpected positional argument '$arg'."
                    }
                    i++
                }
            }
        }
        return CompareCliOptions(sub, config, serial, skipRecord, assertTouch, minTouchTarget) to null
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

        val (options, error) = parseOptions(args, deviceFromGlobal)
        if (error != null || options == null) {
            println("[-] Error: ${error ?: "Invalid compare options."}")
            printUsage()
            return 1
        }
        if (options.sub == null || options.config == null) {
            println("[-] Error: Missing subcommand or --config spec.json")
            printUsage()
            return 1
        }
        val effectiveOptions = if (options.sub == "record" || (options.sub == "all" && !options.skipRecord)) {
            options.copy(serial = deviceResolver(options.serial))
        } else {
            options
        }
        return executeStages(effectiveOptions)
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
