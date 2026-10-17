package com.jefferyforbes.flowdebugger

import android.app.Application
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController

object FlowDebugger {

    private const val LIFECYCLE_CALLBACKS_CLASS =
        "com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks"

    @Volatile
    internal var isInitialized = false

    @Volatile
    private var hasRegisteredCallbacks = false

    internal fun resetForTesting() {
        isInitialized = false
        hasRegisteredCallbacks = false
    }

    @JvmStatic
    @JvmOverloads
    fun init(application: Application, defaultManifestJson: String? = null) {
        isInitialized = true
        if (hasRegisteredCallbacks) return
        hasRegisteredCallbacks = true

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
        try {
            val callbacks = Class.forName(LIFECYCLE_CALLBACKS_CLASS)
                .getDeclaredConstructor()
                .newInstance() as? Application.ActivityLifecycleCallbacks
            if (callbacks != null) {
                application.registerActivityLifecycleCallbacks(callbacks)
            }
        } catch (_: Exception) {
            // Best effort registration
        }
    }
}
