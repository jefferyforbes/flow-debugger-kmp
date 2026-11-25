package com.jefferyforbes.flowdebugger.cli.capture

/**
 * Floating callout card rendered on an annotated screenshot.
 */
data class CaptureCallout(
    val title: String,
    val badge: String = "NOTE",
    val badgeColor: String = "#003ADC",
    val desc: String = ""
)
