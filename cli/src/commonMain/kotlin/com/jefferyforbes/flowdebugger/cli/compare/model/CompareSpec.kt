package com.jefferyforbes.flowdebugger.cli.compare.model

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlinx.serialization.json.JsonObject

/** Parsed comparison spec; [raw] keeps the full JSON for render/compose stages. */
internal data class CompareSpec(
    val raw: JsonObject,
    val outputDir: String,
    val packageName: String?,
    val activity: String?,
    val stepsCount: Int,
    val stepDuration: Double,
    val stepCommands: List<String>?,
    val serial: String?,
    val startBroadcast: String?,
    val setupDevice: Boolean,
    val screenSize: String?,
    val screenDensity: String?,
    val flow: FlowSpec?,
    val captureMode: String
) {
    init {
        require(stepsCount >= 1) { "steps_count must be >= 1 (was $stepsCount)" }
        require(stepDuration.isFinite() && stepDuration >= 0.2) {
            "step_duration must be finite and >= 0.2 (was $stepDuration)"
        }
    }

    companion object {
        fun load(path: String, serialOverride: String?): CompareSpec {
            val text = CliRuntime.readFileBytes(path)?.decodeToString() ?: error("Cannot read spec $path")
            val obj = SafeJson.parseObjectOrNull(text) ?: error("Invalid compare spec JSON object: $path")
            val stepsCount = resolveStepsCount(obj)
            val captureMode = resolveCaptureMode(SafeJson.strOrNull(obj["capture_mode"]))

            return CompareSpec(
                raw = obj,
                outputDir = SafeJson.strOrNull(obj["output_dir"]) ?: "./build/reports/ui_comparison",
                packageName = SafeJson.strOrNull(obj["package"]),
                activity = SafeJson.strOrNull(obj["activity"]),
                stepsCount = stepsCount,
                stepDuration = SafeJson.doubleOrNull(obj["step_duration"]) ?: 8.0,
                stepCommands = SafeJson.arrayOrNull(obj["step_commands"])?.mapNotNull { SafeJson.strOrNull(it) },
                serial = serialOverride ?: SafeJson.strOrNull(obj["serial"]),
                startBroadcast = SafeJson.strOrNull(obj["start_broadcast"]),
                setupDevice = SafeJson.boolOrNull(obj["setup_device"]) ?: true,
                screenSize = SafeJson.strOrNull(obj["screen_size"]) ?: "1080x1920",
                screenDensity = SafeJson.strOrNull(obj["screen_density"]) ?: "180",
                flow = parseFlowSpec(obj),
                captureMode = captureMode
            )
        }

        private fun parseFlowSpec(obj: JsonObject): FlowSpec? {
            val flowObj = SafeJson.objOrNull(obj["flow"]) ?: return null
            val id = SafeJson.strOrNull(flowObj["id"]) ?: return null
            val flowsJson = SafeJson.strOrNull(flowObj["flows_json"]) ?: return null
            return FlowSpec(id, flowsJson)
        }

        private fun resolveStepsCount(obj: JsonObject): Int {
            val explicit = SafeJson.numberToIntOrNull(obj["steps_count"])
            if (explicit != null) return explicit
            val steps = SafeJson.arrayOrNull(obj["steps"])?.size ?: 0
            return steps.coerceAtLeast(2)
        }

        private fun resolveCaptureMode(raw: String?): String {
            val cap = raw ?: "stills"
            require(cap == "stills" || cap == "screenrecord") { "capture_mode must be stills|screenrecord" }
            return cap
        }
    }
}
