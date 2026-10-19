package com.jefferyforbes.flowdebugger.cli.compare

import com.jefferyforbes.flowdebugger.cli.compare.compose.ComposeStage
import com.jefferyforbes.flowdebugger.cli.compare.record.JourneyRecorder
import com.jefferyforbes.flowdebugger.cli.compare.render.RenderStage

/** Dispatcher for: compare <record|render|compose|all> --config spec.json [--skip-record] [--serial X]. */
internal object CompareCommand {
    private val VALID_SUBCOMMANDS = setOf("record", "render", "compose", "all")

    fun run(args: List<String>, deviceFromGlobal: String?): Int {
        val sub = args.firstOrNull { !it.startsWith("-") }
        val config = extractFlagValue(args, "--config")
        val serial = extractFlagValue(args, "--serial") ?: deviceFromGlobal
        if (sub !in VALID_SUBCOMMANDS || config == null) {
            println("Usage: flow_debugger compare <record|render|compose|all> --config spec.json [--skip-record] [--serial X]")
            return 1
        }
        return executeStages(sub, config, serial, args)
    }

    private fun extractFlagValue(args: List<String>, flag: String): String? {
        val idx = args.indexOf(flag)
        return if (idx >= 0) args.getOrNull(idx + 1) else null
    }

    private fun executeStages(sub: String?, config: String, serial: String?, args: List<String>): Int {
        return try {
            val spec = CompareSpec.load(config, serial)
            runSelectedStages(sub, spec, args)
            println("[SUCCESS] Pipeline step complete.")
            0
        } catch (e: Exception) {
            println("[-] compare failed: ${e.message}")
            1
        }
    }

    private fun runSelectedStages(sub: String?, spec: CompareSpec, args: List<String>) {
        if (shouldRecord(sub, args)) {
            JourneyRecorder.run(spec, listOf("baseline", "refreshed"), args.contains("--assert-touch"))
        }
        if (sub == "render" || sub == "all") {
            RenderStage.run(spec)
        }
        if (sub == "compose" || sub == "all") {
            ComposeStage.run(spec)
        }
    }

    private fun shouldRecord(sub: String?, args: List<String>): Boolean {
        return sub == "record" || (sub == "all" && !args.contains("--skip-record"))
    }
}
