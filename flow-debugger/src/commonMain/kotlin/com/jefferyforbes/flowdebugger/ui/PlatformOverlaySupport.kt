package com.jefferyforbes.flowdebugger.ui

/**
 * Platform capability hook controlling whether the shared Compose Multiplatform
 * [FlowDebuggerGeometryOverlay] should render bounds and touch-target geometry directly.
 */
internal expect object PlatformOverlaySupport {
    val rendersComposeGeometryOverlay: Boolean
}
