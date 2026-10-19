package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Inspected layout geometry (bounds, padding, and optional margin) for a single UI view or semantics node.
 */
@Serializable
data class ViewInspection(
    @SerialName("id") val id: String,
    @SerialName("class") val className: String,
    @SerialName("bounds_dp") val boundsDp: ComponentBounds,
    @SerialName("padding_dp") val paddingDp: SpacingInsets,
    @SerialName("margin_dp") val marginDp: SpacingInsets? = null
)
