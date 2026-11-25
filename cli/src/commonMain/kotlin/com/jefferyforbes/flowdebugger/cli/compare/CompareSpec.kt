package com.jefferyforbes.flowdebugger.cli.compare

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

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
    companion object {
        fun load(path: String, serialOverride: String?): CompareSpec {
            val text = CliRuntime.readFileBytes(path)?.decodeToString() ?: error("Cannot read spec $path")
            val obj = Json.parseToJsonElement(text).jsonObject
            val stepsCount = resolveStepsCount(obj)
            val captureMode = resolveCaptureMode(obj["capture_mode"]?.jsonPrimitive?.contentOrNull)

            return CompareSpec(
                raw = obj,
                outputDir = obj["output_dir"]?.jsonPrimitive?.contentOrNull ?: "./build/reports/ui_comparison",
                packageName = obj["package"]?.jsonPrimitive?.contentOrNull,
                activity = obj["activity"]?.jsonPrimitive?.contentOrNull,
                stepsCount = stepsCount,
                stepDuration = obj["step_duration"]?.jsonPrimitive?.doubleOrNull ?: 8.0,
                stepCommands = obj["step_commands"]?.jsonArray?.map { it.jsonPrimitive.content },
                serial = serialOverride ?: obj["serial"]?.jsonPrimitive?.contentOrNull,
                startBroadcast = obj["start_broadcast"]?.jsonPrimitive?.contentOrNull,
                setupDevice = obj["setup_device"]?.jsonPrimitive?.booleanOrNull ?: true,
                screenSize = obj["screen_size"]?.jsonPrimitive?.contentOrNull ?: "1080x1920",
                screenDensity = obj["screen_density"]?.jsonPrimitive?.contentOrNull ?: "180",
                flow = parseFlowSpec(obj),
                captureMode = captureMode
            )
        }

        private fun parseFlowSpec(obj: JsonObject): FlowSpec? {
            val flowObj = obj["flow"]?.jsonObject ?: return null
            val id = flowObj["id"]?.jsonPrimitive?.content ?: return null
            val flowsJson = flowObj["flows_json"]?.jsonPrimitive?.content ?: return null
            return FlowSpec(id, flowsJson)
        }

        private fun resolveStepsCount(obj: JsonObject): Int {
            val explicit = obj["steps_count"]?.jsonPrimitive?.doubleOrNull?.toInt()
            if (explicit != null) return explicit
            val steps = obj["steps"]?.jsonArray?.size ?: 0
            return steps.coerceAtLeast(2)
        }

        private fun resolveCaptureMode(raw: String?): String {
            val cap = raw ?: "stills"
            require(cap == "stills" || cap == "screenrecord") { "capture_mode must be stills|screenrecord" }
            return cap
        }
    }
}
