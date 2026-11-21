package com.jefferyforbes.flowdebugger.cli.capture

/**
 * Custom annotation specification for post-processing a captured screenshot.
 */
data class CaptureAnnotationSpec(
    val banner: CaptureBanner? = null,
    val highlights: List<CaptureHighlight> = emptyList(),
    val callouts: List<CaptureCallout> = emptyList()
) {
    fun hasAnnotations(): Boolean = banner != null || highlights.isNotEmpty() || callouts.isNotEmpty()
}
