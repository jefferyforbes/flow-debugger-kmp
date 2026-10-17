package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.model.FlowStep

expect object PlatformDispatcher {
    fun dispatchStep(step: FlowStep)
    fun auditLayout(): String
    fun setTouchTargetOverlay(enabled: Boolean)
    fun setLayoutBoundsOverlay(enabled: Boolean)
}
