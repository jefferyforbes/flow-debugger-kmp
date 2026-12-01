package com.jefferyforbes.flowdebugger.inspector

/**
 * Cross-platform in-process screenshot capture returning PNG bytes for the active host UI.
 */
expect object PlatformScreenCapture {

    fun capturePng(): ScreenCaptureOutcome

    fun capturePng(options: ScreenCaptureOptions): ScreenCaptureOutcome
}
