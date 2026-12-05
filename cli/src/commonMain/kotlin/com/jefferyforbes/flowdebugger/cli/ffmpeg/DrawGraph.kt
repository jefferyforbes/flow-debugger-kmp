package com.jefferyforbes.flowdebugger.cli.ffmpeg

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator
import kotlin.concurrent.Volatile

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
        val safeColor = FfmpegColor.sanitizeFfmpegColorExpr(color)
        filters += "drawbox=x=$x:y=$y:w=$safeW:h=$safeH:color=$safeColor:t=fill:replace=1"
    }

    fun outline(x: Int, y: Int, w: Int, h: Int, color: String, thickness: Int) {
        val safeW = w.coerceAtLeast(1)
        val safeH = h.coerceAtLeast(1)
        val safeThickness = thickness.coerceAtLeast(1)
        val safeColor = FfmpegColor.sanitizeFfmpegColorExpr(color)
        filters += "drawbox=x=$x:y=$y:w=$safeW:h=$safeH:color=$safeColor:t=$safeThickness:replace=1"
    }

    fun text(value: String, x: Int, y: Int, size: Int, color: String, bold: Boolean = false) {
        if (value.isEmpty()) return
        if (!ToolLocator.hasDrawtext()) {
            warnNoDrawtextOnce()
            return
        }
        val path = "$textDir/${prefix}_${textCount++}.txt"
        if (!CompareFiles.write(path, value)) return
        writtenTextFiles += path
        val override = fontResolverOverride
        val font = if (override != null) override(bold) else resolveFont(bold)
        val fontParam = if (font != null) "fontfile=${escapeFilterOptionValue(font)}:" else ""
        val escapedPath = escapeFilterOptionValue(path)
        val safeColor = FfmpegColor.sanitizeFfmpegColorExpr(color)
        filters += "drawtext=${fontParam}textfile=$escapedPath:x=$x:y=$y:fontsize=$size:fontcolor=$safeColor:expansion=none"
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

        internal fun resetWarningForTest() {
            hasWarned = false
        }

        @Volatile
        internal var fontResolverOverride: ((Boolean) -> String?)? = null

        internal fun escapeFilterOptionValue(raw: String): String {
            val level1 = raw
                .replace("\\", "\\\\")
                .replace(":", "\\:")
                .replace("'", "\\'")
            return "'" + level1.replace("'", "'\\''") + "'"
        }

        internal fun allocateTempTextDir(prefix: String = "flow_debugger_text_"): String {
            return CliRuntime.createTempDir(CliPlatformUtils.resolveTempDir(), prefix)
        }

        private fun warnNoDrawtextOnce() {
            if (!hasWarned) {
                hasWarned = true
                CliRuntime.printStderr("[!] Note: ffmpeg build does not have drawtext filter enabled; rendering layout frames without typography overlay.")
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
