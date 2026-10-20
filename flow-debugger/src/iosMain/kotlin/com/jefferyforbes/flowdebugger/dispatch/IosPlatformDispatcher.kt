package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.model.FlowStep

/**
 * iOS implementation of [PlatformDispatcher].
 */
actual object PlatformDispatcher {
    actual fun dispatchStep(step: FlowStep) = Unit

    actual fun auditLayout(): String {
        return """{"platform": "iOS", "status": "stubbed"}"""
    }

    actual fun setKeepScreenOn(enabled: Boolean) = Unit
}
