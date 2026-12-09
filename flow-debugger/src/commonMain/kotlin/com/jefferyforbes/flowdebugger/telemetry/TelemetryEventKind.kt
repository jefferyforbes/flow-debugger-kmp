package com.jefferyforbes.flowdebugger.telemetry

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

/**
 * Category of causal runtime telemetry captured in [TelemetryRingBuffer].
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
enum class TelemetryEventKind {
    @JsonNames("HTTP", "http")
    @SerialName("http")
    Http,

    @JsonNames("EXCEPTION", "exception")
    @SerialName("exception")
    Exception,

    @JsonNames("NAVIGATION", "navigation")
    @SerialName("navigation")
    Navigation,

    @JsonNames("FRAME_METRICS", "frame_metrics")
    @SerialName("frame_metrics")
    FrameMetrics,

    @JsonNames("BREADCRUMB", "breadcrumb")
    @SerialName("breadcrumb")
    Breadcrumb
}
