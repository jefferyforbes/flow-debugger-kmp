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
}
