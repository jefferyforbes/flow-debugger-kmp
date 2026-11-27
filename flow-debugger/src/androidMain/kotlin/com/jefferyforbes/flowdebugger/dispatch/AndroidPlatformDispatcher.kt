package com.jefferyforbes.flowdebugger.dispatch

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.jefferyforbes.flowdebugger.inspector.LayoutAuditor
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.StepType
import java.lang.ref.WeakReference
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException

/**
 * Android implementation of [PlatformDispatcher] handling Activity intents, deep links,
 * broadcasts, route dispatches, and live window layout audits.
 */
actual object PlatformDispatcher {

    interface ScreenOnDelegate {
        fun setKeepScreenOn(activity: Activity, enabled: Boolean)
        fun disableAll() {}
        fun removeActivity(activity: Activity) {}
        fun clear() {}
    }

    private const val TAG = "FlowDebugger"
    internal const val APPLY_STATE_ACTION = "com.jefferyforbes.flowdebugger.APPLY_STATE"
    internal const val NAVIGATE_ROUTE_ACTION = "com.jefferyforbes.flowdebugger.NAVIGATE_ROUTE"

    private val keepScreenOnLock = Any()

    @Volatile
    private var controllerBridge: PlatformDispatchBridge? = null

    private val controllerAuditDepth = ThreadLocal<Int>()

    internal actual fun setControllerBridge(bridge: PlatformDispatchBridge?) {
        controllerBridge = bridge
        LayoutAuditor.reportSink = bridge?.let { target ->
            { report -> target.updateLastAuditReport(report) }
        }
    }

    internal actual fun <T> withControllerAuditScope(block: () -> T): T {
        val prev = controllerAuditDepth.get() ?: 0
        controllerAuditDepth.set(prev + 1)
        return try {
            block()
        } finally {
            if (prev == 0) controllerAuditDepth.remove() else controllerAuditDepth.set(prev)
        }
    }

    @Volatile
    private var currentActivityRef: WeakReference<Activity>? = null

    @Volatile
    var isKeepScreenOn: Boolean = false
        internal set

    @Volatile
    var screenOnDelegate: ScreenOnDelegate? = null

    @Volatile
    internal var activityIntentFactory: (Activity, Class<*>) -> Intent = { activity, clazz ->
        Intent(activity, clazz)
    }

    fun attachActivity(activity: Activity) {
        synchronized(keepScreenOnLock) {
            currentActivityRef = WeakReference(activity)
            val engaged = controllerBridge?.isEngaged() ?: false
            isKeepScreenOn = engaged
            screenOnDelegate?.setKeepScreenOn(activity, engaged)
        }
    }

    fun detachActivity(activity: Activity) {
        synchronized(keepScreenOnLock) {
            if (currentActivityRef?.get() === activity) {
                currentActivityRef = null
            }
            screenOnDelegate?.removeActivity(activity)
        }
    }

    internal fun clearActivityForTesting() {
        synchronized(keepScreenOnLock) {
            currentActivityRef = null
            isKeepScreenOn = false
            activityIntentFactory = { activity, clazz -> Intent(activity, clazz) }
            screenOnDelegate?.clear()
        }
    }

    actual fun setKeepScreenOn(enabled: Boolean) {
        synchronized(keepScreenOnLock) {
            isKeepScreenOn = enabled
            if (!enabled) {
                screenOnDelegate?.disableAll()
                return
            }
            val activity = currentActivityRef?.get() ?: return
            screenOnDelegate?.setKeepScreenOn(activity, true)
        }
    }

    actual fun dispatchStep(step: FlowStep) {
        val activity = currentActivityRef?.get()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            if (!(step.type == StepType.BROADCAST && step.target.isBlank())) {
                controllerBridge?.reportError("Cannot dispatch step '${step.name}': no active Activity")
            }
            return
        }
        when (step.type) {
            StepType.ACTIVITY -> dispatchActivityStep(activity, step)
            StepType.DEEPLINK -> dispatchDeeplinkStep(activity, step)
            StepType.BROADCAST -> dispatchPackageBroadcast(
                activity = activity,
                step = step,
                action = step.target.ifBlank { APPLY_STATE_ACTION }
            )
            StepType.ROUTE -> if (controllerBridge?.hasStepDispatchedListener() != true) {
                dispatchPackageBroadcast(
                    activity = activity,
                    step = step,
                    action = NAVIGATE_ROUTE_ACTION,
                    routeTarget = step.target
                )
            }
        }
    }

    private fun dispatchActivityStep(activity: Activity, step: FlowStep) {
        try {
            val classLoader = activity.classLoader ?: PlatformDispatcher::class.java.classLoader
            val targetClass = Class.forName(step.target, false, classLoader)
            if (!Activity::class.java.isAssignableFrom(targetClass)) {
                throw IllegalArgumentException("Target '${step.target}' is not an Activity")
            }
            val intent = activityIntentFactory(activity, targetClass)
            val packageName = activity.packageName
            intent.setPackage(packageName)
            val resolvedPackage = activity.packageManager?.let { pm ->
                intent.resolveActivity(pm)?.packageName
            }
            if (packageName.isNullOrBlank() || resolvedPackage != packageName) {
                throw SecurityException(
                    "Activity '${step.target}' resolved to package '$resolvedPackage' instead of '$packageName'"
                )
            }
            putStepExtras(intent, step)
            activity.startActivity(intent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logDispatchFailure(step, e)
        }
    }

    private val BLOCKED_DEEPLINK_SCHEMES = setOf(
        "file", "content", "intent", "javascript", "data", "android-app"
    )

    private fun dispatchDeeplinkStep(activity: Activity, step: FlowStep) {
        try {
            if (step.target.isBlank()) {
                throw IllegalArgumentException("Deeplink target must not be blank")
            }
            val scheme = step.target.substringBefore(':', "")
                .takeIf { step.target.contains(':') }
                ?.trim()
                ?.lowercase()
            if (scheme in BLOCKED_DEEPLINK_SCHEMES) {
                throw SecurityException("Blocked unsafe deeplink scheme '$scheme' for target '${step.target}'")
            }
            val uri = Uri.parse(step.target)
            val parsedScheme = uri?.scheme?.lowercase()
            if (parsedScheme in BLOCKED_DEEPLINK_SCHEMES) {
                throw SecurityException("Blocked unsafe deeplink scheme '$parsedScheme' for target '${step.target}'")
            }
            val intent = Intent(Intent.ACTION_VIEW, uri)
            val packageName = activity.packageName
            if (packageName.isNullOrBlank()) {
                throw SecurityException("Cannot dispatch deeplink '${step.target}' without a host packageName")
            }
            intent.setPackage(packageName)
            val resolvedPackage = activity.packageManager?.let { pm ->
                intent.resolveActivity(pm)?.packageName
            }
            if (resolvedPackage != null && resolvedPackage != packageName) {
                throw SecurityException(
                    "Deeplink '${step.target}' resolved to package '$resolvedPackage' instead of '$packageName'"
                )
            }
            putStepExtras(intent, step)
            activity.startActivity(intent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logDispatchFailure(step, e)
        }
    }

    private fun dispatchPackageBroadcast(
        activity: Activity,
        step: FlowStep,
        action: String,
        routeTarget: String? = null
    ) {
        try {
            val intent = Intent(action)
            intent.setPackage(activity.packageName)
            if (routeTarget != null) {
                intent.putExtra("route", routeTarget)
            }
            putStepExtras(intent, step)
            activity.sendBroadcast(intent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logDispatchFailure(step, e)
        }
    }

    actual fun auditLayout(): String = auditLayout(48)

    actual fun auditLayout(minTouchTargetDp: Int): String {
        val publishToController = (controllerAuditDepth.get() ?: 0) == 0
        val activity = currentActivityRef?.get()
        return if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
            LayoutAuditor.audit(activity, minTouchTargetDp, publishToController = publishToController)
        } else {
            """{"error": "No active activity"}"""
        }
    }

    private fun isReservedExtraKey(key: String): Boolean {
        return key == "scenario_id" || key == "route" || key.startsWith("toggle_")
    }

    private fun putStepExtras(intent: Intent, step: FlowStep) {
        val bridge = controllerBridge
        val mergedExtras = (bridge?.stateExtras() ?: emptyMap()) + step.extras
        mergedExtras.forEach { (k, v) ->
            if (!isReservedExtraKey(k)) {
                intent.putExtra(k, v)
            }
        }
        val mergedToggles = (bridge?.stateToggles() ?: emptyMap()) + step.stateToggles
        mergedToggles.forEach { (k, v) -> intent.putExtra("toggle_$k", v) }
        val effectiveScenario = step.scenarioId?.takeIf { it.isNotBlank() }
            ?: bridge?.activeScenario()?.takeIf { it.isNotBlank() }
        if (effectiveScenario != null) {
            intent.putExtra("scenario_id", effectiveScenario)
        }
    }

    private fun logDispatchFailure(step: FlowStep, error: Exception) {
        val msg = "Failed to dispatch step '${step.name}' (${step.type}: ${step.target}): ${error.message ?: error.javaClass.simpleName}"
        controllerBridge?.reportError(msg)
        try {
            Log.w(TAG, msg, error)
        } catch (_: Throwable) {
            // Ignored in JVM host unit tests without Android Log stub
        }
    }
}
