package com.jefferyforbes.flowdebugger.inspector

/**
 * Outcome of attempting an in-process PNG screenshot capture on the active platform host.
 */
sealed interface ScreenCaptureOutcome {

    class Captured(
        val pngBytes: ByteArray,
        val widthPx: Int,
        val heightPx: Int,
        val format: CaptureFormat = CaptureFormat.PNG
    ) : ScreenCaptureOutcome

    data class Unsupported(val reason: String) : ScreenCaptureOutcome

    data class Error(val reason: String) : ScreenCaptureOutcome
}
