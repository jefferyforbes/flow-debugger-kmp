package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Metadata describing an active OS window root inspected during a layout audit.
 */
@Serializable
data class WindowLayerInfo(
    @SerialName("window_id") val windowId: Int,
    @SerialName("layer") val layer: WindowLayer,
    @SerialName("bounds_dp") val boundsDp: ComponentBounds,
    @SerialName("title") val title: String? = null
) {
    /** Semantic window surface classification. */
    @Serializable
    enum class WindowLayer {
        @SerialName("primary") PRIMARY,
        @SerialName("dialog") DIALOG,
        @SerialName("popup") POPUP,
        @SerialName("ime") IME,
        @SerialName("system_overlay") SYSTEM_OVERLAY
    }
}
