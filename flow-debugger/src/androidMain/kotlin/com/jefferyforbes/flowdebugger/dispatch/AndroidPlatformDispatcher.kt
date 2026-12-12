package com.jefferyforbes.flowdebugger.dispatch

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.jefferyforbes.flowdebugger.controller.EnvOverrideStore
import com.jefferyforbes.flowdebugger.inspector.LayoutAuditor
import com.jefferyforbes.flowdebugger.inspector.UiActionExecutor
import com.jefferyforbes.flowdebugger.model.EnvOverrideState
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformCapabilities
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.StepType
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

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
    private val json = Json { ignoreUnknownKeys = true }
    private val ANDROID_CAPABILITIES = PlatformCapabilities(
        platformName = "android",
        supportsLayoutAudit = true,
        supportsActionSteps = true,
        supportsTouchTargetOverlay = true,
        supportsLayoutBoundsOverlay = true,
        supportsCaptureSuppression = true,
        supportsKeepScreenOn = true,
        defaultMinTouchTargetDp = 48,
        note = "Full Android View & Compose layout audit and UI action execution supported."
    )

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

    internal fun currentActivityOrNull(): Activity? =
        currentActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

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

    actual fun capabilities(): PlatformCapabilities = ANDROID_CAPABILITIES

    actual fun dispatchStep(step: FlowStep) {
        dispatchStepOutcome(step)
    }

    actual fun dispatchStepOutcome(step: FlowStep): PlatformDispatchOutcome {
        val activity = currentActivityRef?.get()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            if (!(step.type == StepType.BROADCAST && step.target.isBlank())) {
                val msg = "Cannot dispatch step '${step.name}': no active Activity"
                controllerBridge?.reportError(msg)
                return PlatformDispatchOutcome.Failed(step.type, msg)
            }
            return PlatformDispatchOutcome.Dispatched
        }
        return when (step.type) {
            StepType.ACTIVITY -> dispatchActivityStep(activity, step)
            StepType.DEEPLINK -> dispatchDeeplinkStep(activity, step)
            StepType.BROADCAST -> dispatchPackageBroadcast(
                activity = activity,
                step = step,
                action = step.target.ifBlank { APPLY_STATE_ACTION }
            )
            StepType.ROUTE -> when {
                controllerBridge?.hasStepDispatchedListener() == true -> PlatformDispatchOutcome.Dispatched
                step.target == "__back__" -> dispatchBackNavigation(activity, step)
                else -> dispatchPackageBroadcast(
                    activity = activity,
                    step = step,
                    action = NAVIGATE_ROUTE_ACTION,
                    routeTarget = step.target
                )
            }
            StepType.BACK -> dispatchBackNavigation(activity, step)
            StepType.TAP, StepType.LONG_PRESS, StepType.INPUT, StepType.SCROLL, StepType.SWIPE,
            StepType.DISMISS_KEYBOARD, StepType.WAIT_FOR, StepType.ASSERT -> {
                val outcome = UiActionExecutor.execute(activity, step)
                if (outcome is PlatformDispatchOutcome.Failed) {
                    controllerBridge?.reportError(outcome.reason)
                } else if (outcome is PlatformDispatchOutcome.Unsupported) {
                    controllerBridge?.reportError(outcome.reason)
                }
                outcome
            }
        }
    }

    private fun dispatchBackNavigation(activity: Activity, step: FlowStep): PlatformDispatchOutcome {
        return try {
            val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
            if (mainLooper == null || Looper.myLooper() == mainLooper) {
                invokeActivityBack(activity)
                PlatformDispatchOutcome.Dispatched
            } else {
                runBackOnMainThread(mainLooper, activity, step)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PlatformDispatchOutcome.Failed(StepType.ROUTE, logDispatchFailure(step, e))
        }
    }

    private fun invokeActivityBack(activity: Activity) {
        val dispatcher = runCatching {
            activity.javaClass.getMethod("getOnBackPressedDispatcher").invoke(activity)
        }.getOrNull()
        if (dispatcher != null) {
            dispatcher.javaClass.getMethod("onBackPressed").invoke(dispatcher)
        } else {
            @Suppress("DEPRECATION")
            activity.onBackPressed()
        }
    }

    private fun runBackOnMainThread(
        mainLooper: Looper,
        activity: Activity,
        step: FlowStep,
    ): PlatformDispatchOutcome {
        val latch = CountDownLatch(1)
        var failure: Exception? = null
        val posted = runCatching {
            Handler(mainLooper).post {
                try {
                    invokeActivityBack(activity)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e
                } finally {
                    latch.countDown()
                }
            }
        }.getOrDefault(false)
        val completed = posted && try {
            latch.await(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return PlatformDispatchOutcome.Failed(StepType.ROUTE, "Interrupted dispatching back navigation")
        }
        if (!completed) {
            return PlatformDispatchOutcome.Failed(StepType.ROUTE, "Timed out dispatching back navigation")
        }
        return failure?.let { PlatformDispatchOutcome.Failed(StepType.ROUTE, logDispatchFailure(step, it)) }
            ?: PlatformDispatchOutcome.Dispatched
    }

    private fun dispatchActivityStep(activity: Activity, step: FlowStep): PlatformDispatchOutcome {
        return try {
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
            PlatformDispatchOutcome.Dispatched
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PlatformDispatchOutcome.Failed(step.type, logDispatchFailure(step, e))
        }
    }

    private val BLOCKED_DEEPLINK_SCHEMES = setOf(
        "file", "content", "intent", "javascript", "data", "android-app"
    )

    private fun dispatchDeeplinkStep(activity: Activity, step: FlowStep): PlatformDispatchOutcome {
        return try {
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
            PlatformDispatchOutcome.Dispatched
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PlatformDispatchOutcome.Failed(step.type, logDispatchFailure(step, e))
        }
    }

    private fun dispatchPackageBroadcast(
        activity: Activity,
        step: FlowStep,
        action: String,
        routeTarget: String? = null
    ): PlatformDispatchOutcome {
        return try {
            val intent = Intent(action)
            intent.setPackage(activity.packageName)
            if (routeTarget != null) {
                intent.putExtra("route", routeTarget)
            }
            putStepExtras(intent, step)
            activity.sendBroadcast(intent)
            PlatformDispatchOutcome.Dispatched
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PlatformDispatchOutcome.Failed(step.type, logDispatchFailure(step, e))
        }
    }

    actual fun auditLayout(): String = auditLayout(48)

    actual fun auditLayout(minTouchTargetDp: Int): String =
        when (val outcome = auditLayoutOutcome(minTouchTargetDp)) {
            is PlatformAuditOutcome.Supported -> outcome.rawJson
            is PlatformAuditOutcome.Unsupported -> outcome.rawJson
            is PlatformAuditOutcome.Error -> outcome.rawJson
        }

    actual fun auditLayoutOutcome(minTouchTargetDp: Int): PlatformAuditOutcome {
        val publishToController = (controllerAuditDepth.get() ?: 0) == 0
        val activity = currentActivityRef?.get()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            val raw = """{"error": "No active activity"}"""
            return PlatformAuditOutcome.Error("No active activity", raw)
        }
        val rawJson = LayoutAuditor.audit(activity, minTouchTargetDp, publishToController = publishToController)
        val parsed = try {
            json.decodeFromString<LayoutAuditReport>(rawJson).takeIf { it.activityName.isNotBlank() }
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        return if (parsed != null) {
            PlatformAuditOutcome.Supported(parsed, rawJson)
        } else {
            PlatformAuditOutcome.Error(parseJsonErrorField(rawJson) ?: rawJson, rawJson)
        }
    }

    private fun parseJsonErrorField(rawJson: String): String? {
        val element = try {
            json.parseToJsonElement(rawJson) as? JsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        return element?.get("error")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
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

    @Volatile
    private var orientationOverrideApplied: Boolean = false

    actual fun applyEnvOverride(state: EnvOverrideState, recreate: Boolean): Boolean {
        EnvOverrideStore.update(state)
        val sanitizedOrientation = EnvOverrideStore.current().orientation
        val needsOrientationUpdate = sanitizedOrientation != null || orientationOverrideApplied
        if (!recreate && !needsOrientationUpdate) return true
        val activity = currentActivityRef?.get() ?: return !recreate
        return runCatching {
            val action = {
                if (needsOrientationUpdate) {
                    activity.requestedOrientation = when (sanitizedOrientation) {
                        "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                        "landscape" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    }
                    orientationOverrideApplied = sanitizedOrientation != null
                }
                if (recreate) {
                    activity.recreate()
                }
            }
            val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
            if (mainLooper == null || Looper.myLooper() == mainLooper) {
                action()
            } else {
                Handler(mainLooper).post(action)
            }
            true
        }.getOrDefault(false)
    }

    private fun logDispatchFailure(step: FlowStep, error: Exception): String {
        val msg = "Failed to dispatch step '${step.name}' (${step.type}: ${step.target}): ${error.message ?: error.javaClass.simpleName}"
        controllerBridge?.reportError(msg)
        try {
            Log.w(TAG, msg, error)
        } catch (_: Throwable) {
            // Ignored in JVM host unit tests without Android Log stub
        }
        return msg
    }
}
