package com.jefferyforbes.flowdebugger

import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Looper
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.controller.ManifestEpoch
import com.jefferyforbes.flowdebugger.receiver.FlowDebuggerBroadcastReceiver
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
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

    private val initLock = Any()

    @Volatile
    private var initGeneration: Long = 0L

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
        FlowDebuggerLifecycleBridge.provider()

    fun resetForTesting() {
        val jobToCancel: Job?
        synchronized(initLock) {
            initGeneration++
            jobToCancel = initJob
            initJob = null
            isInitialized = false
            isEnabledInRelease = false
            hasRegisteredCallbacks = false
            ioDispatcher = defaultIoDispatcher()
            mainDispatcher = defaultMainDispatcher()
            lifecycleBridge.resetForTesting()
            lifecycleBridge = createDefaultLifecycleBridge()
        }
        jobToCancel?.cancel()
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebuggerController.setTargetAppId(null)
    }

    @JvmStatic
    @JvmOverloads
    fun init(
        application: Application,
        defaultManifestJson: String? = null,
        enableInRelease: Boolean = false
    ) {
        if (!isInitializationAllowed(application, enableInRelease)) return

        val initEpoch: ManifestEpoch
        val expectedGeneration: Long
        val job: Job
        synchronized(initLock) {
            isEnabledInRelease = enableInRelease
            isInitialized = true
            if (hasRegisteredCallbacks) return
            hasRegisteredCallbacks = true
            expectedGeneration = ++initGeneration
            FlowDebuggerController.setTargetAppId(application.packageName)
            initEpoch = FlowDebuggerController.snapshotManifestEpoch()
            job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                loadInitialManifestAsync(
                    application = application,
                    defaultManifestJson = defaultManifestJson,
                    initEpoch = initEpoch,
                    expectedGeneration = expectedGeneration
                )
            }
            initJob = job
            if (isInitialized && initGeneration == expectedGeneration) {
                registerLifecycleBridgeSafely(application)
            }
        }
        if (!job.start()) {
            synchronized(initLock) {
                if (initJob === job) {
                    initJob = null
                }
            }
        }
    }

    private fun isInitializationAllowed(application: Application, enableInRelease: Boolean): Boolean {
        if (enableInRelease) return true
        val appInfo = application.applicationInfo ?: return false
        return (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private suspend fun loadInitialManifestAsync(
        application: Application,
        defaultManifestJson: String?,
        initEpoch: ManifestEpoch,
        expectedGeneration: Long
    ) {
        currentCoroutineContext().ensureActive()
        if (initEpoch.hasExplicitOverride) return
        val rawJson = readDefaultOrBundledManifest(application, defaultManifestJson) ?: return
        currentCoroutineContext().ensureActive()
        if (!isInitialized || initGeneration != expectedGeneration) return

        val parsed = FlowDebuggerController.mutex.withLock {
            FlowDebuggerController.parseAndValidateManifest(rawJson)
        } ?: return

        withContext(mainDispatcher) {
            if (!isActive || !isInitialized || initGeneration != expectedGeneration) return@withContext
            FlowDebuggerController.applyInitialManifestIfUnmodified(parsed, initEpoch)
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
