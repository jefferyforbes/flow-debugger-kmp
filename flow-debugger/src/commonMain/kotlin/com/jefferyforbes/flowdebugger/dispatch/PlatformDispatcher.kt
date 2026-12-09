package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.model.EnvOverrideState
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformCapabilities
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome

/**
 * Multiplatform dispatcher responsible for executing journey [FlowStep] navigation
 * and performing platform-specific layout and accessibility audits.
 */
expect object PlatformDispatcher {
    internal fun setControllerBridge(bridge: PlatformDispatchBridge?)
    internal fun <T> withControllerAuditScope(block: () -> T): T
    fun capabilities(): PlatformCapabilities
    fun dispatchStep(step: FlowStep)
    fun dispatchStepOutcome(step: FlowStep): PlatformDispatchOutcome
    fun auditLayout(): String
    fun auditLayout(minTouchTargetDp: Int): String
    fun auditLayoutOutcome(minTouchTargetDp: Int): PlatformAuditOutcome
    fun setKeepScreenOn(enabled: Boolean)
    fun applyEnvOverride(state: EnvOverrideState, recreate: Boolean = false): Boolean
}
