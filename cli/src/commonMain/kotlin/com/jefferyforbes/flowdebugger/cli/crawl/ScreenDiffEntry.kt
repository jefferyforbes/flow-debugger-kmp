package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Screen-level diff entry describing an unreachable, missing, or newly discovered UI state.
 */
@Serializable
data class ScreenDiffEntry(
    @SerialName("hash") val hash: String,
    @SerialName("structural_hash") val structuralHash: String = "",
    @SerialName("activity") val activity: String,
    @SerialName("environment") val environment: Map<String, String> = emptyMap(),
    @SerialName("reason") val reason: String,
    @SerialName("matched_hash") val matchedHash: String? = null,
    @SerialName("touch_target_violations_count") val touchTargetViolationsCount: Int = 0,
    @SerialName("layout_defects_count") val layoutDefectsCount: Int = 0
)
