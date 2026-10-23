package com.jefferyforbes.flowdebugger.cli.compare.render

/** Parses "#RRGGBB" / "#RRGGBBAA" hex colors into ffmpeg "0xRRGGBB@a" strings. */
object FfmpegColor {

    private fun isHexColor(str: String): Boolean =
        (str.length == 6 || str.length == 8) && str.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }

    private fun sanitizeDefault(default: String): String {
        val trimmed = default.trim().removePrefix("#")
        return if (trimmed.length >= 6 && isHexColor(trimmed.take(6))) {
            trimmed.take(6)
        } else {
            "FFFFFF"
        }
    }

    private fun extractAlpha(hex: String): Double {
        if (hex.length != 8) return 1.0
        val alphaInt = hex.substring(6, 8).toIntOrNull(16) ?: 255
        return (alphaInt / 255.0 * 100).toInt() / 100.0
    }

    fun parseToFfmpegColor(value: String?, default: String = "#FFFFFF"): String {
        val rawHex = (value ?: default).trim().removePrefix("#")
        val hex = if (isHexColor(rawHex)) rawHex else sanitizeDefault(default)
        val rgb = hex.substring(0, 6)
        val alpha = extractAlpha(hex)
        return "0x$rgb@$alpha"
    }
}
