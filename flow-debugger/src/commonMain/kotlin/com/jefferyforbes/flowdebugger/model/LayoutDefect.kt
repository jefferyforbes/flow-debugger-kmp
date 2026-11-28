package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Actionable layout or accessibility defect identified by the layout audit analyzer.
 */
@Serializable
data class LayoutDefect(
    @SerialName("type") val type: LayoutDefectType,
    @SerialName("severity") val severity: Severity = Severity.WARNING,
    @SerialName("element_id") val elementId: String,
    @SerialName("node_path") val nodePath: String? = null,
    @SerialName("bounds_dp") val boundsDp: ComponentBounds,
    @SerialName("related_element_id") val relatedElementId: String? = null,
    @SerialName("window_layer") val windowLayer: String? = null,
    @SerialName("message") val message: String,
    @SerialName("suggested_remediation") val suggestedRemediation: String? = null
) {
    /** Severity level assigned to an audit defect. */
    @Serializable
    enum class Severity {
        @SerialName("error") ERROR,
        @SerialName("warning") WARNING,
        @SerialName("info") INFO
    }
}
