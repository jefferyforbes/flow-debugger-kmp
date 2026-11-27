package com.jefferyforbes.flowdebugger.ui.lifecycle

import android.app.Application
import com.jefferyforbes.flowdebugger.FlowDebuggerLifecycleBridge
import java.lang.ref.WeakReference

/**
 * Default presentation-layer lifecycle bridge that registers [FlowDebuggerLifecycleCallbacks]
 * without requiring domain classes to directly import presentation types.
 */
internal class DefaultFlowDebuggerLifecycleBridge : FlowDebuggerLifecycleBridge {
    private val lock = Any()
    private var registeredAppRef: WeakReference<Application>? = null
    private var registeredCallbacks: FlowDebuggerLifecycleCallbacks? = null

    override fun register(application: Application) {
        val callbacks = FlowDebuggerLifecycleCallbacks()
        synchronized(lock) {
            registeredAppRef = WeakReference(application)
            registeredCallbacks = callbacks
        }
        try {
            application.registerActivityLifecycleCallbacks(callbacks)
        } catch (_: Exception) {
            synchronized(lock) {
                if (registeredCallbacks === callbacks) {
                    registeredAppRef = null
                    registeredCallbacks = null
                }
            }
            callbacks.cancelForTesting()
        }
    }

    override fun resetForTesting() {
        val app: Application?
        val callbacks: FlowDebuggerLifecycleCallbacks?
        synchronized(lock) {
            app = registeredAppRef?.get()
            callbacks = registeredCallbacks
            registeredAppRef = null
            registeredCallbacks = null
        }
        if (app != null && callbacks != null) {
            try {
                app.unregisterActivityLifecycleCallbacks(callbacks)
            } catch (_: Exception) {
                // Best effort unregistration
            }
        }
        callbacks?.cancelForTesting()
        FlowDebuggerLifecycleCallbacks.resetCompanionStateForTesting()
    }
}
