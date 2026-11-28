package com.jefferyforbes.flowdebugger.cli.compare.evidence

import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.compare.model.CompareSpec
import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.orion.nativeio.fs.PlatformFileSystem
import kotlinx.serialization.json.JsonObject

/** Captures layout audit JSON after a step and summarizes before/after deltas. */
object LayoutEvidence {

    fun layoutPath(outputDir: String, mode: String, index: Int): String =
        "$outputDir/step_${mode}_$index.layout.json"

    /**
     * Runs the audit broadcast in-process with Adb and writes step_<mode>_<N>.layout.json.
     * Returns the touch-target violation count, or null when the audit could not run.
     */
    internal fun capture(
        spec: CompareSpec,
        mode: String,
        index: Int,
        minTouchTargetDp: Int = 48
    ): Int? = captureWithClient(
        client = AdbAuditClient(Adb(spec.serial)),
        spec = spec,
        outputPath = layoutPath(spec.outputDir, mode, index),
        minTouchTargetDp = minTouchTargetDp
    )

    /** Testable audit capture seam accepting an injected [AdbAuditClient]. */
    internal fun captureWithClient(
        client: AdbAuditClient,
        spec: CompareSpec,
        outputPath: String,
        minTouchTargetDp: Int = 48
    ): Int? {
        val pkg = resolveTargetPackage(client, spec) ?: return null
        val payload = client.captureAuditJson(pkg, minTouchTargetDp) ?: return null
        val trimmed = payload.trim()
        val obj = SafeJson.parseObjectOrNull(trimmed) ?: return null
        if (!writeAuditPayload(outputPath, trimmed)) return null
        return SafeJson.intOrNull(obj["touch_target_violations_count"]) ?: 0
    }

    private fun resolveTargetPackage(client: AdbAuditClient, spec: CompareSpec): String? {
        val explicitPkg = spec.packageName?.takeIf { it.isNotBlank() } ?: return client.resolveActivePackage()
        if (!CliPlatformUtils.isValidPackageName(explicitPkg)) {
            warn("Invalid packageName '$explicitPkg' in CompareSpec; skipping layout audit.")
            return null
        }
        return explicitPkg
    }

    private fun writeAuditPayload(outputPath: String, trimmedPayload: String): Boolean {
        val parentDir = outputPath.substringBeforeLast('/', "")
        if (parentDir.isNotEmpty() && !CompareFiles.fileExists(parentDir) && !PlatformFileSystem.mkdirs(parentDir)) {
            warn("Failed to create layout output directory '$parentDir'.")
            return false
        }
        if (!CompareFiles.write(outputPath, trimmedPayload)) {
            warn("Failed to write layout audit JSON to '$outputPath'.")
            return false
        }
        return true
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
        return SafeJson.parseObjectOrNull(text)
    }

    private fun warn(message: String) {
        CliRuntime.printStderr("[!] Warning: $message")
    }

    private fun violations(o: JsonObject?): Int? =
        SafeJson.intOrNull(o?.get("touch_target_violations_count"))

    private fun bounds(o: JsonObject?): Map<String, Pair<Int, Int>> {
        val out = mutableMapOf<String, Pair<Int, Int>>()
        SafeJson.arrayOrNull(o?.get("interactive_elements"))?.forEach { item ->
            val e = SafeJson.objOrNull(item) ?: return@forEach
            val id = SafeJson.strOrNull(e["id"]) ?: return@forEach
            val w = SafeJson.intOrNull(e["width_dp"]) ?: return@forEach
            val h = SafeJson.intOrNull(e["height_dp"]) ?: return@forEach
            out[id] = w to h
        }
        return out
    }
}
