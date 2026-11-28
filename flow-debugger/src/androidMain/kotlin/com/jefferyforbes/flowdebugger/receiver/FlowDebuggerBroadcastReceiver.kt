package com.jefferyforbes.flowdebugger.receiver

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Choreographer
import com.jefferyforbes.flowdebugger.FlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.inspector.AuditReportWriter
import com.jefferyforbes.flowdebugger.model.PlaybackState
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun PlaybackState.toWireName(): String = when (this) {
    PlaybackState.IDLE -> "IDLE"
    PlaybackState.PLAYING -> "PLAYING"
    PlaybackState.PAUSED -> "PAUSED"
    PlaybackState.COMPLETED -> "COMPLETED"
}

/**
 * BroadcastReceiver that processes ADB and in-app intents for controlling Flow Debugger playback,
 * overlays, layout audits, and dynamic manifest hot-reloading.
 */
class FlowDebuggerBroadcastReceiver @JvmOverloads constructor(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = defaultMainDispatcher()
) : BroadcastReceiver() {

    private fun interface ReceiverCommand {
        fun execute(intent: Intent)
    }

    companion object {
        private const val ACTION_PREFIX = "com.jefferyforbes.flowdebugger."
        private const val DEFAULT_ALLOWED_TMP_DIR = "/data/local/tmp"
        internal const val MAX_HOT_RELOAD_BYTES = HotReloadCoordinator.MAX_HOT_RELOAD_BYTES
        private const val HOT_RELOAD_TIMEOUT_MS = 8_000L
        internal const val BINDER_INLINE_LIMIT_BYTES = 49_152

        internal val SUPPORTED_ACTIONS: List<String> = listOf(
            "TOGGLE", "PLAY", "PAUSE", "STOP", "TOGGLE_TOUCH_BOUNDS", "TOUCH_BOUNDS_ON", "TOUCH_BOUNDS_OFF",
            "TOGGLE_LAYOUT_BOUNDS", "LAYOUT_BOUNDS_ON", "LAYOUT_BOUNDS_OFF", "STEP_NEXT", "STEP_PREV",
            "SET_DELAY", "AUDIT_LAYOUT", "HOT_RELOAD", "STATUS", "ACTION", "STATE_TOGGLE",
            "SCENARIO", "DISPATCH_STEP", "CLEAR_TOGGLES", "SUPPRESS_UI", "RESTORE_UI"
        ).map { "$ACTION_PREFIX$it" }

        internal fun createIntentFilter(): IntentFilter = IntentFilter().apply {
            SUPPORTED_ACTIONS.forEach { addAction(it) }
        }

        private val simpleActionCommands: Map<String, ReceiverCommand> = mapOf(
            "TOGGLE" to ReceiverCommand { FlowDebuggerController.toggle() },
            "PLAY" to ReceiverCommand { FlowDebuggerController.play() },
            "PAUSE" to ReceiverCommand { FlowDebuggerController.pause() },
            "STOP" to ReceiverCommand { FlowDebuggerController.stop() },
            "TOGGLE_TOUCH_BOUNDS" to ReceiverCommand { FlowDebuggerController.toggleTouchTargetOverlay() },
            "TOUCH_BOUNDS_ON" to ReceiverCommand { intent ->
                ReceiverIntentParser.resolveMinTouchTargetOrNull(intent)
                    ?.let { FlowDebuggerController.setTouchTargetOverlayEnabled(true, it) }
                    ?: FlowDebuggerController.setTouchTargetOverlayEnabled(true)
            },
            "TOUCH_BOUNDS_OFF" to ReceiverCommand { FlowDebuggerController.setTouchTargetOverlayEnabled(false) },
            "TOGGLE_LAYOUT_BOUNDS" to ReceiverCommand { FlowDebuggerController.toggleLayoutBounds() },
            "LAYOUT_BOUNDS_ON" to ReceiverCommand { FlowDebuggerController.setLayoutBoundsEnabled(true) },
            "LAYOUT_BOUNDS_OFF" to ReceiverCommand { FlowDebuggerController.setLayoutBoundsEnabled(false) },
            "STEP_NEXT" to ReceiverCommand { FlowDebuggerController.stepNext() },
            "STEP_PREV" to ReceiverCommand { FlowDebuggerController.stepPrevious() },
            "AUDIT_LAYOUT" to ReceiverCommand { intent ->
                ReceiverIntentParser.resolveMinTouchTargetOrNull(intent)
                    ?.let { FlowDebuggerController.auditLayout(it) }
                    ?: FlowDebuggerController.auditLayout()
            }
        )

        private val compositeSubActionCommands: Map<String, ReceiverCommand> = mapOf(
            "open" to ReceiverCommand { FlowDebuggerController.open() },
            "open_drawer" to ReceiverCommand { FlowDebuggerController.open() },
            "close" to ReceiverCommand { FlowDebuggerController.close() },
            "close_drawer" to ReceiverCommand { FlowDebuggerController.close() },
            "toggle" to ReceiverCommand { FlowDebuggerController.toggle() },
            "play" to ReceiverCommand { FlowDebuggerController.play() },
            "pause" to ReceiverCommand { FlowDebuggerController.pause() },
            "stop" to ReceiverCommand { FlowDebuggerController.stop() },
            "next" to ReceiverCommand { FlowDebuggerController.stepNext() },
            "step_next" to ReceiverCommand { FlowDebuggerController.stepNext() },
            "prev" to ReceiverCommand { FlowDebuggerController.stepPrevious() },
            "step_prev" to ReceiverCommand { FlowDebuggerController.stepPrevious() },
            "touch_bounds_on" to ReceiverCommand { intent ->
                ReceiverIntentParser.resolveMinTouchTargetOrNull(intent)
                    ?.let { FlowDebuggerController.setTouchTargetOverlayEnabled(true, it) }
                    ?: FlowDebuggerController.setTouchTargetOverlayEnabled(true)
            },
            "touch_bounds_off" to ReceiverCommand { FlowDebuggerController.setTouchTargetOverlayEnabled(false) },
            "toggle_touch_bounds" to ReceiverCommand { FlowDebuggerController.toggleTouchTargetOverlay() },
            "layout_bounds_on" to ReceiverCommand { FlowDebuggerController.setLayoutBoundsEnabled(true) },
            "layout_bounds_off" to ReceiverCommand { FlowDebuggerController.setLayoutBoundsEnabled(false) },
            "toggle_layout_bounds" to ReceiverCommand { FlowDebuggerController.toggleLayoutBounds() },
            "audit_layout" to ReceiverCommand { intent ->
                ReceiverIntentParser.resolveMinTouchTargetOrNull(intent)
                    ?.let { FlowDebuggerController.auditLayout(it) }
                    ?: FlowDebuggerController.auditLayout()
            }
        )

        private fun defaultMainDispatcher(): CoroutineDispatcher {
            return try {
                if (Looper.getMainLooper() != null) Dispatchers.Main.immediate else Dispatchers.Unconfined
            } catch (_: Throwable) {
                Dispatchers.Unconfined
            }
        }

        internal fun isPathWithinAllowedDirectory(
            candidateFile: File,
            allowedDirectory: File = File(DEFAULT_ALLOWED_TMP_DIR)
        ): Boolean = HotReloadCoordinator.isPathWithinAllowedDirectory(candidateFile, allowedDirectory)

        private val statusJsonEncoder = Json { encodeDefaults = true }

        @Serializable
        internal data class ActivePresetStatusPayload(
            val id: String,
            val name: String,
            val currentStep: Int,
            val totalSteps: Int
        )

        @Serializable
        internal data class StatusPayload(
            val isOpen: Boolean,
            val playbackState: String,
            val activePreset: ActivePresetStatusPayload,
            val delaySeconds: Int,
            val activeScreen: String,
            val touchBoundsOverlay: Boolean,
            val layoutBoundsOverlay: Boolean,
            val lastAuditViolations: Int,
            val lastError: String?,
            val isKeepScreenOn: Boolean,
            val activeScenario: String?,
            val activeStateToggles: Map<String, Boolean>,
            val activeStateExtras: Map<String, String>,
            val minTouchTargetDp: Int,
            val isPullTabSuppressed: Boolean = false,
            val reqId: String? = null
        )

        internal fun buildStatusJson(reqId: String? = null): String {
            val preset = FlowDebuggerController.activePreset.value
            val violations = FlowDebuggerController.lastAuditReport.value?.touchTargetViolationsCount ?: -1
            val payload = StatusPayload(
                isOpen = FlowDebuggerController.isOpen.value,
                playbackState = FlowDebuggerController.playbackState.value.toWireName(),
                activePreset = ActivePresetStatusPayload(
                    id = preset.id,
                    name = preset.name,
                    currentStep = FlowDebuggerController.currentStepIndex.value,
                    totalSteps = preset.steps.size
                ),
                delaySeconds = FlowDebuggerController.delaySeconds.value,
                activeScreen = FlowDebuggerController.activeScreenName.value,
                touchBoundsOverlay = FlowDebuggerController.isTouchTargetOverlayEnabled.value,
                layoutBoundsOverlay = FlowDebuggerController.isLayoutBoundsEnabled.value,
                lastAuditViolations = violations,
                lastError = FlowDebuggerController.lastError.value,
                isKeepScreenOn = FlowDebuggerController.isEngaged.value,
                activeScenario = FlowDebuggerController.activeScenario.value,
                activeStateToggles = FlowDebuggerController.stateToggles.value,
                activeStateExtras = FlowDebuggerController.stateExtras.value,
                minTouchTargetDp = FlowDebuggerController.minTouchTargetDp.value,
                isPullTabSuppressed = FlowDebuggerController.isPullTabSuppressed.value,
                reqId = reqId
            )
            return statusJsonEncoder.encodeToString(StatusPayload.serializer(), payload)
        }

        private val hotReloadJobLock = Any()
        internal val hotReloadCommitLock: Any
            get() = HotReloadPolicyHolder.hotReloadCommitLock

        @Volatile
        private var hotReloadGeneration: Long = 0L

        @Volatile
        private var hotReloadSupervisor: CompletableJob = SupervisorJob()

        @Volatile
        internal var activeHotReloadJob: Job? = null
            private set

        internal var allowedHotReloadDirectory: File
            get() = HotReloadPolicyHolder.allowedHotReloadDirectory
            set(value) {
                HotReloadPolicyHolder.allowedHotReloadDirectory = value
            }

        @Volatile
        internal var sdkIntOverride: Int? = null

        @Volatile
        internal var sentFromUidProvider: ((BroadcastReceiver) -> Int)? = null

        @Volatile
        internal var myUidProvider: () -> Int = { Process.myUid() }

        internal var defaultHotReloadPath: String
            get() = HotReloadPolicyHolder.defaultHotReloadPath
            set(value) {
                HotReloadPolicyHolder.defaultHotReloadPath = value
            }

        internal fun resetStateForTesting(): Pair<Job?, CompletableJob> {
            val previousJob: Job?
            val previousSupervisor: CompletableJob
            synchronized(hotReloadJobLock) {
                hotReloadGeneration = 0L
                previousJob = activeHotReloadJob
                activeHotReloadJob = null
                previousSupervisor = hotReloadSupervisor
                hotReloadSupervisor = SupervisorJob()
            }
            HotReloadPolicyHolder.resetForTesting()
            sdkIntOverride = null
            sentFromUidProvider = null
            myUidProvider = { Process.myUid() }
            return previousJob to previousSupervisor
        }

        internal fun resetForTesting() {
            val (previousJob, previousSupervisor) = resetStateForTesting()
            previousJob?.cancel()
            previousSupervisor.cancel()
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val rawAction = intent?.action ?: return
        if (!rawAction.startsWith(ACTION_PREFIX) || !FlowDebugger.isInitialized) return
        val isDebuggable = BroadcastAuthGuard.resolveIsDebuggable(context) ?: return
        val caller = BroadcastAuthGuard.CallerPolicyContext(
            receiver = this,
            intent = intent,
            isDebuggable = isDebuggable,
            sdkIntOverride = sdkIntOverride,
            sentFromUidProvider = sentFromUidProvider,
            myUidProvider = myUidProvider
        )
        if (!BroadcastAuthGuard.isAllowedToProcess(caller)) return

        val command = rawAction.removePrefix(ACTION_PREFIX)
        if (!dispatchSpecialCommand(command, context, intent, isDebuggable)) {
            simpleActionCommands[command]?.execute(intent)
        }
    }

    private fun dispatchSpecialCommand(
        command: String,
        context: Context,
        intent: Intent,
        isDebuggable: Boolean
    ): Boolean {
        when (command) {
            "SET_DELAY" -> applyPositiveDelay(intent)
            "STATUS" -> handleStatusCommand(intent)
            "AUDIT_LAYOUT" -> handleAuditLayoutCommand(context, intent)
            "SUPPRESS_UI" -> handleSuppressUiCommand(intent)
            "RESTORE_UI" -> handleRestoreUiCommand(intent)
            "HOT_RELOAD" -> handleHotReload(context, intent, isDebuggable)
            "ACTION" -> handleCompositeAction(intent, isDebuggable)
            "STATE_TOGGLE", "SCENARIO" -> handleStateMutation(intent)
            "DISPATCH_STEP" -> handleDispatchStep(intent)
            "CLEAR_TOGGLES" -> FlowDebuggerController.clearScenarioState()
            else -> return false
        }
        return true
    }

    private fun handleStatusCommand(intent: Intent) {
        val reqId = ReceiverIntentParser.optReqId(intent)
        val statusJson = buildStatusJson(reqId)
        val isOrdered = ReceiverIntentParser.optExtraOrDefault(false) { isOrderedBroadcast }
        if (isOrdered) {
            ReceiverIntentParser.optExtraOrDefault(Unit) {
                setResult(Activity.RESULT_OK, statusJson, null)
            }
        }
        try {
            Log.i("FLOW_DEBUGGER_STATUS", statusJson)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            println(statusJson)
        }
    }

    private fun handleAuditLayoutCommand(context: Context, intent: Intent) {
        val minTarget = ReceiverIntentParser.resolveMinTouchTargetOrNull(intent)
        val reqId = ReceiverIntentParser.optReqId(intent)
        val isOrdered = ReceiverIntentParser.optExtraOrDefault(false) { isOrderedBroadcast }
        if (!isOrdered && reqId == null) {
            simpleActionCommands["AUDIT_LAYOUT"]?.execute(intent)
            return
        }
        val auditJson = minTarget?.let { FlowDebuggerController.auditLayout(it) }
            ?: FlowDebuggerController.auditLayout()
        val replyPayload = buildAuditReplyPayload(context, reqId, auditJson)
        if (isOrdered) {
            ReceiverIntentParser.optExtraOrDefault(Unit) {
                setResult(Activity.RESULT_OK, replyPayload, null)
            }
        }
    }

    private fun buildAuditReplyPayload(context: Context, reqId: String?, auditJson: String): String {
        val utf8Bytes = auditJson.encodeToByteArray().size
        if (utf8Bytes <= BINDER_INLINE_LIMIT_BYTES) {
            return auditJson
        }
        val effectiveReqId = reqId ?: "latest"
        val written = AuditReportWriter.writeReqScopedAuditFile(context, effectiveReqId, auditJson)
        return if (written != null) {
            buildJsonObject {
                put("fd_transport", "file")
                put("path", "files/${written.name}")
                put("req_id", effectiveReqId)
                put("bytes", utf8Bytes)
            }.toString()
        } else {
            buildJsonObject {
                put("fd_transport", "error")
                put("reason", "spill_write_failed")
                put("req_id", effectiveReqId)
                put("bytes", utf8Bytes)
            }.toString()
        }
    }

    private fun handleSuppressUiCommand(intent: Intent) {
        val token = ReceiverIntentParser.optString(intent, "token")?.trim()?.ifEmpty { null } ?: "default_capture"
        val ttlMs = ReceiverIntentParser.optLong(intent, "ttl_ms", 10_000L)
        FlowDebuggerController.beginPullTabSuppression(token, ttlMs)
        val ackJson = buildJsonObject {
            put("suppressed", true)
            put("token", token)
        }.toString()
        val isOrdered = ReceiverIntentParser.optExtraOrDefault(false) { isOrderedBroadcast }
        if (!isOrdered) return
        val pending = ReceiverIntentParser.optExtraOrDefault(null) { goAsync() } ?: return
        awaitNextChoreographerFrame(pending, ackJson)
    }

    private fun handleRestoreUiCommand(intent: Intent) {
        val token = ReceiverIntentParser.optString(intent, "token")?.trim()?.ifEmpty { null } ?: "default_capture"
        FlowDebuggerController.endPullTabSuppression(token)
        val isOrdered = ReceiverIntentParser.optExtraOrDefault(false) { isOrderedBroadcast }
        if (isOrdered) {
            val ackJson = buildJsonObject {
                put("suppressed", false)
                put("token", token)
            }.toString()
            ReceiverIntentParser.optExtraOrDefault(Unit) {
                setResult(Activity.RESULT_OK, ackJson, null)
            }
        }
    }

    private fun awaitNextChoreographerFrame(pending: PendingResult, ackJson: String) {
        val finished = AtomicBoolean(false)
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        val handler = mainLooper?.let { Handler(it) }
        lateinit var fallbackRunnable: Runnable
        fun completeOnce() {
            if (finished.compareAndSet(false, true)) {
                handler?.removeCallbacks(fallbackRunnable)
                ReceiverIntentParser.optExtraOrDefault(Unit) {
                    pending.setResultCode(Activity.RESULT_OK)
                    pending.setResultData(ackJson)
                    pending.finish()
                }
            }
        }
        fallbackRunnable = Runnable { completeOnce() }
        if (handler == null) {
            completeOnce()
            return
        }
        val fallbackPosted = handler.postDelayed(fallbackRunnable, 350L)
        val posted = handler.post {
            val scheduled = try {
                Choreographer.getInstance().postFrameCallback {
                    Choreographer.getInstance().postFrameCallback { completeOnce() }
                }
                true
            } catch (_: Exception) {
                false
            }
            if (!scheduled) completeOnce()
        }
        if (!posted && !fallbackPosted) {
            completeOnce()
        }
    }

    private fun applyPositiveDelay(intent: Intent) {
        val delaySeconds = ReceiverIntentParser.optInt(intent, "delay", -1)
        if (delaySeconds > 0) FlowDebuggerController.setDelaySeconds(delaySeconds)
    }

    private fun cancelActiveHotReloadJob() {
        val previous = synchronized(hotReloadJobLock) {
            hotReloadGeneration++
            activeHotReloadJob.also { activeHotReloadJob = null }
        }
        previous?.cancel()
    }

    private fun loadManifestFromIntent(
        rawJson: String,
        isDebuggable: Boolean,
        isSharedDefaultFile: Boolean = false
    ): Boolean = HotReloadCoordinator.loadValidatedManifest(rawJson, isDebuggable, isSharedDefaultFile)

    private fun isInlineManifestWithinLimit(raw: String): Boolean {
        if (raw.length > MAX_HOT_RELOAD_BYTES) return false
        return raw.encodeToByteArray().size <= MAX_HOT_RELOAD_BYTES
    }

    private fun applyInlineManifestIfPresent(intent: Intent, isDebuggable: Boolean): Boolean {
        val raw = ReceiverIntentParser.optString(intent, "manifest")
            ?: ReceiverIntentParser.optString(intent, "json")
            ?: return true
        if (raw.isBlank()) return true
        if (!isInlineManifestWithinLimit(raw)) {
            ReceiverIntentParser.reportSanitizedError("Inline manifest exceeds maximum allowed size")
            return false
        }
        cancelActiveHotReloadJob()
        synchronized(hotReloadCommitLock) {
            if (loadManifestFromIntent(raw, isDebuggable)) {
                FlowDebuggerController.recordInlineHotReload()
            }
        }
        return true
    }

    private fun launchTrackedHotReloadJob(
        dispatcher: CoroutineDispatcher,
        pending: PendingResult?,
        block: suspend CoroutineScope.(currentJob: Job?, jobGeneration: Long) -> Unit
    ) {
        val pendingFinished = AtomicBoolean(false)
        fun finishPendingOnce() {
            if (pending != null && pendingFinished.compareAndSet(false, true)) {
                ReceiverIntentParser.optExtraOrDefault(Unit) { pending.finish() }
            }
        }
        fun clearIfCurrent(job: Job) = synchronized(hotReloadJobLock) {
            if (activeHotReloadJob === job) activeHotReloadJob = null
        }

        val previousJob: Job?
        val newJob: Job
        synchronized(hotReloadJobLock) {
            previousJob = activeHotReloadJob
            val jobGeneration = ++hotReloadGeneration
            newJob = CoroutineScope(hotReloadSupervisor + dispatcher).launch(start = CoroutineStart.LAZY) {
                val currentJob = coroutineContext[Job]
                try {
                    block(currentJob, jobGeneration)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Best effort
                }
            }
            activeHotReloadJob = newJob
        }
        previousJob?.cancel()
        newJob.invokeOnCompletion {
            finishPendingOnce()
            clearIfCurrent(newJob)
        }
        if (!newJob.start()) {
            finishPendingOnce()
            clearIfCurrent(newJob)
        }
    }

    private fun isCurrentHotReloadJob(currentJob: Job?, jobGeneration: Long): Boolean = synchronized(hotReloadJobLock) {
        activeHotReloadJob === currentJob && hotReloadGeneration == jobGeneration
    }

    private fun handleHotReload(context: Context, intent: Intent, isDebuggable: Boolean) {
        val inlineRaw = ReceiverIntentParser.optString(intent, "manifest")
            ?: ReceiverIntentParser.optString(intent, "json")
        if (!inlineRaw.isNullOrBlank()) {
            if (!isInlineManifestWithinLimit(inlineRaw)) {
                ReceiverIntentParser.reportSanitizedError("Inline manifest exceeds maximum allowed size")
                return
            }
            val pending = ReceiverIntentParser.optExtraOrDefault(null) { goAsync() }
            launchTrackedHotReloadJob(mainDispatcher, pending) { currentJob, jobGeneration ->
                FlowDebuggerController.mutex.withLock {
                    coroutineContext.ensureActive()
                    synchronized(hotReloadCommitLock) {
                        coroutineContext.ensureActive()
                        if (isCurrentHotReloadJob(currentJob, jobGeneration) &&
                            loadManifestFromIntent(inlineRaw, isDebuggable)
                        ) {
                            FlowDebuggerController.recordInlineHotReload()
                        }
                    }
                }
            }
            return
        }
        val explicitFile = ReceiverIntentParser.optString(intent, "file")
        val pkgName = ReceiverIntentParser.optExtraOrDefault(null) { context.packageName }
        val pending = ReceiverIntentParser.optExtraOrDefault(null) { goAsync() }
        launchTrackedHotReloadJob(ioDispatcher, pending) { currentJob, jobGeneration ->
            withTimeout(HOT_RELOAD_TIMEOUT_MS) {
                val file = HotReloadCoordinator.resolveCandidateFile(
                    allowedDirectory = allowedHotReloadDirectory,
                    explicitFile = explicitFile,
                    pkgName = pkgName,
                    defaultHotReloadPath = defaultHotReloadPath
                ) ?: return@withTimeout
                val isSharedDefaultFile = HotReloadCoordinator.isSharedDefaultFile(file, defaultHotReloadPath)
                val (modified, content) = file.lastModified() to file.readText()
                withContext(mainDispatcher) {
                    FlowDebuggerController.mutex.withLock {
                        coroutineContext.ensureActive()
                        synchronized(hotReloadCommitLock) {
                            coroutineContext.ensureActive()
                            if (isCurrentHotReloadJob(currentJob, jobGeneration) &&
                                loadManifestFromIntent(content, isDebuggable, isSharedDefaultFile)
                            ) {
                                FlowDebuggerController.recordHotReloadFile(file.path, modified)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleCompositeAction(intent: Intent, isDebuggable: Boolean) {
        if (!applyInlineManifestIfPresent(intent, isDebuggable)) return
        val action = (ReceiverIntentParser.optString(intent, "action") ?: "toggle").trim().lowercase()
        if (!applyCompositePresetIfRequested(intent, action)) return
        applyCompositeOverlayExtras(intent)
        applyPositiveDelay(intent)
        dispatchCompositeSubAction(intent, action)
    }

    private fun applyCompositePresetIfRequested(intent: Intent, action: String): Boolean {
        val presetId = ReceiverIntentParser.optString(intent, "preset")?.takeIf { it.isNotBlank() } ?: return true
        val preset = FlowDebuggerController.allPresets.value.firstOrNull { it.id.equals(presetId, ignoreCase = true) }
        if (preset == null) {
            ReceiverIntentParser.reportSanitizedError("Preset '${presetId.take(64)}' not found")
            return false
        }
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = action != "play")
        return true
    }

    private fun applyCompositeOverlayExtras(intent: Intent) {
        val resolvedMinTarget = ReceiverIntentParser.resolveMinTouchTargetOrNull(intent)
        if (resolvedMinTarget != null) {
            FlowDebuggerController.setMinTouchTargetDp(resolvedMinTarget)
        }
        if (ReceiverIntentParser.hasExtraKey(intent, "touch_bounds")) {
            FlowDebuggerController.setTouchTargetOverlayEnabled(
                ReceiverIntentParser.optBooleanOrNull(intent, "touch_bounds") ?: false,
                resolvedMinTarget
            )
        }
        if (ReceiverIntentParser.hasExtraKey(intent, "layout_bounds")) {
            FlowDebuggerController.setLayoutBoundsEnabled(
                ReceiverIntentParser.optBooleanOrNull(intent, "layout_bounds") ?: false
            )
        }
    }

    private fun dispatchCompositeSubAction(intent: Intent, action: String) {
        when (action) {
            "state_toggle", "state-toggle", "scenario" -> handleStateMutation(intent)
            "dispatch_step" -> handleDispatchStep(intent)
            "clear_toggles", "reset_toggles" -> FlowDebuggerController.clearScenarioState()
            else -> {
                if (ReceiverIntentParser.hasAnyStateMutationExtra(intent) && !handleStateMutation(intent)) return
                compositeSubActionCommands[action]?.execute(intent)
            }
        }
    }

    private fun handleStateMutation(intent: Intent): Boolean {
        val builder = ReceiverIntentParser.parseStateMutation(intent) ?: return false
        if (!builder.hasMutation) {
            ReceiverIntentParser.reportSanitizedError("No valid scenario or state toggles provided")
            return false
        }
        FlowDebuggerController.updateScenarioState(builder.scenarioId, builder.toggles, builder.extras, builder.resetExisting)
        return true
    }

    private fun handleDispatchStep(intent: Intent) {
        val step = ReceiverIntentParser.parseDispatchStep(intent) ?: return
        FlowDebuggerController.dispatchStep(step)
    }

    internal fun resolveMinTouchTargetOrNull(intent: Intent): Int? =
        ReceiverIntentParser.resolveMinTouchTargetOrNull(intent)
}
