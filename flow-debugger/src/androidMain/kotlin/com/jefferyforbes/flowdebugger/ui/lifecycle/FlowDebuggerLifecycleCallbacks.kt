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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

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
    }

    private val effectiveSdkInt: Int
        get() = sdkIntOverride ?: Build.VERSION.SDK_INT

    private var supervisorJob = SupervisorJob()
    private var ioScope = CoroutineScope(supervisorJob + Dispatchers.IO)
    private var observerJob: Job? = null
    private var backJob: Job? = null
    private var activeActivityClass: String? = null
    private var backCallbackHelper: Api33BackCallbackHelper? = null

    override fun onActivityResumed(activity: Activity) {
        PlatformDispatcher.attachActivity(activity)

        val currentActivityClass = resolveCanonicalActivityClass(activity)
        if (FlowDebuggerController.activeScreenName.value == "Unknown" ||
            currentActivityClass != lastResumedActivityClass
        ) {
            val simpleName = currentActivityClass.substringAfterLast('.').substringAfterLast('$')
            FlowDebuggerController.updateActiveScreen(simpleName)
        }
        lastResumedActivityClass = currentActivityClass
        activeActivityClass = currentActivityClass

        // Hot-reload dynamic flows on IO dispatcher if package-specific or shared manifest exists on device
        ioScope.launch {
            try {
                val pkgName = activity.packageName
                val packageSpecificFile = File("/data/local/tmp/flows_${pkgName}.json")
                val defaultFile = File(FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH)
                val targetFile = when {
                    packageSpecificFile.exists() && packageSpecificFile.isFile -> packageSpecificFile
                    defaultFile.exists() && defaultFile.isFile -> defaultFile
                    else -> null
                }
                if (targetFile != null) {
                    val modified = targetFile.lastModified()
                    if (modified != FlowDebuggerController.lastHotReloadModifiedMs &&
                        modified != lastRejectedModifiedMs
                    ) {
                        val content = targetFile.readText()
                        withContext(Dispatchers.Main) {
                            val accepted = FlowDebuggerController.loadManifestJson(content, validateAppId = true)
                            if (accepted) {
                                FlowDebuggerController.lastHotReloadModifiedMs = modified
                            } else {
                                lastRejectedModifiedMs = modified
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Best effort
            }
        }

        // Wrap Window.Callback to intercept shortcuts (Cmd+M, F12, F2, Ctrl+D)
        try {
            val currentCallback = activity.window.callback
            if (currentCallback != null && currentCallback !is WindowCallbackWrapper) {
                activity.window.callback = WindowCallbackWrapper(currentCallback)
            }
        } catch (_: Throwable) {
            // Ignored if window callback is unavailable in mocks
        }

        setupPredictiveBackNavigation(activity)
        attachOverlays(activity)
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
        val decorView = try {
            activity.window.decorView as? ViewGroup
        } catch (_: Throwable) {
            null
        } ?: return

        var touchTargetOverlay: TouchTargetOverlayView? = try {
            decorView.findViewWithTag(TAG_TOUCH_TARGET_OVERLAY) as? TouchTargetOverlayView
        } catch (_: Throwable) {
            null
        }
        if (touchTargetOverlay == null) {
            try {
                touchTargetOverlay = TouchTargetOverlayView(activity, activity).apply {
                    tag = TAG_TOUCH_TARGET_OVERLAY
                    elevation = 999f
                    translationZ = 999f
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    visibility =
                        if (FlowDebuggerController.isTouchTargetOverlayEnabled.value) View.VISIBLE else View.GONE
                }
                decorView.addView(touchTargetOverlay)
            } catch (_: Throwable) {
                // Best effort on mock/headless environments
            }
        }

        var layoutBoundsOverlay: LayoutBoundsOverlayView? = try {
            decorView.findViewWithTag(TAG_LAYOUT_BOUNDS_OVERLAY) as? LayoutBoundsOverlayView
        } catch (_: Throwable) {
            null
        }
        if (layoutBoundsOverlay == null) {
            try {
                layoutBoundsOverlay = LayoutBoundsOverlayView(activity, activity).apply {
                    tag = TAG_LAYOUT_BOUNDS_OVERLAY
                    elevation = 999f
                    translationZ = 999f
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    visibility =
                        if (FlowDebuggerController.isLayoutBoundsEnabled.value) View.VISIBLE else View.GONE
                }
                decorView.addView(layoutBoundsOverlay)
            } catch (_: Throwable) {
                // Best effort on mock/headless environments
            }
        }

        val existingComposeOverlay = decorView.findViewWithTag<View>(TAG_FLOW_OVERLAY)
        if (existingComposeOverlay == null) {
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

        val targetOverlay = touchTargetOverlay
        val boundsOverlay = layoutBoundsOverlay
        observerJob?.cancel()
        observerJob = CoroutineScope(supervisorJob + Dispatchers.Main.immediate).launch {
            launch {
                FlowDebuggerController.isTouchTargetOverlayEnabled.collect { isEnabled ->
                    try {
                        targetOverlay?.visibility = if (isEnabled) View.VISIBLE else View.GONE
                        targetOverlay?.invalidate()
                    } catch (_: Throwable) {
                        // Best effort
                    }
                }
            }
            launch {
                FlowDebuggerController.isLayoutBoundsEnabled.collect { isEnabled ->
                    try {
                        boundsOverlay?.visibility = if (isEnabled) View.VISIBLE else View.GONE
                        boundsOverlay?.invalidate()
                    } catch (_: Throwable) {
                        // Best effort
                    }
                }
            }
        }
    }

    override fun onActivityPaused(activity: Activity) {
        if (activeActivityClass == resolveCanonicalActivityClass(activity)) {
            activeActivityClass = null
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
        if (activeActivityClass == resolveCanonicalActivityClass(activity)) {
            activeActivityClass = null
            backJob?.cancel()
            backJob = null
            backCallbackHelper?.unregister()
            backCallbackHelper = null
            observerJob?.cancel()
            observerJob = null
        }
        try {
            val currentCallback = activity.window.callback
            if (currentCallback is WindowCallbackWrapper) {
                activity.window.callback = currentCallback.wrapped
            }
        } catch (_: Throwable) {
            // Best effort
        }
        PlatformDispatcher.detachActivity(activity)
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
