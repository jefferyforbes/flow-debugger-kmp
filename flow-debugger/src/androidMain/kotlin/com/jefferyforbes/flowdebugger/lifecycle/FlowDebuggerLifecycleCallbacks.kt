package com.jefferyforbes.flowdebugger.lifecycle

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.getPlatformDispatcher
import com.jefferyforbes.flowdebugger.inspector.LayoutBoundsOverlayView
import com.jefferyforbes.flowdebugger.inspector.TouchTargetOverlayView
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class FlowDebuggerLifecycleCallbacks : Application.ActivityLifecycleCallbacks {

    companion object {
        private const val TAG_FLOW_OVERLAY = "TAG_FLOW_DEBUGGER_COMPOSE_OVERLAY"
        private const val TAG_TOUCH_TARGET_OVERLAY = "TAG_TOUCH_TARGET_OVERLAY"
        private const val TAG_LAYOUT_BOUNDS_OVERLAY = "TAG_LAYOUT_BOUNDS_OVERLAY"
        private const val HOT_RELOAD_PATH = "/data/local/tmp/flows.json"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null
    private var lastHotReloadModified: Long = -1L

    override fun onActivityResumed(activity: Activity) {
        val dispatcher = getPlatformDispatcher()
        dispatcher.attachActivity(activity)
        if (FlowDebuggerController.activeScreenName.value == "Unknown") {
            FlowDebuggerController.updateActiveScreen(activity.javaClass.simpleName)
        }

        // Hot-reload dynamic flows if file exists on device and has changed
        try {
            val file = File(HOT_RELOAD_PATH)
            if (file.exists()) {
                val modified = file.lastModified()
                if (modified != lastHotReloadModified) {
                    lastHotReloadModified = modified
                    FlowDebuggerController.loadManifestJson(file.readText())
                }
            }
        } catch (_: Exception) {
            // Best effort
        }

        // Wrap Window.Callback to intercept shortcuts (Cmd+M, F12, F2, Ctrl+D)
        val currentCallback = activity.window.callback
        if (currentCallback != null && currentCallback !is WindowCallbackWrapper) {
            activity.window.callback = WindowCallbackWrapper(currentCallback)
        }

        attachOverlays(activity)
    }

    private fun attachOverlays(activity: Activity) {
        val decorView = activity.window.decorView as? ViewGroup ?: return

        var touchTargetOverlay =
            decorView.findViewWithTag<TouchTargetOverlayView>(TAG_TOUCH_TARGET_OVERLAY)
        if (touchTargetOverlay == null) {
            touchTargetOverlay = TouchTargetOverlayView(activity, activity).apply {
                tag = TAG_TOUCH_TARGET_OVERLAY
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                visibility =
                    if (FlowDebuggerController.isTouchTargetOverlayEnabled.value) View.VISIBLE else View.GONE
            }
            decorView.addView(touchTargetOverlay)
        }

        var layoutBoundsOverlay =
            decorView.findViewWithTag<LayoutBoundsOverlayView>(TAG_LAYOUT_BOUNDS_OVERLAY)
        if (layoutBoundsOverlay == null) {
            layoutBoundsOverlay = LayoutBoundsOverlayView(activity, activity).apply {
                tag = TAG_LAYOUT_BOUNDS_OVERLAY
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                visibility =
                    if (FlowDebuggerController.isLayoutBoundsEnabled.value) View.VISIBLE else View.GONE
            }
            decorView.addView(layoutBoundsOverlay)
        }

        val existingComposeOverlay = decorView.findViewWithTag<View>(TAG_FLOW_OVERLAY)
        if (existingComposeOverlay == null) {
            val composeOverlay = ComposeView(activity).apply {
                tag = TAG_FLOW_OVERLAY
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
        }

        observerJob?.cancel()
        observerJob = scope.launch {
            launch {
                FlowDebuggerController.isTouchTargetOverlayEnabled.collect { isEnabled ->
                    touchTargetOverlay.visibility = if (isEnabled) View.VISIBLE else View.GONE
                    touchTargetOverlay.invalidate()
                }
            }
            launch {
                FlowDebuggerController.isLayoutBoundsEnabled.collect { isEnabled ->
                    layoutBoundsOverlay.visibility = if (isEnabled) View.VISIBLE else View.GONE
                    layoutBoundsOverlay.invalidate()
                }
            }
        }
    }

    override fun onActivityPaused(activity: Activity) {
        observerJob?.cancel()
        observerJob = null
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
