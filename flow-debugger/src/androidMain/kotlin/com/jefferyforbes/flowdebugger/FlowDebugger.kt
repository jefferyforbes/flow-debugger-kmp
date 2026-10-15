package com.jefferyforbes.flowdebugger

import android.app.Application
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.lifecycle.FlowDebuggerLifecycleCallbacks

object FlowDebugger {

    private var isInitialized = false

    @JvmStatic
    @JvmOverloads
    fun init(application: Application, defaultManifestJson: String? = null) {
        if (isInitialized) return
        isInitialized = true

        // 1. Try loading user-provided manifest string
        if (!defaultManifestJson.isNullOrBlank()) {
            FlowDebuggerController.loadManifestJson(defaultManifestJson)
        } else {
            // 2. Try loading from app assets if present
            try {
                application.assets.open("flows.json").use { stream ->
                    val content = stream.bufferedReader().readText()
                    FlowDebuggerController.loadManifestJson(content)
                }
            } catch (_: Exception) {
                // No default assets/flows.json found
            }
        }

        // 3. Register lifecycle callbacks to auto-attach overlays and shortcuts
        application.registerActivityLifecycleCallbacks(FlowDebuggerLifecycleCallbacks())
    }
}
