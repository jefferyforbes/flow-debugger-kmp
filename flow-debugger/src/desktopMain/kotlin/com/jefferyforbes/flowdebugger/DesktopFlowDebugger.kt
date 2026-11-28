package com.jefferyforbes.flowdebugger

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.inspector.DesktopLayoutAuditor
import com.jefferyforbes.flowdebugger.model.FlowStep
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

    fun init(
        manifestJson: String? = null,
        rootComponent: Component? = null,
        minTouchTargetDp: Int = DesktopLayoutAuditor.DEFAULT_MIN_TOUCH_TARGET_DP,
        stepHandler: ((FlowStep) -> Unit)? = null
    ) {
        FlowDebuggerController.setMinTouchTargetDp(minTouchTargetDp.coerceAtLeast(1))
        PlatformDispatcher.setRootComponent(rootComponent)
        PlatformDispatcher.setStepHandler(stepHandler)
        if (!manifestJson.isNullOrBlank()) {
            FlowDebuggerController.loadManifestJson(manifestJson)
        }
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

    internal fun resetForTesting() {
        PlatformDispatcher.resetForTesting()
        FlowDebuggerController.resetForTesting()
    }
}
