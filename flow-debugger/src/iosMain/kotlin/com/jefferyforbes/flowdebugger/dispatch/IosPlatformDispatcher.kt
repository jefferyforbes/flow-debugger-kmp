package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.inspector.IosLayoutAuditor
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.StepType
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.Volatile
import kotlinx.serialization.json.Json
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIView

/**
 * iOS implementation of [PlatformDispatcher].
 */
actual object PlatformDispatcher {

    private val BLOCKED_DEEPLINK_SCHEMES = setOf("file", "javascript", "data", "vbscript")
    private val json = Json { encodeDefaults = true }
    private val controllerAuditDepth = AtomicInt(0)

    @Volatile
    private var controllerBridge: PlatformDispatchBridge? = null

    @Volatile
    private var rootView: UIView? = null

    @Volatile
    private var stepHandler: ((FlowStep) -> Unit)? = null

    @Volatile
    private var broadcastHandler: ((FlowStep, Map<String, String>, Map<String, Boolean>, String?) -> Unit)? = null

    @Volatile
    internal var urlOpener: (String) -> Boolean = ::defaultOpenUrl

    @Volatile
    internal var notificationPoster: (String, Map<Any?, *>) -> Unit = ::defaultPostNotification

    @Volatile
    internal var idleTimerSetter: (Boolean) -> Unit = ::defaultSetIdleTimer

    @Volatile
    var isKeepScreenOn: Boolean = false
        private set

    internal actual fun setControllerBridge(bridge: PlatformDispatchBridge?) {
        controllerBridge = bridge
    }

    internal actual fun <T> withControllerAuditScope(block: () -> T): T {
        controllerAuditDepth.addAndGet(1)
        return try {
            block()
        } finally {
            controllerAuditDepth.addAndGet(-1)
        }
    }

    fun setRootView(view: UIView?) {
        rootView = view
    }

    fun setStepHandler(handler: ((FlowStep) -> Unit)?) {
        stepHandler = handler
    }

    fun setBroadcastHandler(
        handler: ((FlowStep, Map<String, String>, Map<String, Boolean>, String?) -> Unit)?
    ) {
        broadcastHandler = handler
    }

    actual fun dispatchStep(step: FlowStep) {
        when (step.type) {
            StepType.DEEPLINK -> dispatchDeeplink(step)
            StepType.BROADCAST -> dispatchBroadcast(step)
            StepType.ROUTE, StepType.ACTIVITY -> dispatchRouteOrActivity(step)
        }
    }

    private fun dispatchDeeplink(step: FlowStep) {
        val target = step.target.trim()
        if (target.isEmpty()) {
            controllerBridge?.reportError("Cannot dispatch deeplink '${step.name}': target URL must not be blank")
            return
        }
        val scheme = extractValidScheme(target) ?: return
        if (scheme in BLOCKED_DEEPLINK_SCHEMES) {
            controllerBridge?.reportError("Blocked unsafe deeplink scheme '$scheme' for target '$target'")
            return
        }
        val opened = runCatching { urlOpener(target) }.getOrElse { error ->
            controllerBridge?.reportError("Failed to open deeplink '$target': ${error.message ?: "unknown error"}")
            return
        }
        if (!opened) {
            controllerBridge?.reportError("Unable to open iOS deeplink '$target'")
        }
    }

    private fun extractValidScheme(target: String): String? {
        if (!target.contains(':')) {
            controllerBridge?.reportError("Invalid deeplink URL '$target': missing scheme")
            return null
        }
        val scheme = target.substringBefore(':').trim().lowercase()
        if (scheme.isEmpty() || scheme.any { !it.isLetterOrDigit() && it != '+' && it != '-' && it != '.' }) {
            controllerBridge?.reportError("Invalid deeplink scheme in '$target'")
            return null
        }
        return scheme
    }

    private fun dispatchBroadcast(step: FlowStep) {
        val bridge = controllerBridge
        val mergedExtras = (bridge?.stateExtras() ?: emptyMap()) + step.extras
        val mergedToggles = (bridge?.stateToggles() ?: emptyMap()) + step.stateToggles
        val effectiveScenario = step.scenarioId?.takeIf { it.isNotBlank() }
            ?: bridge?.activeScenario()?.takeIf { it.isNotBlank() }

        val customBroadcast = broadcastHandler
        if (customBroadcast != null) {
            customBroadcast(step, mergedExtras, mergedToggles, effectiveScenario)
            return
        }

        val name = step.target.trim()
        if (name.isEmpty()) {
            if (stepHandler != null) stepHandler?.invoke(step)
            return
        }
        val userInfo = buildMap<Any?, Any> {
            mergedExtras.forEach { (k, v) -> put(k, v) }
            mergedToggles.forEach { (k, v) -> put("toggle_$k", v) }
            if (effectiveScenario != null) put("scenario_id", effectiveScenario)
        }
        notificationPoster(name, userInfo)
    }

    private fun dispatchRouteOrActivity(step: FlowStep) {
        val handler = stepHandler
        if (handler != null) {
            handler(step)
            return
        }
        if (controllerBridge?.hasStepDispatchedListener() != true) {
            controllerBridge?.reportError("No iOS step handler registered for ${step.type} '${step.target}'")
        }
    }

    actual fun auditLayout(): String = auditLayout(IosLayoutAuditor.DEFAULT_MIN_TOUCH_TARGET_DP)

    actual fun auditLayout(minTouchTargetDp: Int): String {
        val effectiveMin = minTouchTargetDp.coerceAtLeast(1)
        val resolvedRoot = rootView ?: IosLayoutAuditor.findKeyWindow()
            ?: return """{"error": "No active iOS window or root view"}"""
        val report = IosLayoutAuditor.audit(resolvedRoot, effectiveMin)
        if (controllerAuditDepth.value == 0) {
            controllerBridge?.updateLastAuditReport(report)
        }
        return json.encodeToString(LayoutAuditReport.serializer(), report)
    }

    actual fun setKeepScreenOn(enabled: Boolean) {
        isKeepScreenOn = enabled
        runCatching { idleTimerSetter(enabled) }
    }

    internal fun resetForTesting() {
        isKeepScreenOn = false
        rootView = null
        stepHandler = null
        broadcastHandler = null
        urlOpener = ::defaultOpenUrl
        notificationPoster = ::defaultPostNotification
        idleTimerSetter = ::defaultSetIdleTimer
        controllerAuditDepth.value = 0
    }

    private fun defaultOpenUrl(urlString: String): Boolean {
        val nsUrl = NSURL.URLWithString(urlString) ?: return false
        return UIApplication.sharedApplication.openURL(nsUrl)
    }

    private fun defaultPostNotification(name: String, userInfo: Map<Any?, *>) {
        NSNotificationCenter.defaultCenter.postNotificationName(
            aName = name,
            `object` = null,
            userInfo = userInfo
        )
    }

    private fun defaultSetIdleTimer(enabled: Boolean) {
        UIApplication.sharedApplication.idleTimerDisabled = enabled
    }
}
