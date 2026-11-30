package com.jefferyforbes.flowdebugger.controller

import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowManifest
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.UiSelector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json

/**
 * Coordinates interactive geometry picker selection and step-by-step recording of user
 * interactions into exportable [FlowManifest] v2 JSON journeys.
 */
object JourneyRecorderController {

    data class SelectedInspectionItem(
        val elementId: String,
        val className: String,
        val boundsDp: ComponentBounds,
        val widthDp: Int,
        val heightDp: Int,
        val passesThreshold: Boolean,
        val thresholdDp: Int,
        val deficitDp: DeficitDp? = null,
        val actions: List<String> = emptyList(),
        val matchingDefects: List<LayoutDefect> = emptyList()
    ) {
        fun toUiSelector(): UiSelector = UiSelector(testTag = elementId)
    }

    private val lock = PlatformLock()
    private val exportJson = Json { prettyPrint = true; encodeDefaults = false }

    private val _isInspectPickerEnabled = MutableStateFlow(false)
    val isInspectPickerEnabled: StateFlow<Boolean> = _isInspectPickerEnabled.asStateFlow()

    private val _selectedElement = MutableStateFlow<SelectedInspectionItem?>(null)
    val selectedElement: StateFlow<SelectedInspectionItem?> = _selectedElement.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _recordedSteps = MutableStateFlow<List<FlowStep>>(emptyList())
    val recordedSteps: StateFlow<List<FlowStep>> = _recordedSteps.asStateFlow()

    fun setInspectPickerEnabled(enabled: Boolean) {
        lock.withLock {
            _isInspectPickerEnabled.value = enabled
        }
    }

    fun toggleInspectPicker() {
        lock.withLock {
            _isInspectPickerEnabled.value = !_isInspectPickerEnabled.value
        }
    }

    fun selectElement(item: SelectedInspectionItem?) {
        lock.withLock {
            _selectedElement.value = item
        }
    }

    fun startRecording() {
        lock.withLock {
            _isRecording.value = true
        }
    }

    fun stopRecording() {
        lock.withLock {
            _isRecording.value = false
        }
    }

    fun toggleRecording() {
        lock.withLock {
            _isRecording.value = !_isRecording.value
        }
    }

    fun recordTap(selector: UiSelector, label: String? = null) {
        val targetLabel = label ?: selector.testTag ?: selector.text ?: selector.contentDesc ?: "Element"
        recordStep(
            FlowStep(
                name = "Tap $targetLabel",
                type = StepType.TAP,
                target = selector.testTag ?: targetLabel,
                selector = selector
            )
        )
    }

    fun recordInput(selector: UiSelector, inputText: String, label: String? = null) {
        val targetLabel = label ?: selector.testTag ?: "Field"
        recordStep(
            FlowStep(
                name = "Input $targetLabel",
                type = StepType.INPUT,
                target = selector.testTag ?: targetLabel,
                selector = selector,
                inputText = inputText
            )
        )
    }

    fun recordStep(step: FlowStep) {
        lock.withLock {
            _recordedSteps.value = _recordedSteps.value + step
        }
    }

    fun clearRecordedSteps() {
        lock.withLock {
            _recordedSteps.value = emptyList()
        }
    }

    fun exportManifestJson(
        flowId: String = "recorded_flow",
        flowName: String = "Recorded Flow",
        appId: String = ""
    ): String {
        val stepsSnapshot = lock.withLock { _recordedSteps.value }
        val manifest = FlowManifest(
            version = 2,
            appId = appId,
            flows = listOf(
                FlowDefinition(
                    id = flowId,
                    name = flowName,
                    description = "Recorded via Flow Debugger UI Inspector (${stepsSnapshot.size} steps)",
                    steps = stepsSnapshot
                )
            )
        )
        return exportJson.encodeToString(FlowManifest.serializer(), manifest)
    }

    fun loadRecordedIntoController(
        flowId: String = "recorded_flow",
        flowName: String = "Recorded Flow"
    ): Boolean {
        val stepsSnapshot = lock.withLock { _recordedSteps.value }
        if (stepsSnapshot.isEmpty()) return false
        return FlowDebuggerController.loadManifestJson(exportManifestJson(flowId, flowName))
    }

    fun resetForTesting() {
        lock.withLock {
            _isInspectPickerEnabled.value = false
            _selectedElement.value = null
            _isRecording.value = false
            _recordedSteps.value = emptyList()
        }
    }
}
