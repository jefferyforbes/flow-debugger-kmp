package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.inspector.DesktopLayoutAuditor
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.StepType
import java.awt.Component
import java.awt.Desktop
import java.net.URI
import kotlin.concurrent.Volatile
import kotlinx.serialization.json.Json

/**
 * Desktop JVM implementation of [PlatformDispatcher].
 */
actual object PlatformDispatcher {

    private val BLOCKED_DEEPLINK_SCHEMES = setOf("file", "javascript", "data", "vbscript")
    private val json = Json { encodeDefaults = true }

    @Volatile
    private var controllerBridge: PlatformDispatchBridge? = null

    private val controllerAuditDepth = ThreadLocal<Int>()

    @Volatile
    private var rootComponent: Component? = null

    @Volatile
    private var stepHandler: ((FlowStep) -> Unit)? = null

    @Volatile
    private var broadcastHandler: ((FlowStep, Map<String, String>, Map<String, Boolean>, String?) -> Unit)? = null

    @Volatile
    internal var urlLauncher: (URI) -> Boolean = ::defaultBrowseUri

    @Volatile
    var isKeepScreenOn: Boolean = false
        private set

    internal actual fun setControllerBridge(bridge: PlatformDispatchBridge?) {
        controllerBridge = bridge
    }

    internal actual fun <T> withControllerAuditScope(block: () -> T): T {
        val previous = controllerAuditDepth.get() ?: 0
        controllerAuditDepth.set(previous + 1)
        return try {
            block()
        } finally {
            if (previous == 0) controllerAuditDepth.remove() else controllerAuditDepth.set(previous)
        }
    }

    fun setRootComponent(component: Component?) {
        rootComponent = component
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
            controllerBridge?.reportError("Cannot dispatch deeplink '${step.name}': target URI must not be blank")
            return
        }
        val uri = parseAllowedUri(target) ?: return
        val launched = runCatching { urlLauncher(uri) }.getOrElse { error ->
            controllerBridge?.reportError("Failed to open deeplink '$target': ${error.message ?: "unknown error"}")
            return
        }
        if (!launched) {
            controllerBridge?.reportError("Desktop browser/URI launcher unavailable for deeplink '$target'")
        }
    }

    private fun parseAllowedUri(target: String): URI? {
        val uri = runCatching { URI(target) }.getOrElse {
            controllerBridge?.reportError("Invalid deeplink URI '$target'")
            return null
        }
        val scheme = uri.scheme?.trim()?.lowercase()
        if (scheme.isNullOrEmpty() || scheme in BLOCKED_DEEPLINK_SCHEMES) {
            controllerBridge?.reportError("Blocked or missing deeplink scheme for target '$target'")
            return null
        }
        return uri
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
        val customStep = stepHandler
        if (customStep != null) {
            customStep(step)
            return
        }
        if (bridge?.hasStepDispatchedListener() != true && step.target.isNotBlank()) {
            bridge?.reportError("No desktop broadcast handler registered for '${step.target}'")
        }
    }

    private fun dispatchRouteOrActivity(step: FlowStep) {
        val handler = stepHandler
        if (handler != null) {
            handler(step)
            return
        }
        if (controllerBridge?.hasStepDispatchedListener() != true) {
            controllerBridge?.reportError("No desktop step handler registered for ${step.type} '${step.target}'")
        }
    }

    actual fun auditLayout(): String = auditLayout(DesktopLayoutAuditor.DEFAULT_MIN_TOUCH_TARGET_DP)

    actual fun auditLayout(minTouchTargetDp: Int): String {
        val effectiveMin = minTouchTargetDp.coerceAtLeast(1)
        val resolvedRoot = rootComponent ?: DesktopLayoutAuditor.findActiveWindow()
            ?: return """{"error": "No active desktop window or root component"}"""
        val report = DesktopLayoutAuditor.audit(resolvedRoot, effectiveMin)
        if ((controllerAuditDepth.get() ?: 0) == 0) {
            controllerBridge?.updateLastAuditReport(report)
        }
        return json.encodeToString(LayoutAuditReport.serializer(), report)
    }

    actual fun setKeepScreenOn(enabled: Boolean) {
        isKeepScreenOn = enabled
    }

    internal fun resetForTesting() {
        isKeepScreenOn = false
        rootComponent = null
        stepHandler = null
        broadcastHandler = null
        urlLauncher = ::defaultBrowseUri
        controllerAuditDepth.remove()
    }

    private fun defaultBrowseUri(uri: URI): Boolean {
        if (!Desktop.isDesktopSupported()) return false
        val desktop = Desktop.getDesktop()
        if (!desktop.isSupported(Desktop.Action.BROWSE)) return false
        desktop.browse(uri)
        return true
    }
}
