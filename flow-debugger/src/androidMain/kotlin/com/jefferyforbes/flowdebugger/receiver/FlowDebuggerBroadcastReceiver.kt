package com.jefferyforbes.flowdebugger.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Looper
import android.os.Process
import android.util.Log
import com.jefferyforbes.flowdebugger.FlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.model.StepType
import java.io.File
import java.security.MessageDigest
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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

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
        fun execute()
    }

    companion object {
        private const val ACTION_PREFIX = "com.jefferyforbes.flowdebugger."
        private const val DEFAULT_ALLOWED_TMP_DIR = "/data/local/tmp"
        private const val MAX_TOGGLE_ENTRIES = 64
        private const val MAX_VALUE_LENGTH = 256
        private const val MAX_COLLECTION_PAYLOAD_LEN = 16_384
        internal const val MAX_HOT_RELOAD_BYTES = 1_048_576L
        private const val HOT_RELOAD_TIMEOUT_MS = 8_000L
        private val KEY_REGEX = Regex("^[a-zA-Z0-9_.-]{1,64}$")
        private val SCENARIO_REGEX = Regex("^[a-zA-Z0-9_.:/-]{1,128}$")
        private val CONTROL_CHAR_REGEX = Regex("[\\r\\n\\u0000-\\u001F\\u007F]")
        private val STATE_MUTATION_INTENT_KEYS = listOf(
            "scenario", "scenario_id", "state_toggles", "toggles",
            "toggle_key", "state_key", "state_extras", "extras",
            "clear_toggles", "reset_existing", "reset"
        )
        private val lenientJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        internal val SUPPORTED_ACTIONS: List<String> = listOf(
            "TOGGLE", "PLAY", "PAUSE", "STOP", "TOGGLE_TOUCH_BOUNDS", "TOUCH_BOUNDS_ON", "TOUCH_BOUNDS_OFF",
            "TOGGLE_LAYOUT_BOUNDS", "LAYOUT_BOUNDS_ON", "LAYOUT_BOUNDS_OFF", "STEP_NEXT", "STEP_PREV",
            "SET_DELAY", "AUDIT_LAYOUT", "HOT_RELOAD", "STATUS", "ACTION", "STATE_TOGGLE",
            "SCENARIO", "DISPATCH_STEP", "CLEAR_TOGGLES"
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
            "TOUCH_BOUNDS_ON" to ReceiverCommand { FlowDebuggerController.setTouchTargetOverlayEnabled(true) },
            "TOUCH_BOUNDS_OFF" to ReceiverCommand { FlowDebuggerController.setTouchTargetOverlayEnabled(false) },
            "TOGGLE_LAYOUT_BOUNDS" to ReceiverCommand { FlowDebuggerController.toggleLayoutBounds() },
            "LAYOUT_BOUNDS_ON" to ReceiverCommand { FlowDebuggerController.setLayoutBoundsEnabled(true) },
            "LAYOUT_BOUNDS_OFF" to ReceiverCommand { FlowDebuggerController.setLayoutBoundsEnabled(false) },
            "STEP_NEXT" to ReceiverCommand { FlowDebuggerController.stepNext() },
            "STEP_PREV" to ReceiverCommand { FlowDebuggerController.stepPrevious() },
            "AUDIT_LAYOUT" to ReceiverCommand { FlowDebuggerController.auditLayout() }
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
            "touch_bounds_on" to ReceiverCommand { FlowDebuggerController.setTouchTargetOverlayEnabled(true) },
            "touch_bounds_off" to ReceiverCommand { FlowDebuggerController.setTouchTargetOverlayEnabled(false) },
            "toggle_touch_bounds" to ReceiverCommand { FlowDebuggerController.toggleTouchTargetOverlay() },
            "layout_bounds_on" to ReceiverCommand { FlowDebuggerController.setLayoutBoundsEnabled(true) },
            "layout_bounds_off" to ReceiverCommand { FlowDebuggerController.setLayoutBoundsEnabled(false) },
            "toggle_layout_bounds" to ReceiverCommand { FlowDebuggerController.toggleLayoutBounds() },
            "audit_layout" to ReceiverCommand { FlowDebuggerController.auditLayout() }
        )

        private fun defaultMainDispatcher(): CoroutineDispatcher {
            return try {
                if (Looper.getMainLooper() != null) {
                    Dispatchers.Main.immediate
                } else {
                    Dispatchers.Unconfined
                }
            } catch (_: Throwable) {
                Dispatchers.Unconfined
            }
        }

        internal fun isPathWithinAllowedDirectory(
            candidateFile: File,
            allowedDirectory: File = File(DEFAULT_ALLOWED_TMP_DIR)
        ): Boolean {
            return try {
                val canonicalCandidate = candidateFile.canonicalFile
                val canonicalBase = allowedDirectory.canonicalFile
                val basePrefix = "${canonicalBase.path}${File.separator}"
                canonicalCandidate.parentFile == canonicalBase ||
                    canonicalCandidate.path.startsWith(basePrefix)
            } catch (_: Exception) {
                false
            }
        }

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
            val isKeepScreenOn: Boolean = false,
            val activeScenario: String? = null,
            val activeStateToggles: Map<String, Boolean> = emptyMap(),
            val activeStateExtras: Map<String, String> = emptyMap(),
            val minTouchTargetDp: Int = 48
        )

        internal fun buildStatusJson(): String {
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
                minTouchTargetDp = FlowDebuggerController.minTouchTargetDp.value
            )
            return statusJsonEncoder.encodeToString(StatusPayload.serializer(), payload)
        }

        private val hotReloadJobLock = Any()
        private val hotReloadCommitLock = Any()

        @Volatile
        private var hotReloadGeneration: Long = 0L

        @Volatile
        private var hotReloadSupervisor: CompletableJob = SupervisorJob()

        @Volatile
        internal var activeHotReloadJob: Job? = null
            private set

        @Volatile
        internal var allowedHotReloadDirectory: File = File(DEFAULT_ALLOWED_TMP_DIR)

        @Volatile
        internal var sdkIntOverride: Int? = null

        @Volatile
        internal var sentFromUidProvider: ((BroadcastReceiver) -> Int)? = null

        @Volatile
        internal var myUidProvider: () -> Int = { Process.myUid() }

        @Volatile
        internal var defaultHotReloadPath: String = FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH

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
            allowedHotReloadDirectory = File(DEFAULT_ALLOWED_TMP_DIR)
            sdkIntOverride = null
            sentFromUidProvider = null
            myUidProvider = { Process.myUid() }
            defaultHotReloadPath = FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH
            return previousJob to previousSupervisor
        }

        internal fun resetForTesting() {
            val (previousJob, previousSupervisor) = resetStateForTesting()
            previousJob?.cancel()
            previousSupervisor.cancel()
        }
    }

    private class StateMutationBuilder(
        var scenarioId: String? = null,
        val toggles: MutableMap<String, Boolean> = LinkedHashMap(),
        val extras: MutableMap<String, String> = LinkedHashMap(),
        var resetExisting: Boolean = false,
        var hasMutation: Boolean = false
    )

    private class CollectionSpec<V>(
        val keys: List<String>,
        val label: String,
        val dest: MutableMap<String, V>,
        val fromJson: (String, JsonElement) -> V?,
        val fromCsv: (String, String) -> V?
    )

    private fun trimSpaces(value: String): String = value.trim(' ')

    private fun <T> optExtraOrDefault(default: T, read: () -> T): T = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        default
    }

    private fun Intent.optString(name: String): String? = optExtraOrDefault(null) { getStringExtra(name) }
    private fun Intent.optInt(name: String, default: Int = -1): Int = optExtraOrDefault(default) { getIntExtra(name, default) }
    private fun Intent.optHasExtra(name: String): Boolean = optExtraOrDefault(false) { hasExtra(name) }
    private fun Intent.hasExtraKey(name: String): Boolean = optString(name) != null || optHasExtra(name)

    private fun Intent.optBooleanOrNull(name: String): Boolean? {
        optString(name)?.let { return parseStrictBoolean(it) }
        if (!optHasExtra(name)) return null
        val f = optExtraOrDefault<Boolean?>(null) { getBooleanExtra(name, false) }
        val t = optExtraOrDefault<Boolean?>(null) { getBooleanExtra(name, true) }
        return when {
            f != null && t != null -> if (f == t) f else when (optInt(name, Int.MIN_VALUE)) { 1 -> true; 0 -> false; else -> null }
            else -> f ?: t
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val rawAction = intent?.action ?: return
        if (!rawAction.startsWith(ACTION_PREFIX) || !FlowDebugger.isInitialized) return
        val isDebuggable = resolveIsDebuggable(context) ?: return
        if (!isAllowedToProcess(intent, isDebuggable)) return

        val command = rawAction.removePrefix(ACTION_PREFIX)
        when (command) {
            "SET_DELAY" -> applyPositiveDelay(intent)
            "STATUS" -> logStatusJson()
            "HOT_RELOAD" -> handleHotReload(context, intent, isDebuggable)
            "ACTION" -> handleCompositeAction(intent, isDebuggable)
            "AUDIT_LAYOUT" -> resolveMinTouchTargetOrNull(intent)
                ?.let { FlowDebuggerController.auditLayout(it) }
                ?: simpleActionCommands.getValue("AUDIT_LAYOUT").execute()
            "TOUCH_BOUNDS_ON" -> resolveMinTouchTargetOrNull(intent)
                ?.let { FlowDebuggerController.setTouchTargetOverlayEnabled(true, it) }
                ?: simpleActionCommands.getValue("TOUCH_BOUNDS_ON").execute()
            "STATE_TOGGLE", "SCENARIO" -> handleStateMutation(intent)
            "DISPATCH_STEP" -> handleDispatchStep(intent)
            "CLEAR_TOGGLES" -> FlowDebuggerController.clearScenarioState()
            else -> simpleActionCommands[command]?.execute()
        }
    }

    private fun resolveIsDebuggable(context: Context): Boolean? {
        val appInfo = context.applicationInfo ?: return null
        return (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private fun isAllowedToProcess(intent: Intent, isDebuggable: Boolean): Boolean {
        if (!isDebuggable && !FlowDebugger.isEnabledInRelease) return false

        val effectiveSdk = sdkIntOverride ?: Build.VERSION.SDK_INT
        if (effectiveSdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val senderUid = optExtraOrDefault(-1) { sentFromUidProvider?.invoke(this) ?: sentFromUid }
            val myUid = optExtraOrDefault(-1) { myUidProvider() }
            if (senderUid < 0) return false
            if (!isDebuggable && !FlowDebugger.allowExternalBroadcastsInRelease) {
                if (senderUid != myUid) return false
            } else if (senderUid != myUid && senderUid != Process.SHELL_UID && senderUid != Process.ROOT_UID) {
                return false
            }
        }

        val expectedToken = FlowDebugger.broadcastAuthToken
        if (expectedToken != null) {
            if (expectedToken.isBlank()) return false
            val actualToken = intent.optString("auth_token") ?: return false
            if (!MessageDigest.isEqual(
                    expectedToken.toByteArray(Charsets.UTF_8),
                    actualToken.toByteArray(Charsets.UTF_8)
                )
            ) {
                return false
            }
        }
        return true
    }

    private fun applyPositiveDelay(intent: Intent) {
        val delaySec = intent.optInt("delay", -1)
        if (delaySec > 0) {
            FlowDebuggerController.setDelaySeconds(delaySec)
        }
    }

    private fun logStatusJson() {
        val statusJson = buildStatusJson()
        try {
            Log.i("FLOW_DEBUGGER_STATUS", statusJson)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            println(statusJson)
        }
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
    ): Boolean {
        return if (!isDebuggable || isSharedDefaultFile) {
            FlowDebuggerController.loadExternalManifestJson(rawJson, requireExplicitAppId = true)
        } else {
            FlowDebuggerController.loadManifestJson(rawJson, validateAppId = true)
        }
    }

    private fun applyInlineManifestIfPresent(intent: Intent, isDebuggable: Boolean) {
        val raw = intent.optString("manifest") ?: intent.optString("json") ?: return
        if (raw.isBlank()) return
        synchronized(hotReloadCommitLock) {
            cancelActiveHotReloadJob()
            if (loadManifestFromIntent(raw, isDebuggable)) {
                FlowDebuggerController.recordInlineHotReload()
            }
        }
    }

    private fun launchTrackedHotReloadJob(
        dispatcher: CoroutineDispatcher,
        pending: PendingResult?,
        block: suspend CoroutineScope.(currentJob: Job?, jobGeneration: Long) -> Unit
    ) {
        val pendingFinished = AtomicBoolean(false)
        fun finishPendingOnce() {
            if (pending != null && pendingFinished.compareAndSet(false, true)) optExtraOrDefault(Unit) { pending.finish() }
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
        val inlineRaw = intent.optString("manifest") ?: intent.optString("json")
        if (!inlineRaw.isNullOrBlank()) {
            val pending = optExtraOrDefault(null) { goAsync() }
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
        val explicitFile = intent.optString("file")
        val pkgName = optExtraOrDefault(null) { context.packageName }
        val pending = optExtraOrDefault(null) { goAsync() }
        launchTrackedHotReloadJob(ioDispatcher, pending) { currentJob, jobGeneration ->
            withTimeout(HOT_RELOAD_TIMEOUT_MS) {
                val pkgFile = pkgName?.takeIf { it.isNotBlank() }?.let { File(allowedHotReloadDirectory, "flows_$it.json") }
                val rawPath = explicitFile ?: pkgFile?.takeIf { it.exists() && it.isFile }?.path
                    ?: defaultHotReloadPath
                val file = File(rawPath).canonicalFile
                if (isPathWithinAllowedDirectory(file, allowedHotReloadDirectory) &&
                    file.exists() && file.isFile &&
                    file.length() <= MAX_HOT_RELOAD_BYTES
                ) {
                    val defaultCanonical = File(defaultHotReloadPath).canonicalFile
                    val sharedDefaultCanonical = File(FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH).canonicalFile
                    val isSharedDefaultFile = file == defaultCanonical || file == sharedDefaultCanonical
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
    }

    private fun handleCompositeAction(intent: Intent, isDebuggable: Boolean) {
        applyInlineManifestIfPresent(intent, isDebuggable)
        val action = (intent.optString("action") ?: "toggle").trim().lowercase()
        val presetId = intent.optString("preset")
        if (!presetId.isNullOrBlank()) {
            val preset = FlowDebuggerController.allPresets.value.firstOrNull { it.id.equals(presetId, ignoreCase = true) }
                ?: return Unit.also { reportSanitizedError("Preset '${presetId.take(64)}' not found") }
            FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = action != "play")
        }
        val resolvedMinTarget = resolveMinTouchTargetOrNull(intent)
        if (resolvedMinTarget != null) {
            FlowDebuggerController.setMinTouchTargetDp(resolvedMinTarget)
        }
        if (intent.optHasExtra("touch_bounds")) {
            FlowDebuggerController.setTouchTargetOverlayEnabled(
                intent.optBooleanOrNull("touch_bounds") ?: false,
                resolvedMinTarget
            )
        }
        if (intent.optHasExtra("layout_bounds")) {
            FlowDebuggerController.setLayoutBoundsEnabled(intent.optBooleanOrNull("layout_bounds") ?: false)
        }
        applyPositiveDelay(intent)
        when (action) {
            "audit_layout" -> resolvedMinTarget
                ?.let { FlowDebuggerController.auditLayout(it) }
                ?: compositeSubActionCommands.getValue("audit_layout").execute()
            "touch_bounds_on" -> resolvedMinTarget
                ?.let { FlowDebuggerController.setTouchTargetOverlayEnabled(true, it) }
                ?: compositeSubActionCommands.getValue("touch_bounds_on").execute()
            "state_toggle", "state-toggle", "scenario" -> handleStateMutation(intent)
            "dispatch_step" -> handleDispatchStep(intent)
            "clear_toggles", "reset_toggles" -> FlowDebuggerController.clearScenarioState()
            else -> {
                if (hasAnyStateMutationExtra(intent) && !handleStateMutation(intent)) return
                compositeSubActionCommands[action]?.execute()
            }
        }
    }

    private fun hasAnyStateMutationExtra(intent: Intent): Boolean {
        for (key in STATE_MUTATION_INTENT_KEYS) {
            if (intent.hasExtraKey(key)) return true
        }
        return false
    }

    private fun handleStateMutation(intent: Intent): Boolean {
        val builder = parseStateMutation(intent) ?: return false
        if (!builder.hasMutation) { reportSanitizedError("No valid scenario or state toggles provided"); return false }
        FlowDebuggerController.updateScenarioState(builder.scenarioId, builder.toggles, builder.extras, builder.resetExisting)
        return true
    }

    private fun parseStateMutation(intent: Intent): StateMutationBuilder? {
        val b = StateMutationBuilder()
        if (!parseResetFlags(intent, b) || !parseScenarioExtras(intent, b) || !parseSingleToggleExtras(intent, b)) return null
        val toggleSpec = CollectionSpec(
            listOf("state_toggles", "toggles"), "state_toggles", b.toggles,
            { k, el -> extractJsonBoolean(el) ?: run { reportSanitizedError("Invalid boolean value for toggle '${k.take(64)}'"); null } },
            { k, v -> parseStrictBoolean(v) ?: run { reportSanitizedError("Invalid boolean value for toggle '${k.take(64)}'"); null } }
        )
        val extraSpec = CollectionSpec(
            listOf("state_extras", "extras"), "state_extras", b.extras,
            ::extractValidatedJsonString,
            { k, v -> if (v.isEmpty() || !isValidExtraValue(v)) { reportSanitizedError("Invalid extra '${k.take(64)}'"); null } else v }
        )
        if (!parseCollectionExtra(intent, b, toggleSpec) || !parseCollectionExtra(intent, b, extraSpec)) return null
        if (!validateStateMaps(b.toggles, b.extras, b.resetExisting)) return null
        return b
    }

    private fun Intent.withCheckedStringExtra(key: String, block: (String) -> Boolean): Boolean {
        if (!hasExtraKey(key)) return true
        val raw = optString(key) ?: run { reportSanitizedError("Invalid '$key' extra"); return false }
        if (CONTROL_CHAR_REGEX.containsMatchIn(raw)) { reportSanitizedError("Invalid control characters in '$key'"); return false }
        return block(raw)
    }

    private fun parseResetFlags(intent: Intent, builder: StateMutationBuilder): Boolean {
        for (flag in listOf("clear_toggles", "reset_existing", "reset")) {
            if (!intent.hasExtraKey(flag)) continue
            intent.optString(flag)?.let {
                if (CONTROL_CHAR_REGEX.containsMatchIn(it)) { reportSanitizedError("Invalid control characters in '$flag'"); return false }
            }
            val v = intent.optBooleanOrNull(flag) ?: run { reportSanitizedError("Invalid boolean for '$flag'"); return false }
            if (v) { builder.resetExisting = true; builder.hasMutation = true }
        }
        return true
    }

    private fun parseScenarioExtras(intent: Intent, builder: StateMutationBuilder): Boolean {
        if (!intent.withCheckedStringExtra("scenario_id") { raw ->
                builder.scenarioId = validateScenarioId(raw, "scenario_id") ?: return@withCheckedStringExtra false
                builder.hasMutation = true
                true
            }
        ) return false
        return intent.withCheckedStringExtra("scenario") { raw ->
            val eq = raw.indexOf('=')
            if (eq >= 0) {
                applyKeyValueToBuilder(trimSpaces(raw.substring(0, eq)), trimSpaces(raw.substring(eq + 1)), builder)
            } else {
                val id = validateScenarioId(raw, "scenario") ?: return@withCheckedStringExtra false
                if (builder.scenarioId == null) builder.scenarioId = id
                builder.hasMutation = true
                true
            }
        }
    }

    private fun applyKeyValueToBuilder(key: String, value: String, builder: StateMutationBuilder): Boolean {
        if (!isValidKey(key)) { reportSanitizedError("Invalid toggle key '${key.take(64)}'"); return false }
        if (value.isEmpty() || value.length > MAX_VALUE_LENGTH) { reportSanitizedError("Invalid value length for '${key.take(64)}'"); return false }
        val boolVal = parseStrictBoolean(value)
        if (boolVal != null) builder.toggles[key] = boolVal else builder.extras[key] = value
        builder.hasMutation = true
        return true
    }

    private fun parseSingleToggleExtras(intent: Intent, builder: StateMutationBuilder): Boolean {
        val toggleKey = intent.optString("toggle_key")
        val rawKey = toggleKey ?: intent.optString("state_key")
        if (rawKey == null && !intent.optHasExtra("toggle_key") && !intent.optHasExtra("state_key")) return true
        val key = rawKey?.let(::trimSpaces)?.takeIf(::isValidKey)
            ?: run { reportSanitizedError("Invalid toggle key '${rawKey.orEmpty().take(64)}'"); return false }
        val strictKey = listOf("toggle_value", "enabled").firstOrNull { intent.hasExtraKey(it) }
        if (strictKey != null) {
            intent.optString(strictKey)?.let {
                if (CONTROL_CHAR_REGEX.containsMatchIn(it)) { reportSanitizedError("Invalid control characters in '$strictKey'"); return false }
            }
            builder.toggles[key] = intent.optBooleanOrNull(strictKey)
                ?: run { reportSanitizedError("Invalid boolean for '$strictKey'"); return false }
            builder.hasMutation = true
            return true
        }
        val flexKey = listOf("state_value", "value").firstOrNull { intent.hasExtraKey(it) }
            ?: run { reportSanitizedError("Missing value for toggle key '${key.take(64)}'"); return false }
        val rawFlex = intent.optString(flexKey)
        if (rawFlex != null && CONTROL_CHAR_REGEX.containsMatchIn(rawFlex)) {
            reportSanitizedError("Invalid control characters in '$flexKey'"); return false
        }
        intent.optBooleanOrNull(flexKey)?.let {
            builder.toggles[key] = it; builder.hasMutation = true; return true
        }
        if (toggleKey == null && rawFlex != null) {
            val v = trimSpaces(rawFlex)
            if (v.isEmpty() || v.length > MAX_VALUE_LENGTH) { reportSanitizedError("Invalid value length for '${key.take(64)}'"); return false }
            builder.extras[key] = v; builder.hasMutation = true; return true
        }
        reportSanitizedError("Invalid boolean for '$flexKey'"); return false
    }

    private fun <V> parseCollectionExtra(intent: Intent, builder: StateMutationBuilder, spec: CollectionSpec<V>): Boolean {
        val key = spec.keys.firstOrNull { intent.hasExtraKey(it) } ?: return true
        return intent.withCheckedStringExtra(key) { raw ->
            if (raw.isBlank() || raw.length > MAX_COLLECTION_PAYLOAD_LEN) {
                reportSanitizedError("Invalid '${spec.label}' payload")
                return@withCheckedStringExtra false
            }
            val parsed = if (raw.trimStart().startsWith("{")) {
                val root = parseJsonObjectRoot(raw, spec.label) ?: return@withCheckedStringExtra false
                collectValidatedMap(root.entries.map { it.key to it.value }, spec.fromJson)
            } else {
                collectValidatedMap(parseCsvPairs(raw, spec.label) ?: return@withCheckedStringExtra false, spec.fromCsv)
            } ?: return@withCheckedStringExtra false
            if (parsed.isNotEmpty()) { spec.dest.putAll(parsed); builder.hasMutation = true }
            true
        }
    }

    private fun <T, V> collectValidatedMap(
        entries: List<Pair<String, T>>,
        transform: (String, T) -> V?
    ): Map<String, V>? {
        val out = LinkedHashMap<String, V>(entries.size)
        for ((k, rawVal) in entries) {
            if (!isValidKey(k)) { reportSanitizedError("Invalid key '${k.take(64)}'"); return null }
            out[k] = transform(k, rawVal) ?: return null
        }
        return out
    }

    private fun <T> parseJsonSafe(errorMessage: String, parse: () -> T): T? = try {
        parse()
    } catch (_: SerializationException) {
        reportSanitizedError(errorMessage); null
    } catch (_: IllegalArgumentException) {
        reportSanitizedError(errorMessage); null
    }

    private fun parseJsonObjectRoot(raw: String, fieldName: String): JsonObject? {
        val root = parseJsonSafe("Malformed JSON in '$fieldName'") { lenientJson.parseToJsonElement(raw) } ?: return null
        if (root !is JsonObject) { reportSanitizedError("'$fieldName' must be a JSON object"); return null }
        if (root.size > MAX_TOGGLE_ENTRIES) { reportSanitizedError("'$fieldName' exceeds $MAX_TOGGLE_ENTRIES entries"); return null }
        return root
    }

    private fun parseCsvPairs(raw: String, fieldName: String): List<Pair<String, String>>? {
        if (CONTROL_CHAR_REGEX.containsMatchIn(raw) || raw.isBlank()) {
            reportSanitizedError("Empty or invalid '$fieldName' payload"); return null
        }
        val pairs = ArrayList<Pair<String, String>>()
        var start = 0
        while (start <= raw.length) {
            val comma = raw.indexOf(',', start).let { if (it < 0) raw.length else it }
            if (pairs.size >= MAX_TOGGLE_ENTRIES) { reportSanitizedError("'$fieldName' exceeds $MAX_TOGGLE_ENTRIES entries"); return null }
            val entry = trimSpaces(raw.substring(start, comma))
            val eq = entry.indexOf('=')
            if (entry.isEmpty() || eq <= 0) { reportSanitizedError("Malformed entry '${entry.take(64)}' in '$fieldName'"); return null }
            pairs.add(trimSpaces(entry.substring(0, eq)) to trimSpaces(entry.substring(eq + 1)))
            start = comma + 1
        }
        return pairs
    }

    private fun extractValidatedJsonString(key: String, elem: JsonElement): String? {
        if (elem !is JsonPrimitive || !elem.isString) {
            reportSanitizedError("Extra '${key.take(64)}' value must be a string"); return null
        }
        return elem.content.takeIf(::isValidExtraValue)
            ?: run { reportSanitizedError("Invalid value for extra '${key.take(64)}'"); null }
    }

    private fun validateStateMaps(toggles: Map<String, Boolean>, extras: Map<String, String>, resetExisting: Boolean): Boolean {
        if (toggles.size > MAX_TOGGLE_ENTRIES || extras.size > MAX_TOGGLE_ENTRIES) {
            reportSanitizedError("State payload exceeds $MAX_TOGGLE_ENTRIES entries"); return false
        }
        toggles.keys.firstOrNull { !isValidKey(it) }?.let {
            reportSanitizedError("Invalid toggle key '${it.take(64)}'"); return false
        }
        extras.entries.firstOrNull { (k, v) -> !isValidKey(k) || !isValidExtraValue(v) }?.let {
            reportSanitizedError("Invalid extra '${it.key.take(64)}'"); return false
        }
        if (!resetExisting) {
            val mergedToggles = (FlowDebuggerController.stateToggles.value + toggles).size
            val mergedExtras = (FlowDebuggerController.stateExtras.value + extras).size
            if (mergedToggles > MAX_TOGGLE_ENTRIES || mergedExtras > MAX_TOGGLE_ENTRIES) {
                reportSanitizedError("Combined state exceeds $MAX_TOGGLE_ENTRIES entries"); return false
            }
        }
        return true
    }

    private fun handleDispatchStep(intent: Intent) {
        val rawStepJson = intent.optString("step")
        val step = (if (rawStepJson != null) parseDispatchStepFromJson(rawStepJson) else parseDispatchStepFromExtras(intent)) ?: return
        if (!validateStepHeader(step) || !validateStateMaps(step.stateToggles, step.extras, resetExisting = false)) return
        FlowDebuggerController.dispatchStep(step)
    }

    private fun parseDispatchStepFromJson(rawStepJson: String): FlowStep? {
        if (rawStepJson.isBlank() || rawStepJson.length > MAX_COLLECTION_PAYLOAD_LEN) {
            reportSanitizedError("Empty or oversized 'step' JSON payload"); return null
        }
        return parseJsonSafe("Malformed 'step' JSON payload") { lenientJson.decodeFromString(FlowStep.serializer(), rawStepJson) }
    }

    private fun parseDispatchStepFromExtras(intent: Intent): FlowStep? {
        val rawType = intent.optString("step_type") ?: intent.optString("type")
            ?: run { reportSanitizedError("Missing 'step_type'"); return null }
        if (CONTROL_CHAR_REGEX.containsMatchIn(rawType)) { reportSanitizedError("Invalid 'step_type'"); return null }
        val stepType = parseStepType(rawType) ?: run { reportSanitizedError("Unknown step_type '${rawType.take(64)}'"); return null }
        val rawTarget = intent.optString("target")
        val rawName = intent.optString("name")
        if (rawTarget != null && CONTROL_CHAR_REGEX.containsMatchIn(rawTarget)) {
            reportSanitizedError("Invalid control characters in 'target'"); return null
        }
        if (rawName != null && CONTROL_CHAR_REGEX.containsMatchIn(rawName)) {
            reportSanitizedError("Invalid control characters in 'name'"); return null
        }
        val stateBuilder = parseStateMutation(intent) ?: return null
        return FlowStep(
            name = rawName?.let(::trimSpaces)?.takeIf { it.isNotEmpty() } ?: "dispatch_step",
            type = stepType,
            target = rawTarget?.let(::trimSpaces) ?: "",
            extras = stateBuilder.extras.toMap(),
            scenarioId = stateBuilder.scenarioId,
            stateToggles = stateBuilder.toggles.toMap()
        )
    }

    private fun validateStepHeader(step: FlowStep): Boolean {
        if (step.name.isBlank() || CONTROL_CHAR_REGEX.containsMatchIn(step.name) || step.name.length > MAX_VALUE_LENGTH) {
            reportSanitizedError("Invalid step name"); return false
        }
        if (CONTROL_CHAR_REGEX.containsMatchIn(step.target) || step.target.length > MAX_VALUE_LENGTH) {
            reportSanitizedError("Invalid step target"); return false
        }
        if (step.type != StepType.BROADCAST && step.target.isBlank()) {
            reportSanitizedError("Target is required for step type '${step.type}'"); return false
        }
        if (step.type == StepType.BROADCAST && step.target.startsWith(ACTION_PREFIX) &&
            step.target != PlatformDispatcher.APPLY_STATE_ACTION
        ) {
            reportSanitizedError("Broadcast target '${step.target.take(64)}' cannot invoke receiver actions"); return false
        }
        if (step.scenarioId?.let(::isValidScenario) == false) {
            reportSanitizedError("Invalid scenario_id in step"); return false
        }
        return true
    }

    private fun validateScenarioId(raw: String, fieldName: String): String? {
        if (CONTROL_CHAR_REGEX.containsMatchIn(raw)) {
            reportSanitizedError("Invalid control characters in '$fieldName'"); return null
        }
        return trimSpaces(raw).takeIf(::isValidScenario)
            ?: run { reportSanitizedError("Invalid '$fieldName' value"); null }
    }

    private fun isValidKey(key: String): Boolean = !CONTROL_CHAR_REGEX.containsMatchIn(key) && KEY_REGEX.matchEntire(key) != null
    private fun isValidScenario(value: String): Boolean = !CONTROL_CHAR_REGEX.containsMatchIn(value) && SCENARIO_REGEX.matchEntire(value) != null
    private fun isValidExtraValue(value: String): Boolean = !CONTROL_CHAR_REGEX.containsMatchIn(value) && value.length <= MAX_VALUE_LENGTH

    private fun extractJsonBoolean(element: JsonElement): Boolean? {
        if (element !is JsonPrimitive) return null
        return if (element.isString) parseStrictBoolean(element.content) else element.booleanOrNull
    }

    private fun parseStrictBoolean(raw: String): Boolean? {
        if (CONTROL_CHAR_REGEX.containsMatchIn(raw)) return null
        return when (trimSpaces(raw).lowercase()) { "true" -> true; "false" -> false; else -> null }
    }

    private fun parseStepType(rawType: String): StepType? = when (trimSpaces(rawType).lowercase()) {
        "activity" -> StepType.ACTIVITY
        "route" -> StepType.ROUTE
        "deeplink", "deep_link", "deep-link" -> StepType.DEEPLINK
        "broadcast", "action", "scenario", "state_toggle", "state-toggle" -> StepType.BROADCAST
        else -> null
    }

    private fun reportSanitizedError(message: String) = FlowDebuggerController.reportError(CONTROL_CHAR_REGEX.replace(message, " "))

    internal fun resolveMinTouchTargetOrNull(intent: Intent): Int? {
        val minTargetExtra = intent.optInt("min_touch_target", -1)
        if (minTargetExtra > 0) return minTargetExtra

        val targetDpExtra = intent.optInt("target_dp", -1)
        if (targetDpExtra > 0) return targetDpExtra

        val platform = (intent.optString("platform") ?: intent.optString("target_platform"))
            ?.trim()
            ?.lowercase()
        return when (platform) {
            "ios" -> 44
            "desktop", "macos", "web" -> 24
            "android" -> 48
            else -> null
        }
    }
}

