package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Structured layout and accessibility audit report for an inspected screen hierarchy.
 */
@Serializable
data class LayoutAuditReport(
    @SerialName("activity") val activityName: String,
    @SerialName("density") val density: Float,
    @SerialName("screen_width_dp") val screenWidthDp: Int,
    @SerialName("screen_height_dp") val screenHeightDp: Int,
    @SerialName("target_threshold_dp") val targetThresholdDp: Int = 48,
    @SerialName("touch_target_violations_count") val touchTargetViolationsCount: Int,
    @SerialName("total_interactive_elements") val totalInteractiveElements: Int,
    @SerialName("total_views_inspected") val totalViewsInspected: Int,
    @SerialName("interactive_elements") val interactiveElements: List<TouchTargetViolation> = emptyList(),
    @SerialName("views") val views: List<ViewInspection> = emptyList()
)
