package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.model.FlowStep

actual class PlatformDispatcher {
    actual fun dispatchStep(step: FlowStep) {
        // Phase 2: Implement via UIApplication.sharedApplication.openURL or UIViewController presentation
    }

    actual fun auditLayout(): String {
        // Phase 2: Implement via keyWindow.rootViewController.view traversal (Apple HIG 44pt gate)
        return """{"platform": "iOS", "status": "stubbed"}"""
    }

    actual fun setTouchTargetOverlay(enabled: Boolean) = Unit
    actual fun setLayoutBoundsOverlay(enabled: Boolean) = Unit
}

private val instance = PlatformDispatcher()

actual fun getPlatformDispatcher(): PlatformDispatcher = instance
