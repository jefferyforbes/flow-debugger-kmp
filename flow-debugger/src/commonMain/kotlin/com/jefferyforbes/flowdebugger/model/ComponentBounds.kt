package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Screen-relative bounding box dimensions and coordinates in density-independent pixels (dp).
 */
@Serializable
data class ComponentBounds(
    @SerialName("left") val left: Int,
    @SerialName("top") val top: Int,
    @SerialName("right") val right: Int,
    @SerialName("bottom") val bottom: Int,
    @SerialName("width") val width: Int,
    @SerialName("height") val height: Int
)
