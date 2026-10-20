package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.model.FlowStep
import kotlin.concurrent.Volatile

/**
 * Desktop JVM implementation of [PlatformDispatcher].
 */
actual object PlatformDispatcher {

    @Volatile
    var isKeepScreenOn: Boolean = false
        private set

    actual fun dispatchStep(step: FlowStep) = Unit

    actual fun auditLayout(): String {
        return """{"platform": "desktop", "status": "stubbed"}"""
    }

    actual fun setKeepScreenOn(enabled: Boolean) {
        isKeepScreenOn = enabled
    }

    internal fun resetForTesting() {
        isKeepScreenOn = false
    }
}
