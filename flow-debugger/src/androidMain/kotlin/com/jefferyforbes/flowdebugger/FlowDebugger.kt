package com.jefferyforbes.flowdebugger

import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Looper
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Core entry point for initializing Flow Debugger in Android applications.
 */
object FlowDebugger {

    @Volatile
    internal var isInitialized = false

    @Volatile
    internal var isEnabledInRelease = false

    @Volatile
    private var hasRegisteredCallbacks = false

    @Volatile
    internal var ioDispatcher: CoroutineDispatcher = defaultDispatcher()

    @Volatile
    internal var initJob: Job? = null

    @Volatile
    internal var lifecycleBridge: FlowDebuggerLifecycleBridge = createDefaultLifecycleBridge()

    private val supervisorJob = SupervisorJob()
    private val scope = CoroutineScope(supervisorJob + Dispatchers.IO)

    private fun defaultDispatcher(): CoroutineDispatcher {
        return try {
            if (Looper.getMainLooper() != null) {
                Dispatchers.IO
            } else {
                Dispatchers.Unconfined
            }
        } catch (_: Throwable) {
            Dispatchers.Unconfined
        }
    }

    private fun createDefaultLifecycleBridge(): FlowDebuggerLifecycleBridge =
        FlowDebuggerLifecycleBridge { application ->
            try {
                val clazz = Class.forName("com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks")
                val constructor = clazz.getDeclaredConstructor()
                constructor.isAccessible = true
                val callbacks = constructor.newInstance() as Application.ActivityLifecycleCallbacks
                application.registerActivityLifecycleCallbacks(callbacks)
            } catch (_: Exception) {
                // Best effort registration
            }
        }

    fun resetForTesting() {
        initJob?.cancel()
        initJob = null
        isInitialized = false
        isEnabledInRelease = false
        hasRegisteredCallbacks = false
        ioDispatcher = defaultDispatcher()
        lifecycleBridge = createDefaultLifecycleBridge()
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

        // 2. Offload manifest reading and JSON deserialization to Dispatchers.IO
        initJob = scope.launch(ioDispatcher) {
            if (!defaultManifestJson.isNullOrBlank()) {
                FlowDebuggerController.loadManifestJson(defaultManifestJson)
            } else {
                try {
                    val content = withContext(ioDispatcher) {
                        application.assets.open("flows.json").use { stream ->
                            stream.bufferedReader().readText()
                        }
                    }
                    FlowDebuggerController.loadManifestJson(content)
                } catch (_: Exception) {
                    // No default assets/flows.json found
                }
            }
        }

        // 3. Register lifecycle callbacks via decoupled bridge
        try {
            lifecycleBridge.register(application)
        } catch (_: Exception) {
            // Best effort registration
        }
    }
}
