package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Compact, agent-oriented semantic snapshot of the active screen including actionable
 * [UiSelector] descriptors, touch target compliance, and defect summaries.
 */
@Serializable
data class SemanticScreenSnapshot(
    @SerialName("screen_fingerprint") val screenFingerprint: String,
    @SerialName("activity") val activityName: String,
    @SerialName("density") val density: Float,
    @SerialName("screen_width_dp") val screenWidthDp: Int,
    @SerialName("screen_height_dp") val screenHeightDp: Int,
    @SerialName("target_threshold_dp") val targetThresholdDp: Int,
    @SerialName("touch_target_violations_count") val touchTargetViolationsCount: Int,
    @SerialName("layout_issues_count") val layoutIssuesCount: Int,
    @SerialName("total_interactive_elements") val totalInteractiveElements: Int,
    @SerialName("elements") val elements: List<ActionableElement> = emptyList(),
    @SerialName("defects") val defects: List<DefectSummary> = emptyList(),
    @SerialName("screenshot_base64") val screenshotBase64: String? = null,
    @SerialName("screenshot_mime_type") val screenshotMimeType: String? = null
) {
    @Serializable
    data class ActionableElement(
        @SerialName("id") val id: String,
        @SerialName("class") val className: String,
        @SerialName("selector") val selector: UiSelector,
        @SerialName("bounds_dp") val boundsDp: ComponentBounds? = null,
        @SerialName("is_editable") val isEditable: Boolean = false,
        @SerialName("is_scrollable") val isScrollable: Boolean = false,
        @SerialName("passes_touch_target") val passesTouchTarget: Boolean = true,
        @SerialName("actions") val actions: List<String> = emptyList(),
        @SerialName("text") val text: String? = null,
        @SerialName("content_desc") val contentDesc: String? = null,
        @SerialName("test_tag") val testTag: String? = null,
        @SerialName("node_path") val nodePath: String? = null,
        @SerialName("ref") val ref: String? = null
    )

    @Serializable
    data class DefectSummary(
        @SerialName("type") val type: LayoutDefectType,
        @SerialName("severity") val severity: LayoutDefect.Severity,
        @SerialName("element_id") val elementId: String,
        @SerialName("message") val message: String
    )
}
