package com.jefferyforbes.flowdebugger

import androidx.compose.ui.semantics.SemanticsOwner
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.diagnostics.DiagnosticsRegistry
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.faults.FaultRegistry
import com.jefferyforbes.flowdebugger.inspector.ComposeSemanticsRegistry
import com.jefferyforbes.flowdebugger.inspector.IosLayoutAuditor
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.server.FlowDebuggerDevServer
import kotlin.concurrent.Volatile
import kotlinx.serialization.json.Json
import platform.Foundation.NSURLComponents
import platform.Foundation.NSURLQueryItem
import platform.UIKit.UIView

/**
 * iOS entry point for configuring Flow Debugger and handling `flowdebugger://` automation URLs
 * (for example via `xcrun simctl openurl booted "flowdebugger://play"`).
 */
object IosFlowDebugger {

    private const val URL_SCHEME = "flowdebugger"
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    @Volatile
    private var devServerHandle: FlowDebuggerDevServer.Handle? = null

    fun init(
        manifestJson: String? = null,
        rootView: UIView? = null,
        minTouchTargetDp: Int = IosLayoutAuditor.DEFAULT_MIN_TOUCH_TARGET_DP,
        stepHandler: ((FlowStep) -> Unit)? = null,
        enableDevServer: Boolean = false,
        devServerPort: Int = 0
    ) {
        FlowDebuggerController.setMinTouchTargetDp(minTouchTargetDp.coerceAtLeast(1))
        PlatformDispatcher.setRootView(rootView)
        PlatformDispatcher.setStepHandler(stepHandler)
        if (!manifestJson.isNullOrBlank()) {
            FlowDebuggerController.loadManifestJson(manifestJson)
        }
        if (enableDevServer) {
            startDevServer(devServerPort)
        }
    }

    fun startDevServer(port: Int = 0, discoveryId: String? = null): FlowDebuggerDevServer.Handle {
        devServerHandle?.stop()
        return FlowDebuggerDevServer.start(port = port, discoveryId = discoveryId).also {
            devServerHandle = it
        }
    }

    fun stopDevServer() {
        devServerHandle?.stop()
        devServerHandle = null
    }

    fun handleIncomingUrl(urlString: String): Boolean {
        val components = NSURLComponents.componentsWithString(urlString) ?: return false
        if (!components.scheme.equals(URL_SCHEME, ignoreCase = true)) return false
        val command = (components.host ?: components.path?.trimStart('/') ?: "").lowercase()
        val params = extractQueryParams(components)
        return executeUrlCommand(command, params)
    }

    private fun extractQueryParams(components: NSURLComponents): Map<String, String> =
        buildMap {
            components.queryItems.orEmpty().forEach { raw ->
                val item = raw as? NSURLQueryItem ?: return@forEach
                put(item.name.lowercase(), item.value ?: "")
            }
        }

    private val urlCommandHandlers: Map<String, (Map<String, String>) -> Boolean> = mapOf(
        "play" to { true.also { FlowDebuggerController.play() } },
        "pause" to { true.also { FlowDebuggerController.pause() } },
        "stop" to { true.also { FlowDebuggerController.stop() } },
        "next" to { true.also { FlowDebuggerController.stepNext() } },
        "prev" to { true.also { FlowDebuggerController.stepPrevious() } },
        "toggle" to { true.also { FlowDebuggerController.toggle() } },
        "clear-toggles" to { true.also { FlowDebuggerController.clearScenarioState() } },
        "clear_toggles" to { true.also { FlowDebuggerController.clearScenarioState() } },
        "preset" to ::handlePresetCommand,
        "delay" to ::handleDelayCommand,
        "audit" to ::handleAuditCommand,
        "overlay" to ::handleOverlayCommand,
        "scenario" to ::handleScenarioCommand,
        "state-toggle" to ::handleStateToggleCommand,
        "state_toggle" to ::handleStateToggleCommand,
        "manifest" to ::handleManifestCommand,
        "step" to ::handleStepCommand
    )

