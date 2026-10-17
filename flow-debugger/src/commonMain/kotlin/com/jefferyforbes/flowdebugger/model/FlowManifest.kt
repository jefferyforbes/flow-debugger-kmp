package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class FlowManifest(
    @SerialName("version") val version: Int = 1,
    @SerialName("app_id") val appId: String = "",
    @SerialName("flows") val flows: List<FlowDefinition> = emptyList()
)
