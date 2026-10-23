package com.jefferyforbes.flowdebugger.ui.lifecycle

import android.app.Application
import com.jefferyforbes.flowdebugger.FlowDebuggerLifecycleBridge

/**
 * Default presentation-layer lifecycle bridge that registers [FlowDebuggerLifecycleCallbacks]
 * without requiring domain classes to directly import presentation types.
 */
internal class DefaultFlowDebuggerLifecycleBridge : FlowDebuggerLifecycleBridge {
    override fun register(application: Application) {
        try {
            application.registerActivityLifecycleCallbacks(FlowDebuggerLifecycleCallbacks())
        } catch (_: Exception) {
            // Best effort registration
        }
    }

    override fun resetForTesting() {
        FlowDebuggerLifecycleCallbacks.resetCompanionStateForTesting()
    }
}
