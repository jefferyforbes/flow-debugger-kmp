package com.jefferyforbes.flowdebugger.inspector

/**
 * Supported image encoding formats for in-process screenshot capture.
 */
enum class CaptureFormat(val wireName: String, val mimeType: String) {
    PNG("png", "image/png"),
    JPEG("jpeg", "image/jpeg"),
    WEBP("webp", "image/webp");

    companion object {
        fun fromWireName(raw: String?): CaptureFormat = when (raw?.trim()?.lowercase()) {
            "jpeg", "jpg" -> JPEG
            "webp" -> WEBP
            else -> PNG
        }
    }
}
