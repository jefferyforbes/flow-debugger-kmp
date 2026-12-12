package com.jefferyforbes.flowdebugger.controller

import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatchBridge
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowManifest
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformCapabilities
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.concurrent.Volatile
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext

internal data class ManifestEpoch(val version: Long = 0L, val hasExplicitOverride: Boolean = false)

/**
 * Central state machine and reactive controller for Flow Debugger playback, presets,
 * visual inspection overlays, and layout audit results across platforms.
 */
object FlowDebuggerController {

    private val dispatchBridge = object : PlatformDispatchBridge {
        override fun isEngaged(): Boolean = _isEngaged.value
        override fun stateExtras(): Map<String, String> = _stateExtras.value
        override fun stateToggles(): Map<String, Boolean> = _stateToggles.value
        override fun activeScenario(): String? = _activeScenario.value
        override fun hasStepDispatchedListener(): Boolean = onStepDispatchedListener != null
        override fun reportError(message: String) = this@FlowDebuggerController.reportError(message)
        override fun updateLastAuditReport(report: LayoutAuditReport) =
            this@FlowDebuggerController.updateLastAuditReport(report)
    }

    init {
        PlatformDispatcher.setControllerBridge(dispatchBridge)
    }

    internal val mutex = Mutex()
    private val manifestLock = PlatformLock()
    private val keepScreenOnDispatchLock = PlatformLock()
    private var manifestEpoch = ManifestEpoch()
    private var scenarioBroadcastGeneration: Long = 0L
    private var appliedScenarioBroadcastGen: Long = 0L
    private var isDispatchingScenarioBroadcast: Boolean = false

    private data class CachedScreenSnapshot(
        val minTouchTargetDp: Int,
        val activityName: String?,
        val manifestEpochVersion: Long,
        val layoutSignature: Long?,
        val version: Long,
        val snapshot: com.jefferyforbes.flowdebugger.model.SemanticScreenSnapshot
    )

    private var snapshotVersion: Long = 0L

    private var cachedScreenSnapshot: CachedScreenSnapshot? = null

    private fun invalidateScreenSnapshotCacheLocked() {
        snapshotVersion++
        cachedScreenSnapshot = null
    }

    internal fun invalidateScreenSnapshotCache() {
        manifestLock.withLock {
            invalidateScreenSnapshotCacheLocked()
        }
    }

    internal fun cacheScreenSnapshot(
        minTouchTargetDp: Int,
        activityName: String?,
        snapshot: com.jefferyforbes.flowdebugger.model.SemanticScreenSnapshot,
        layoutSignature: Long? = null
    ) {
        manifestLock.withLock {
            cachedScreenSnapshot = CachedScreenSnapshot(
                minTouchTargetDp = minTouchTargetDp,
                activityName = activityName,
                manifestEpochVersion = manifestEpoch.version,
                layoutSignature = layoutSignature,
                version = snapshotVersion,
                snapshot = snapshot
            )
        }
    }

    internal fun getCachedScreenSnapshot(
        minTouchTargetDp: Int,
        activityName: String?,
        layoutSignature: Long? = null
    ): com.jefferyforbes.flowdebugger.model.SemanticScreenSnapshot? = manifestLock.withLock {
        val cached = cachedScreenSnapshot ?: return@withLock null
        if (cached.minTouchTargetDp == minTouchTargetDp &&
            cached.activityName == activityName &&
            cached.manifestEpochVersion == manifestEpoch.version &&
            cached.layoutSignature == layoutSignature &&
            cached.version == snapshotVersion
        ) {
            cached.snapshot
        } else {
            null
        }
    }

    private data class ApplyManifestEffects(
        val detachedJob: Job?,
        val shouldDrainScenarioBroadcast: Boolean,
        val engagedChange: Boolean?
    )

    private data class PlaybackStepEffects(
        val detachedJob: Job?,
        val stepToDispatch: FlowStep?,
        val engagedChange: Boolean?
    )

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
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

    private val _isPullTabSuppressed = MutableStateFlow(false)
    val isPullTabSuppressed: StateFlow<Boolean> = _isPullTabSuppressed.asStateFlow()

    private val suppressionTokens = LinkedHashMap<String, Job>()

    private val _isEngaged = MutableStateFlow(false)
    val isEngaged: StateFlow<Boolean> = _isEngaged.asStateFlow()

