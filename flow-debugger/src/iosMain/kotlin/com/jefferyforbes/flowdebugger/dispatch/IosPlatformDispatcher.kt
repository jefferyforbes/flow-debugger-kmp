package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.model.FlowStep
import kotlin.concurrent.Volatile

/**
 * iOS implementation of [PlatformDispatcher].
 */
actual object PlatformDispatcher {
    @Volatile
    private var controllerBridge: PlatformDispatchBridge? = null

    @Volatile
    var isKeepScreenOn: Boolean = false
        private set

    internal actual fun setControllerBridge(bridge: PlatformDispatchBridge?) {
        controllerBridge = bridge
    }

    internal actual fun <T> withControllerAuditScope(block: () -> T): T = block()

    actual fun dispatchStep(step: FlowStep) = Unit

    actual fun auditLayout(): String = auditLayout(44)

    actual fun auditLayout(minTouchTargetDp: Int): String {
        return """{"platform": "iOS", "status": "stubbed", "target_threshold_dp": $minTouchTargetDp}"""
    }

    actual fun setKeepScreenOn(enabled: Boolean) {
        isKeepScreenOn = enabled
    }
}
