package com.jefferyforbes.flowdebugger.cli.compare

import com.jefferyforbes.flowdebugger.cli.compare.compose.ComposeStage
import com.jefferyforbes.flowdebugger.cli.compare.record.JourneyRecorder
import com.jefferyforbes.flowdebugger.cli.compare.render.RenderStage

/** Dispatcher for: compare <record|render|compose|all> --config spec.json [--skip-record] [--serial X]. */
internal object CompareCommand {
    private val VALID_SUBCOMMANDS = setOf("record", "render", "compose", "all")

    fun run(args: List<String>, deviceFromGlobal: String?): Int {
        if (args.isEmpty() || args.contains("-h") || args.contains("--help")) {
            printUsage()
            return 0
        }

        var sub: String? = null
        var config: String? = null
        var serial: String? = deviceFromGlobal
        var skipRecord = false
        var assertTouch = false

        var i = 0
        while (i < args.size) {
            when (val arg = args[i]) {
                "-c", "--config" -> {
                    config = args.getOrNull(i + 1)
                    i += 2
                }
                "-s", "--serial" -> {
                    serial = args.getOrNull(i + 1)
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
                else -> {
                    if (!arg.startsWith("-") && sub == null && arg in VALID_SUBCOMMANDS) {
                        sub = arg
                    }
                    i++
                }
            }
        }

        if (sub == null || config == null) {
            println("[-] Error: Missing subcommand or --config spec.json")
            printUsage()
            return 1
        }
        return executeStages(sub, config, serial, skipRecord, assertTouch)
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
              -h, --help             Display this help message
        """.trimIndent())
    }

    private fun executeStages(
        sub: String,
        config: String,
        serial: String?,
        skipRecord: Boolean,
        assertTouch: Boolean
    ): Int {
        return try {
            val spec = CompareSpec.load(config, serial)
            runSelectedStages(sub, spec, skipRecord, assertTouch)
            println("[SUCCESS] Pipeline step complete.")
            0
        } catch (e: Exception) {
            println("[-] compare failed: ${e.message}")
            1
        }
    }

    private fun runSelectedStages(
        sub: String,
        spec: CompareSpec,
        skipRecord: Boolean,
        assertTouch: Boolean
    ) {
        if (sub == "record" || (sub == "all" && !skipRecord)) {
            JourneyRecorder.run(spec, listOf("baseline", "refreshed"), assertTouch)
        }
        if (sub == "render" || sub == "all") {
            RenderStage.run(spec)
        }
        if (sub == "compose" || sub == "all") {
            ComposeStage.run(spec)
        }
    }
}
