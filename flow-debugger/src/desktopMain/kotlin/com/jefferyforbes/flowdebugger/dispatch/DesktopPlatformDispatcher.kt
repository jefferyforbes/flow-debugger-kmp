package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.controller.EnvOverrideStore
import com.jefferyforbes.flowdebugger.inspector.ComposeSemanticsRegistry
import com.jefferyforbes.flowdebugger.inspector.ComposeUiActionExecutor
import com.jefferyforbes.flowdebugger.inspector.DesktopLayoutAuditor
import com.jefferyforbes.flowdebugger.model.EnvOverrideState
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformCapabilities
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.StepType
import java.awt.Component
import java.awt.Desktop
import java.net.URI
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.swing.SwingUtilities
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json

/**
 * Desktop JVM implementation of [PlatformDispatcher].
 */
actual object PlatformDispatcher {

    private val BLOCKED_DEEPLINK_SCHEMES = setOf("file", "javascript", "data", "vbscript")
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val DESKTOP_CAPABILITIES = PlatformCapabilities(
        platformName = "desktop",
        supportsLayoutAudit = true,
        supportsActionSteps = true,
        supportsTouchTargetOverlay = true,
        supportsLayoutBoundsOverlay = true,
        supportsCaptureSuppression = true,
        supportsKeepScreenOn = false,
        defaultMinTouchTargetDp = DesktopLayoutAuditor.DEFAULT_MIN_TOUCH_TARGET_DP,
        note = "AWT/Swing and Compose Multiplatform layout audit, Canvas overlays, and Compose action steps supported."
    )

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

    internal const val DEFAULT_UI_SYNC_TIMEOUT_MS = 5_000L

    @Volatile
    internal var waitSleepFn: (Long) -> Unit = { ms -> Thread.sleep(ms) }

    @Volatile
    internal var uiSyncTimeoutMs: Long = DEFAULT_UI_SYNC_TIMEOUT_MS

    @Volatile
    internal var edtPoster: (Runnable) -> Unit = { task -> SwingUtilities.invokeLater(task) }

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

    internal fun currentRootComponentOrNull(): Component? = rootComponent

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

    actual fun capabilities(): PlatformCapabilities = DESKTOP_CAPABILITIES

    actual fun dispatchStep(step: FlowStep) {
        dispatchStepOutcome(step)
    }

    actual fun dispatchStepOutcome(step: FlowStep): PlatformDispatchOutcome {
        return when (step.type) {
            StepType.DEEPLINK -> dispatchDeeplink(step)
            StepType.BROADCAST -> dispatchBroadcast(step)
            StepType.ROUTE, StepType.ACTIVITY -> dispatchRouteOrActivity(step)
            StepType.TAP, StepType.LONG_PRESS, StepType.INPUT, StepType.SCROLL, StepType.SWIPE,
            StepType.BACK, StepType.DISMISS_KEYBOARD, StepType.WAIT_FOR, StepType.ASSERT ->
                dispatchActionStep(step)
        }
    }

    private fun dispatchActionStep(step: FlowStep): PlatformDispatchOutcome {
        val handler = stepHandler
        if (handler != null) {
            return invokeGuarded(step, "step handler") {
                handler(step)
                PlatformDispatchOutcome.Dispatched
            }
        }
        val outcome = if (step.type == StepType.WAIT_FOR) {
            ComposeUiActionExecutor.pollWaitFor(
                step = step,
                platformName = "Desktop",
                isOnUiThread = { SwingUtilities.isEventDispatchThread() },
                probeOnce = { executeComposeActionOnce(step) },
                sleepMs = waitSleepFn
            )
        } else {
            executeComposeActionOnce(step)
        }
        if (outcome is PlatformDispatchOutcome.Failed) {
            controllerBridge?.reportError(outcome.reason)
        }
        return outcome
    }

    private fun executeComposeActionOnce(step: FlowStep): PlatformDispatchOutcome {
        val outcome = try {
            runOnEdtSync { inspectAndExecuteOnEdt(step) }
        } catch (t: CancellationException) {
            throw t
        } catch (_: TimeoutException) {
            return PlatformDispatchOutcome.Failed(
                step.type,
                "Timed out waiting for Desktop EDT (${uiSyncTimeoutMs}ms)"
            )
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return PlatformDispatchOutcome.Failed(step.type, "Interrupted waiting for Desktop EDT")
        } catch (t: Throwable) {
            return PlatformDispatchOutcome.Failed(step.type, formatActionThrowable(t))
        }
        return outcome ?: PlatformDispatchOutcome.Failed(
            step.type,
            "Action step '${step.type}' failed: no active Compose semantics tree or registered step handler on desktop"
        )
    }

    private fun inspectAndExecuteOnEdt(step: FlowStep): PlatformDispatchOutcome? {
        val activeRoot = rootComponent ?: DesktopLayoutAuditor.findActiveWindow()
        val owners = DesktopLayoutAuditor.collectComposeSemanticsOwners(activeRoot)
        return if (owners.isNotEmpty()) {
            ComposeUiActionExecutor.execute(owners, step, DESKTOP_CAPABILITIES)
        } else {
            null
        }
    }

    private fun formatActionThrowable(t: Throwable): String {
        val typeName = t::class.simpleName ?: "Throwable"
        val message = t.message ?: "UI action exception"
        val topFrames = t.stackTraceToString().lineSequence().take(25).joinToString("\n")
        return "$typeName: $message\n$topFrames"
    }

    private fun dispatchDeeplink(step: FlowStep): PlatformDispatchOutcome {
        val target = step.target.trim()
        if (target.isEmpty()) {
            val msg = "Cannot dispatch deeplink '${step.name}': target URI must not be blank"
            controllerBridge?.reportError(msg)
            return PlatformDispatchOutcome.Failed(step.type, msg)
        }
        val uri = parseAllowedUri(target)
            ?: return PlatformDispatchOutcome.Failed(step.type, "Invalid or blocked deeplink URI '$target'")
        return invokeGuarded(step, "open deeplink '$target'") {
            if (!urlLauncher(uri)) {
                val msg = "Desktop browser/URI launcher unavailable for deeplink '$target'"
                controllerBridge?.reportError(msg)
                PlatformDispatchOutcome.Failed(step.type, msg)
            } else {
                PlatformDispatchOutcome.Dispatched
            }
        }
    }

    private fun parseAllowedUri(target: String): URI? {
        val uri = try {
            URI(target)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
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

    private fun dispatchBroadcast(step: FlowStep): PlatformDispatchOutcome {
        val bridge = controllerBridge
        val mergedExtras = (bridge?.stateExtras() ?: emptyMap()) + step.extras
        val mergedToggles = (bridge?.stateToggles() ?: emptyMap()) + step.stateToggles
        val effectiveScenario = step.scenarioId?.takeIf { it.isNotBlank() }
            ?: bridge?.activeScenario()?.takeIf { it.isNotBlank() }

        val customBroadcast = broadcastHandler
        if (customBroadcast != null) {
            return invokeGuarded(step, "broadcast handler") {
                customBroadcast(step, mergedExtras, mergedToggles, effectiveScenario)
                PlatformDispatchOutcome.Dispatched
            }
        }
        val customStep = stepHandler
        if (customStep != null) {
            return invokeGuarded(step, "step handler") {
                customStep(step)
                PlatformDispatchOutcome.Dispatched
            }
        }
        if (bridge?.hasStepDispatchedListener() != true && step.target.isNotBlank()) {
            val msg = "No desktop broadcast handler registered for '${step.target}'"
            bridge?.reportError(msg)
            return PlatformDispatchOutcome.Unsupported(step.type, DESKTOP_CAPABILITIES, msg)
        }
        return PlatformDispatchOutcome.Dispatched
    }

    private fun dispatchRouteOrActivity(step: FlowStep): PlatformDispatchOutcome {
        val handler = stepHandler
        if (handler != null) {
            return invokeGuarded(step, "step handler") {
                handler(step)
                PlatformDispatchOutcome.Dispatched
            }
        }
        if (controllerBridge?.hasStepDispatchedListener() != true) {
            val msg = "No desktop step handler registered for ${step.type} '${step.target}'"
            controllerBridge?.reportError(msg)
            return PlatformDispatchOutcome.Unsupported(step.type, DESKTOP_CAPABILITIES, msg)
        }
        return PlatformDispatchOutcome.Dispatched
    }

    private inline fun invokeGuarded(
        step: FlowStep,
        operation: String,
        block: () -> PlatformDispatchOutcome
    ): PlatformDispatchOutcome {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = "Failed to $operation for '${step.name}': ${e.message ?: "unknown error"}"
            controllerBridge?.reportError(msg)
            PlatformDispatchOutcome.Failed(step.type, msg)
        }
    }

    actual fun auditLayout(): String = auditLayout(DesktopLayoutAuditor.DEFAULT_MIN_TOUCH_TARGET_DP)

    actual fun auditLayout(minTouchTargetDp: Int): String =
        when (val outcome = auditLayoutOutcome(minTouchTargetDp)) {
            is PlatformAuditOutcome.Supported -> outcome.rawJson
            is PlatformAuditOutcome.Unsupported -> outcome.rawJson
            is PlatformAuditOutcome.Error -> outcome.rawJson
        }

    actual fun auditLayoutOutcome(minTouchTargetDp: Int): PlatformAuditOutcome {
        val effectiveMin = minTouchTargetDp.coerceAtLeast(1)
        val report = try {
            runOnEdtSync { auditDesktopHierarchyOnEdt(effectiveMin) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: TimeoutException) {
            val msg = "Timed out waiting for Desktop EDT (${uiSyncTimeoutMs}ms)"
            return PlatformAuditOutcome.Error(msg, """{"error": "$msg"}""")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            val msg = "Interrupted waiting for Desktop EDT"
            return PlatformAuditOutcome.Error(msg, """{"error": "$msg"}""")
        } ?: run {
            val raw = """{"error": "No active desktop window or root component"}"""
            return PlatformAuditOutcome.Error("No active desktop window or root component", raw)
        }
        if ((controllerAuditDepth.get() ?: 0) == 0) {
            controllerBridge?.updateLastAuditReport(report)
        }
        return PlatformAuditOutcome.Supported(
            report = report,
            rawJson = json.encodeToString(LayoutAuditReport.serializer(), report)
        )
    }

    private fun auditDesktopHierarchyOnEdt(effectiveMin: Int): LayoutAuditReport? {
        val resolvedRoot = rootComponent ?: DesktopLayoutAuditor.findActiveWindow()
        val hasRegistryOwners = ComposeSemanticsRegistry.snapshotOwners().isNotEmpty()
        if (resolvedRoot == null && !hasRegistryOwners) return null
        return DesktopLayoutAuditor.audit(resolvedRoot, effectiveMin)
    }

    actual fun setKeepScreenOn(enabled: Boolean) {
        isKeepScreenOn = enabled
    }

    actual fun applyEnvOverride(state: EnvOverrideState, recreate: Boolean): Boolean {
        EnvOverrideStore.update(state)
        return true
    }

    internal fun resetForTesting() {
        isKeepScreenOn = false
        rootComponent = null
        stepHandler = null
        broadcastHandler = null
        urlLauncher = ::defaultBrowseUri
        waitSleepFn = { ms -> Thread.sleep(ms) }
        uiSyncTimeoutMs = DEFAULT_UI_SYNC_TIMEOUT_MS
        edtPoster = { task -> SwingUtilities.invokeLater(task) }
        controllerAuditDepth.remove()
        ComposeSemanticsRegistry.clear()
    }

    private fun <T> runOnEdtSync(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return block()
        val future = FutureTask { block() }
        edtPoster(future)
        return try {
            future.get(uiSyncTimeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: TimeoutException) {
            future.cancel(false)
            throw e
        } catch (e: InterruptedException) {
            future.cancel(false)
            throw e
        }
    }

    internal fun <T> runOnEdtSyncOrNull(timeoutMs: Long = 250L, block: () -> T): T? {
        if (SwingUtilities.isEventDispatchThread()) return block()
        val future = FutureTask { block() }; edtPoster(future)
        return try { future.get(minOf(uiSyncTimeoutMs.coerceAtLeast(1L), timeoutMs.coerceAtLeast(1L)), TimeUnit.MILLISECONDS) }
        catch (e: ExecutionException) { e.cause.let { if (it is VirtualMachineError || it is CancellationException) throw it else null } }
        catch (_: TimeoutException) { future.cancel(false); null }
        catch (_: InterruptedException) { future.cancel(false); Thread.currentThread().interrupt(); null }
    }

    private fun defaultBrowseUri(uri: URI): Boolean {
        if (!Desktop.isDesktopSupported()) return false
        val desktop = Desktop.getDesktop()
        if (!desktop.isSupported(Desktop.Action.BROWSE)) return false
        desktop.browse(uri)
        return true
    }
}
