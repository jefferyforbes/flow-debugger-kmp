package com.jefferyforbes.flowdebugger.cli.compare.render

/** Parses "#RRGGBB" / "#RRGGBBAA" or named CSS/FFmpeg colors into "0xRRGGBB@a" strings. */
object FfmpegColor {

    private val NAMED_HEX_COLORS = mapOf(
        "black" to "000000",
        "white" to "FFFFFF",
        "red" to "FF0000",
        "green" to "008000",
        "lime" to "00FF00",
        "blue" to "0000FF",
        "yellow" to "FFFF00",
        "cyan" to "00FFFF",
        "aqua" to "00FFFF",
        "magenta" to "FF00FF",
        "fuchsia" to "FF00FF",
        "orange" to "FFA500",
        "gray" to "808080",
        "grey" to "808080",
        "silver" to "C0C0C0"
    )

    private fun isHexColor(str: String): Boolean =
        (str.length == 6 || str.length == 8) && str.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }

    private fun resolveHexOrNull(value: String?): String? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val named = NAMED_HEX_COLORS[trimmed.lowercase()]
        if (named != null) return named
        val stripped = trimmed.removePrefix("#")
        return stripped.takeIf(::isHexColor)
    }

    private fun sanitizeDefault(default: String): String {
        val resolved = resolveHexOrNull(default)
        return if (resolved != null && resolved.length >= 6) resolved.take(6) else "FFFFFF"
    }

    private fun extractAlpha(hex: String): Double {
        if (hex.length != 8) return 1.0
        val alphaInt = hex.substring(6, 8).toIntOrNull(16) ?: 255
        return (alphaInt / 255.0 * 100).toInt() / 100.0
    }

    fun parseToFfmpegColor(value: String?, default: String = "#FFFFFF"): String {
        val hex = resolveHexOrNull(value) ?: sanitizeDefault(default)
        val rgb = hex.substring(0, 6)
        val alpha = extractAlpha(hex)
        return "0x$rgb@$alpha"
    }

    fun withAlpha(value: String?, alpha: Double, default: String = "#FFFFFF"): String {
        val hex = resolveHexOrNull(value) ?: sanitizeDefault(default)
        val rgb = hex.substring(0, 6)
        val clamped = ((alpha.coerceIn(0.0, 1.0)) * 100).toInt() / 100.0
        return "0x$rgb@$clamped"
    }

    private val FFMPEG_HEX_EXPR_REGEX = Regex("^0x[0-9A-Fa-f]{6}(?:@[0-9]+(?:\\.[0-9]+)?)?$")
    private val FFMPEG_ALPHA_REGEX = Regex("^[0-9]+(?:\\.[0-9]+)?$")

    fun sanitizeFfmpegColorExpr(value: String?, default: String = "0xFFFFFF@1.0"): String {
        val trimmed = value?.trim().orEmpty()
        if (FFMPEG_HEX_EXPR_REGEX.matches(trimmed)) {
            return trimmed
        }
        val atIdx = trimmed.indexOf('@')
        if (atIdx > 0) {
            val base = trimmed.substring(0, atIdx).lowercase()
            val alpha = trimmed.substring(atIdx + 1)
            if (base in NAMED_HEX_COLORS && FFMPEG_ALPHA_REGEX.matches(alpha)) {
                return "$base@$alpha"
            }
        }
        val fallback = if (FFMPEG_HEX_EXPR_REGEX.matches(default)) default else "0xFFFFFF@1.0"
        return if (resolveHexOrNull(trimmed) != null) parseToFfmpegColor(trimmed) else fallback
    }
}
