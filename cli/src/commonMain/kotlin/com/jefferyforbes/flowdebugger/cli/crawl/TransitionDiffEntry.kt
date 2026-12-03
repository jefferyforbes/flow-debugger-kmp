package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Transition-level diff entry representing a lost, no-op, failed, or newly terminal navigation edge.
 */
@Serializable
data class TransitionDiffEntry(
    @SerialName("from_hash") val fromHash: String,
    @SerialName("to_hash") val toHash: String? = null,
    @SerialName("from_activity") val fromActivity: String = "",
    @SerialName("action_type") val actionType: String,
    @SerialName("target_element_id") val targetElementId: String,
    @SerialName("target_element_key") val targetElementKey: String? = null,
    @SerialName("reason") val reason: String
)
