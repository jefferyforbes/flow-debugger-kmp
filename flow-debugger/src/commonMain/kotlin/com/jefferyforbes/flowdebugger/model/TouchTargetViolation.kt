package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Audit record for an interactive UI element evaluated against the $48\times 48\text{dp}$ touch target standard.
 */
@Serializable
data class TouchTargetViolation(
    @SerialName("id") val id: String,
    @SerialName("class") val className: String,
    @SerialName("width_dp") val widthDp: Int,
    @SerialName("height_dp") val heightDp: Int,
    @SerialName("passes_48dp") val passes48dp: Boolean,
    @SerialName("target_threshold_dp") val targetThresholdDp: Int = 48,
    @SerialName("deficit_dp") val deficitDp: DeficitDp? = null,
    @SerialName("suggested_remediation") val suggestedRemediation: String? = null,
    @SerialName("bounds_dp") val boundsDp: ComponentBounds? = null,
    @SerialName("is_editable") val isEditable: Boolean = false,
    @SerialName("actions") val actions: List<String> = emptyList(),
    @SerialName("node_path") val nodePath: String? = null,
    @SerialName("content_desc") val contentDesc: String? = null,
    @SerialName("text") val text: String? = null,
    @SerialName("test_tag") val testTag: String? = null,
    @SerialName("window_layer") val windowLayer: String? = null
)
