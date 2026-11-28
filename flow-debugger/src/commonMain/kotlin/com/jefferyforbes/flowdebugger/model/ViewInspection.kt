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
    @SerialName("margin_dp") val marginDp: SpacingInsets? = null,
    @SerialName("node_path") val nodePath: String? = null,
    @SerialName("text") val text: String? = null,
    @SerialName("content_desc") val contentDesc: String? = null,
    @SerialName("test_tag") val testTag: String? = null,
    @SerialName("is_clickable") val isClickable: Boolean = false,
    @SerialName("is_clipped") val isClipped: Boolean = false,
    @SerialName("window_layer") val windowLayer: String? = null,
    @SerialName("parent_id") val parentId: String? = null
)
