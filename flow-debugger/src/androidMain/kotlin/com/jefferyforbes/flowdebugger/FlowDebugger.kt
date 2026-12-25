package com.jefferyforbes.flowdebugger

import android.app.Application
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Looper
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.controller.ManifestEpoch
import com.jefferyforbes.flowdebugger.diagnostics.DiagnosticsRegistry
import com.jefferyforbes.flowdebugger.faults.AndroidFaultStore
import com.jefferyforbes.flowdebugger.faults.FaultRegistry
import com.jefferyforbes.flowdebugger.receiver.FlowDebuggerBroadcastReceiver
import com.jefferyforbes.flowdebugger.server.FlowDebuggerDevServer
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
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

    internal data class ReceiverPolicySnapshot(
        val isEnabledInRelease: Boolean,
        val allowExternalBroadcastsInRelease: Boolean,
        val allowExternalBroadcastsInDebug: Boolean,
        val broadcastAuthToken: String?
    )

    @Volatile
    internal var isInitialized = false

    @field:Volatile
    internal var isEnabledInRelease = false
        set(value) {
            field = value
            refreshPolicySnapshot()
        }

    @field:Volatile
    internal var allowExternalBroadcastsInRelease = false
        set(value) {
            field = value
            refreshPolicySnapshot()
        }

    @field:Volatile
    internal var allowExternalBroadcastsInDebug = true
        set(value) {
            field = value
            refreshPolicySnapshot()
        }

    @field:Volatile
    internal var broadcastAuthToken: String? = null
        set(value) {
            field = value
            refreshPolicySnapshot()
        }

    @Volatile
    private var policySnapshot = ReceiverPolicySnapshot(
        isEnabledInRelease = false,
        allowExternalBroadcastsInRelease = false,
        allowExternalBroadcastsInDebug = true,
        broadcastAuthToken = null
    )

    private fun refreshPolicySnapshot() {
        policySnapshot = ReceiverPolicySnapshot(
            isEnabledInRelease = isEnabledInRelease,
            allowExternalBroadcastsInRelease = allowExternalBroadcastsInRelease,
            allowExternalBroadcastsInDebug = allowExternalBroadcastsInDebug,
            broadcastAuthToken = broadcastAuthToken
        )
    }

    internal fun currentPolicySnapshot(): ReceiverPolicySnapshot = policySnapshot

    @Volatile
    internal var sdkIntOverride: Int? = null

    @Volatile
    internal var intentFilterFactory: () -> IntentFilter = { FlowDebuggerBroadcastReceiver.createIntentFilter() }

    @Volatile
    private var hasRegisteredCallbacks = false

    @Volatile
    private var hasRegisteredReceiver = false

    @Volatile
    private var hasAttachedFaultStore = false

    @Volatile
    private var registeredApplicationRef: WeakReference<Application>? = null

    @Volatile
    internal var registeredReceiver: FlowDebuggerBroadcastReceiver? = null
        private set

    @Volatile
    internal var ioDispatcher: CoroutineDispatcher = defaultIoDispatcher()

    @Volatile
    internal var mainDispatcher: CoroutineDispatcher = defaultMainDispatcher()

    @Volatile
    internal var initJob: Job? = null

    @Volatile
    internal var enableDevServer: Boolean = true

    @Volatile
    internal var devServerHandle: FlowDebuggerDevServer.Handle? = null
        private set

    @Volatile
    private var devServerJob: Job? = null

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

    internal fun resetForTesting() {
        val jobToCancel: Job?
        val serverJobToCancel: Job?
        val serverToStop: FlowDebuggerDevServer.Handle?
        val appToUnregister: Application?
        val receiverToUnregister: FlowDebuggerBroadcastReceiver?
        val receiverJobsToCancel: Pair<Job?, CompletableJob>
        synchronized(initLock) {
            initGeneration++
            jobToCancel = initJob
            initJob = null
            serverJobToCancel = devServerJob
            devServerJob = null
            serverToStop = devServerHandle
            devServerHandle = null
            enableDevServer = true
            appToUnregister = registeredApplicationRef?.get()
            receiverToUnregister = registeredReceiver
            registeredApplicationRef = null
            registeredReceiver = null
            isInitialized = false
            isEnabledInRelease = false
            allowExternalBroadcastsInRelease = false
            allowExternalBroadcastsInDebug = true
            broadcastAuthToken = null
            sdkIntOverride = null
            intentFilterFactory = { FlowDebuggerBroadcastReceiver.createIntentFilter() }
            hasRegisteredCallbacks = false
            hasRegisteredReceiver = false
            hasAttachedFaultStore = false
            ioDispatcher = defaultIoDispatcher()
            mainDispatcher = defaultMainDispatcher()
            lifecycleBridge.resetForTesting()
            lifecycleBridge = createDefaultLifecycleBridge()
            receiverJobsToCancel = FlowDebuggerBroadcastReceiver.resetStateForTesting()
            FlowDebuggerController.setTargetAppId(null)
            FaultRegistry.resetForTesting()
            AndroidFaultStore.resetForTesting()
            DiagnosticsRegistry.clear()
        }
        jobToCancel?.cancel()
        serverJobToCancel?.cancel()
        runCatching { serverToStop?.stop() }
        receiverJobsToCancel.first?.cancel()
        receiverJobsToCancel.second.cancel()
        if (appToUnregister != null && receiverToUnregister != null) {
            try {
                appToUnregister.unregisterReceiver(receiverToUnregister)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best effort unregistration
            }
        }
    }

    @JvmStatic
    @JvmOverloads
    fun init(
        application: Application,
        defaultManifestJson: String? = null,
        enableInRelease: Boolean = false,
        allowExternalBroadcastsInRelease: Boolean = false,
        broadcastAuthToken: String? = null,
        allowExternalBroadcastsInDebug: Boolean = true
    ) {
        if (!isInitializationAllowed(application, enableInRelease)) return

        var jobToLaunch: Job? = null
        var serverJobToLaunch: Job? = null
        var shouldAttachFaultStore = false
        synchronized(initLock) {
            if (hasRegisteredCallbacks && hasRegisteredReceiver) return
            val firstInit = !hasRegisteredCallbacks && !isInitialized
            val isDebuggable = isAppDebuggable(application)
            if (!hasRegisteredReceiver) {
                isEnabledInRelease = enableInRelease
                this.allowExternalBroadcastsInRelease = allowExternalBroadcastsInRelease
                this.allowExternalBroadcastsInDebug = allowExternalBroadcastsInDebug
                this.broadcastAuthToken = broadcastAuthToken
                refreshPolicySnapshot()
            }
            val expectedGeneration = ++initGeneration
            if (firstInit) {
                jobToLaunch = createInitialManifestLoadJobLocked(application, defaultManifestJson, expectedGeneration)
            }
            if (isDebuggable && !hasAttachedFaultStore) {
                hasAttachedFaultStore = true
                shouldAttachFaultStore = true
            }
            if (isDebuggable && enableDevServer && devServerHandle == null && devServerJob == null) {
                serverJobToLaunch = createDevServerStartJobLocked(application, expectedGeneration)
            }
            if (initGeneration == expectedGeneration) {
                completePlatformRegistrationsLocked(application, isDebuggable)
            }
        }
        if (shouldAttachFaultStore) {
            try {
                AndroidFaultStore.attachAndRestore { application.filesDir }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best effort fault store attachment
            }
        }
        startInitialManifestJobIfPresent(jobToLaunch)
        serverJobToLaunch?.start()
    }

    private fun createDevServerStartJobLocked(
        application: Application,
        expectedGeneration: Long
    ): Job {
        devServerJob?.cancel()
        return scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            startDevServerSafely(application, expectedGeneration)
        }.also { devServerJob = it }
    }

    private fun startDevServerSafely(application: Application, expectedGeneration: Long) {
        val filesDir = runCatching { application.filesDir }.getOrNull() ?: return
        val pkg = runCatching { application.packageName }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        val started = runCatching {
            FlowDebuggerDevServer.startWithDiscoveryDir(
                filesDir = filesDir,
                packageName = pkg,
                dispatcher = Dispatchers.IO
            )
        }.getOrNull() ?: return
        val stale = synchronized(initLock) {
            if (!isInitialized || initGeneration != expectedGeneration || devServerHandle != null) {
                true
            } else {
                devServerHandle = started
                false
            }
        }
        if (stale) {
            runCatching { started.stop() }
        }
    }

    private fun createInitialManifestLoadJobLocked(
        application: Application,
        defaultManifestJson: String?,
        expectedGeneration: Long
    ): Job {
        FlowDebuggerController.setTargetAppId(application.packageName)
        val initEpoch = FlowDebuggerController.snapshotManifestEpoch()
        initJob?.cancel()
        return scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            loadInitialManifestAsync(
                application = application,
                defaultManifestJson = defaultManifestJson,
                initEpoch = initEpoch,
                expectedGeneration = expectedGeneration
            )
        }.also { initJob = it }
    }

    private fun completePlatformRegistrationsLocked(application: Application, isDebuggable: Boolean) {
        if (!hasRegisteredCallbacks) {
            hasRegisteredCallbacks = registerLifecycleBridgeSafely(application)
        }
        if (!hasRegisteredReceiver) {
            val exportReceiver = if (isDebuggable) allowExternalBroadcastsInDebug else allowExternalBroadcastsInRelease
            hasRegisteredReceiver = registerBroadcastReceiverSafely(application, exportReceiver)
        }
        isInitialized = hasRegisteredCallbacks || hasRegisteredReceiver
    }

    private fun startInitialManifestJobIfPresent(jobToLaunch: Job?) {
        val launched = jobToLaunch ?: return
        if (!launched.start()) {
            synchronized(initLock) {
                if (initJob === launched) {
                    initJob = null
                }
            }
        }
    }

    private fun isAppDebuggable(application: Application): Boolean {
        val appInfo = application.applicationInfo ?: return false
        return (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private fun isInitializationAllowed(application: Application, enableInRelease: Boolean): Boolean {
        return enableInRelease || isAppDebuggable(application)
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

    private fun registerLifecycleBridgeSafely(application: Application): Boolean {
        return try {
            lifecycleBridge.register(application)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun registerBroadcastReceiverSafely(
        application: Application,
        exportReceiver: Boolean
    ): Boolean {
        val receiver = FlowDebuggerBroadcastReceiver()
        val filter = intentFilterFactory()
        val effectiveSdk = sdkIntOverride ?: Build.VERSION.SDK_INT
        return try {
            if (effectiveSdk >= Build.VERSION_CODES.TIRAMISU) {
                val flags = if (exportReceiver) Context.RECEIVER_EXPORTED else Context.RECEIVER_NOT_EXPORTED
                application.registerReceiver(receiver, filter, flags)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                application.registerReceiver(receiver, filter)
            }
            registeredApplicationRef = WeakReference(application)
            registeredReceiver = receiver
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }
}
