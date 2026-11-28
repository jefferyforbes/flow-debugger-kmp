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
    @SerialName("views") val views: List<ViewInspection> = emptyList(),
    @SerialName("schema_version") val schemaVersion: Int = 2,
    @SerialName("audit_source") val auditSource: String = "flow-debugger-sdk",
    @SerialName("capabilities") val capabilities: Set<HierarchyCapability> = emptySet(),
    @SerialName("defects") val defects: List<LayoutDefect> = emptyList(),
    @SerialName("layout_issues_count") val layoutIssuesCount: Int = 0,
    @SerialName("windows") val windows: List<WindowLayerInfo> = emptyList(),
    @SerialName("req_id") val reqId: String? = null
)
