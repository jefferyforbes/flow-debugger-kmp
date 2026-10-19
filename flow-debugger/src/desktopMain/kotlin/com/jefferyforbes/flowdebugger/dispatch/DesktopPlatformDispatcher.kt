package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.model.FlowStep

/**
 * Desktop JVM implementation of [PlatformDispatcher].
 */
actual object PlatformDispatcher {
    actual fun dispatchStep(step: FlowStep) = Unit

    actual fun auditLayout(): String {
        return """{"platform": "desktop", "status": "stubbed"}"""
    }
}
