package com.jefferyforbes.flowdebugger.cli.compare.render

import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles

/**
 * Accumulates ffmpeg drawbox/drawtext filters. Text is written to files and referenced via
 * textfile= so no filtergraph escaping of user text is needed.
 */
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
        val path = "$textDir/${prefix}_${textCount++}.txt"
        CompareFiles.write(path, value)
        val font = if (bold) BOLD_FONT else REGULAR_FONT
        filters += "drawtext=fontfile=$font:textfile=$path:x=$x:y=$y:fontsize=$size:fontcolor=$color"
    }

    fun build(): String = filters.joinToString(",").ifEmpty { "null" }

    private companion object {
        const val BOLD_FONT = "/System/Library/Fonts/Supplemental/Arial Bold.ttf"
        const val REGULAR_FONT = "/System/Library/Fonts/Supplemental/Arial.ttf"
    }
}
