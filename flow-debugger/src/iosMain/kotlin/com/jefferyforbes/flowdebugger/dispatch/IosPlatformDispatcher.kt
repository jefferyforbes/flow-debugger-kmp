package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.controller.EnvOverrideStore
import com.jefferyforbes.flowdebugger.inspector.ComposeSemanticsRegistry
import com.jefferyforbes.flowdebugger.inspector.ComposeUiActionExecutor
import com.jefferyforbes.flowdebugger.inspector.IosLayoutAuditor
import com.jefferyforbes.flowdebugger.model.EnvOverrideState
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformCapabilities
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.StepType
import kotlin.concurrent.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.native.concurrent.ThreadLocal
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import platform.Foundation.NSBundle
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSString
import platform.Foundation.NSThread
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.writeToFile
import platform.UIKit.UIApplication
import platform.UIKit.UIView
import platform.UIKit.endEditing
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time
import platform.posix.usleep

@ThreadLocal
private var iosControllerAuditDepth: Int = 0

/**
 * iOS implementation of [PlatformDispatcher].
 */
actual object PlatformDispatcher {

    internal const val DEFAULT_UI_SYNC_TIMEOUT_MS = 5_000L
    internal const val DEFAULT_OPEN_URL_TIMEOUT_NS = 2_000_000_000L

    private class MainQueueTimeoutException(message: String) : RuntimeException(message)

    private val BLOCKED_DEEPLINK_SCHEMES = setOf("file", "javascript", "data", "vbscript")
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val IOS_CAPABILITIES = PlatformCapabilities(
        platformName = "ios",
        supportsLayoutAudit = true,
        supportsActionSteps = true,
        supportsTouchTargetOverlay = true,
        supportsLayoutBoundsOverlay = true,
        supportsCaptureSuppression = true,
        supportsKeepScreenOn = true,
        defaultMinTouchTargetDp = IosLayoutAuditor.DEFAULT_MIN_TOUCH_TARGET_DP,
        note = "UIKit/Compose hierarchy inspection, Canvas overlays, and Compose action steps supported."
    )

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
    internal var waitSleepFn: (Long) -> Unit = { ms -> usleep((ms.coerceAtLeast(1L) * 1_000L).toUInt()) }

    @Volatile
    internal var nativeUrlOpener: (NSURL, ((Boolean) -> Unit)?) -> Unit = ::defaultNativeOpenUrl

    @Volatile
    internal var mainQueueAsyncDispatcher: (() -> Unit) -> Unit = { block ->
        dispatch_async(dispatch_get_main_queue(), block)
    }

    @Volatile
    internal var uiSyncTimeoutMs: Long = DEFAULT_UI_SYNC_TIMEOUT_MS

    @Volatile
    internal var openUrlTimeoutNs: Long = DEFAULT_OPEN_URL_TIMEOUT_NS

    @Volatile
    internal var forceMainQueueSyncForTesting: Boolean = false

    @Volatile
    var isKeepScreenOn: Boolean = false
        private set

    internal actual fun setControllerBridge(bridge: PlatformDispatchBridge?) {
        controllerBridge = bridge
    }

    internal actual fun <T> withControllerAuditScope(block: () -> T): T {
        iosControllerAuditDepth += 1
        return try {
            block()
        } finally {
            iosControllerAuditDepth = (iosControllerAuditDepth - 1).coerceAtLeast(0)
        }
    }

    internal fun currentRootViewOrNull(): UIView? = rootView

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

    actual fun capabilities(): PlatformCapabilities = IOS_CAPABILITIES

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
        val outcome = when (step.type) {
            StepType.DISMISS_KEYBOARD -> dispatchDismissKeyboard()
            StepType.WAIT_FOR -> ComposeUiActionExecutor.pollWaitFor(
                step = step,
                platformName = "iOS",
                isOnUiThread = { NSBundle.mainBundle.bundleIdentifier != null && NSThread.isMainThread },
                probeOnce = { executeComposeActionOnce(step) },
                sleepMs = waitSleepFn
            )
            else -> executeComposeActionOnce(step)
        }
        if (outcome is PlatformDispatchOutcome.Failed) {
            controllerBridge?.reportError(outcome.reason)
        }
        return outcome
    }

    private fun dispatchDismissKeyboard(): PlatformDispatchOutcome {
        val view = rootView
            ?: return PlatformDispatchOutcome.Unsupported(
                stepType = StepType.DISMISS_KEYBOARD,
                capabilities = IOS_CAPABILITIES,
                reason = "DISMISS_KEYBOARD requires an attached iOS root UIView"
            )
        return try {
            runOnMainSyncIfAppBundle {
                view.endEditing(true)
            }
            PlatformDispatchOutcome.Dispatched
        } catch (e: MainQueueTimeoutException) {
            PlatformDispatchOutcome.Failed(StepType.DISMISS_KEYBOARD, e.message ?: "Timed out on iOS main queue")
        }
    }

    private fun executeComposeActionOnce(step: FlowStep): PlatformDispatchOutcome {
        val owners = ComposeSemanticsRegistry.snapshotOwners()
        if (owners.isNotEmpty()) {
            return try {
                runOnMainSyncIfAppBundle {
                    ComposeUiActionExecutor.execute(owners, step, IOS_CAPABILITIES)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MainQueueTimeoutException) {
                PlatformDispatchOutcome.Failed(step.type, e.message ?: "Timed out on iOS main queue")
            }
        }
        return PlatformDispatchOutcome.Failed(
            step.type,
            "Action step '${step.type}' failed: no active SemanticsOwner or registered step handler on iOS"
        )
    }

    private fun dispatchDeeplink(step: FlowStep): PlatformDispatchOutcome {
        val target = step.target.trim()
        if (target.isEmpty()) {
            val msg = "Cannot dispatch deeplink '${step.name}': target URL must not be blank"
            controllerBridge?.reportError(msg)
            return PlatformDispatchOutcome.Failed(step.type, msg)
        }
        val scheme = extractValidScheme(target)
            ?: return PlatformDispatchOutcome.Failed(step.type, "Invalid deeplink URL '$target'")
        if (scheme in BLOCKED_DEEPLINK_SCHEMES) {
            val msg = "Blocked unsafe deeplink scheme '$scheme' for target '$target'"
            controllerBridge?.reportError(msg)
            return PlatformDispatchOutcome.Failed(step.type, msg)
        }
        return invokeGuarded(step, "open deeplink '$target'") {
            if (!urlOpener(target)) {
                val msg = "Unable to open iOS deeplink '$target'"
                controllerBridge?.reportError(msg)
                PlatformDispatchOutcome.Failed(step.type, msg)
            } else {
                PlatformDispatchOutcome.Dispatched
            }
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

        val name = step.target.trim()
        if (name.isEmpty()) {
            val handler = stepHandler
            return if (handler != null) {
                invokeGuarded(step, "step handler") {
                    handler(step)
                    PlatformDispatchOutcome.Dispatched
                }
            } else {
                PlatformDispatchOutcome.Dispatched
            }
        }
        val userInfo = buildMap<Any?, Any> {
            mergedExtras.forEach { (k, v) -> put(k, v) }
            mergedToggles.forEach { (k, v) -> put("toggle_$k", v) }
            if (effectiveScenario != null) put("scenario_id", effectiveScenario)
        }
        return invokeGuarded(step, "post notification '$name'") {
            notificationPoster(name, userInfo)
            PlatformDispatchOutcome.Dispatched
        }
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
            val msg = "No iOS step handler registered for ${step.type} '${step.target}'"
            controllerBridge?.reportError(msg)
            return PlatformDispatchOutcome.Unsupported(step.type, IOS_CAPABILITIES, msg)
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

    actual fun auditLayout(): String = auditLayout(IosLayoutAuditor.DEFAULT_MIN_TOUCH_TARGET_DP)

    actual fun auditLayout(minTouchTargetDp: Int): String =
        when (val outcome = auditLayoutOutcome(minTouchTargetDp)) {
            is PlatformAuditOutcome.Supported -> outcome.rawJson
            is PlatformAuditOutcome.Unsupported -> outcome.rawJson
            is PlatformAuditOutcome.Error -> outcome.rawJson
        }

    actual fun auditLayoutOutcome(minTouchTargetDp: Int): PlatformAuditOutcome {
        val effectiveMin = minTouchTargetDp.coerceAtLeast(1)
        val auditPair = try {
            runOnMainSyncIfAppBundle { auditIosHierarchyOnMain(effectiveMin) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: MainQueueTimeoutException) {
            val msg = e.message ?: "Timed out waiting for iOS main queue"
            return PlatformAuditOutcome.Error(msg, """{"error": "$msg"}""")
        }
        val report = auditPair ?: run {
            val raw = """{"error": "No active iOS window or root view"}"""
            return PlatformAuditOutcome.Error("No active iOS window or root view", raw)
        }
        if (iosControllerAuditDepth == 0) {
            controllerBridge?.updateLastAuditReport(report)
        }
        val rawJson = json.encodeToString(LayoutAuditReport.serializer(), report)
        persistAuditJsonIfInAppBundle(rawJson)
        return PlatformAuditOutcome.Supported(
            report = report,
            rawJson = rawJson
        )
    }

    private fun auditIosHierarchyOnMain(effectiveMin: Int): LayoutAuditReport? {
        val resolvedRoot = rootView ?: IosLayoutAuditor.findKeyWindow()
        val hasComposeOwners = ComposeSemanticsRegistry.snapshotOwners().isNotEmpty()
        if (resolvedRoot == null && !hasComposeOwners) return null
        return IosLayoutAuditor.audit(resolvedRoot, effectiveMin)
    }

    @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
    private fun persistAuditJsonIfInAppBundle(rawJson: String) {
        if (NSBundle.mainBundle.bundleIdentifier == null) return
        runCatching {
            val urls = NSFileManager.defaultManager.URLsForDirectory(
                NSDocumentDirectory,
                NSUserDomainMask
            )
            val docsUrl = urls.firstOrNull() as? NSURL ?: return
            val targetPath = docsUrl.URLByAppendingPathComponent("flow_debugger_audit.json")?.path ?: return
            NSString.create(string = rawJson).writeToFile(
                targetPath,
                atomically = true,
                encoding = NSUTF8StringEncoding,
                error = null
            )
        }
    }

    actual fun setKeepScreenOn(enabled: Boolean) {
        isKeepScreenOn = enabled
        try {
            idleTimerSetter(enabled)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Headless / test environment without UIApplication
        }
    }

    internal fun resetForTesting() {
        isKeepScreenOn = false
        rootView = null
        stepHandler = null
        broadcastHandler = null
        urlOpener = ::defaultOpenUrl
        notificationPoster = ::defaultPostNotification
        idleTimerSetter = ::defaultSetIdleTimer
        waitSleepFn = { ms -> usleep((ms.coerceAtLeast(1L) * 1_000L).toUInt()) }
        nativeUrlOpener = ::defaultNativeOpenUrl
        mainQueueAsyncDispatcher = { block -> dispatch_async(dispatch_get_main_queue(), block) }
        uiSyncTimeoutMs = DEFAULT_UI_SYNC_TIMEOUT_MS
        openUrlTimeoutNs = DEFAULT_OPEN_URL_TIMEOUT_NS
        forceMainQueueSyncForTesting = false
        iosControllerAuditDepth = 0
        ComposeSemanticsRegistry.clear()
    }

    actual fun applyEnvOverride(state: EnvOverrideState, recreate: Boolean): Boolean {
        EnvOverrideStore.update(state)
        return true
    }

    private fun defaultOpenUrl(urlString: String): Boolean {
        val nsUrl = NSURL.URLWithString(urlString) ?: return false
        if (NSBundle.mainBundle.bundleIdentifier == null) {
            return false
        }
        return openNsUrlOnMainQueue(nsUrl, isMainThread = NSThread.isMainThread)
    }

    internal fun openNsUrlOnMainQueue(nsUrl: NSURL, isMainThread: Boolean = NSThread.isMainThread): Boolean {
        if (isMainThread) {
            nativeUrlOpener(nsUrl, null)
            return true
        }
        val sem = dispatch_semaphore_create(0)
        val opened = AtomicReference<Boolean?>(null)
        mainQueueAsyncDispatcher {
            nativeUrlOpener(nsUrl) { success ->
                opened.value = success
                dispatch_semaphore_signal(sem)
            }
        }
        val timeoutNs = openUrlTimeoutNs.coerceAtLeast(1_000_000L)
        val waitResult = dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, timeoutNs))
        return if (waitResult == 0L) (opened.value ?: false) else false
    }

    private fun defaultNativeOpenUrl(nsUrl: NSURL, completionHandler: ((Boolean) -> Unit)?) {
        UIApplication.sharedApplication.openURL(
            url = nsUrl,
            options = emptyMap<Any?, Any>(),
            completionHandler = completionHandler
        )
    }

    private fun defaultPostNotification(name: String, userInfo: Map<Any?, *>) {
        NSNotificationCenter.defaultCenter.postNotificationName(
            aName = name,
            `object` = null,
            userInfo = userInfo
        )
    }

    private fun defaultSetIdleTimer(enabled: Boolean) {
        if (NSBundle.mainBundle.bundleIdentifier == null) return
        if (NSThread.isMainThread) {
            UIApplication.sharedApplication.idleTimerDisabled = enabled
        } else {
            mainQueueAsyncDispatcher {
                UIApplication.sharedApplication.idleTimerDisabled = isKeepScreenOn
            }
        }
    }

    internal fun <T> runOnMainSyncIfAppBundle(block: () -> T): T {
        val mustMarshal = forceMainQueueSyncForTesting ||
            (NSBundle.mainBundle.bundleIdentifier != null && !NSThread.isMainThread)
        if (!mustMarshal) {
            return block()
        }
        val sem = dispatch_semaphore_create(0)
        val holder = AtomicReference<Result<T>?>(null)
        mainQueueAsyncDispatcher {
            try {
                holder.value = runCatching(block)
            } finally {
                dispatch_semaphore_signal(sem)
            }
        }
        val timeoutNs = uiSyncTimeoutMs.coerceAtLeast(1L) * 1_000_000L
        val waitResult = dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, timeoutNs))
        if (waitResult != 0L) {
            throw MainQueueTimeoutException("Timed out waiting for iOS main queue (${uiSyncTimeoutMs}ms)")
        }
        return (holder.value ?: error("Main queue dispatch produced no result")).getOrThrow()
    }

    internal fun <T> runOnMainSyncIfAppBundleOrNull(timeoutMs: Long = 250L, block: () -> T): T? {
        if (!forceMainQueueSyncForTesting && (NSBundle.mainBundle.bundleIdentifier == null || NSThread.isMainThread)) return block()
        val sem = dispatch_semaphore_create(0); val holder = AtomicReference<Result<T>?>(null)
        mainQueueAsyncDispatcher { try { holder.value = runCatching(block) } finally { dispatch_semaphore_signal(sem) } }
        val ms = minOf(uiSyncTimeoutMs.coerceAtLeast(1L), timeoutMs.coerceAtLeast(1L))
        if (dispatch_semaphore_wait(sem, dispatch_time(DISPATCH_TIME_NOW, ms * 1_000_000L)) != 0L) return null
        val res = holder.value ?: return null
        res.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        return res.getOrNull()
    }
}
