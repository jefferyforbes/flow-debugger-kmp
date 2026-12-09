package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Individual navigation or state-mutation step within a `FlowDefinition` preset.
 */
@Serializable
data class FlowStep(
    @SerialName("name") val name: String,
    @SerialName("type") val type: StepType = StepType.ACTIVITY,
    @SerialName("target") val target: String = "",
    @SerialName("extras") val extras: Map<String, String> = emptyMap(),
    @SerialName("delay_sec") val delaySec: Int? = null,
    @SerialName("scenario_id") val scenarioId: String? = null,
    @SerialName("state_toggles") val stateToggles: Map<String, Boolean> = emptyMap(),
    @SerialName("selector") val selector: UiSelector? = null,
    @SerialName("input_text") val inputText: String? = null,
    @SerialName("direction") val direction: String? = null,
    @SerialName("timeout_ms") val timeoutMs: Long? = null,
    @SerialName("expected_text") val expectedText: String? = null,
    @SerialName("expected_visible") val expectedVisible: Boolean? = null,
    @SerialName("require_exact_unicode") val requireExactUnicode: Boolean = false,
    @SerialName("swipe_distance_fraction") val swipeDistanceFraction: Float? = null
)
