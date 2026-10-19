package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Root JSON manifest schema bundling an optional target application identifier and flow presets.
 */
@Serializable
data class FlowManifest(
    @SerialName("version") val version: Int = 1,
    @SerialName("app_id") val appId: String = "",
    @SerialName("flows") val flows: List<FlowDefinition> = emptyList()
)
