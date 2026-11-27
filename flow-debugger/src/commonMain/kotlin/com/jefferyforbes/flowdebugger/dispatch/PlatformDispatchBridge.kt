package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.model.LayoutAuditReport

/**
 * Callback bridge supplied by the controller layer so platform dispatchers and auditors
 * do not hold direct backward dependencies on `FlowDebuggerController`.
 */
internal interface PlatformDispatchBridge {
    fun isEngaged(): Boolean
    fun stateExtras(): Map<String, String>
    fun stateToggles(): Map<String, Boolean>
    fun activeScenario(): String?
    fun hasStepDispatchedListener(): Boolean
    fun reportError(message: String)
    fun updateLastAuditReport(report: LayoutAuditReport)
}
