package com.jefferyforbes.flowdebugger.cli.compare.evidence

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Captures `flow_debugger audit --json` after a step and summarizes before/after deltas. */
object LayoutEvidence {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun layoutPath(outputDir: String, mode: String, index: Int): String =
        "$outputDir/step_${mode}_$index.layout.json"

    /**
     * Runs the audit CLI and writes step_<mode>_<N>.layout.json.
     * Returns the touch-target violation count, or null when the audit could not run.
     * With [assertTouch], a non-zero count is reported as a failure by the caller.
     */
    fun capture(outputDir: String, mode: String, index: Int, packageName: String?, device: String?): Int? {
        val exe = ToolLocator.find("flow_debugger") ?: return null
        val argv = mutableListOf(exe)
        if (!device.isNullOrBlank()) argv += listOf("--device", device)
        if (!packageName.isNullOrBlank()) argv += listOf("--package", packageName)
        argv += listOf("audit", "--json")
        val res = ArgvProcess.run(argv)
        val payload = res.output.substring(res.output.indexOf('{').coerceAtLeast(0))
        if (!res.ok && !payload.startsWith("{")) return null
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return null
        CompareFiles.write(layoutPath(outputDir, mode, index), payload)
        return obj["touch_target_violations_count"]?.jsonPrimitive?.intOrNull ?: 0
    }

    fun summarize(outputDir: String, index: Int): StepEvidence {
        val before = load(layoutPath(outputDir, "before", index))
        val after = load(layoutPath(outputDir, "after", index))
        val bBounds = bounds(before)
        val aBounds = bounds(after)
        val common = bBounds.keys.intersect(aBounds.keys)
        val changed = common.count { bBounds[it] != aBounds[it] }
        return StepEvidence(violations(before), violations(after), changed, common.size)
    }

    private fun load(path: String): JsonObject? {
        val text = CompareFiles.read(path) ?: return null
        return runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
    }

    private fun violations(o: JsonObject?): Int? =
        o?.get("touch_target_violations_count")?.jsonPrimitive?.intOrNull

    private fun bounds(o: JsonObject?): Map<String, Pair<Int, Int>> {
        val out = mutableMapOf<String, Pair<Int, Int>>()
        o?.get("interactive_elements")?.jsonArray?.forEach {
            val e = it.jsonObject
            val id = e["id"]?.jsonPrimitive?.content ?: return@forEach
            val w = e["width_dp"]?.jsonPrimitive?.intOrNull ?: return@forEach
            val h = e["height_dp"]?.jsonPrimitive?.intOrNull ?: return@forEach
            out[id] = w to h
        }
        return out
    }
}
