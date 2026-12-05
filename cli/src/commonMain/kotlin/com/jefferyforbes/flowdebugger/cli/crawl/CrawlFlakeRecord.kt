package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Records a transient transition failure encountered during autonomous crawling and its
 * quarantine/recovery outcome after bounded retry settlement.
 */
@Serializable
data class CrawlFlakeRecord(
    @SerialName("from_hash") val fromHash: String = "",
    @SerialName("to_hash") val toHash: String = "",
    @SerialName("activity") val activity: String = "",
    @SerialName("action_type") val actionType: String = "",
    @SerialName("target_element_id") val targetElementId: String = "",
    @SerialName("target_element_key") val targetElementKey: String? = null,
    @SerialName("failure_reason") val failureReason: String = "",
    @SerialName("attempt_count") val attemptCount: Int = 2,
    @SerialName("recovered") val recovered: Boolean = true,
    @SerialName("detail") val detail: String? = null
)
