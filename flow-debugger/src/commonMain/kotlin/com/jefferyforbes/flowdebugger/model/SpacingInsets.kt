package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Directional padding or margin insets in density-independent pixels (dp).
 */
@Serializable
data class SpacingInsets(
    @SerialName("left") val left: Int = 0,
    @SerialName("top") val top: Int = 0,
    @SerialName("right") val right: Int = 0,
    @SerialName("bottom") val bottom: Int = 0
)
