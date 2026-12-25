package com.jefferyforbes.flowdebugger.faults

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Serializable snapshot of [FaultRegistry] persisted for cold-start fault injection tests.
 */
@Serializable
data class PersistedFaultSnapshot(
    @SerialName("clock_offset_ms") val clockOffsetMs: Long = 0L,
    @SerialName("offline_mode") val offlineMode: Boolean = false,
    @SerialName("http_overrides") val httpOverrides: Map<String, PersistedHttpFaultOverride> = emptyMap(),
    @SerialName("consume_once") val consumeOnce: Boolean = false
)
