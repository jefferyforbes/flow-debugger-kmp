package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class FlowManifest(
    @SerialName("version") val version: Int = 1,
    @SerialName("app_id") val appId: String = "",
    @SerialName("flows") val flows: List<FlowDefinition> = emptyList()
)

@Serializable
data class FlowDefinition(
    @SerialName("id") val id: String,
    @SerialName("name") val name: String,
    @SerialName("description") val description: String = "",
    @SerialName("steps") val steps: List<FlowStep> = emptyList()
)

@Serializable
data class FlowStep(
    @SerialName("name") val name: String,
    @SerialName("type") val type: StepType = StepType.ACTIVITY,
    @SerialName("target") val target: String = "",
    @SerialName("extras") val extras: Map<String, String> = emptyMap(),
    @SerialName("delay_sec") val delaySec: Int? = null,
    @SerialName("scenario_id") val scenarioId: String? = null,
    @SerialName("state_toggles") val stateToggles: Map<String, Boolean> = emptyMap()
)

@Serializable
enum class StepType {
    @SerialName("activity") ACTIVITY,
    @SerialName("route") ROUTE,
    @SerialName("deeplink") DEEPLINK,
    @SerialName("broadcast") BROADCAST
}

@Serializable
enum class PlaybackState {
    IDLE,
    PLAYING,
    PAUSED,
    COMPLETED
}

@Serializable
data class ComponentBounds(
    @SerialName("left") val left: Int,
    @SerialName("top") val top: Int,
    @SerialName("right") val right: Int,
    @SerialName("bottom") val bottom: Int,
    @SerialName("width") val width: Int,
    @SerialName("height") val height: Int
)

@Serializable
data class SpacingInsets(
    @SerialName("left") val left: Int = 0,
    @SerialName("top") val top: Int = 0,
    @SerialName("right") val right: Int = 0,
    @SerialName("bottom") val bottom: Int = 0
)

@Serializable
data class DeficitDp(
    @SerialName("width_deficit") val widthDeficit: Int = 0,
    @SerialName("height_deficit") val heightDeficit: Int = 0
)

@Serializable
data class TouchTargetViolation(
    @SerialName("id") val id: String,
    @SerialName("class") val className: String,
    @SerialName("width_dp") val widthDp: Int,
    @SerialName("height_dp") val heightDp: Int,
    @SerialName("passes_48dp") val passes48dp: Boolean,
    @SerialName("deficit_dp") val deficitDp: DeficitDp? = null
)

@Serializable
data class ViewInspection(
    @SerialName("id") val id: String,
    @SerialName("class") val className: String,
    @SerialName("bounds_dp") val boundsDp: ComponentBounds,
    @SerialName("padding_dp") val paddingDp: SpacingInsets,
    @SerialName("margin_dp") val marginDp: SpacingInsets? = null
)

@Serializable
data class LayoutAuditReport(
    @SerialName("activity") val activityName: String,
    @SerialName("density") val density: Float,
    @SerialName("screen_width_dp") val screenWidthDp: Int,
    @SerialName("screen_height_dp") val screenHeightDp: Int,
    @SerialName("touch_target_violations_count") val touchTargetViolationsCount: Int,
    @SerialName("total_interactive_elements") val totalInteractiveElements: Int,
    @SerialName("total_views_inspected") val totalViewsInspected: Int,
    @SerialName("interactive_elements") val interactiveElements: List<TouchTargetViolation> = emptyList(),
    @SerialName("views") val views: List<ViewInspection> = emptyList()
)
