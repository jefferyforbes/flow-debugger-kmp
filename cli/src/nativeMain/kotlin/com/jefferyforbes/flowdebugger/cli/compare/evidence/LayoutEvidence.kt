package com.jefferyforbes.flowdebugger.cli.compare.evidence

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.compare.record.Adb
import com.jefferyforbes.flowdebugger.cli.compare.record.Proc
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Captures layout audit JSON after a step and summarizes before/after deltas. */
object LayoutEvidence {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private const val AUDIT_ACTION = "com.jefferyforbes.flowdebugger.AUDIT_LAYOUT"

    fun layoutPath(outputDir: String, mode: String, index: Int): String =
        "$outputDir/step_${mode}_$index.layout.json"

    /**
     * Runs the audit broadcast in-process with Adb and writes step_<mode>_<N>.layout.json.
     * Returns the touch-target violation count, or null when the audit could not run.
     * With [assertTouch], a non-zero count is reported as a failure by the caller.
     */
    fun capture(
        outputDir: String,
        mode: String,
        index: Int,
        packageName: String?,
        device: String?,
        minTouchTargetDp: Int = 48
    ): Int? {
        val adb = Adb(device)
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: resolveActivePackage(adb) ?: return null

        adb.run("logcat", "-c")
        adb.run("shell", "run-as", pkg, "rm", "-f", "files/layout_audit.json")
        adb.run("shell", "rm", "-f", "/sdcard/Android/data/$pkg/files/layout_audit.json", "/data/local/tmp/layout_audit.json")

        val broadcastArgs = mutableListOf("shell", "am", "broadcast", "-a", AUDIT_ACTION, "-p", pkg)
        if (minTouchTargetDp != 48) {
            broadcastArgs.addAll(listOf("--ei", "min_touch_target", minTouchTargetDp.toString()))
        }
        adb.run(*broadcastArgs.toTypedArray())

        var payload: String? = null
        repeat(20) {
            Proc.sleepMs(50)
            val candidate = pullAuditJson(adb, pkg)
            if (candidate != null) {
                payload = candidate
                return@repeat
            }
        }
        val nonNullPayload = payload ?: return null
        val trimmed = nonNullPayload.trim()
        val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
        CompareFiles.write(layoutPath(outputDir, mode, index), trimmed)
        return obj["touch_target_violations_count"]?.jsonPrimitive?.intOrNull ?: 0
    }

    private val componentPackageRegex = Regex("""([a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+)/[a-zA-Z0-9_.]+""")

    private fun findWindowFocusPackage(adb: Adb): String? {
        val (code, output) = adb.capture("shell", "dumpsys", "window")
        if (code != 0 || output.isBlank()) return null
        for (line in output.lines()) {
            if (!line.contains("mCurrentFocus") && !line.contains("mFocusedApp")) continue
            val pkg = componentPackageRegex.find(line)?.groupValues?.get(1) ?: continue
            if (!pkg.startsWith("com.android.") && !pkg.startsWith("com.google.android.")) {
                return pkg
            }
        }
        return null
    }

    private fun findResumedActivityPackage(adb: Adb): String? {
        val (code, output) = adb.capture("shell", "dumpsys", "activity", "activities")
        if (code != 0 || output.isBlank()) return null
        for (line in output.lines()) {
            if (!line.contains("ResumedActivity")) continue
            val pkg = componentPackageRegex.find(line)?.groupValues?.get(1)
            if (pkg != null) return pkg
        }
        return null
    }

    private fun resolveActivePackage(adb: Adb): String? =
        findWindowFocusPackage(adb) ?: findResumedActivityPackage(adb)

    private fun pullFirstMatchingFile(adb: Adb, commandSets: List<List<String>>): String? {
        for (cmd in commandSets) {
            val res = adb.capture(*cmd.toTypedArray())
            if (res.first == 0 && isCompleteJson(res.second)) return res.second
        }
        return null
    }

    private fun pullAuditJson(adb: Adb, pkg: String): String? {
        val fileCommands = listOf(
            listOf("shell", "run-as", pkg, "cat", "files/layout_audit.json"),
            listOf("shell", "cat", "/sdcard/Android/data/$pkg/files/layout_audit.json"),
            listOf("shell", "cat", "/data/local/tmp/layout_audit.json")
        )
        pullFirstMatchingFile(adb, fileCommands)?.let { return it }

        val logcat = adb.capture("logcat", "-d", "-s", "FLOW_DEBUGGER_AUDIT:I")
        if (logcat.first == 0 && logcat.second.isNotBlank()) {
            val extracted = CliPlatformUtils.parseLogcatAuditOutput(logcat.second)
            if (extracted != null && isCompleteJson(extracted)) return extracted
        }
        return null
    }

    private fun isCompleteJson(candidate: String): Boolean {
        val trimmed = candidate.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return false
        return try {
            json.parseToJsonElement(trimmed)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun summarize(outputDir: String, index: Int): StepEvidence {
        val before = load(layoutPath(outputDir, "baseline", index))
            ?: load(layoutPath(outputDir, "before", index))
        val after = load(layoutPath(outputDir, "refreshed", index))
            ?: load(layoutPath(outputDir, "after", index))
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
