package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Violation-level diff entry capturing new, worsened, or fixed touch-target and layout regressions.
 */
@Serializable
data class ViolationDiffEntry(
    @SerialName("kind") val kind: String,
    @SerialName("state_hash") val stateHash: String,
    @SerialName("structural_hash") val structuralHash: String = "",
    @SerialName("activity") val activity: String,
    @SerialName("element_id") val elementId: String? = null,
    @SerialName("element_class") val elementClass: String? = null,
    @SerialName("width_dp") val widthDp: Int? = null,
    @SerialName("height_dp") val heightDp: Int? = null,
    @SerialName("baseline_count") val baselineCount: Int? = null,
    @SerialName("current_count") val currentCount: Int? = null,
    @SerialName("detail") val detail: String? = null
)
