package com.jefferyforbes.flowdebugger.cli.compare.render

/** Parses "#RRGGBB" / "#RRGGBBAA" hex colors into ffmpeg "0xRRGGBB@a" strings. */
object FfmpegColor {
    fun parseToFfmpegColor(value: String?, default: String = "#FFFFFF"): String {
        val safeDefault = default.trim().removePrefix("#").let {
            if (it.length >= 6 && it.take(6).all { c -> c.isDigit() || c.lowercaseChar() in 'a'..'f' }) it.take(6) else "FFFFFF"
        }
        val hex = (value ?: default).trim().removePrefix("#")
        val ok = (hex.length == 6 || hex.length == 8) && hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        val h = if (ok) hex else safeDefault
        val rgb = h.substring(0, 6)
        val alpha = if (h.length == 8) h.substring(6, 8).toInt(16) / 255.0 else 1.0
        return "0x$rgb@${((alpha * 100).toInt() / 100.0).toString()}"
    }
}
