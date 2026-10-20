package com.jefferyforbes.flowdebugger.cli.capture

/**
 * Bounding-box highlight with an optional pill label, resolved either from explicit coordinates
 * or by matching an inspected element identifier in the layout audit report.
 */
data class CaptureHighlight(
    val box: List<Int>? = null,
    val target: String? = null,
    val label: String = "",
    val color: String = "#38BDF8",
    val chipPos: String = "top"
)
