package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

/**
 * Representation of an interactive or actionable UI element discovered during crawling.
 */
@Serializable
data class CrawlElement(
    @SerialName("id") val id: String,
    @SerialName("class") val className: String,
    @SerialName("left_dp") val leftDp: Int,
    @SerialName("top_dp") val topDp: Int,
    @SerialName("width_dp") val widthDp: Int,
    @SerialName("height_dp") val heightDp: Int,
    @SerialName("passes_48dp") val passes48dp: Boolean,
    @SerialName("is_input_field") val isInputField: Boolean = false,
    @SerialName("is_editable") val isEditable: Boolean = false,
    @SerialName("actions") val actions: List<String> = emptyList(),
    @SerialName("text") val text: String? = null,
    @SerialName("content_desc") val contentDesc: String? = null,
    @SerialName("test_tag") val testTag: String? = null
) {
    val hasScrollBy: Boolean get() = actions.contains("ScrollBy")

    /** Stable per-bounds identity distinguishing sibling elements that share the same [id]. */
    fun uniqueKey(): String = "$id@$leftDp,$topDp,${widthDp}x${heightDp}"

    /** Computes the horizontal center pixel coordinate using [density], optionally clamped to [maxWidthPx]. */
    fun centerX(density: Float, maxWidthPx: Int? = null): Int {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1.0f
        val centerDp = leftDp + (widthDp / 2.0f)
        val rawPx = (centerDp * safeDensity).roundToInt()
        return if (maxWidthPx != null && maxWidthPx > 0) {
            rawPx.coerceIn(0, (maxWidthPx - 1).coerceAtLeast(0))
        } else {
            rawPx
        }
    }

    /** Computes the vertical center pixel coordinate using [density], optionally clamped to [maxHeightPx]. */
    fun centerY(density: Float, maxHeightPx: Int? = null): Int {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1.0f
        val centerDp = topDp + (heightDp / 2.0f)
        val rawPx = (centerDp * safeDensity).roundToInt()
        return if (maxHeightPx != null && maxHeightPx > 0) {
            rawPx.coerceIn(0, (maxHeightPx - 1).coerceAtLeast(0))
        } else {
            rawPx
        }
    }
}
