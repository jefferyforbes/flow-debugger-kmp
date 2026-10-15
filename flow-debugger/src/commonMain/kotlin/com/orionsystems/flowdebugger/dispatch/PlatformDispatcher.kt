package com.orionsystems.flowdebugger.dispatch

import com.orionsystems.flowdebugger.model.FlowStep

expect class PlatformDispatcher {
    fun dispatchStep(step: FlowStep)
    fun auditLayout(): String
    fun setTouchTargetOverlay(enabled: Boolean)
    fun setLayoutBoundsOverlay(enabled: Boolean)
}

expect fun getPlatformDispatcher(): PlatformDispatcher
