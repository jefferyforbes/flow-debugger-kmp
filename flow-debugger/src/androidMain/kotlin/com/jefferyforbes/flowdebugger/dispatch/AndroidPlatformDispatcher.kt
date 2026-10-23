package com.jefferyforbes.flowdebugger.dispatch

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.util.Log
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.inspector.LayoutAuditor
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.StepType
import java.lang.ref.WeakReference
import kotlin.concurrent.Volatile

/**
 * Android implementation of [PlatformDispatcher] handling Activity intents, deep links,
 * broadcasts, route dispatches, and live window layout audits.
 */
actual object PlatformDispatcher {

    interface ScreenOnDelegate {
        fun setKeepScreenOn(activity: Activity, enabled: Boolean)
        fun removeActivity(activity: Activity) {}
        fun clear() {}
    }

    private const val TAG = "FlowDebugger"

    private var currentActivityRef: WeakReference<Activity>? = null

    @Volatile
    var isKeepScreenOn: Boolean = false
        internal set

    @Volatile
    var screenOnDelegate: ScreenOnDelegate? = null

    fun attachActivity(activity: Activity) {
        currentActivityRef = WeakReference(activity)
        if (FlowDebuggerController.isEngaged.value) {
            screenOnDelegate?.setKeepScreenOn(activity, true)
        }
    }

    fun detachActivity(activity: Activity) {
        if (currentActivityRef?.get() === activity) {
            currentActivityRef = null
        }
        screenOnDelegate?.removeActivity(activity)
    }

    internal fun clearActivityForTesting() {
        currentActivityRef = null
        isKeepScreenOn = false
        screenOnDelegate?.clear()
    }

    actual fun setKeepScreenOn(enabled: Boolean) {
        isKeepScreenOn = enabled
        val activity = currentActivityRef?.get() ?: return
        screenOnDelegate?.setKeepScreenOn(activity, enabled)
    }

    private fun isHeadlessOrMainThread(): Boolean = try {
        val mainLooper = Looper.getMainLooper()
        mainLooper == null || Looper.myLooper() == mainLooper
    } catch (_: Throwable) {
        true
    }

    actual fun dispatchStep(step: FlowStep) {
        val activity = currentActivityRef?.get()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            FlowDebuggerController.reportError("Cannot dispatch step '${step.name}': no active Activity")
            return
        }
        when (step.type) {
            StepType.ACTIVITY -> {
                try {
                    val targetClass = Class.forName(step.target)
                    val intent = Intent(activity, targetClass).apply {
                        putStepExtras(step)
                    }
                    activity.startActivity(intent)
                } catch (e: Exception) {
                    logDispatchFailure(step, e)
                }
            }
            StepType.DEEPLINK -> {
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(step.target)).apply {
                        putStepExtras(step)
                    }
                    activity.startActivity(intent)
                } catch (e: Exception) {
                    logDispatchFailure(step, e)
                }
            }
            StepType.BROADCAST -> {
                try {
                    val intent = Intent(step.target).apply {
                        setPackage(activity.packageName)
                        putStepExtras(step)
                    }
                    activity.sendBroadcast(intent)
                } catch (e: Exception) {
                    logDispatchFailure(step, e)
                }
            }
            StepType.ROUTE -> {
                if (FlowDebuggerController.hasStepDispatchedListener()) return
                try {
                    val intent = Intent("com.jefferyforbes.flowdebugger.NAVIGATE_ROUTE").apply {
                        setPackage(activity.packageName)
                        putExtra("route", step.target)
                        putStepExtras(step)
                    }
                    activity.sendBroadcast(intent)
                } catch (e: Exception) {
                    logDispatchFailure(step, e)
                }
            }
        }
    }

    actual fun auditLayout(): String = auditLayout(48)

    actual fun auditLayout(minTouchTargetDp: Int): String {
        val activity = currentActivityRef?.get()
        return if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
            LayoutAuditor.audit(activity, minTouchTargetDp)
        } else {
            """{"error": "No active activity"}"""
        }
    }

    private fun Intent.putStepExtras(step: FlowStep) {
        if (!step.scenarioId.isNullOrBlank()) {
            putExtra("scenario_id", step.scenarioId)
        }
        step.stateToggles.forEach { (k, v) -> putExtra("toggle_$k", v) }
        step.extras.forEach { (k, v) -> putExtra(k, v) }
    }

    private fun logDispatchFailure(step: FlowStep, error: Exception) {
        val msg = "Failed to dispatch step '${step.name}' (${step.type}: ${step.target}): ${error.message ?: error.javaClass.simpleName}"
        FlowDebuggerController.reportError(msg)
        try {
            Log.w(TAG, msg, error)
        } catch (_: Throwable) {
            // Ignored in JVM host unit tests without Android Log stub
        }
    }
}
