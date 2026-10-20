package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.model.FlowStep

/**
 * iOS implementation of [PlatformDispatcher].
 */
actual object PlatformDispatcher {
    actual fun dispatchStep(step: FlowStep) = Unit

    actual fun auditLayout(): String = auditLayout(44)

    actual fun auditLayout(minTouchTargetDp: Int): String {
        return """{"platform": "iOS", "status": "stubbed", "target_threshold_dp": $minTouchTargetDp}"""
    }

    actual fun setKeepScreenOn(enabled: Boolean) = Unit
}
