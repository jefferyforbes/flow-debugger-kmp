package com.jefferyforbes.flowdebugger.dispatch

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.util.Log
import android.view.WindowManager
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

    private const val TAG = "FlowDebugger"

    private var currentActivityRef: WeakReference<Activity>? = null

    @Volatile
    var isKeepScreenOn: Boolean = false
        internal set

    private val hostKeepScreenOnFlags = mutableMapOf<Int, Boolean>()

    fun attachActivity(activity: Activity) {
        currentActivityRef = WeakReference(activity)
        if (FlowDebuggerController.isEngaged.value) {
            applyKeepScreenOnToActivity(activity, true)
        }
    }

    fun detachActivity(activity: Activity) {
        if (currentActivityRef?.get() === activity) {
            currentActivityRef = null
        }
        hostKeepScreenOnFlags.remove(System.identityHashCode(activity))
    }

    internal fun clearActivityForTesting() {
        currentActivityRef = null
        isKeepScreenOn = false
        hostKeepScreenOnFlags.clear()
    }

    actual fun setKeepScreenOn(enabled: Boolean) {
        isKeepScreenOn = enabled
        val activity = currentActivityRef?.get() ?: return
        applyKeepScreenOnToActivity(activity, enabled)
    }

    private fun applyKeepScreenOnToActivity(activity: Activity, enabled: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return
        val key = System.identityHashCode(activity)

        runOnActivityUiThread(activity) {
            val window = try { activity.window } catch (_: Throwable) { null } ?: return@runOnActivityUiThread
            if (enabled) {
                if (!hostKeepScreenOnFlags.containsKey(key)) {
                    val currentFlags = try { window.attributes?.flags ?: 0 } catch (_: Throwable) { 0 }
                    val hostAlreadyHadFlag = (currentFlags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
                    hostKeepScreenOnFlags[key] = hostAlreadyHadFlag
                }
                try {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } catch (_: Throwable) {}
                try {
                    window.decorView.keepScreenOn = true
                } catch (_: Throwable) {}
            } else {
                try {
                    window.decorView.keepScreenOn = false
                } catch (_: Throwable) {}
                val hostHadFlag = hostKeepScreenOnFlags[key] ?: false
                if (!hostHadFlag) {
                    try {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun runOnActivityUiThread(activity: Activity, action: () -> Unit) {
        val isHeadlessOrMain = try {
            val mainLooper = Looper.getMainLooper()
            mainLooper == null || Looper.myLooper() == mainLooper
        } catch (_: Throwable) {
            true
        }

        if (isHeadlessOrMain) {
            try {
                action()
            } catch (_: Throwable) {
                // Safe for mock/headless unit test environments
            }
        } else {
            try {
                activity.runOnUiThread(action)
            } catch (_: Throwable) {
                try {
                    action()
                } catch (_: Throwable) {
                    // Safe for mock/headless unit test environments
                }
            }
        }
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

    actual fun auditLayout(): String {
        val activity = currentActivityRef?.get()
        return if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
            LayoutAuditor.audit(activity)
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
