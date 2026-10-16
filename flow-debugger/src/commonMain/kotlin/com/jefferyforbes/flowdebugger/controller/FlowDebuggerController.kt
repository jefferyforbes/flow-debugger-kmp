package com.jefferyforbes.flowdebugger.controller

import com.jefferyforbes.flowdebugger.dispatch.getPlatformDispatcher
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowManifest
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

object FlowDebuggerController {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        prettyPrint = true
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var playbackJob: Job? = null

    private val defaultPreset = FlowDefinition(
        id = "default_empty",
        name = "Quick Start Flow",
        description = "Initial flow definition",
        steps = emptyList()
    )

    private val _isOpen = MutableStateFlow(false)
    val isOpen: StateFlow<Boolean> = _isOpen.asStateFlow()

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
    private var isUserDelayOverride = false

    private val _remainingCountdown = MutableStateFlow(0)
    val remainingCountdown: StateFlow<Int> = _remainingCountdown.asStateFlow()

    private val _isTouchTargetOverlayEnabled = MutableStateFlow(false)
    val isTouchTargetOverlayEnabled: StateFlow<Boolean> = _isTouchTargetOverlayEnabled.asStateFlow()

    private val _isLayoutBoundsEnabled = MutableStateFlow(false)
    val isLayoutBoundsEnabled: StateFlow<Boolean> = _isLayoutBoundsEnabled.asStateFlow()

    private val _activeScreenName = MutableStateFlow("Unknown")
    val activeScreenName: StateFlow<String> = _activeScreenName.asStateFlow()

    fun open() { _isOpen.value = true }
    fun close() { _isOpen.value = false }
    fun toggle() { _isOpen.value = !_isOpen.value }

    fun setDelaySeconds(seconds: Int) {
        _delaySeconds.value = seconds.coerceAtLeast(1)
        isUserDelayOverride = true
    }

    fun resetDelayToDefault() {
        isUserDelayOverride = false
        _delaySeconds.value = 3
    }
    fun updateActiveScreen(name: String) { _activeScreenName.value = name }

    fun setTouchTargetOverlayEnabled(enabled: Boolean) {
        _isTouchTargetOverlayEnabled.value = enabled
        getPlatformDispatcher().setTouchTargetOverlay(enabled)
    }

    fun toggleTouchTargetOverlay() {
        setTouchTargetOverlayEnabled(!_isTouchTargetOverlayEnabled.value)
    }

    fun setLayoutBoundsEnabled(enabled: Boolean) {
        _isLayoutBoundsEnabled.value = enabled
        getPlatformDispatcher().setLayoutBoundsOverlay(enabled)
    }

    fun toggleLayoutBounds() {
        setLayoutBoundsEnabled(!_isLayoutBoundsEnabled.value)
    }

    fun auditLayout(): String {
        return getPlatformDispatcher().auditLayout()
    }

    fun loadManifestJson(manifestJson: String) {
        try {
            val manifest = json.decodeFromString<FlowManifest>(manifestJson)
            if (manifest.flows.isNotEmpty()) {
                pause()
                _allPresets.value = manifest.flows
                _activePreset.value = manifest.flows.first()
                _currentStepIndex.value = 0
                _playbackState.value = PlaybackState.IDLE
            }
        } catch (_: Exception) {
            // Keep current presets on parse failure
        }
    }

    fun loadPreset(preset: FlowDefinition) {
        pause()
        _activePreset.value = preset
        _currentStepIndex.value = 0
        if (preset.steps.isNotEmpty()) {
            executeStep(preset.steps.first())
        }
    }

    fun play() {
        if (_playbackState.value == PlaybackState.PLAYING) return
        _playbackState.value = PlaybackState.PLAYING
        startPlaybackLoop()
    }

    fun pause() {
        playbackJob?.cancel()
        playbackJob = null
        _playbackState.value = PlaybackState.PAUSED
        _remainingCountdown.value = 0
    }

    fun stepNext() {
        val wasIdleAtStart = _playbackState.value == PlaybackState.IDLE && _currentStepIndex.value == 0
        pause()
        val steps = _activePreset.value.steps
        if (wasIdleAtStart && steps.isNotEmpty()) {
            executeStep(steps[0])
            return
        }
        val nextIndex = _currentStepIndex.value + 1
        if (nextIndex < steps.size) {
            _currentStepIndex.value = nextIndex
            executeStep(steps[nextIndex])
        } else {
            _playbackState.value = PlaybackState.COMPLETED
        }
    }

    fun stepPrevious() {
        pause()
        val prevIndex = _currentStepIndex.value - 1
        if (prevIndex >= 0) {
            _currentStepIndex.value = prevIndex
            executeStep(_activePreset.value.steps[prevIndex])
        }
    }

    fun jumpToStep(index: Int) {
        pause()
        if (index in 0 until _activePreset.value.steps.size) {
            _currentStepIndex.value = index
            executeStep(_activePreset.value.steps[index])
        }
    }

    private fun startPlaybackLoop() {
        playbackJob?.cancel()
        playbackJob = scope.launch {
            if (_currentStepIndex.value >= _activePreset.value.steps.size - 1) {
                _currentStepIndex.value = 0
                _activePreset.value.steps.firstOrNull()?.let { executeStep(it) }
            } else if (_currentStepIndex.value == 0) {
                _activePreset.value.steps.firstOrNull()?.let { executeStep(it) }
            }

            while (_currentStepIndex.value < _activePreset.value.steps.size) {
                val stepInterval = _activePreset.value.steps.getOrNull(_currentStepIndex.value)?.delaySec
                val totalSeconds = if (isUserDelayOverride) {
                    _delaySeconds.value
                } else {
                    stepInterval ?: _delaySeconds.value
                }
                val interval = if (totalSeconds > 0) totalSeconds else 1

                for (s in interval downTo 1) {
                    _remainingCountdown.value = s
                    delay(1000L)
                }
                _remainingCountdown.value = 0

                val nextIndex = _currentStepIndex.value + 1
                if (nextIndex < _activePreset.value.steps.size) {
                    _currentStepIndex.value = nextIndex
                    executeStep(_activePreset.value.steps[nextIndex])
                } else {
                    _playbackState.value = PlaybackState.COMPLETED
                    break
                }
            }
        }
    }

    private fun executeStep(step: FlowStep) {
        getPlatformDispatcher().dispatchStep(step)
    }
}
