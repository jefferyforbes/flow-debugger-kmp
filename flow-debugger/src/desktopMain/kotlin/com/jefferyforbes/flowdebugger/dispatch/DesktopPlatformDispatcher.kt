package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.model.FlowStep

actual class PlatformDispatcher {
    actual fun dispatchStep(step: FlowStep) {
        // Phase 3: Implement via Compose NavHost / Window route navigation
    }

    actual fun auditLayout(): String {
        // Phase 3: Implement via Compose SemanticsNode inspection
        return """{"platform": "desktop", "status": "stubbed"}"""
    }

    actual fun setTouchTargetOverlay(enabled: Boolean) = Unit
    actual fun setLayoutBoundsOverlay(enabled: Boolean) = Unit
}

private val instance = PlatformDispatcher()

actual fun getPlatformDispatcher(): PlatformDispatcher = instance
