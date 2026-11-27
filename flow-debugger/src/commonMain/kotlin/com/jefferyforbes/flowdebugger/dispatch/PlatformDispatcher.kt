package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.model.FlowStep

/**
 * Multiplatform dispatcher responsible for executing journey [FlowStep] navigation
 * and performing platform-specific layout and accessibility audits.
 */
expect object PlatformDispatcher {
    internal fun setControllerBridge(bridge: PlatformDispatchBridge?)
    internal fun <T> withControllerAuditScope(block: () -> T): T
    fun dispatchStep(step: FlowStep)
    fun auditLayout(): String
    fun auditLayout(minTouchTargetDp: Int): String
    fun setKeepScreenOn(enabled: Boolean)
}
