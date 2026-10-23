package com.jefferyforbes.flowdebugger

import android.app.Application

/**
 * Bridge interface decoupling domain FlowDebugger initialization from presentation lifecycle registration.
 */
fun interface FlowDebuggerLifecycleBridge {
    /**
     * Registers activity lifecycle callbacks with the host application.
     */
    fun register(application: Application)

    /**
     * Resets any companion or singleton lifecycle state during test teardowns.
     */
    fun resetForTesting() {}

    companion object {
        private const val DEFAULT_BRIDGE_CLASS =
            "com.jefferyforbes.flowdebugger.ui.lifecycle.DefaultFlowDebuggerLifecycleBridge"

        @Volatile
        var provider: () -> FlowDebuggerLifecycleBridge = {
            createDefaultBridge()
        }

        private fun createDefaultBridge(): FlowDebuggerLifecycleBridge = try {
            val clazz = Class.forName(DEFAULT_BRIDGE_CLASS)
            clazz.getDeclaredConstructor().newInstance() as FlowDebuggerLifecycleBridge
        } catch (_: Throwable) {
            FlowDebuggerLifecycleBridge { }
        }
    }
}
