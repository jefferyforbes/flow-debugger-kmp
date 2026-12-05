package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Structured diff between a baseline crawl state graph and a current crawl execution.
 */
@Serializable
data class CrawlBaselineDiffResult(
    @SerialName("unreachable_screens") val unreachableScreens: List<ScreenDiffEntry> = emptyList(),
    @SerialName("dead_end_transitions") val deadEndTransitions: List<TransitionDiffEntry> = emptyList(),
    @SerialName("new_violations") val newViolations: List<ViolationDiffEntry> = emptyList(),
    @SerialName("fixed_violations") val fixedViolations: List<ViolationDiffEntry> = emptyList(),
    @SerialName("new_screens") val newScreens: List<ScreenDiffEntry> = emptyList(),
    @SerialName("unchanged_screens_count") val unchangedScreensCount: Int = 0,
    @SerialName("structurally_matched_screens_count") val structurallyMatchedScreensCount: Int = 0,
    @SerialName("has_regressions") val hasRegressions: Boolean = false
)
