package com.jefferyforbes.flowdebugger.ui.lifecycle

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.inspector.LayoutBoundsOverlayView
import com.jefferyforbes.flowdebugger.inspector.TouchTargetOverlayView
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerOverlay
import com.jefferyforbes.flowdebugger.ui.window.ActivityWindowKeepScreenOnHelper
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

        @JvmStatic
        internal fun resetCompanionStateForTesting() {
            lastResumedActivityClass = null
            sdkIntOverride = null
            lastRejectedModifiedMs = -1L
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
    private var observerJob: Job? = null
    private var backJob: Job? = null
    private var activeActivityRef: WeakReference<Activity>? = null
    private var backCallbackHelper: Api33BackCallbackHelper? = null

    override fun onActivityResumed(activity: Activity) {
        PlatformDispatcher.attachActivity(activity)
        updateScreenNameForResumedActivity(activity)
        activeActivityRef = WeakReference(activity)
        scheduleAutoHotReload(activity)
        wrapWindowCallbackIfNeeded(activity)
        setupPredictiveBackNavigation(activity)
        attachOverlays(activity)
    }

    private fun updateScreenNameForResumedActivity(activity: Activity) {
        val currentActivityClass = resolveCanonicalActivityClass(activity)
        if (FlowDebuggerController.activeScreenName.value == "Unknown" ||
            currentActivityClass != lastResumedActivityClass
        ) {
            val simpleName = currentActivityClass.substringAfterLast('.').substringAfterLast('$')
            FlowDebuggerController.updateActiveScreen(simpleName)
        }
        lastResumedActivityClass = currentActivityClass
    }

    private fun scheduleAutoHotReload(activity: Activity) {
        val pkgName = try { activity.packageName } catch (_: Throwable) { null }
        ioScope.launch {
            try {
                checkAndApplyDeviceManifest(pkgName)
            } catch (_: Exception) {
                // Best effort
            }
        }
    }

    private suspend fun checkAndApplyDeviceManifest(pkgName: String?) {
        val targetFile = resolveAutoReloadCandidateFile(pkgName) ?: return
        val canonicalPath = targetFile.canonicalPath
        val modified = targetFile.lastModified()
        if (!FlowDebuggerController.shouldAutoReloadFile(canonicalPath, modified, lastRejectedModifiedMs)) {
            return
        }
        val content = targetFile.readText()
        withContext(Dispatchers.Main) {
            val accepted = FlowDebuggerController.loadManifestJson(content, validateAppId = true)
            if (accepted) {
                FlowDebuggerController.recordHotReloadFile(canonicalPath, modified)
            } else {
                lastRejectedModifiedMs = modified
            }
        }
    }

    private fun resolveAutoReloadCandidateFile(pkgName: String?): File? {
        val packageSpecificFile = if (!pkgName.isNullOrBlank()) {
            File("/data/local/tmp/flows_${pkgName}.json")
        } else {
            null
        }
        val defaultFile = File(FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH)
        return when {
            packageSpecificFile != null && packageSpecificFile.exists() && packageSpecificFile.isFile -> packageSpecificFile
            defaultFile.exists() && defaultFile.isFile -> defaultFile
            else -> null
        }
    }

    private fun wrapWindowCallbackIfNeeded(activity: Activity) {
        try {
            val currentCallback = activity.window.callback
            if (currentCallback != null && currentCallback !is WindowCallbackWrapper) {
                activity.window.callback = WindowCallbackWrapper(currentCallback)
            }
        } catch (_: Throwable) {
            // Ignored if window callback is unavailable in mocks
        }
    }

    private fun setupPredictiveBackNavigation(activity: Activity) {
        if (effectiveSdkInt < Build.VERSION_CODES.TIRAMISU) return
        backCallbackHelper?.unregister()
        val helper = Api33BackCallbackHelper(activity) {
            FlowDebuggerController.close()
        }
        backCallbackHelper = helper

        backJob?.cancel()
        backJob = CoroutineScope(supervisorJob + Dispatchers.Main.immediate).launch {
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
    }

    private fun attachOverlays(activity: Activity) {
        val decorView = findDecorViewGroup(activity) ?: return
        val touchTargetOverlay = getOrCreateTouchTargetOverlay(decorView, activity)
        val layoutBoundsOverlay = getOrCreateLayoutBoundsOverlay(decorView, activity)
        ensureComposeOverlayAttached(decorView, activity)
        observeOverlayVisibility(touchTargetOverlay, layoutBoundsOverlay)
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

    private fun ensureComposeOverlayAttached(decorView: ViewGroup, activity: Activity) {
        val existing = try {
            decorView.findViewWithTag<View>(TAG_FLOW_OVERLAY)
        } catch (_: Throwable) {
            null
        }
        if (existing != null) return
        try {
            val composeOverlay = ComposeView(activity).apply {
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
            decorView.addView(composeOverlay)
        } catch (_: Throwable) {
            // Best effort on mock/headless environments
        }
    }

    private fun observeOverlayVisibility(
        targetOverlay: TouchTargetOverlayView?,
        boundsOverlay: LayoutBoundsOverlayView?
    ) {
        observerJob?.cancel()
        observerJob = CoroutineScope(supervisorJob + Dispatchers.Main.immediate).launch {
            launch {
                FlowDebuggerController.isTouchTargetOverlayEnabled.collect { isEnabled ->
                    updateViewVisibilitySafely(targetOverlay, isEnabled)
                }
            }
            launch {
                FlowDebuggerController.minTouchTargetDp.collect { threshold ->
                    try {
                        targetOverlay?.minTouchTargetDp = threshold
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        // Best effort on mock/headless environments
                    }
                }
            }
            launch {
                FlowDebuggerController.isLayoutBoundsEnabled.collect { isEnabled ->
                    updateViewVisibilitySafely(boundsOverlay, isEnabled)
                }
            }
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

    override fun onActivityPaused(activity: Activity) {
        clearActiveActivityIfMatches(activity)
    }

    private fun clearActiveActivityIfMatches(activity: Activity) {
        if (activeActivityRef?.get() === activity) {
            activeActivityRef = null
            backJob?.cancel()
            backJob = null
            backCallbackHelper?.unregister()
            backCallbackHelper = null
            observerJob?.cancel()
            observerJob = null
        }
    }

    private fun resolveCanonicalActivityClass(activity: Activity): String {
        return activity.javaClass.name
            .substringBefore("\$ByteBuddy\$")
            .substringBefore("\$Subclass")
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) {
        clearActiveActivityIfMatches(activity)
        detachOverlays(activity)
        unwrapWindowCallback(activity)
        PlatformDispatcher.detachActivity(activity)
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
            val currentCallback = activity.window.callback
            if (currentCallback is WindowCallbackWrapper) {
                activity.window.callback = currentCallback.wrapped
            }
        } catch (_: Throwable) {
            // Best effort
        }
    }

    internal fun cancelScopeForTesting() {
        backJob?.cancel()
        backJob = null
        observerJob?.cancel()
        observerJob = null
        supervisorJob.cancel()
        supervisorJob = SupervisorJob()
        ioScope = CoroutineScope(supervisorJob + Dispatchers.IO)
    }

    private class Api33BackCallbackHelper(
        private val activity: Activity,
        private val onBack: () -> Unit
    ) {
        private var isRegistered = false
        private val callback = OnBackInvokedCallback { onBack() }

        fun register() {
            if (!isRegistered && !activity.isFinishing && !activity.isDestroyed) {
                try {
                    activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        callback
                    )
                    isRegistered = true
                } catch (_: Throwable) {
                    // Ignored on mock/unsupported environments
                }
            }
        }

        fun unregister() {
            if (isRegistered) {
                try {
                    activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
                } catch (_: Throwable) {
                    // Ignored if dispatcher was already released
                }
                isRegistered = false
            }
        }
    }
}

