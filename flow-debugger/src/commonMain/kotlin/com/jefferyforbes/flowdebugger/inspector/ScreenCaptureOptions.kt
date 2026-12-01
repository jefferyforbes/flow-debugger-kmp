package com.jefferyforbes.flowdebugger.inspector

/**
 * Options controlling screenshot downscaling and compression format.
 */
data class ScreenCaptureOptions(
    val scale: Float = 1.0f,
    val format: CaptureFormat = CaptureFormat.PNG,
    val quality: Int = 85
) {
    val clampedScale: Float get() = if (scale.isFinite()) scale.coerceIn(0.25f, 1.0f) else 1.0f
    val clampedQuality: Int get() = quality.coerceIn(10, 100)
}
