package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Named sequence of user journey or diagnostic steps that can be loaded and played in Flow Debugger.
 */
@Serializable
data class FlowDefinition(
    @SerialName("id") val id: String,
    @SerialName("name") val name: String,
    @SerialName("description") val description: String = "",
    @SerialName("steps") val steps: List<FlowStep> = emptyList()
)