    private fun executeUrlCommand(command: String, params: Map<String, String>): Boolean =
        urlCommandHandlers[command]?.invoke(params) ?: false

    private fun handleScenarioCommand(params: Map<String, String>): Boolean {
        val reset = params["reset"]?.toBooleanStrictOrNull() ?: false
        val scenario = params["scenario"] ?: params["id"]
        if (!reset && scenario.isNullOrBlank()) return false
        if (reset) {
            FlowDebuggerController.clearScenarioState()
        } else if (!scenario.isNullOrBlank()) {
            FlowDebuggerController.updateScenarioState(scenarioId = scenario)
        }
        return true
    }

    private fun handleStateToggleCommand(params: Map<String, String>): Boolean {
        val reset = params["reset"]?.toBooleanStrictOrNull() ?: false
        val key = params["key"]
        if (!reset && key.isNullOrBlank()) return false
        if (reset) {
            FlowDebuggerController.clearScenarioState()
        } else if (!key.isNullOrBlank()) {
            val rawVal = params["value"].orEmpty()
            val boolVal = rawVal.lowercase().toBooleanStrictOrNull()
            if (boolVal != null) {
                FlowDebuggerController.updateScenarioState(toggles = mapOf(key to boolVal))
            } else {
                FlowDebuggerController.updateScenarioState(extras = mapOf(key to rawVal))
            }
        }
        return true
    }

    private fun handleManifestCommand(params: Map<String, String>): Boolean {
        val manifestJson = params["json"]?.takeIf { it.isNotBlank() } ?: return false
        return FlowDebuggerController.loadManifestJson(manifestJson)
    }

    private fun handleStepCommand(params: Map<String, String>): Boolean {
        val stepJson = params["json"]?.takeIf { it.isNotBlank() } ?: return false
        val step = runCatching { json.decodeFromString(FlowStep.serializer(), stepJson) }.getOrNull()
            ?: return false
        return PlatformDispatcher.dispatchStepOutcome(step) == PlatformDispatchOutcome.Dispatched
    }

    private fun handlePresetCommand(params: Map<String, String>): Boolean {
        val id = params["id"]?.takeIf { it.isNotBlank() } ?: return false
        val preset = FlowDebuggerController.allPresets.value.firstOrNull { it.id.equals(id, ignoreCase = true) }
            ?: return false
        val autoPlay = params["play"]?.lowercase() == "true"
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = !autoPlay)
        if (autoPlay) FlowDebuggerController.play()
        return true
    }

    private fun handleDelayCommand(params: Map<String, String>): Boolean {
        val seconds = params["seconds"]?.toIntOrNull()?.takeIf { it > 0 } ?: return false
        FlowDebuggerController.setDelaySeconds(seconds)
        return true
    }

    private fun handleAuditCommand(params: Map<String, String>): Boolean {
        val minTouch = params["min_touch"]?.toIntOrNull()?.takeIf { it > 0 }
        if (minTouch != null) FlowDebuggerController.auditLayout(minTouch)
        else FlowDebuggerController.auditLayout()
        return true
    }

    private fun handleOverlayCommand(params: Map<String, String>): Boolean {
        var applied = false
        params["bounds"]?.toBooleanStrictOrNull()?.let {
            FlowDebuggerController.setLayoutBoundsEnabled(it)
            applied = true
        }
        params["touch"]?.toBooleanStrictOrNull()?.let {
            FlowDebuggerController.setTouchTargetOverlayEnabled(it)
            applied = true
        }
        return applied
    }

    fun registerSemanticsOwner(key: Any, owner: SemanticsOwner) {
        ComposeSemanticsRegistry.registerOwner(key, owner)
    }

    fun unregisterSemanticsOwner(key: Any) {
        ComposeSemanticsRegistry.unregisterOwner(key)
    }

    internal fun resetForTesting() {
        stopDevServer()
        ComposeSemanticsRegistry.clear()
        PlatformDispatcher.resetForTesting()
        FlowDebuggerController.resetForTesting()
        FaultRegistry.resetForTesting()
        DiagnosticsRegistry.clear()
    }
}
