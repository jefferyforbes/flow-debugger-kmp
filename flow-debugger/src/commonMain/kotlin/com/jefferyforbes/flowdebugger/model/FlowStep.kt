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
    @SerialName("state_toggles") val stateToggles: Map<String, Boolean> = emptyMap()
)
