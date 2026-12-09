package com.jefferyforbes.flowdebugger.model

import com.jefferyforbes.flowdebugger.telemetry.TelemetryEvent
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Atomic response returned by `POST /v1/act` after dispatching a [FlowStep], awaiting UI
 * frame settlement, and capturing the post-action [SemanticScreenSnapshot].
 */
@Serializable
data class ActAndSettleResult(
    @SerialName("dispatched") val dispatched: Boolean,
    @SerialName("step") val stepName: String,
    @SerialName("settled") val settled: Boolean,
    @SerialName("screen_changed") val screenChanged: Boolean,
    @SerialName("previous_fingerprint") val previousFingerprint: String,
    @SerialName("current_fingerprint") val currentFingerprint: String,
    @SerialName("added_element_ids") val addedElementIds: List<String> = emptyList(),
    @SerialName("removed_element_ids") val removedElementIds: List<String> = emptyList(),
    @SerialName("new_touch_violations_count") val newTouchViolationsCount: Int = 0,
    @SerialName("new_layout_issues_count") val newLayoutIssuesCount: Int = 0,
    @SerialName("screen") val screen: SemanticScreenSnapshot,
    @SerialName("screenshot_base64") val screenshotBase64: String? = null,
    @SerialName("screenshot_mime_type") val screenshotMimeType: String? = null,
    @SerialName("settle_duration_ms") val settleDurationMs: Long? = null,
    @SerialName("events") val events: List<TelemetryEvent> = emptyList()
)
