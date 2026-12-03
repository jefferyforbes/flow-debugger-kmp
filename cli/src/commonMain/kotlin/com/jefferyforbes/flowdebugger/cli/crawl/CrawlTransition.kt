package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Directed action edge connecting two UI states in the crawled state graph.
 */
@Serializable
data class CrawlTransition(
    @SerialName("from_hash") val fromHash: String,
    @SerialName("to_hash") val toHash: String,
    @SerialName("action_type") val actionType: String,
    @SerialName("target_element_id") val targetElementId: String,
    @SerialName("input_value") val inputValue: String? = null,
    @SerialName("timestamp_ms") val timestampMs: Long = 0L,
    @SerialName("target_element_key") val targetElementKey: String? = null
)
