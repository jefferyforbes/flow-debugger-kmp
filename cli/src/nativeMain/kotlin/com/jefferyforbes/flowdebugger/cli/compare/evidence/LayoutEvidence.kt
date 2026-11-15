@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.cli.compare.evidence

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.compare.CompareSpec
import com.jefferyforbes.flowdebugger.cli.compare.record.Adb
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbAuditClient
import com.orion.nativeio.fs.PlatformFileSystem
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.posix.fflush
import platform.posix.fputs
import platform.posix.stderr

/** Captures layout audit JSON after a step and summarizes before/after deltas. */
object LayoutEvidence {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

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
        val explicitPkg = spec.packageName?.takeIf { it.isNotBlank() }
        val pkg = if (explicitPkg != null) {
            if (!CliPlatformUtils.isValidPackageName(explicitPkg)) {
                warn("Invalid packageName '${explicitPkg}' in CompareSpec; skipping layout audit.")
                return null
            }
            explicitPkg
        } else {
            client.resolveActivePackage() ?: return null
        }

        val payload = client.captureAuditJson(pkg, minTouchTargetDp) ?: return null
        val trimmed = payload.trim()
        val obj = parseJsonObjectOrNull(trimmed) ?: return null
        val parentDir = outputPath.substringBeforeLast('/', "")
        if (parentDir.isNotEmpty() && !CompareFiles.fileExists(parentDir) && !PlatformFileSystem.mkdirs(parentDir)) {
            warn("Failed to create layout output directory '$parentDir'.")
            return null
        }
        if (!CompareFiles.write(outputPath, trimmed)) {
            warn("Failed to write layout audit JSON to '$outputPath'.")
            return null
        }
        return obj["touch_target_violations_count"]?.jsonPrimitive?.intOrNull ?: 0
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
        return parseJsonObjectOrNull(text)
    }

    private fun parseJsonObjectOrNull(text: String): JsonObject? = try {
        json.parseToJsonElement(text).jsonObject
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun warn(message: String) {
        fputs("[!] Warning: $message\n", stderr)
        fflush(stderr)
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
