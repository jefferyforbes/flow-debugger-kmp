package com.jefferyforbes.flowdebugger.ui

/**
 * Android uses native DecorView overlay views ([LayoutBoundsOverlayView], [TouchTargetOverlayView]),
 * so the Compose drawer omits duplicate Canvas geometry rendering on Android.
 */
internal actual object PlatformOverlaySupport {
    actual val rendersComposeGeometryOverlay: Boolean = false
}
