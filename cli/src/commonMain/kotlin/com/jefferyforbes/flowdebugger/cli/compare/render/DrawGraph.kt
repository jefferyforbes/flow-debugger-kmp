@file:OptIn(ExperimentalAtomicApi::class)

package com.jefferyforbes.flowdebugger.cli.compare.render

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.HostOs
import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * Accumulates ffmpeg drawbox/drawtext filters. Text is written to files and referenced via
 * textfile= so no filtergraph escaping of user text is needed.
 */
class DrawGraph(private val textDir: String, private val prefix: String) {
    private val filters = mutableListOf<String>()
    private val writtenTextFiles = mutableListOf<String>()
    private var textCount = 0

    init {
        CompareFiles.mkdirs(textDir)
    }

    fun fill(x: Int, y: Int, w: Int, h: Int, color: String) {
        val safeW = w.coerceAtLeast(1)
        val safeH = h.coerceAtLeast(1)
        filters += "drawbox=x=$x:y=$y:w=$safeW:h=$safeH:color=$color:t=fill:replace=1"
    }

    fun outline(x: Int, y: Int, w: Int, h: Int, color: String, thickness: Int) {
        val safeW = w.coerceAtLeast(1)
        val safeH = h.coerceAtLeast(1)
        val safeThickness = thickness.coerceAtLeast(1)
        filters += "drawbox=x=$x:y=$y:w=$safeW:h=$safeH:color=$color:t=$safeThickness:replace=1"
    }

    fun text(value: String, x: Int, y: Int, size: Int, color: String, bold: Boolean = false) {
        if (value.isEmpty()) return
        if (!ToolLocator.hasDrawtext()) {
            warnNoDrawtextOnce()
            return
        }
        val path = "$textDir/${prefix}_${textCount++}.txt"
        CompareFiles.write(path, value)
        writtenTextFiles += path
        val override = fontResolverOverride
        val font = if (override != null) override(bold) else resolveFont(bold)
        val fontParam = if (font != null) "fontfile=${escapeFilterOptionValue(font)}:" else ""
        val escapedPath = escapeFilterOptionValue(path)
        filters += "drawtext=${fontParam}textfile=$escapedPath:x=$x:y=$y:fontsize=$size:fontcolor=$color"
    }

    fun build(): String = filters.joinToString(",").ifEmpty { "null" }

    fun cleanup() {
        for (path in writtenTextFiles) {
            CliRuntime.removeFile(path)
        }
        writtenTextFiles.clear()
        CliRuntime.removeDir(textDir)
    }

    companion object {
        @Volatile
        private var hasWarned = false
        private val nextTextDirSeq = AtomicLong(0L)

        @Volatile
        internal var fontResolverOverride: ((Boolean) -> String?)? = null

        internal fun resetForTesting() {
            hasWarned = false
            fontResolverOverride = null
        }

        internal fun escapeFilterOptionValue(raw: String): String {
            val level1 = raw
                .replace("\\", "\\\\")
                .replace(":", "\\:")
                .replace("'", "\\'")
            return "'" + level1.replace("'", "'\\''") + "'"
        }

        internal fun allocateTempTextDir(prefix: String = "flow_debugger_text_"): String {
            val tempRoot = CliPlatformUtils.resolveTempDir()
            val pid = CliRuntime.processId()
            val base = if (tempRoot == "/" || (CliRuntime.hostOs == HostOs.WINDOWS && tempRoot.endsWith("\\"))) {
                tempRoot
            } else {
                "$tempRoot/"
            }
            var candidate: String
            do {
                val seq = nextTextDirSeq.incrementAndFetch()
                candidate = "$base$prefix${pid}_$seq"
            } while (CliRuntime.fileExists(candidate))
            val created = PlatformFileSystem.mkdirs(candidate)
            check(created) { "Failed to create directory: $candidate" }
            return candidate
        }

        private fun warnNoDrawtextOnce() {
            if (!hasWarned) {
                hasWarned = true
                println("[!] Note: ffmpeg build does not have drawtext filter enabled; rendering layout frames without typography overlay.")
            }
        }

        internal fun resolveFont(bold: Boolean): String? {
            val candidates = if (bold) {
                listOf(
                    "/System/Library/Fonts/Supplemental/Arial Bold.ttf",
                    "/Library/Fonts/Arial Bold.ttf",
                    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
                    "/System/Library/Fonts/Helvetica.ttc"
                )
            } else {
                listOf(
                    "/System/Library/Fonts/Supplemental/Arial.ttf",
                    "/Library/Fonts/Arial.ttf",
                    "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
                    "/System/Library/Fonts/Helvetica.ttc"
                )
            }
            return candidates.firstOrNull { CliRuntime.fileExists(it) }
        }
    }
}
