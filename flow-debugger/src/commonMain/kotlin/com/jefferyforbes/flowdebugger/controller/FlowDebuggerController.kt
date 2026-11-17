package com.jefferyforbes.flowdebugger.controller

import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowManifest
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.model.StepType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Central state machine and reactive controller for Flow Debugger playback, presets,
 * visual inspection overlays, and layout audit results across platforms.
 */
object FlowDebuggerController {

    internal val mutex = Mutex()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        prettyPrint = true
    }

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        _lastError.value = throwable.message ?: throwable.toString()
    }

    private val supervisorJob = SupervisorJob()
    @Volatile
    private var playbackJob: Job? = null
    @Volatile
    private var playbackGeneration: Long = 0L
    @Volatile
    internal var playbackDispatcherOverride: CoroutineDispatcher? = null
    @Volatile
    private var onStepDispatchedListener: ((FlowStep) -> Unit)? = null
    @Volatile
    private var stepDispatchedOnLoad = false

    private val defaultPreset = FlowDefinition(
        id = "default_empty",
        name = "Quick Start Flow",
        description = "Initial flow definition",
        steps = emptyList()
    )

    private val _isOpen = MutableStateFlow(false)
    val isOpen: StateFlow<Boolean> = _isOpen.asStateFlow()

    private val _isEngaged = MutableStateFlow(false)
    val isEngaged: StateFlow<Boolean> = _isEngaged.asStateFlow()

    private fun updateEngagedState() {
        val engaged = _isOpen.value || _playbackState.value == PlaybackState.PLAYING
        if (_isEngaged.value != engaged) {
            _isEngaged.value = engaged
            PlatformDispatcher.setKeepScreenOn(engaged)
        }
    }

    private val _activePreset = MutableStateFlow(defaultPreset)
    val activePreset: StateFlow<FlowDefinition> = _activePreset.asStateFlow()

    private val _allPresets = MutableStateFlow<List<FlowDefinition>>(listOf(defaultPreset))
    val allPresets: StateFlow<List<FlowDefinition>> = _allPresets.asStateFlow()

    private val _currentStepIndex = MutableStateFlow(0)
    val currentStepIndex: StateFlow<Int> = _currentStepIndex.asStateFlow()

    private val _playbackState = MutableStateFlow(PlaybackState.IDLE)
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private val _delaySeconds = MutableStateFlow(3)
    val delaySeconds: StateFlow<Int> = _delaySeconds.asStateFlow()
    private val _isUserDelayOverride = MutableStateFlow(false)
    val isUserDelayOverride: StateFlow<Boolean> = _isUserDelayOverride.asStateFlow()

    private val _remainingCountdown = MutableStateFlow(0)
    val remainingCountdown: StateFlow<Int> = _remainingCountdown.asStateFlow()

    private val _isTouchTargetOverlayEnabled = MutableStateFlow(false)
    val isTouchTargetOverlayEnabled: StateFlow<Boolean> = _isTouchTargetOverlayEnabled.asStateFlow()

    private val _minTouchTargetDp = MutableStateFlow(48)
    val minTouchTargetDp: StateFlow<Int> = _minTouchTargetDp.asStateFlow()

    private val _isLayoutBoundsEnabled = MutableStateFlow(false)
    val isLayoutBoundsEnabled: StateFlow<Boolean> = _isLayoutBoundsEnabled.asStateFlow()

    private val _activeScreenName = MutableStateFlow("Unknown")
    val activeScreenName: StateFlow<String> = _activeScreenName.asStateFlow()

    private val _lastAuditReport = MutableStateFlow<LayoutAuditReport?>(null)
    val lastAuditReport: StateFlow<LayoutAuditReport?> = _lastAuditReport.asStateFlow()

    private val _dispatchedSteps = MutableSharedFlow<FlowStep>(extraBufferCapacity = 16)
    val dispatchedSteps: SharedFlow<FlowStep> = _dispatchedSteps.asSharedFlow()
    private val _targetAppId = MutableStateFlow<String?>(null)
    val targetAppId: StateFlow<String?> = _targetAppId.asStateFlow()

    private val _activeScenario = MutableStateFlow<String?>(null)
    val activeScenario: StateFlow<String?> = _activeScenario.asStateFlow()

    private val _stateToggles = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val stateToggles: StateFlow<Map<String, Boolean>> = _stateToggles.asStateFlow()

    private val _stateExtras = MutableStateFlow<Map<String, String>>(emptyMap())
    val stateExtras: StateFlow<Map<String, String>> = _stateExtras.asStateFlow()

    fun setTargetAppId(appId: String?) {
        _targetAppId.value = appId
    }

    internal const val DEFAULT_HOT_RELOAD_PATH = "/data/local/tmp/flows.json"

    @Volatile
    internal var lastHotReloadModifiedMs: Long = -1L

    private val lastHotReloadModifiedByPath = MutableStateFlow<Map<String, Long>>(emptyMap())

    @Volatile
    internal var hasExplicitHotReload: Boolean = false

    internal fun recordHotReloadFile(canonicalPath: String, modifiedMs: Long) {
        lastHotReloadModifiedByPath.value = lastHotReloadModifiedByPath.value + (canonicalPath to modifiedMs)
        lastHotReloadModifiedMs = modifiedMs
        hasExplicitHotReload = true
    }

    internal fun recordInlineHotReload() {
        hasExplicitHotReload = true
    }

    internal fun shouldAutoReloadFile(canonicalPath: String, modifiedMs: Long, rejectedModifiedMs: Long): Boolean {
        if (modifiedMs <= 0L || modifiedMs == rejectedModifiedMs) return false
        val previousForPath = lastHotReloadModifiedByPath.value[canonicalPath]
        if (previousForPath != null) {
            return modifiedMs > previousForPath
        }
        if (hasExplicitHotReload) {
            return modifiedMs > lastHotReloadModifiedMs && lastHotReloadModifiedMs > 0L
        }
        return modifiedMs != lastHotReloadModifiedMs
    }

    fun open() {
        _isOpen.value = true
        updateEngagedState()
    }
    fun close() {
        _isOpen.value = false
        updateEngagedState()
    }
    fun toggle() {
        _isOpen.value = !_isOpen.value
        updateEngagedState()
    }

    fun setOnStepDispatchedListener(listener: ((FlowStep) -> Unit)?) {
        onStepDispatchedListener = listener
    }

    fun hasStepDispatchedListener(): Boolean = onStepDispatchedListener != null

    fun setDelaySeconds(seconds: Int) {
        val coerced = seconds.coerceAtLeast(1)
        _delaySeconds.value = coerced
        _isUserDelayOverride.value = true
        if (_playbackState.value == PlaybackState.PLAYING && _remainingCountdown.value > coerced) {
            _remainingCountdown.value = coerced
        }
    }

    fun resetDelayToDefault() {
        _isUserDelayOverride.value = false
        _delaySeconds.value = 3
    }

    fun clearError() {
        _lastError.value = null
    }

    internal fun reportError(message: String) {
        _lastError.value = message
    }

    fun updateActiveScreen(name: String) {
        _activeScreenName.value = name
    }

    internal fun updateLastAuditReport(report: LayoutAuditReport?) {
        _lastAuditReport.value = report
    }

    private fun cancelPlayback(): Long {
        val nextGen = ++playbackGeneration
        playbackJob?.cancel()
        playbackJob = null
        return nextGen
    }

    fun resetForTesting() {
        cancelPlayback()
        playbackDispatcherOverride = null
        onStepDispatchedListener = null
        _isOpen.value = false
        _allPresets.value = listOf(defaultPreset)
        _activePreset.value = defaultPreset
        _currentStepIndex.value = 0
        _playbackState.value = PlaybackState.IDLE
        _isEngaged.value = false
        PlatformDispatcher.setKeepScreenOn(false)
        _isUserDelayOverride.value = false
        _delaySeconds.value = 3
        _remainingCountdown.value = 0
        _isTouchTargetOverlayEnabled.value = false
        _isLayoutBoundsEnabled.value = false
        _minTouchTargetDp.value = 48
        _activeScreenName.value = "Unknown"
        _lastAuditReport.value = null
        _lastError.value = null
        _targetAppId.value = null
        _activeScenario.value = null
        _stateToggles.value = emptyMap()
        _stateExtras.value = emptyMap()
        lastHotReloadModifiedMs = -1L
        lastHotReloadModifiedByPath.value = emptyMap()
        hasExplicitHotReload = false
        stepDispatchedOnLoad = false
    }

    private fun mergeScenarioMetadata(
        scenarioId: String?,
        toggles: Map<String, Boolean>,
        extras: Map<String, String>,
        resetExisting: Boolean = false
    ) {
        val normalizedScenario = scenarioId?.takeIf { it.isNotBlank() }
        if (resetExisting) {
            _activeScenario.value = normalizedScenario
            _stateToggles.value = toggles.toMap()
            _stateExtras.value = extras.toMap()
            return
        }
        if (normalizedScenario != null) {
            _activeScenario.value = normalizedScenario
        }
        if (toggles.isNotEmpty()) {
            _stateToggles.value = _stateToggles.value + toggles
        }
        if (extras.isNotEmpty()) {
            _stateExtras.value = _stateExtras.value + extras
        }
    }

    /**
     * Updates active scenario, boolean toggles, and categorical state extras,
     * then broadcasts the merged state to the host without emitting step-player events.
     */
    fun updateScenarioState(
        scenarioId: String? = null,
        toggles: Map<String, Boolean> = emptyMap(),
        extras: Map<String, String> = emptyMap(),
        resetExisting: Boolean = false
    ) {
        mergeScenarioMetadata(scenarioId, toggles, extras, resetExisting)
        dispatchStateUpdateBroadcast()
    }

    /**
     * Clears active scenario, boolean toggles, and categorical state extras,
     * then broadcasts the cleared state to the host without emitting step-player events.
     */
    fun clearScenarioState() {
        _activeScenario.value = null
        _stateToggles.value = emptyMap()
        _stateExtras.value = emptyMap()
        dispatchStateUpdateBroadcast()
    }

    /**
     * Dispatches an ad-hoc [FlowStep] immediately, synchronizing its scenario/toggle/extra
     * metadata into controller state without altering the preset playback cursor.
     */
    fun dispatchStep(step: FlowStep) {
        mergeScenarioMetadata(step.scenarioId, step.stateToggles, step.extras)
        executeStep(step)
    }

    private fun dispatchStateUpdateBroadcast() {
        try {
            PlatformDispatcher.dispatchStep(
                FlowStep(
                    name = "state_update",
                    type = StepType.BROADCAST,
                    target = "",
                    extras = _stateExtras.value,
                    scenarioId = _activeScenario.value,
                    stateToggles = _stateToggles.value
                )
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            _lastError.value = t.message ?: t.toString()
        }
    }

    fun setMinTouchTargetDp(dp: Int) {
        if (dp > 0) {
            _minTouchTargetDp.value = dp
        }
    }

    fun setTouchTargetOverlayEnabled(enabled: Boolean, minTouchTargetDp: Int? = null) {
        if (minTouchTargetDp != null && minTouchTargetDp > 0) {
            _minTouchTargetDp.value = minTouchTargetDp
        }
        _isTouchTargetOverlayEnabled.value = enabled
    }

    fun toggleTouchTargetOverlay() {
        setTouchTargetOverlayEnabled(!_isTouchTargetOverlayEnabled.value)
    }

    fun setLayoutBoundsEnabled(enabled: Boolean) {
        _isLayoutBoundsEnabled.value = enabled
    }

    fun toggleLayoutBounds() {
        setLayoutBoundsEnabled(!_isLayoutBoundsEnabled.value)
    }

    fun auditLayout(minTouchTargetDp: Int = _minTouchTargetDp.value): String {
        if (minTouchTargetDp > 0) {
            _minTouchTargetDp.value = minTouchTargetDp
        }
        val resultJson = PlatformDispatcher.auditLayout(minTouchTargetDp)
        try {
            val parsed = json.decodeFromString<LayoutAuditReport>(resultJson)
            if (parsed.activityName.isNotBlank()) {
                _lastAuditReport.value = parsed
                return resultJson
            }
        } catch (_: SerializationException) {
            // Check for stubbed or error JSON payload below
        } catch (_: IllegalArgumentException) {
            // Check for stubbed or error JSON payload below
        }
        if (resultJson.contains("\"status\"") && resultJson.contains("\"stubbed\"")) {
            _lastError.value = "Layout auditing is not yet supported on this platform"
        } else if (resultJson.contains("\"error\"")) {
            _lastError.value = resultJson
        }
        return resultJson
    }

    internal fun parseAndValidateManifest(manifestJson: String, validateAppId: Boolean = true): FlowManifest? {
        return try {
            val manifest = json.decodeFromString<FlowManifest>(manifestJson)
            val expected = _targetAppId.value
            if (validateAppId && !expected.isNullOrBlank() && manifest.appId.isNotBlank() && manifest.appId != expected) {
                return null
            }
            if (manifest.flows.isNotEmpty()) manifest else null
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    internal fun applyManifest(manifest: FlowManifest) {
        cancelPlayback()
        _remainingCountdown.value = 0
        stepDispatchedOnLoad = false
        val hasScenarioState = _activeScenario.value != null ||
            _stateToggles.value.isNotEmpty() ||
            _stateExtras.value.isNotEmpty()
        if (hasScenarioState) {
            clearScenarioState()
        }
        _allPresets.value = manifest.flows
        _activePreset.value = if (manifest.flows.isEmpty()) defaultPreset else manifest.flows[0]
        _currentStepIndex.value = 0
        _playbackState.value = PlaybackState.IDLE
        updateEngagedState()
    }

    fun loadManifestJson(manifestJson: String, validateAppId: Boolean = true): Boolean {
        val manifest = parseAndValidateManifest(manifestJson, validateAppId) ?: return false
        applyManifest(manifest)
        return true
    }

    fun loadPreset(preset: FlowDefinition, autoExecuteFirstStep: Boolean = true) {
        cancelPlayback()
        _remainingCountdown.value = 0
        _playbackState.value = PlaybackState.IDLE
        _activePreset.value = preset
        _currentStepIndex.value = 0
        if (autoExecuteFirstStep && preset.steps.isNotEmpty()) {
            stepDispatchedOnLoad = true
            executeStep(preset.steps[0])
        } else {
            stepDispatchedOnLoad = false
        }
        updateEngagedState()
    }

    fun play() {
        val steps = _activePreset.value.steps
        if (steps.isEmpty()) return
        if (_playbackState.value == PlaybackState.PLAYING) return
        val wasIdleOrCompleted = _playbackState.value == PlaybackState.IDLE ||
            _playbackState.value == PlaybackState.COMPLETED
        _playbackState.value = PlaybackState.PLAYING
        updateEngagedState()
        startPlaybackLoop(wasIdleOrCompleted)
    }

    fun pause() {
        cancelPlayback()
        _playbackState.value = PlaybackState.PAUSED
        _remainingCountdown.value = 0
        updateEngagedState()
    }

    fun stop() {
        cancelPlayback()
        _playbackState.value = PlaybackState.IDLE
        _currentStepIndex.value = 0
        _remainingCountdown.value = 0
        stepDispatchedOnLoad = false
        updateEngagedState()
    }

    fun stepNext() {
        val steps = _activePreset.value.steps
        if (steps.isEmpty()) return
        val alreadyDispatchedOnLoad = stepDispatchedOnLoad
        stepDispatchedOnLoad = false
        val wasIdleAtStart = !alreadyDispatchedOnLoad &&
            _playbackState.value == PlaybackState.IDLE &&
            _currentStepIndex.value == 0
        pause()
        if (wasIdleAtStart) {
            executeStep(steps[0])
            return
        }
        val nextIndex = _currentStepIndex.value + 1
        if (nextIndex < steps.size) {
            _currentStepIndex.value = nextIndex
            executeStep(steps[nextIndex])
        } else {
            _playbackState.value = PlaybackState.COMPLETED
            updateEngagedState()
        }
    }

    fun stepPrevious() {
        val steps = _activePreset.value.steps
        if (steps.isEmpty()) return
        val prevIndex = _currentStepIndex.value - 1
        if (prevIndex < 0 && _playbackState.value != PlaybackState.PLAYING) return
        stepDispatchedOnLoad = false
        pause()
        if (prevIndex >= 0) {
            _currentStepIndex.value = prevIndex
            executeStep(steps[prevIndex])
        }
    }

    fun jumpToStep(index: Int) {
        stepDispatchedOnLoad = false
        pause()
        if (index in 0 until _activePreset.value.steps.size) {
            _currentStepIndex.value = index
            executeStep(_activePreset.value.steps[index])
        }
    }

    private fun resolvePlaybackDispatcher(): CoroutineDispatcher {
        return playbackDispatcherOverride ?: runCatching {
            Dispatchers.Main.also { it.isDispatchNeeded(EmptyCoroutineContext) }
        }.getOrElse {
            Dispatchers.Default
        }
    }

    private fun startPlaybackLoop(wasIdleOrCompleted: Boolean) {
        val generation = cancelPlayback()
        if (_activePreset.value.steps.isEmpty()) {
            _playbackState.value = PlaybackState.IDLE
            updateEngagedState()
            return
        }
        val dispatcher = resolvePlaybackDispatcher()
        playbackJob = CoroutineScope(supervisorJob + dispatcher + exceptionHandler).launch {
            val initialSteps = _activePreset.value.steps
            if (initialSteps.isEmpty()) {
                if (isActive && playbackGeneration == generation) {
                    _playbackState.value = PlaybackState.IDLE
                    updateEngagedState()
                }
                return@launch
            }
            prepareInitialPlaybackStep(wasIdleOrCompleted, initialSteps)
            while (
                isActive &&
                playbackGeneration == generation &&
                _currentStepIndex.value < _activePreset.value.steps.size
            ) {
                runStepCountdown()
                if (!isActive || playbackGeneration != generation) return@launch
                if (!advanceOrCompletePlayback()) break
            }
            if (isActive && playbackGeneration == generation && _playbackState.value == PlaybackState.PLAYING) {
                _playbackState.value = PlaybackState.COMPLETED
                updateEngagedState()
            }
        }
    }

    private fun prepareInitialPlaybackStep(wasIdleOrCompleted: Boolean, initialSteps: List<FlowStep>) {
        if (stepDispatchedOnLoad) {
            stepDispatchedOnLoad = false
            return
        }
        if (!wasIdleOrCompleted) return
        if (_currentStepIndex.value >= initialSteps.size - 1) {
            _currentStepIndex.value = 0
        }
        initialSteps.getOrNull(_currentStepIndex.value)?.let { executeStep(it) }
    }

    private suspend fun runStepCountdown() {
        var elapsedSeconds = 0
        while (elapsedSeconds < resolveCurrentStepInterval()) {
            val remaining = (resolveCurrentStepInterval() - elapsedSeconds).coerceAtLeast(1)
            _remainingCountdown.value = remaining
            delay(1000L)
            elapsedSeconds++
        }
        _remainingCountdown.value = 0
    }

    private fun advanceOrCompletePlayback(): Boolean {
        val steps = _activePreset.value.steps
        val nextIndex = _currentStepIndex.value + 1
        return if (nextIndex < steps.size) {
            _currentStepIndex.value = nextIndex
            executeStep(steps[nextIndex])
            true
        } else {
            _playbackState.value = PlaybackState.COMPLETED
            updateEngagedState()
            false
        }
    }

    private fun resolveCurrentStepInterval(): Int {
        val stepInterval = _activePreset.value.steps.getOrNull(_currentStepIndex.value)?.delaySec
        val totalSeconds = if (_isUserDelayOverride.value) {
            _delaySeconds.value
        } else {
            stepInterval ?: _delaySeconds.value
        }
        return totalSeconds.coerceAtLeast(1)
    }

    private fun executeStep(step: FlowStep) {
        try {
            if (step.target.isNotBlank()) {
                when (step.type) {
                    StepType.ACTIVITY -> {
                        _activeScreenName.value = step.target.substringAfterLast('.')
                    }
                    StepType.ROUTE -> {
                        _activeScreenName.value = step.target
                    }
                    else -> Unit
                }
            }
            onStepDispatchedListener?.invoke(step)
            _dispatchedSteps.tryEmit(step)
            PlatformDispatcher.dispatchStep(step)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            _lastError.value = t.message ?: t.toString()
        }
    }
}
