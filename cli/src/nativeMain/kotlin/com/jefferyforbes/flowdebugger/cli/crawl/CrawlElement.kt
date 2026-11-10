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
    @SerialName("is_input_field") val isInputField: Boolean = false
) {
    fun centerX(density: Float): Int {
        val centerDp = leftDp + (widthDp / 2.0f)
        return (centerDp * density).roundToInt()
    }

    fun centerY(density: Float): Int {
        val centerDp = topDp + (heightDp / 2.0f)
        return (centerDp * density).roundToInt()
    }
}
