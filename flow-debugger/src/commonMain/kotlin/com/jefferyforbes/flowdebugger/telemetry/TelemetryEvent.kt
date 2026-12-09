package com.jefferyforbes.flowdebugger.telemetry

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Structured causal telemetry event recorded inside the running app and surfaced
 * to autonomous agents via DevServer `GET /v1/events` or inline on `POST /v1/act`.
 */
@Serializable
data class TelemetryEvent(
    @SerialName("seq") val seq: Long,
    @SerialName("timestamp_ms") val timestampMs: Long,
    @SerialName("kind") val kind: TelemetryEventKind,
    @SerialName("name") val name: String,
    @SerialName("status_code") val statusCode: Int? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    @SerialName("fault_injected") val faultInjected: Boolean = false,
    @SerialName("attributes") val attributes: Map<String, String> = emptyMap()
)
