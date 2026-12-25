package com.jefferyforbes.flowdebugger.faults

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Serializable representation of an HTTP route fault override persisted across process restarts.
 */
@Serializable
data class PersistedHttpFaultOverride(
    @SerialName("status_code") val statusCode: Int,
    @SerialName("delay_ms") val delayMs: Long = 0L,
    @SerialName("body") val body: String? = null
)
