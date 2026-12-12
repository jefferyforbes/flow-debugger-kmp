package com.jefferyforbes.flowdebugger.ui.lifecycle

import android.app.Activity
import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.jefferyforbes.flowdebugger.FlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.inspector.LayoutBoundsOverlayView
import com.jefferyforbes.flowdebugger.inspector.TouchTargetOverlayView
import com.jefferyforbes.flowdebugger.receiver.HotReloadCoordinator
import com.jefferyforbes.flowdebugger.receiver.HotReloadPolicyHolder
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerOverlay
import com.jefferyforbes.flowdebugger.ui.lifecycle.FallbackActivityLifecycleOwner as ExtractedFallbackActivityLifecycleOwner
import com.jefferyforbes.flowdebugger.ui.window.ActivityWindowKeepScreenOnHelper
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * Activity lifecycle observer that attaches Flow Debugger overlays, predictive back callbacks,
 * keyboard shortcut interceptors, and device manifest hot-reload checks.
 */
internal class FlowDebuggerLifecycleCallbacks : Application.ActivityLifecycleCallbacks {

    companion object {
        private const val TAG_FLOW_OVERLAY = "TAG_FLOW_DEBUGGER_COMPOSE_OVERLAY"
        private const val TAG_TOUCH_TARGET_OVERLAY = "TAG_TOUCH_TARGET_OVERLAY"
        private const val TAG_LAYOUT_BOUNDS_OVERLAY = "TAG_LAYOUT_BOUNDS_OVERLAY"

        @Volatile
        internal var lastResumedActivityClass: String? = null

        @Volatile
        internal var sdkIntOverride: Int? = null

        @Volatile
        internal var lastRejectedModifiedMs: Long = -1L

        private val rejectedPathsLock = Any()
        private val rejectedModifiedByPath = mutableMapOf<String, Long>()

        @JvmStatic
        internal fun resetCompanionStateForTesting() {
            lastResumedActivityClass = null
            sdkIntOverride = null
            lastRejectedModifiedMs = -1L
            synchronized(rejectedPathsLock) {
                rejectedModifiedByPath.clear()
            }
        }
    }

    private val effectiveSdkInt: Int
        get() = sdkIntOverride ?: Build.VERSION.SDK_INT

    init {
        PlatformDispatcher.screenOnDelegate = object : PlatformDispatcher.ScreenOnDelegate {
            override fun setKeepScreenOn(activity: Activity, enabled: Boolean) {
                ActivityWindowKeepScreenOnHelper.apply(activity, enabled)
            }
            override fun disableAll() {
                ActivityWindowKeepScreenOnHelper.disableAll()
            }
            override fun removeActivity(activity: Activity) {
                ActivityWindowKeepScreenOnHelper.removeActivity(activity)
            }
            override fun clear() {
                ActivityWindowKeepScreenOnHelper.clear()
            }
        }
    }

    private var supervisorJob = SupervisorJob()
    private var ioScope = CoroutineScope(supervisorJob + Dispatchers.IO)
    private val sessionsLock = Any()
    private val sessions = mutableMapOf<Int, MutableList<ActivitySession>>()

    @Volatile
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    @Volatile
    internal var mainDispatcher: CoroutineDispatcher = Dispatchers.Main
    @Volatile
    internal var identityHashProvider: (Activity) -> Int = { System.identityHashCode(it) }
    @Volatile
    internal var composeOverlayFactory: (Activity) -> View = ::createDefaultComposeOverlay

    internal fun cancelForTesting() {
        val cleanups = mutableListOf<SessionCleanup>()
        synchronized(sessionsLock) {
            sessions.values.forEach { bucket ->
                bucket.forEach { session ->
                    cleanups.add(snapshotAndDestroySessionLocked(session))
                }
            }
            sessions.clear()
        }
        runCleanups(cleanups, detachFromSupervisor = true)
        supervisorJob.cancel()
    }

    override fun onActivityResumed(activity: Activity) {
        PlatformDispatcher.attachActivity(activity)
        updateScreenNameForResumedActivity(activity)
        val session = getOrCreateSession(activity)
        session.fallbackLifecycleOwner.moveToState(Lifecycle.State.RESUMED)
        scheduleAutoHotReload(activity)
        wrapWindowCallbackIfNeeded(activity, session)
        setupPredictiveBackNavigation(activity, session)
        attachOverlays(activity, session)
    }

