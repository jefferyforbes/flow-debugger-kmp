package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Explicit runtime capability contract advertised by each platform's [PlatformDispatcher].
 */
@Serializable
data class PlatformCapabilities(
    @SerialName("platform") val platformName: String,
    @SerialName("supports_layout_audit") val supportsLayoutAudit: Boolean,
    @SerialName("supports_action_steps") val supportsActionSteps: Boolean,
    @SerialName("supports_touch_target_overlay") val supportsTouchTargetOverlay: Boolean,
    @SerialName("supports_layout_bounds_overlay") val supportsLayoutBoundsOverlay: Boolean,
    @SerialName("supports_capture_suppression") val supportsCaptureSuppression: Boolean,
    @SerialName("supports_keep_screen_on") val supportsKeepScreenOn: Boolean,
    @SerialName("default_min_touch_target_dp") val defaultMinTouchTargetDp: Int,
    @SerialName("note") val note: String? = null
)
