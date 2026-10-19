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
    internal var ioDispatcher: CoroutineDispatcher = defaultIoDispatcher()

    @Volatile
    internal var mainDispatcher: CoroutineDispatcher = defaultMainDispatcher()

    @Volatile
    internal var initJob: Job? = null

    @Volatile
    internal var lifecycleBridge: FlowDebuggerLifecycleBridge = createDefaultLifecycleBridge()

    private val supervisorJob = SupervisorJob()
    private val scope = CoroutineScope(supervisorJob + Dispatchers.IO)

    private fun defaultIoDispatcher(): CoroutineDispatcher {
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

    private fun defaultMainDispatcher(): CoroutineDispatcher {
        return try {
            if (Looper.getMainLooper() != null) {
                Dispatchers.Main.immediate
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
        ioDispatcher = defaultIoDispatcher()
        mainDispatcher = defaultMainDispatcher()
        lifecycleBridge = createDefaultLifecycleBridge()
        FlowDebuggerController.setTargetAppId(null)
        try {
            val clazz = Class.forName("com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks")
            clazz.getDeclaredMethod("resetCompanionStateForTesting").apply {
                isAccessible = true
                invoke(null)
            }
        } catch (_: Exception) {
            // Best effort reset
        }
    }

    @JvmStatic
    @JvmOverloads
    fun init(
        application: Application,
        defaultManifestJson: String? = null,
        enableInRelease: Boolean = false
    ) {
        if (!isInitializationAllowed(application, enableInRelease)) return

        isEnabledInRelease = enableInRelease
        isInitialized = true
        if (hasRegisteredCallbacks) return
        hasRegisteredCallbacks = true

        FlowDebuggerController.setTargetAppId(application.packageName)
        initJob = scope.launch(ioDispatcher) {
            loadInitialManifestAsync(application, defaultManifestJson)
        }
        registerLifecycleBridgeSafely(application)
    }

    private fun isInitializationAllowed(application: Application, enableInRelease: Boolean): Boolean {
        if (enableInRelease) return true
        val appInfo = application.applicationInfo ?: return false
        return (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private suspend fun loadInitialManifestAsync(application: Application, defaultManifestJson: String?) {
        val rawJson = readDefaultOrBundledManifest(application, defaultManifestJson) ?: return
        val parsed = FlowDebuggerController.parseAndValidateManifest(rawJson) ?: return
        withContext(mainDispatcher) {
            FlowDebuggerController.applyManifest(parsed)
        }
    }

    private fun readDefaultOrBundledManifest(application: Application, defaultManifestJson: String?): String? {
        if (!defaultManifestJson.isNullOrBlank()) return defaultManifestJson
        return try {
            application.assets.open("flows.json").use { stream ->
                stream.bufferedReader().readText()
            }.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun registerLifecycleBridgeSafely(application: Application) {
        try {
            lifecycleBridge.register(application)
        } catch (_: Exception) {
            // Best effort registration
        }
    }
}
