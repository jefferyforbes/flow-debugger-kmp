package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.model.FlowStep
import kotlin.concurrent.Volatile

/**
 * Desktop JVM implementation of [PlatformDispatcher].
 */
actual object PlatformDispatcher {

    @Volatile
    private var controllerBridge: PlatformDispatchBridge? = null

    internal actual fun setControllerBridge(bridge: PlatformDispatchBridge?) {
        controllerBridge = bridge
    }

    internal actual fun <T> withControllerAuditScope(block: () -> T): T = block()

    @Volatile
    var isKeepScreenOn: Boolean = false
        private set

    actual fun dispatchStep(step: FlowStep) = Unit

    actual fun auditLayout(): String = auditLayout(24)

    actual fun auditLayout(minTouchTargetDp: Int): String {
        return """{"platform": "desktop", "status": "stubbed", "target_threshold_dp": $minTouchTargetDp}"""
    }

    actual fun setKeepScreenOn(enabled: Boolean) {
        isKeepScreenOn = enabled
    }

    internal fun resetForTesting() {
        isKeepScreenOn = false
    }
}
