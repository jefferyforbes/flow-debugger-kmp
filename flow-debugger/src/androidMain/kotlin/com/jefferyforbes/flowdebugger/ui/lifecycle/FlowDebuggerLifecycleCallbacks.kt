package com.jefferyforbes.flowdebugger.ui.lifecycle

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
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
    }

    private val supervisorJob = SupervisorJob()
    private val ioScope = CoroutineScope(supervisorJob + Dispatchers.IO)
    private var observerJob: Job? = null
    private var activeActivityClass: String? = null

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

        // Hot-reload dynamic flows on IO dispatcher if file exists on device and has changed
        ioScope.launch {
            try {
                val file = File(FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH)
                if (file.exists() && file.isFile) {
                    val modified = file.lastModified()
                    if (modified != FlowDebuggerController.lastHotReloadModifiedMs) {
                        FlowDebuggerController.lastHotReloadModifiedMs = modified
                        val content = file.readText()
                        withContext(Dispatchers.Main) {
                            FlowDebuggerController.loadManifestJson(content)
                        }
                    }
                }
            } catch (_: Exception) {
                // Best effort
            }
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
        }

        var layoutBoundsOverlay =
            decorView.findViewWithTag<LayoutBoundsOverlayView>(TAG_LAYOUT_BOUNDS_OVERLAY)
        if (layoutBoundsOverlay == null) {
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
        }

        val existingComposeOverlay = decorView.findViewWithTag<View>(TAG_FLOW_OVERLAY)
        if (existingComposeOverlay == null) {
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
        }

        observerJob?.cancel()
        observerJob = CoroutineScope(supervisorJob + Dispatchers.Main.immediate).launch {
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
        if (activeActivityClass == resolveCanonicalActivityClass(activity)) {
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
    override fun onActivityDestroyed(activity: Activity) = Unit
}
