package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Runtime environment and accessibility configuration overrides controlled via `POST /v1/env`.
 */
@Serializable
data class EnvOverrideState(
    @SerialName("font_scale") val fontScale: Float? = null,
    @SerialName("dark_mode") val darkMode: Boolean? = null,
    @SerialName("rtl") val rtl: Boolean? = null,
    @SerialName("orientation") val orientation: String? = null
)
