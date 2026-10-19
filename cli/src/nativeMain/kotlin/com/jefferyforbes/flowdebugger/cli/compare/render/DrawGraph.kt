package com.jefferyforbes.flowdebugger.cli.compare.render

import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.F_OK
import platform.posix.access

/**
 * Accumulates ffmpeg drawbox/drawtext filters. Text is written to files and referenced via
 * textfile= so no filtergraph escaping of user text is needed.
 */
@OptIn(ExperimentalForeignApi::class)
class DrawGraph(private val textDir: String, private val prefix: String) {
    private val filters = mutableListOf<String>()
    private var textCount = 0

    init {
        CompareFiles.mkdirs(textDir)
    }

    fun fill(x: Int, y: Int, w: Int, h: Int, color: String) {
        filters += "drawbox=x=$x:y=$y:w=$w:h=$h:color=$color:t=fill:replace=1"
    }

    fun outline(x: Int, y: Int, w: Int, h: Int, color: String, thickness: Int) {
        filters += "drawbox=x=$x:y=$y:w=$w:h=$h:color=$color:t=$thickness:replace=1"
    }

    fun text(value: String, x: Int, y: Int, size: Int, color: String, bold: Boolean = false) {
        if (value.isEmpty()) return
        if (!ToolLocator.hasDrawtext()) {
            warnNoDrawtextOnce()
            return
        }
        val path = "$textDir/${prefix}_${textCount++}.txt"
        CompareFiles.write(path, value)
        val font = resolveFont(bold)
        val fontParam = if (font != null) "fontfile='$font':" else ""
        filters += "drawtext=${fontParam}textfile='$path':x=$x:y=$y:fontsize=$size:fontcolor=$color"
    }

    fun build(): String = filters.joinToString(",").ifEmpty { "null" }

    companion object {
        private var hasWarned = false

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
            return candidates.firstOrNull { access(it, F_OK) == 0 }
        }
    }
}
