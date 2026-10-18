package com.jefferyforbes.flowdebugger

import android.app.Application
import android.content.pm.ApplicationInfo
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks

object FlowDebugger {

    @Volatile
    internal var isInitialized = false

    @Volatile
    internal var isEnabledInRelease = false

    @Volatile
    private var hasRegisteredCallbacks = false

    fun resetForTesting() {
        isInitialized = false
        isEnabledInRelease = false
        hasRegisteredCallbacks = false
        FlowDebuggerController.setTargetAppId(null)
    }

    @JvmStatic
    @JvmOverloads
    fun init(
        application: Application,
        defaultManifestJson: String? = null,
        enableInRelease: Boolean = false
    ) {
        val appInfo = application.applicationInfo
        val isDebuggable = appInfo != null && (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!isDebuggable && !enableInRelease) {
            return
        }

        isEnabledInRelease = enableInRelease
        isInitialized = true
        if (hasRegisteredCallbacks) return
        hasRegisteredCallbacks = true

        // 1. Establish host application target app ID for flow manifest isolation
        FlowDebuggerController.setTargetAppId(application.packageName)

        // 2. Try loading user-provided manifest string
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
            val callbacks: Application.ActivityLifecycleCallbacks = FlowDebuggerLifecycleCallbacks()
            application.registerActivityLifecycleCallbacks(callbacks)
        } catch (_: Exception) {
            // Best effort registration
        }
    }
}
