package com.jefferyforbes.flowdebugger.cli.audit

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Deterministic numeric visual regression result computed by [VisualDiffEngine].
 */
@Serializable
data class VisualDiffResult(
    @SerialName("ssim") val ssim: Double,
    @SerialName("changed_pixel_ratio") val changedPixelRatio: Double,
    @SerialName("passed") val passed: Boolean,
    @SerialName("threshold") val threshold: Double,
    @SerialName("changed_regions") val changedRegions: List<DiffRegion> = emptyList(),
    @SerialName("error") val error: String? = null
) {
    @Serializable
    data class DiffRegion(
        @SerialName("x_pct") val xPct: Double,
        @SerialName("y_pct") val yPct: Double,
        @SerialName("width_pct") val widthPct: Double,
        @SerialName("height_pct") val heightPct: Double,
        @SerialName("mean_delta") val meanDelta: Double
    )
}
