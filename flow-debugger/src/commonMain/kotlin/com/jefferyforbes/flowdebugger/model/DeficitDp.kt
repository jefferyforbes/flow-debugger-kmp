package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class DeficitDp(
    @SerialName("width_deficit") val widthDeficit: Int = 0,
    @SerialName("height_deficit") val heightDeficit: Int = 0
)
