package com.jefferyforbes.flowdebugger

import androidx.compose.ui.semantics.SemanticsOwner
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.inspector.ComposeSemanticsRegistry
import com.jefferyforbes.flowdebugger.inspector.IosLayoutAuditor
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.server.FlowDebuggerDevServer
import kotlin.concurrent.Volatile
import platform.Foundation.NSURLComponents
import platform.Foundation.NSURLQueryItem
import platform.UIKit.UIView

/**
 * iOS entry point for configuring Flow Debugger and handling `flowdebugger://` automation URLs
 * (for example via `xcrun simctl openurl booted "flowdebugger://play"`).
 */
object IosFlowDebugger {

    private const val URL_SCHEME = "flowdebugger"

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

    private fun executeUrlCommand(command: String, params: Map<String, String>): Boolean {
        return when (command) {
            "play" -> true.also { FlowDebuggerController.play() }
            "pause" -> true.also { FlowDebuggerController.pause() }
            "stop" -> true.also { FlowDebuggerController.stop() }
            "next" -> true.also { FlowDebuggerController.stepNext() }
            "prev" -> true.also { FlowDebuggerController.stepPrevious() }
            "toggle" -> true.also { FlowDebuggerController.toggle() }
            "clear-toggles", "clear_toggles" -> true.also { FlowDebuggerController.clearScenarioState() }
            "preset" -> handlePresetCommand(params)
            "delay" -> handleDelayCommand(params)
            "audit" -> handleAuditCommand(params)
            "overlay" -> handleOverlayCommand(params)
            else -> false
        }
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
    }
}
