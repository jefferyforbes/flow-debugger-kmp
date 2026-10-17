package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.model.FlowStep

actual object PlatformDispatcher {
    actual fun dispatchStep(step: FlowStep) = Unit

    actual fun auditLayout(): String {
        return """{"platform": "desktop", "status": "stubbed"}"""
    }

    actual fun setTouchTargetOverlay(enabled: Boolean) = Unit
    actual fun setLayoutBoundsOverlay(enabled: Boolean) = Unit
}
