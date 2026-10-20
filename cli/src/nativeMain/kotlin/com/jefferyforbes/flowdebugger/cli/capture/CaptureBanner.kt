package com.jefferyforbes.flowdebugger.cli.capture

/**
 * Header or footer banner rendered on an annotated screenshot.
 */
data class CaptureBanner(
    val title: String,
    val subtitle: String? = null,
    val tag: String? = null,
    val badge: String? = null,
    val accentColor: String = "#003ADC",
    val position: String = "top"
)
