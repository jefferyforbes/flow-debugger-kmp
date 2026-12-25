package com.jefferyforbes.flowdebugger

import androidx.compose.ui.semantics.SemanticsOwner
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.diagnostics.DiagnosticsRegistry
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.faults.FaultRegistry
import com.jefferyforbes.flowdebugger.inspector.ComposeSemanticsRegistry
import com.jefferyforbes.flowdebugger.inspector.DesktopLayoutAuditor
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.server.FlowDebuggerDevServer
import java.awt.Component
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Desktop JVM entry point for configuring Flow Debugger, registering an optional root Swing/AWT
 * component for layout inspection, and loading hot-reloaded flow manifests safely off the UI thread.
 */
object DesktopFlowDebugger {

    @Volatile
    private var devServerHandle: FlowDebuggerDevServer.Handle? = null

    fun init(
        manifestJson: String? = null,
        rootComponent: Component? = null,
        minTouchTargetDp: Int = DesktopLayoutAuditor.DEFAULT_MIN_TOUCH_TARGET_DP,
        stepHandler: ((FlowStep) -> Unit)? = null,
        enableDevServer: Boolean = false,
        devServerPort: Int = 0
    ) {
        FlowDebuggerController.setMinTouchTargetDp(minTouchTargetDp.coerceAtLeast(1))
        PlatformDispatcher.setRootComponent(rootComponent)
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

    suspend fun loadManifestFromFile(
        path: Path,
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): Boolean = withContext(dispatcher) {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path) || !Files.isReadable(path)) {
            return@withContext false
        }
        val content = runCatching { Files.readString(path, StandardCharsets.UTF_8) }.getOrNull()
            ?: return@withContext false
        FlowDebuggerController.loadManifestJson(content)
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
