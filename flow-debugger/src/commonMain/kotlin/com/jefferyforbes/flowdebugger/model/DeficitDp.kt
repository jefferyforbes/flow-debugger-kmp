package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Horizontal and vertical touch target size deficit below the minimum $48\times 48\text{dp}$ threshold.
 */
@Serializable
data class DeficitDp(
    @SerialName("width_deficit") val widthDeficit: Int = 0,
    @SerialName("height_deficit") val heightDeficit: Int = 0
)