    private fun updateScreenNameForResumedActivity(activity: Activity) {
        val currentActivityClass = resolveCanonicalActivityClass(activity)
        val activityChanged = currentActivityClass != lastResumedActivityClass
        if (FlowDebuggerController.activeScreenName.value == "Unknown" || activityChanged) {
            val simpleName = currentActivityClass.substringAfterLast('.').substringAfterLast('$')
            FlowDebuggerController.updateActiveScreen(simpleName)
            if (activityChanged) {
                FlowDebuggerController.invalidateScreenSnapshotCache()
            }
        }
        lastResumedActivityClass = currentActivityClass
    }

    private fun resolveIsDebuggable(activity: Activity): Boolean {
        val appInfo = activity.applicationInfo ?: return false
        return (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private fun scheduleAutoHotReload(activity: Activity) {
        val pkgName = try { activity.packageName } catch (_: Throwable) { null }
        val isDebuggable = resolveIsDebuggable(activity)
        ioScope.launch(ioDispatcher) {
            try {
                checkAndApplyDeviceManifest(pkgName, isDebuggable)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best effort
            }
        }
    }

    internal suspend fun checkAndApplyDeviceManifest(pkgName: String?, isDebuggable: Boolean) {
        if (!isDebuggable && (!FlowDebugger.isEnabledInRelease || !FlowDebugger.allowExternalBroadcastsInRelease)) return
        if (FlowDebugger.broadcastAuthToken != null) return
        val allowedDir = HotReloadPolicyHolder.allowedHotReloadDirectory
        val defaultHotReloadPath = HotReloadPolicyHolder.defaultHotReloadPath
        val canonicalFile = HotReloadCoordinator.resolveCandidateFile(
            allowedDirectory = allowedDir,
            explicitFile = null,
            pkgName = pkgName,
            defaultHotReloadPath = defaultHotReloadPath
        ) ?: return
        val canonicalPath = canonicalFile.path
        val modified = canonicalFile.lastModified()
        val rejectedSnapshot = synchronized(rejectedPathsLock) { rejectedModifiedByPath.toMap() }
        if (!FlowDebuggerController.shouldAutoReloadFile(canonicalPath, modified, rejectedSnapshot, lastRejectedModifiedMs)) {
            return
        }
        val startEpoch = FlowDebuggerController.snapshotManifestEpoch()
        val isSharedDefaultFile = HotReloadCoordinator.isSharedDefaultFile(canonicalFile, defaultHotReloadPath)
        val content = canonicalFile.readText()
        withContext(mainDispatcher) {
            FlowDebuggerController.mutex.withLock {
                coroutineContext.ensureActive()
                val latestRejected = synchronized(rejectedPathsLock) { rejectedModifiedByPath.toMap() }
                val shouldApply = FlowDebuggerController.snapshotManifestEpoch() == startEpoch &&
                    FlowDebuggerController.shouldAutoReloadFile(
                        canonicalPath,
                        modified,
                        latestRejected,
                        lastRejectedModifiedMs
                    )
                if (!shouldApply) return@withLock
                val accepted = synchronized(HotReloadPolicyHolder.hotReloadCommitLock) {
                    HotReloadCoordinator.loadValidatedManifest(content, isDebuggable, isSharedDefaultFile).also { loaded ->
                        if (loaded) {
                            FlowDebuggerController.recordHotReloadFile(canonicalPath, modified)
                        }
                    }
                }
                if (!accepted) {
                    synchronized(rejectedPathsLock) {
                        rejectedModifiedByPath[canonicalPath] = modified
                    }
                    lastRejectedModifiedMs = modified
                }
            }
        }
    }

    private fun wrapWindowCallbackIfNeeded(activity: Activity, session: ActivitySession) {
        try {
            val currentCallback = activity.window?.callback ?: return
            val existingWrapper = synchronized(sessionsLock) { session.windowCallbackWrapperRef?.get() }
            if (isWrapperAlreadyActive(currentCallback, existingWrapper)) return
            existingWrapper?.isDetached = true
            val newWrapper = WindowCallbackWrapper(currentCallback)
            if (!registerNewWindowWrapper(session, newWrapper)) return
            activity.window.callback = newWrapper
        } catch (t: Throwable) {
            if (t is VirtualMachineError || t is CancellationException) throw t
            // Ignored if window callback is unavailable in mocks
        }
    }

    private fun isWrapperAlreadyActive(
        currentCallback: android.view.Window.Callback,
        existingWrapper: WindowCallbackWrapper?
    ): Boolean {
        val matchesExisting = existingWrapper != null &&
            !existingWrapper.isDetached &&
            WindowCallbackWrapper.isWrapperInChain(currentCallback, existingWrapper)
        return matchesExisting || WindowCallbackWrapper.hasActiveWrapperInChain(currentCallback)
    }

    private fun registerNewWindowWrapper(
        session: ActivitySession,
        newWrapper: WindowCallbackWrapper
    ): Boolean {
        val wasDestroyed = synchronized(sessionsLock) {
            if (session.isDestroyed) true
            else {
                session.windowCallbackWrapperRef = WeakReference(newWrapper)
                false
            }
        }
        if (wasDestroyed) newWrapper.isDetached = true
        return !wasDestroyed
    }

    private fun setupPredictiveBackNavigation(activity: Activity, session: ActivitySession) {
        if (effectiveSdkInt < Build.VERSION_CODES.TIRAMISU) return
        var oldBackJob: Job? = null
        var oldHelper: Api33BackCallbackHelper? = null
        synchronized(sessionsLock) {
            if (session.isDestroyed) return
            oldBackJob = session.backJob
            oldHelper = session.backCallbackHelper
            session.backJob = null
            session.backCallbackHelper = null
        }
        oldBackJob?.cancel()
        oldHelper?.unregister()

        val helper = Api33BackCallbackHelper(WeakReference(activity)) {
            FlowDebuggerController.close()
        }
        val job = CoroutineScope(supervisorJob + mainDispatcher).launch {
            try {
                FlowDebuggerController.isOpen.collect { isOpen ->
                    if (isOpen) {
                        helper.register()
                    } else {
                        helper.unregister()
                    }
                }
            } finally {
                helper.unregister()
            }
        }
        val shouldCancelImmediately = synchronized(sessionsLock) {
            if (session.isDestroyed) {
                true
            } else {
                session.backJob = job
                session.backCallbackHelper = helper
                false
            }
        }
        if (shouldCancelImmediately) {
            job.cancel()
            helper.unregister()
        }
    }

    private fun attachOverlays(activity: Activity, session: ActivitySession) {
        val decorView = findDecorViewGroup(activity) ?: return
        val touchTargetOverlay = getOrCreateTouchTargetOverlay(decorView, activity)
        val layoutBoundsOverlay = getOrCreateLayoutBoundsOverlay(decorView, activity)
        ensureComposeOverlayAttached(decorView, activity, session)
        observeOverlayVisibility(session, touchTargetOverlay, layoutBoundsOverlay)
    }

    private fun findDecorViewGroup(activity: Activity): ViewGroup? {
        return try {
            activity.window.decorView as? ViewGroup
        } catch (_: Throwable) {
            null
        }
    }

    private fun getOrCreateTouchTargetOverlay(decorView: ViewGroup, activity: Activity): TouchTargetOverlayView? {
        val existing = try {
            decorView.findViewWithTag(TAG_TOUCH_TARGET_OVERLAY) as? TouchTargetOverlayView
        } catch (_: Throwable) {
            null
        }
        if (existing != null) return existing
        return try {
            TouchTargetOverlayView(activity, activity).apply {
                tag = TAG_TOUCH_TARGET_OVERLAY
                elevation = 999f
                translationZ = 999f
                minTouchTargetDp = FlowDebuggerController.minTouchTargetDp.value
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                visibility = if (FlowDebuggerController.isTouchTargetOverlayEnabled.value) View.VISIBLE else View.GONE
            }.also { decorView.addView(it) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun getOrCreateLayoutBoundsOverlay(decorView: ViewGroup, activity: Activity): LayoutBoundsOverlayView? {
        val existing = try {
            decorView.findViewWithTag(TAG_LAYOUT_BOUNDS_OVERLAY) as? LayoutBoundsOverlayView
        } catch (_: Throwable) {
            null
        }
        if (existing != null) return existing
        return try {
            LayoutBoundsOverlayView(activity, activity).apply {
                tag = TAG_LAYOUT_BOUNDS_OVERLAY
                elevation = 999f
                translationZ = 999f
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                visibility = if (FlowDebuggerController.isLayoutBoundsEnabled.value) View.VISIBLE else View.GONE
            }.also { decorView.addView(it) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun createDefaultComposeOverlay(activity: Activity): View {
        return ComposeView(activity).apply {
            tag = TAG_FLOW_OVERLAY
            elevation = 1000f
            translationZ = 1000f
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setContent {
                FlowDebuggerOverlay()
            }
        }
    }

    private fun ensureComposeOverlayAttached(
        decorView: ViewGroup,
        activity: Activity,
        session: ActivitySession
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val existing = try {
            decorView.findViewWithTag<View>(TAG_FLOW_OVERLAY)
        } catch (t: Throwable) {
            if (t is VirtualMachineError || t is CancellationException) throw t
            null
        }
        if (existing != null) {
            clearPendingAttachListener(session)
            return
        }
        if (decorView.isAttachedToWindow) {
            clearPendingAttachListener(session)
            attachComposeOverlayNow(decorView, activity)
            return
        }
        registerPendingAttachListener(decorView, activity, session)
    }

    private fun registerPendingAttachListener(
        decorView: ViewGroup,
        activity: Activity,
        session: ActivitySession
    ) {
        clearPendingAttachListener(session)
        val activityRef = WeakReference(activity)
        val decorViewRef = WeakReference(decorView)
        val listener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                removeAttachListenerSafely(v, this)
                clearSessionPendingListenerIfMatches(session, this)
                val attachedDecor = decorViewRef.get() ?: return
                val targetActivity = activityRef.get() ?: return
                attachedDecor.post {
                    attachComposeOverlayNow(attachedDecor, targetActivity)
                }
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        }
        val registered = synchronized(sessionsLock) {
            if (session.isDestroyed) {
                false
            } else {
                session.pendingAttachListener = listener
                session.pendingAttachDecorViewRef = decorViewRef
                true
            }
        }
        if (!registered) return

        try {
            decorView.addOnAttachStateChangeListener(listener)
        } catch (t: Throwable) {
            if (t is VirtualMachineError || t is CancellationException) throw t
            clearSessionPendingListenerIfMatches(session, listener)
        }
    }

    private fun clearSessionPendingListenerIfMatches(
        session: ActivitySession,
        listener: View.OnAttachStateChangeListener
    ) {
        synchronized(sessionsLock) {
            if (session.pendingAttachListener === listener) {
                session.pendingAttachListener = null
                session.pendingAttachDecorViewRef = null
            }
        }
    }

    private fun attachComposeOverlayNow(decorView: ViewGroup, activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed || !decorView.isAttachedToWindow) return
        val session = findSession(activity)?.takeIf { !it.isDestroyed } ?: return
        if (findExistingComposeOverlay(decorView) != null) return
        addComposeOverlayWithOwners(decorView, activity, session)
    }

    private fun findExistingComposeOverlay(decorView: ViewGroup): View? = try {
        decorView.findViewWithTag<View>(TAG_FLOW_OVERLAY)
    } catch (t: Throwable) {
        if (t is VirtualMachineError || t is CancellationException) throw t
        null
    }

    private fun addComposeOverlayWithOwners(decorView: ViewGroup, activity: Activity, session: ActivitySession) {
        try {
            val composeOverlay = composeOverlayFactory(activity)
            if (decorView.findViewTreeLifecycleOwner() == null) {
                composeOverlay.setViewTreeLifecycleOwner(session.fallbackLifecycleOwner)
            }
            if (decorView.findViewTreeSavedStateRegistryOwner() == null) {
                composeOverlay.setViewTreeSavedStateRegistryOwner(session.fallbackLifecycleOwner)
            }
            decorView.addView(composeOverlay)
        } catch (t: Throwable) {
            if (t is VirtualMachineError || t is CancellationException) throw t
            // Best effort on mock/headless environments
        }
    }

    private fun observeOverlayVisibility(
        session: ActivitySession,
        targetOverlay: TouchTargetOverlayView?,
        boundsOverlay: LayoutBoundsOverlayView?
    ) {
        val targetRef = targetOverlay?.let { WeakReference(it) }
        val boundsRef = boundsOverlay?.let { WeakReference(it) }
        val oldObserverJob = synchronized(sessionsLock) {
            if (session.isDestroyed) return
            session.overlayObserverJob.also { session.overlayObserverJob = null }
        }
        oldObserverJob?.cancel()

        val job = CoroutineScope(supervisorJob + mainDispatcher).launch {
            launch {
                FlowDebuggerController.isTouchTargetOverlayEnabled.collect { isEnabled ->
                    updateViewVisibilitySafely(targetRef?.get(), isEnabled)
                }
            }
            launch {
                FlowDebuggerController.minTouchTargetDp.collect { threshold ->
                    try {
                        targetRef?.get()?.minTouchTargetDp = threshold
                    } catch (e: Throwable) {
                        if (e is VirtualMachineError || e is CancellationException) throw e
                        // Best effort on mock/headless environments
                    }
                }
            }
            launch {
                FlowDebuggerController.isLayoutBoundsEnabled.collect { isEnabled ->
                    updateViewVisibilitySafely(boundsRef?.get(), isEnabled)
                }
            }
        }
        val shouldCancelImmediately = synchronized(sessionsLock) {
            if (session.isDestroyed) {
                true
            } else {
                session.overlayObserverJob = job
                false
            }
        }
        if (shouldCancelImmediately) {
            job.cancel()
        }
    }

    private fun updateViewVisibilitySafely(view: View?, isEnabled: Boolean) {
        try {
            view?.visibility = if (isEnabled) View.VISIBLE else View.GONE
            view?.invalidate()
        } catch (_: Throwable) {
            // Best effort
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        val session = getOrCreateSession(activity)
        session.fallbackLifecycleOwner.moveToState(Lifecycle.State.CREATED)
    }

    override fun onActivityStarted(activity: Activity) {
        val session = getOrCreateSession(activity)
        session.fallbackLifecycleOwner.moveToState(Lifecycle.State.STARTED)
    }

    override fun onActivityPaused(activity: Activity) {
        val session = findSession(activity) ?: return
        var backJobToCancel: Job? = null
        var helperToUnregister: Api33BackCallbackHelper? = null
        var listenerToRemove: View.OnAttachStateChangeListener? = null
        var decorToDetach: ViewGroup? = null
        val shouldMoveToStarted = synchronized(sessionsLock) {
            backJobToCancel = session.backJob
            helperToUnregister = session.backCallbackHelper
            listenerToRemove = session.pendingAttachListener
            decorToDetach = session.pendingAttachDecorViewRef?.get()
            session.backJob = null
            session.backCallbackHelper = null
            session.pendingAttachListener = null
            session.pendingAttachDecorViewRef = null
            !session.isDestroyed
        }
        backJobToCancel?.cancel()
        helperToUnregister?.unregister()
        removeAttachListenerSafely(decorToDetach, listenerToRemove)
        if (shouldMoveToStarted) {
            session.fallbackLifecycleOwner.moveToStateIfAtLeast(
                minState = Lifecycle.State.RESUMED,
                target = Lifecycle.State.STARTED
            )
        }
    }

    override fun onActivityStopped(activity: Activity) {
        val session = findSession(activity) ?: return
        var observerJobToCancel: Job? = null
        val shouldMoveToCreated = synchronized(sessionsLock) {
            observerJobToCancel = session.overlayObserverJob
            session.overlayObserverJob = null
            !session.isDestroyed
        }
        observerJobToCancel?.cancel()
        if (shouldMoveToCreated) {
            session.fallbackLifecycleOwner.moveToStateIfAtLeast(
                minState = Lifecycle.State.STARTED,
                target = Lifecycle.State.CREATED
            )
        }
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) {
        val cleanup = removeSession(activity)
        if (cleanup != null) {
            runCleanups(listOf(cleanup))
        }
        detachOverlays(activity)
        unwrapWindowCallback(activity)
        PlatformDispatcher.detachActivity(activity)
    }

    private fun resolveCanonicalActivityClass(activity: Activity): String {
        return activity.javaClass.name
            .substringBefore("\$ByteBuddy\$")
            .substringBefore("\$Subclass")
    }

    private fun detachOverlays(activity: Activity) {
        val decorView = findDecorViewGroup(activity) ?: return
        removeTaggedViewSafely(decorView, TAG_TOUCH_TARGET_OVERLAY)
        removeTaggedViewSafely(decorView, TAG_LAYOUT_BOUNDS_OVERLAY)
        removeTaggedViewSafely(decorView, TAG_FLOW_OVERLAY)
    }

    private fun removeTaggedViewSafely(decorView: ViewGroup, tag: String) {
        try {
            val view = decorView.findViewWithTag<View>(tag)
            if (view != null) {
                decorView.removeView(view)
            }
        } catch (_: Throwable) {
            // Best effort
        }
    }

    private fun unwrapWindowCallback(activity: Activity) {
        try {
            val currentCallback = activity.window?.callback ?: return
            WindowCallbackWrapper.detachAllInChain(currentCallback)
            if (currentCallback is WindowCallbackWrapper) {
                activity.window.callback = currentCallback.wrapped
            }
        } catch (t: Throwable) {
            if (t is VirtualMachineError || t is CancellationException) throw t
            // Best effort
        }
    }

    internal fun sessionCountForTesting(): Int {
        val cleanups = mutableListOf<SessionCleanup>()
        val count = synchronized(sessionsLock) {
            pruneDeadSessionsLocked(cleanups)
            sessions.values.sumOf { it.size }
        }
        runCleanups(cleanups)
        return count
    }

    internal fun cancelScopeForTesting() {
        val cleanups = mutableListOf<SessionCleanup>()
        synchronized(sessionsLock) {
            sessions.values.forEach { bucket ->
                bucket.forEach { session ->
                    cleanups.add(snapshotAndDestroySessionLocked(session))
                }
            }
            sessions.clear()
        }
        runCleanups(cleanups)
        supervisorJob.cancel()
        supervisorJob = SupervisorJob()
        ioScope = CoroutineScope(supervisorJob + Dispatchers.IO)
    }

    private fun getOrCreateSession(activity: Activity): ActivitySession {
        val cleanups = mutableListOf<SessionCleanup>()
        val key = identityHashProvider(activity)
        val session = synchronized(sessionsLock) {
            pruneDeadSessionsLocked(cleanups)
            val bucket = sessions.getOrPut(key) { mutableListOf() }
            bucket.firstOrNull { it.activityRef.get() === activity && !it.isDestroyed }
                ?: ActivitySession(WeakReference(activity)).also { bucket.add(it) }
        }
        runCleanups(cleanups)
        return session
    }

    private fun findSession(activity: Activity): ActivitySession? {
        val cleanups = mutableListOf<SessionCleanup>()
        val key = identityHashProvider(activity)
        val session = synchronized(sessionsLock) {
            pruneDeadSessionsLocked(cleanups)
            sessions[key]?.firstOrNull { it.activityRef.get() === activity && !it.isDestroyed }
        }
        runCleanups(cleanups)
        return session
    }

    private fun removeSession(activity: Activity): SessionCleanup? {
        val cleanups = mutableListOf<SessionCleanup>()
        val key = identityHashProvider(activity)
        var removedCleanup: SessionCleanup? = null
        synchronized(sessionsLock) {
            pruneDeadSessionsLocked(cleanups)
            val bucket = sessions[key]
            if (bucket != null) {
                val index = bucket.indexOfFirst { it.activityRef.get() === activity }
                if (index >= 0) {
                    val session = bucket.removeAt(index)
                    removedCleanup = snapshotAndDestroySessionLocked(session)
                    if (bucket.isEmpty()) {
                        sessions.remove(key)
                    }
                }
            }
        }
        runCleanups(cleanups)
        return removedCleanup
    }

    private fun clearPendingAttachListener(session: ActivitySession) {
        var listener: View.OnAttachStateChangeListener? = null
        var decorView: ViewGroup? = null
        synchronized(sessionsLock) {
            listener = session.pendingAttachListener
            decorView = session.pendingAttachDecorViewRef?.get()
            session.pendingAttachListener = null
            session.pendingAttachDecorViewRef = null
        }
        removeAttachListenerSafely(decorView, listener)
    }

    private fun pruneDeadSessionsLocked(cleanupsOut: MutableList<SessionCleanup>) {
        val mapIterator = sessions.entries.iterator()
        while (mapIterator.hasNext()) {
            val entry = mapIterator.next()
            val bucket = entry.value
            val bucketIterator = bucket.iterator()
            while (bucketIterator.hasNext()) {
                val session = bucketIterator.next()
                if (session.activityRef.get() == null) {
                    cleanupsOut.add(snapshotAndDestroySessionLocked(session))
                    bucketIterator.remove()
                }
            }
            if (bucket.isEmpty()) {
                mapIterator.remove()
            }
        }
    }

    private fun snapshotAndDestroySessionLocked(session: ActivitySession): SessionCleanup {
        session.isDestroyed = true
        return SessionCleanup(
            backJob = session.backJob,
            overlayObserverJob = session.overlayObserverJob,
            backCallbackHelper = session.backCallbackHelper,
            windowCallbackWrapper = session.windowCallbackWrapperRef?.get(),
            pendingAttachListener = session.pendingAttachListener,
            pendingAttachDecorView = session.pendingAttachDecorViewRef?.get(),
            fallbackLifecycleOwner = session.fallbackLifecycleOwner
        ).also {
            session.backJob = null
            session.overlayObserverJob = null
            session.backCallbackHelper = null
            session.windowCallbackWrapperRef = null
            session.pendingAttachListener = null
            session.pendingAttachDecorViewRef = null
        }
    }

    private fun isOnMainThread(): Boolean {
        return try {
            val mainLooper = Looper.getMainLooper()
            mainLooper == null || Looper.myLooper() == mainLooper
        } catch (e: RuntimeException) {
            true
        }
    }

    private fun runCleanups(
        cleanups: List<SessionCleanup>,
        detachFromSupervisor: Boolean = false
    ) {
        if (cleanups.isEmpty()) return
        for (cleanup in cleanups) {
            cleanup.backJob?.cancel()
            cleanup.overlayObserverJob?.cancel()
            cleanup.windowCallbackWrapper?.isDetached = true
        }
        val applyUiCleanups: () -> Unit = {
            for (cleanup in cleanups) {
                cleanup.backCallbackHelper?.unregister()
                removeAttachListenerSafely(cleanup.pendingAttachDecorView, cleanup.pendingAttachListener)
                cleanup.fallbackLifecycleOwner.moveToState(Lifecycle.State.DESTROYED)
            }
        }
        if (isOnMainThread()) {
            applyUiCleanups()
        } else if (detachFromSupervisor) {
            CoroutineScope(SupervisorJob() + mainDispatcher).launch {
                applyUiCleanups()
            }
        } else {
            ioScope.launch(mainDispatcher) {
                applyUiCleanups()
            }
        }
    }

    private fun removeAttachListenerSafely(
        view: View?,
        listener: View.OnAttachStateChangeListener?
    ) {
        if (view == null || listener == null) return
        try {
            view.removeOnAttachStateChangeListener(listener)
        } catch (t: Throwable) {
            if (t is VirtualMachineError || t is CancellationException) throw t
            // Best effort
        }
    }

    internal typealias FallbackActivityLifecycleOwner = ExtractedFallbackActivityLifecycleOwner

    private class ActivitySession(
        val activityRef: WeakReference<Activity>,
        val fallbackLifecycleOwner: FallbackActivityLifecycleOwner = FallbackActivityLifecycleOwner()
    ) {
        var overlayObserverJob: Job? = null
        var backJob: Job? = null
        var backCallbackHelper: Api33BackCallbackHelper? = null
        var windowCallbackWrapperRef: WeakReference<WindowCallbackWrapper>? = null
        var pendingAttachListener: View.OnAttachStateChangeListener? = null
        var pendingAttachDecorViewRef: WeakReference<ViewGroup>? = null
        var isDestroyed: Boolean = false
    }

    private class SessionCleanup(
        val backJob: Job?,
        val overlayObserverJob: Job?,
        val backCallbackHelper: Api33BackCallbackHelper?,
        val windowCallbackWrapper: WindowCallbackWrapper?,
        val pendingAttachListener: View.OnAttachStateChangeListener?,
        val pendingAttachDecorView: ViewGroup?,
        val fallbackLifecycleOwner: FallbackActivityLifecycleOwner
    )
}