    private fun updateEngagedStateLocked(): Boolean? {
        val engaged = _isOpen.value || _playbackState.value == PlaybackState.PLAYING
        return if (_isEngaged.value != engaged) {
            _isEngaged.value = engaged
            engaged
        } else {
            null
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
        manifestLock.withLock {
            _targetAppId.value = appId
        }
    }

    internal fun snapshotManifestEpoch(): ManifestEpoch = manifestLock.withLock { manifestEpoch }

    internal const val DEFAULT_HOT_RELOAD_PATH = "/data/local/tmp/flows.json"

    @Volatile
    internal var lastHotReloadModifiedMs: Long = -1L

    private val lastHotReloadModifiedByPath = MutableStateFlow<Map<String, Long>>(emptyMap())

    @Volatile
    internal var hasExplicitHotReload: Boolean = false

    internal fun recordHotReloadFile(canonicalPath: String, modifiedMs: Long) {
        manifestLock.withLock {
            lastHotReloadModifiedByPath.value = lastHotReloadModifiedByPath.value + (canonicalPath to modifiedMs)
            lastHotReloadModifiedMs = modifiedMs
            hasExplicitHotReload = true
            manifestEpoch = ManifestEpoch(manifestEpoch.version + 1L, hasExplicitOverride = true)
        }
    }

    internal fun recordInlineHotReload() {
        manifestLock.withLock {
            hasExplicitHotReload = true
            manifestEpoch = ManifestEpoch(manifestEpoch.version + 1L, hasExplicitOverride = true)
        }
    }

    internal fun shouldAutoReloadFile(canonicalPath: String, modifiedMs: Long, rejectedModifiedMs: Long): Boolean =
        shouldAutoReloadFile(
            canonicalPath = canonicalPath,
            modifiedMs = modifiedMs,
            rejectedModifiedByPath = emptyMap(),
            fallbackRejectedMs = rejectedModifiedMs
        )

    internal fun shouldAutoReloadFile(
        canonicalPath: String,
        modifiedMs: Long,
        rejectedModifiedByPath: Map<String, Long>,
        fallbackRejectedMs: Long = -1L
    ): Boolean = manifestLock.withLock {
        val rejectedForPath = rejectedModifiedByPath[canonicalPath] ?: fallbackRejectedMs
        if (modifiedMs <= 0L || modifiedMs == rejectedForPath) return@withLock false
        val previousForPath = lastHotReloadModifiedByPath.value[canonicalPath]
        when {
            previousForPath != null -> modifiedMs > previousForPath
            hasExplicitHotReload -> modifiedMs > lastHotReloadModifiedMs && lastHotReloadModifiedMs > 0L
            else -> modifiedMs != lastHotReloadModifiedMs
        }
    }

    private fun onEngagedChanged() {
        keepScreenOnDispatchLock.withLock {
            val latestEngaged = manifestLock.withLock { _isEngaged.value }
            PlatformDispatcher.setKeepScreenOn(latestEngaged)
        }
    }

    fun open() {
        manifestLock.withLock {
            _isOpen.value = true
            updateEngagedStateLocked()
        }?.let { onEngagedChanged() }
    }

    fun close() {
        manifestLock.withLock {
            _isOpen.value = false
            updateEngagedStateLocked()
        }?.let { onEngagedChanged() }
    }

    fun toggle() {
        manifestLock.withLock {
            _isOpen.value = !_isOpen.value
            updateEngagedStateLocked()
        }?.let { onEngagedChanged() }
    }

    fun setOnStepDispatchedListener(listener: ((FlowStep) -> Unit)?) {
        onStepDispatchedListener = listener
    }

    fun hasStepDispatchedListener(): Boolean = onStepDispatchedListener != null

    fun setDelaySeconds(seconds: Int) {
        val coerced = seconds.coerceAtLeast(1)
        manifestLock.withLock {
            _delaySeconds.value = coerced
            _isUserDelayOverride.value = true
            if (_playbackState.value == PlaybackState.PLAYING && _remainingCountdown.value > coerced) {
                _remainingCountdown.value = coerced
            }
        }
    }

    fun resetDelayToDefault() {
        manifestLock.withLock {
            _isUserDelayOverride.value = false
            _delaySeconds.value = 3
        }
    }

    fun clearError() {
        _lastError.value = null
    }

    internal fun reportError(message: String) {
        _lastError.value = message
        TelemetryRingBuffer.record(
            kind = TelemetryEventKind.Exception,
            name = "controller_error",
            attributes = mapOf("message" to message)
        )
    }

    fun recordBreadcrumb(name: String, attributes: Map<String, String> = emptyMap()) {
        TelemetryRingBuffer.record(
            kind = TelemetryEventKind.Breadcrumb,
            name = name,
            attributes = attributes
        )
    }

    fun recordException(tag: String, throwable: Throwable) {
        TelemetryRingBuffer.record(
            kind = TelemetryEventKind.Exception,
            name = tag,
            attributes = mapOf(
                "type" to (throwable::class.simpleName ?: "Throwable"),
                "message" to (throwable.message ?: throwable.toString())
            )
        )
    }

    fun updateActiveScreen(name: String) {
        var changed = false
        manifestLock.withLock {
            if (_activeScreenName.value != name) {
                _activeScreenName.value = name
                invalidateScreenSnapshotCacheLocked()
                changed = true
            }
        }
        if (changed) {
            TelemetryRingBuffer.record(
                kind = TelemetryEventKind.Navigation,
                name = name
            )
        }
    }

    internal fun updateLastAuditReport(report: LayoutAuditReport?) {
        manifestLock.withLock {
            _lastAuditReport.value = report
            invalidateScreenSnapshotCacheLocked()
        }
    }

    private fun cancelPlaybackLocked(): Pair<Long, Job?> {
        val nextGen = ++playbackGeneration
        val jobToCancel = playbackJob
        playbackJob = null
        return nextGen to jobToCancel
    }

    internal fun resetForTesting() {
        val jobsToCancel = mutableListOf<Job>()
        val detachedJob = manifestLock.withLock {
            val (_, jobToCancel) = cancelPlaybackLocked()
            jobToCancel?.let { jobsToCancel.add(it) }
            jobsToCancel.addAll(suppressionTokens.values)
            suppressionTokens.clear()
            _isPullTabSuppressed.value = false
            playbackDispatcherOverride = null
            onStepDispatchedListener = null
            _isOpen.value = false
            _allPresets.value = listOf(defaultPreset)
            _activePreset.value = defaultPreset
            _currentStepIndex.value = 0
            _playbackState.value = PlaybackState.IDLE
            _isEngaged.value = false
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
            clearScenarioStateInternal()
            lastHotReloadModifiedMs = -1L
            lastHotReloadModifiedByPath.value = emptyMap()
            hasExplicitHotReload = false
            stepDispatchedOnLoad = false
            manifestEpoch = ManifestEpoch(manifestEpoch.version + 1L, hasExplicitOverride = false)
            scenarioBroadcastGeneration++
            appliedScenarioBroadcastGen = scenarioBroadcastGeneration
            isDispatchingScenarioBroadcast = false
            invalidateScreenSnapshotCacheLocked()
            jobsToCancel
        }
        detachedJob.forEach { it.cancel() }
        TelemetryRingBuffer.clear()
        EnvOverrideStore.reset()
        onEngagedChanged()
    }

    fun beginPullTabSuppression(token: String, ttlMs: Long = 10_000L) {
        val cleanToken = token.trim().ifEmpty { return }
        val clampedTtl = ttlMs.coerceIn(500L, 30_000L)
        val dispatcher = playbackDispatcherOverride ?: Dispatchers.Default
        var previousJob: Job? = null
        val watchdog = CoroutineScope(supervisorJob + dispatcher + exceptionHandler).launch(start = CoroutineStart.LAZY) {
            delay(clampedTtl)
            endPullTabSuppression(cleanToken, coroutineContext[Job])
        }
        manifestLock.withLock {
            previousJob = suppressionTokens.put(cleanToken, watchdog)
            _isPullTabSuppressed.value = true
        }
        previousJob?.cancel()
        if (!watchdog.start()) {
            endPullTabSuppression(cleanToken, watchdog)
        }
    }

    fun endPullTabSuppression(token: String) {
        endPullTabSuppression(token, expectedJob = null)
    }

    private fun endPullTabSuppression(token: String, expectedJob: Job?) {
        val cleanToken = token.trim().ifEmpty { return }
        val removed = manifestLock.withLock {
            val current = suppressionTokens[cleanToken]
            if (current == null || (expectedJob != null && current !== expectedJob)) {
                return@withLock null
            }
            suppressionTokens.remove(cleanToken)
            _isPullTabSuppressed.value = suppressionTokens.isNotEmpty()
            current
        }
        removed?.cancel()
    }

    private fun mergeScenarioMetadataLocked(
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

    internal fun clearScenarioStateInternal(): Boolean {
        val hadScenarioState = _activeScenario.value != null ||
            _stateToggles.value.isNotEmpty() ||
            _stateExtras.value.isNotEmpty()
        _activeScenario.value = null
        _stateToggles.value = emptyMap()
        _stateExtras.value = emptyMap()
        return hadScenarioState
    }

    private fun buildStateUpdateStepLocked(): FlowStep = FlowStep(
        name = "state_update", type = StepType.BROADCAST, target = "",
        extras = _stateExtras.value, scenarioId = _activeScenario.value, stateToggles = _stateToggles.value
    )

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
        manifestLock.withLock {
            mergeScenarioMetadataLocked(scenarioId, toggles, extras, resetExisting)
            invalidateScreenSnapshotCacheLocked()
            scenarioBroadcastGeneration++
        }
        drainScenarioStateBroadcasts()
    }

    /**
     * Clears active scenario, boolean toggles, and categorical state extras,
     * then broadcasts the cleared state to the host without emitting step-player events.
     */
    fun clearScenarioState() {
        manifestLock.withLock {
            clearScenarioStateInternal()
            invalidateScreenSnapshotCacheLocked()
            scenarioBroadcastGeneration++
        }
        drainScenarioStateBroadcasts()
    }

    /**
     * Dispatches an ad-hoc [FlowStep] immediately, synchronizing its scenario/toggle/extra
     * metadata into controller state without altering the preset playback cursor.
     */
    fun dispatchStep(step: FlowStep) {
        var needsFollowUpDrain = false
        manifestLock.withLock {
            mergeScenarioMetadataLocked(step.scenarioId, step.stateToggles, step.extras)
            scenarioBroadcastGeneration++
            if (isDispatchingScenarioBroadcast) {
                needsFollowUpDrain = true
            } else {
                appliedScenarioBroadcastGen = scenarioBroadcastGeneration
            }
        }
        executeStep(step)
        if (needsFollowUpDrain) {
            drainScenarioStateBroadcasts()
        }
    }

    private fun drainScenarioStateBroadcasts() {
        var current = manifestLock.withLock { claimNextScenarioBroadcastLocked() } ?: return
        while (true) {
            dispatchSingleStateUpdateStep(current.second)
            val next = manifestLock.withLock { completeOrClaimNextBroadcastLocked(current.first) } ?: return
            current = next
        }
    }

    private fun dispatchSingleStateUpdateStep(step: FlowStep) {
        try {
            PlatformDispatcher.dispatchStep(step)
        } catch (t: Throwable) {
            if (t is CancellationException) {
                manifestLock.withLock { isDispatchingScenarioBroadcast = false }
                throw t
            }
            _lastError.value = t.message ?: t.toString()
        }
    }

    private fun claimNextScenarioBroadcastLocked(): Pair<Long, FlowStep>? {
        if (isDispatchingScenarioBroadcast || appliedScenarioBroadcastGen >= scenarioBroadcastGeneration) {
            return null
        }
        isDispatchingScenarioBroadcast = true
        return scenarioBroadcastGeneration to buildStateUpdateStepLocked()
    }

    private fun completeOrClaimNextBroadcastLocked(dispatchedGen: Long): Pair<Long, FlowStep>? {
        appliedScenarioBroadcastGen = maxOf(appliedScenarioBroadcastGen, dispatchedGen)
        return if (appliedScenarioBroadcastGen >= scenarioBroadcastGeneration) {
            isDispatchingScenarioBroadcast = false
            null
        } else {
            scenarioBroadcastGeneration to buildStateUpdateStepLocked()
        }
    }

    fun setMinTouchTargetDp(dp: Int) {
        if (dp > 0) {
            manifestLock.withLock {
                _minTouchTargetDp.value = dp
                invalidateScreenSnapshotCacheLocked()
            }
        }
    }

    fun setTouchTargetOverlayEnabled(enabled: Boolean, minTouchTargetDp: Int? = null) {
        manifestLock.withLock {
            if (minTouchTargetDp != null && minTouchTargetDp > 0) {
                _minTouchTargetDp.value = minTouchTargetDp
            }
            _isTouchTargetOverlayEnabled.value = enabled
            invalidateScreenSnapshotCacheLocked()
        }
    }

    fun toggleTouchTargetOverlay() {
        manifestLock.withLock {
            _isTouchTargetOverlayEnabled.value = !_isTouchTargetOverlayEnabled.value
            invalidateScreenSnapshotCacheLocked()
        }
    }

    fun setLayoutBoundsEnabled(enabled: Boolean) {
        manifestLock.withLock {
            _isLayoutBoundsEnabled.value = enabled
            invalidateScreenSnapshotCacheLocked()
        }
    }

    fun toggleLayoutBounds() {
        manifestLock.withLock {
            _isLayoutBoundsEnabled.value = !_isLayoutBoundsEnabled.value
            invalidateScreenSnapshotCacheLocked()
        }
    }

    fun platformCapabilities(): PlatformCapabilities = PlatformDispatcher.capabilities()

    fun auditLayout(minTouchTargetDp: Int = manifestLock.withLock { _minTouchTargetDp.value }): String {
        val startEpochVersion = manifestLock.withLock {
            if (minTouchTargetDp > 0) {
                _minTouchTargetDp.value = minTouchTargetDp
                invalidateScreenSnapshotCacheLocked()
            }
            manifestEpoch.version
        }
        val capabilities = PlatformDispatcher.capabilities()
        val resultJson = PlatformDispatcher.withControllerAuditScope {
            PlatformDispatcher.auditLayout(minTouchTargetDp)
        }
        val parsed = decodeAuditReportOrNull(resultJson)
        val rawObject = if (parsed == null) decodeJsonObjectOrNull(resultJson) else null
        manifestLock.withLock {
            if (manifestEpoch.version != startEpochVersion) return@withLock
            if (parsed != null) {
                _lastAuditReport.value = parsed
                invalidateScreenSnapshotCacheLocked()
                return@withLock
            }
            recordAuditErrorState(capabilities, rawObject, resultJson)
        }
        return resultJson
    }

    private fun recordAuditErrorState(
        capabilities: PlatformCapabilities,
        rawObject: JsonObject?,
        resultJson: String
    ) {
        val isStubbed = !capabilities.supportsLayoutAudit || rawObject?.get("status")?.jsonPrimitive?.contentOrNull == "stubbed"
        if (isStubbed) {
            _lastError.value = if (!capabilities.supportsLayoutAudit && capabilities.note != null) {
                capabilities.note
            } else {
                "Layout auditing is not yet supported on this platform"
            }
            return
        }
        if (rawObject?.get("error") != null) {
            _lastError.value = resultJson
        }
    }

    private fun decodeAuditReportOrNull(rawJson: String): LayoutAuditReport? {
        return try {
            json.decodeFromString<LayoutAuditReport>(rawJson)
                .takeIf { it.activityName.isNotBlank() }
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun decodeJsonObjectOrNull(rawJson: String): JsonObject? {
        return try {
            json.parseToJsonElement(rawJson) as? JsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun parseAndValidateManifestInternal(
        manifestJson: String,
        validateAppId: Boolean,
        requireExplicitAppId: Boolean
    ): FlowManifest? {
        return try {
            val manifest = json.decodeFromString<FlowManifest>(manifestJson)
            val expected = manifestLock.withLock { _targetAppId.value }
            if (validateAppId && !isAppIdValidForTarget(manifest.appId, expected, requireExplicitAppId)) {
                return null
            }
            manifest.takeIf { it.flows.isNotEmpty() }
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun isAppIdValidForTarget(
        manifestAppId: String,
        expectedAppId: String?,
        requireExplicitAppId: Boolean
    ): Boolean {
        if (requireExplicitAppId) {
            return !expectedAppId.isNullOrBlank() && manifestAppId.isNotBlank() && manifestAppId == expectedAppId
        }
        return expectedAppId.isNullOrBlank() || manifestAppId.isBlank() || manifestAppId == expectedAppId
    }

    internal fun parseAndValidateManifest(manifestJson: String, validateAppId: Boolean = true): FlowManifest? =
        parseAndValidateManifestInternal(manifestJson, validateAppId, requireExplicitAppId = false)

    private fun applyManifestLocked(
        manifest: FlowManifest,
        markExplicitOverride: Boolean
    ): ApplyManifestEffects {
        val (_, detachedJob) = cancelPlaybackLocked()
        _remainingCountdown.value = 0
        stepDispatchedOnLoad = false
        val hadScenarioState = clearScenarioStateInternal()
        if (hadScenarioState) {
            scenarioBroadcastGeneration++
        }
        _allPresets.value = manifest.flows
        _currentStepIndex.value = 0
        _activePreset.value = if (manifest.flows.isEmpty()) defaultPreset else manifest.flows[0]
        _playbackState.value = PlaybackState.IDLE
        manifestEpoch = ManifestEpoch(manifestEpoch.version + 1L, manifestEpoch.hasExplicitOverride || markExplicitOverride)
        invalidateScreenSnapshotCacheLocked()
        return ApplyManifestEffects(detachedJob, hadScenarioState, updateEngagedStateLocked())
    }

    private fun runApplyEffects(effects: ApplyManifestEffects) {
        effects.detachedJob?.cancel()
        if (effects.shouldDrainScenarioBroadcast) {
            drainScenarioStateBroadcasts()
        }
        effects.engagedChange?.let { onEngagedChanged() }
    }

    internal fun applyManifest(manifest: FlowManifest) {
        val effects = manifestLock.withLock { applyManifestLocked(manifest, markExplicitOverride = true) }
        runApplyEffects(effects)
    }

    internal fun applyInitialManifestIfUnmodified(manifest: FlowManifest, expectedEpoch: ManifestEpoch): Boolean {
        val effects = manifestLock.withLock {
            if (hasExplicitHotReload || manifestEpoch.hasExplicitOverride || manifestEpoch != expectedEpoch) return@withLock null
            applyManifestLocked(manifest, markExplicitOverride = false)
        } ?: return false
        runApplyEffects(effects)
        return true
    }

    fun loadManifestJson(manifestJson: String, validateAppId: Boolean = true): Boolean {
        val manifest = parseAndValidateManifest(manifestJson, validateAppId) ?: return false
        applyManifest(manifest)
        return true
    }

    internal fun loadExternalManifestJson(manifestJson: String, requireExplicitAppId: Boolean): Boolean {
        val manifest = parseAndValidateManifestInternal(
            manifestJson = manifestJson,
            validateAppId = true,
            requireExplicitAppId = requireExplicitAppId
        ) ?: return false
        applyManifest(manifest)
        return true
    }

    private fun runPlaybackStepEffects(effects: PlaybackStepEffects) {
        effects.detachedJob?.cancel()
        effects.engagedChange?.let { onEngagedChanged() }
        effects.stepToDispatch?.let { executeStep(it) }
    }

    fun loadPreset(preset: FlowDefinition, autoExecuteFirstStep: Boolean = true) {
        val effects = manifestLock.withLock {
            val (_, jobToCancel) = cancelPlaybackLocked()
            _remainingCountdown.value = 0
            _playbackState.value = PlaybackState.IDLE
            _currentStepIndex.value = 0
            _activePreset.value = preset
            stepDispatchedOnLoad = autoExecuteFirstStep && preset.steps.isNotEmpty()
            val firstStep = if (stepDispatchedOnLoad) preset.steps[0] else null
            manifestEpoch = ManifestEpoch(manifestEpoch.version + 1L, hasExplicitOverride = true)
            invalidateScreenSnapshotCacheLocked()
            PlaybackStepEffects(jobToCancel, firstStep, updateEngagedStateLocked())
        }
        runPlaybackStepEffects(effects)
    }

    fun play() {
        val dispatcher = resolvePlaybackDispatcher()
        val launchData = manifestLock.withLock {
            if (_activePreset.value.steps.isEmpty() || _playbackState.value == PlaybackState.PLAYING) return@withLock null
            val wasIdleOrCompleted = _playbackState.value == PlaybackState.IDLE || _playbackState.value == PlaybackState.COMPLETED
            val (generation, detachedJob) = cancelPlaybackLocked()
            _playbackState.value = PlaybackState.PLAYING
            val newJob = CoroutineScope(supervisorJob + dispatcher + exceptionHandler).launch(start = CoroutineStart.LAZY) {
                runPlaybackLoop(generation, wasIdleOrCompleted)
            }
            playbackJob = newJob
            Triple(detachedJob, updateEngagedStateLocked(), newJob)
        } ?: return
        launchData.first?.cancel()
        launchData.second?.let { onEngagedChanged() }
        if (!launchData.third.start()) {
            manifestLock.withLock { if (playbackJob === launchData.third) playbackJob = null }
        }
    }

    fun pause() {
        val effects = manifestLock.withLock {
            val (_, detachedJob) = cancelPlaybackLocked()
            _playbackState.value = PlaybackState.PAUSED
            _remainingCountdown.value = 0
            PlaybackStepEffects(detachedJob, null, updateEngagedStateLocked())
        }
        runPlaybackStepEffects(effects)
    }

    fun stop() {
        val effects = manifestLock.withLock {
            val (_, detachedJob) = cancelPlaybackLocked()
            _playbackState.value = PlaybackState.IDLE
            _currentStepIndex.value = 0
            _remainingCountdown.value = 0
            stepDispatchedOnLoad = false
            PlaybackStepEffects(detachedJob, null, updateEngagedStateLocked())
        }
        runPlaybackStepEffects(effects)
    }

    fun stepNext() {
        val effects = manifestLock.withLock {
            val steps = _activePreset.value.steps
            if (steps.isEmpty()) return@withLock null
            val alreadyDispatchedOnLoad = stepDispatchedOnLoad
            stepDispatchedOnLoad = false
            val wasIdleAtStart = !alreadyDispatchedOnLoad && _playbackState.value == PlaybackState.IDLE && _currentStepIndex.value == 0
            val (_, detachedJob) = cancelPlaybackLocked()
            _playbackState.value = PlaybackState.PAUSED
            _remainingCountdown.value = 0
            val nextIndex = _currentStepIndex.value + 1
            val stepToDispatch = when {
                wasIdleAtStart -> steps[0]
                nextIndex < steps.size -> {
                    _currentStepIndex.value = nextIndex
                    steps[nextIndex]
                }
                else -> {
                    _playbackState.value = PlaybackState.COMPLETED
                    null
                }
            }
            PlaybackStepEffects(detachedJob, stepToDispatch, updateEngagedStateLocked())
        } ?: return
        runPlaybackStepEffects(effects)
    }

    fun stepPrevious() {
        val effects = manifestLock.withLock {
            val steps = _activePreset.value.steps
            if (steps.isEmpty()) return@withLock null
            val prevIndex = _currentStepIndex.value - 1
            if (prevIndex < 0 && _playbackState.value != PlaybackState.PLAYING) return@withLock null
            stepDispatchedOnLoad = false
            val (_, detachedJob) = cancelPlaybackLocked()
            _playbackState.value = PlaybackState.PAUSED
            _remainingCountdown.value = 0
            val stepToDispatch = if (prevIndex in steps.indices) {
                _currentStepIndex.value = prevIndex
                steps[prevIndex]
            } else {
                null
            }
            PlaybackStepEffects(detachedJob, stepToDispatch, updateEngagedStateLocked())
        } ?: return
        runPlaybackStepEffects(effects)
    }

    fun jumpToStep(index: Int) {
        val effects = manifestLock.withLock {
            stepDispatchedOnLoad = false
            val (_, detachedJob) = cancelPlaybackLocked()
            _playbackState.value = PlaybackState.PAUSED
            _remainingCountdown.value = 0
            val steps = _activePreset.value.steps
            val stepToDispatch = if (index in steps.indices) {
                _currentStepIndex.value = index
                steps[index]
            } else {
                null
            }
            PlaybackStepEffects(detachedJob, stepToDispatch, updateEngagedStateLocked())
        }
        runPlaybackStepEffects(effects)
    }

    private fun resolvePlaybackDispatcher(): CoroutineDispatcher {
        return playbackDispatcherOverride ?: runCatching {
            Dispatchers.Main.also { it.isDispatchNeeded(EmptyCoroutineContext) }
        }.getOrElse {
            Dispatchers.Default
        }
    }

    private suspend fun runPlaybackLoop(generation: Long, wasIdleOrCompleted: Boolean) {
        if (!prepareInitialPlaybackStep(generation, wasIdleOrCompleted)) return
        while (coroutineContext.isActive && manifestLock.withLock { playbackGeneration == generation && _playbackState.value == PlaybackState.PLAYING && _currentStepIndex.value < _activePreset.value.steps.size }) {
            if (!runStepCountdown(generation)) break
            if (!coroutineContext.isActive || !advanceOrCompletePlayback(generation)) break
        }
    }

    private fun prepareInitialPlaybackStep(generation: Long, wasIdleOrCompleted: Boolean): Boolean {
        val result = manifestLock.withLock {
            val steps = _activePreset.value.steps
            if (playbackGeneration != generation || _playbackState.value != PlaybackState.PLAYING || steps.isEmpty()) return@withLock null
            val step = when {
                stepDispatchedOnLoad -> {
                    stepDispatchedOnLoad = false
                    null
                }
                !wasIdleOrCompleted -> null
                else -> {
                    if (_currentStepIndex.value >= steps.size - 1) _currentStepIndex.value = 0
                    steps.getOrNull(_currentStepIndex.value)
                }
            }
            true to step
        } ?: return false
        result.second?.let { executeStep(it) }
        return result.first
    }

    private suspend fun runStepCountdown(generation: Long): Boolean {
        var elapsedSeconds = 0
        while (true) {
            val shouldContinue = manifestLock.withLock {
                if (playbackGeneration != generation || _playbackState.value != PlaybackState.PLAYING) {
                    return@withLock false
                }
                val totalInterval = resolveCurrentStepIntervalLocked()
                if (elapsedSeconds >= totalInterval) {
                    _remainingCountdown.value = 0
                    return@withLock null
                }
                _remainingCountdown.value = (totalInterval - elapsedSeconds).coerceAtLeast(1)
                true
            }
            if (shouldContinue == false) return false
            if (shouldContinue == null) return true
            delay(1000L)
            elapsedSeconds++
        }
    }

    private fun advanceOrCompletePlayback(generation: Long): Boolean {
        val outcome = manifestLock.withLock {
            if (playbackGeneration != generation || _playbackState.value != PlaybackState.PLAYING) return@withLock null
            val steps = _activePreset.value.steps
            val nextIndex = _currentStepIndex.value + 1
            if (nextIndex < steps.size) {
                _currentStepIndex.value = nextIndex
                Triple(true, steps[nextIndex], null as Boolean?)
            } else {
                _playbackState.value = PlaybackState.COMPLETED
                playbackJob = null
                Triple(false, null as FlowStep?, updateEngagedStateLocked())
            }
        } ?: return false
        outcome.third?.let { onEngagedChanged() }
        outcome.second?.let { executeStep(it) }
        return outcome.first
    }

    private fun resolveCurrentStepIntervalLocked(): Int {
        val stepInterval = _activePreset.value.steps.getOrNull(_currentStepIndex.value)?.delaySec
        val totalSeconds = if (_isUserDelayOverride.value) {
            _delaySeconds.value
        } else {
            stepInterval ?: _delaySeconds.value
        }
        return totalSeconds.coerceAtLeast(1)
    }

    private fun executeStep(step: FlowStep) {
        invalidateScreenSnapshotCache()
        try {
            updateActiveScreenForStep(step)
            onStepDispatchedListener?.invoke(step)
            _dispatchedSteps.tryEmit(step)
            dispatchPlatformStepOutcome(step)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            _lastError.value = t.message ?: t.toString()
        }
    }

    private fun updateActiveScreenForStep(step: FlowStep) {
        val rawTarget = step.target.trim()
        if (rawTarget.isEmpty()) return
        when (step.type) {
            StepType.ACTIVITY -> updateActiveScreen(rawTarget.substringAfterLast('.').substringAfterLast('$'))
            StepType.ROUTE -> updateActiveScreen(rawTarget)
            else -> Unit
        }
    }

    private fun dispatchPlatformStepOutcome(step: FlowStep) {
        if (step.type in ACTION_PLAYBACK_FAILURE_STEPS) {
            when (val outcome = PlatformDispatcher.dispatchStepOutcome(step)) {
                is PlatformDispatchOutcome.Failed -> {
                    _lastError.value = outcome.reason
                    pauseOnActionFailure()
                }
                is PlatformDispatchOutcome.Unsupported -> _lastError.value = outcome.reason
                PlatformDispatchOutcome.Dispatched -> Unit
            }
        } else {
            PlatformDispatcher.dispatchStep(step)
        }
    }

    private fun pauseOnActionFailure() {
        val effects = manifestLock.withLock {
            if (_playbackState.value != PlaybackState.PLAYING) return@withLock null
            val (_, job) = cancelPlaybackLocked()
            _playbackState.value = PlaybackState.PAUSED
            _remainingCountdown.value = 0
            job to updateEngagedStateLocked()
        } ?: return
        effects.first?.cancel()
        effects.second?.let { onEngagedChanged() }
    }

    private val ACTION_PLAYBACK_FAILURE_STEPS = setOf(
        StepType.TAP,
        StepType.LONG_PRESS,
        StepType.INPUT,
        StepType.SCROLL,
        StepType.SWIPE,
        StepType.BACK,
        StepType.DISMISS_KEYBOARD,
        StepType.WAIT_FOR,
        StepType.ASSERT
    )
}
