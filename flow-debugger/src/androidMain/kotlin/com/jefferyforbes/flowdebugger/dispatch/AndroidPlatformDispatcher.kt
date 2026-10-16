package com.jefferyforbes.flowdebugger.dispatch

import android.app.Activity
import android.content.Intent
import android.net.Uri
import com.jefferyforbes.flowdebugger.inspector.LayoutAuditor
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.StepType
import java.lang.ref.WeakReference

actual class PlatformDispatcher {

    private var currentActivityRef: WeakReference<Activity>? = null
    private var isTouchOverlayEnabled = false
    private var isLayoutOverlayEnabled = false

    fun attachActivity(activity: Activity) {
        currentActivityRef = WeakReference(activity)
    }

    actual fun dispatchStep(step: FlowStep) {
        val activity = currentActivityRef?.get() ?: return
        when (step.type) {
            StepType.ACTIVITY -> {
                try {
                    val targetClass = Class.forName(step.target)
                    val intent = Intent(activity, targetClass).apply {
                        step.extras.forEach { (k, v) -> putExtra(k, v) }
                    }
                    activity.startActivity(intent)
                } catch (_: Exception) {
                    // Class not found or failed to start
                }
            }
            StepType.DEEPLINK -> {
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(step.target)).apply {
                        step.extras.forEach { (k, v) -> putExtra(k, v) }
                    }
                    activity.startActivity(intent)
                } catch (_: Exception) {
                    // Failed to handle deep link
                }
            }
            StepType.BROADCAST -> {
                try {
                    val intent = Intent(step.target).apply {
                        setPackage(activity.packageName)
                        if (!step.scenarioId.isNullOrBlank()) {
                            putExtra("scenario_id", step.scenarioId)
                        }
                        step.stateToggles.forEach { (k, v) -> putExtra("toggle_$k", v) }
                        step.extras.forEach { (k, v) -> putExtra(k, v) }
                    }
                    activity.sendBroadcast(intent)
                } catch (_: Exception) {
                    // Failed to send broadcast
                }
            }
            StepType.ROUTE -> {
                // Route navigation: Send internal broadcast or route intent
                val intent = Intent("com.jefferyforbes.flowdebugger.NAVIGATE_ROUTE").apply {
                    setPackage(activity.packageName)
                    putExtra("route", step.target)
                    if (!step.scenarioId.isNullOrBlank()) {
                        putExtra("scenario_id", step.scenarioId)
                    }
                    step.stateToggles.forEach { (k, v) -> putExtra("toggle_$k", v) }
                    step.extras.forEach { (k, v) -> putExtra(k, v) }
                }
                activity.sendBroadcast(intent)
            }
        }
    }

    actual fun auditLayout(): String {
        val activity = currentActivityRef?.get()
        return if (activity != null) {
            LayoutAuditor.audit(activity)
        } else {
            """{"error": "No active activity"}"""
        }
    }

    actual fun setTouchTargetOverlay(enabled: Boolean) {
        isTouchOverlayEnabled = enabled
    }

    actual fun setLayoutBoundsOverlay(enabled: Boolean) {
        isLayoutOverlayEnabled = enabled
    }
}

private val androidDispatcherInstance = PlatformDispatcher()

actual fun getPlatformDispatcher(): PlatformDispatcher = androidDispatcherInstance
