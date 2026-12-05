package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Self-contained manifest written to `bundle.json` describing how to inspect and replay a crawl failure.
 */
@Serializable
data class ReproducerBundleManifest(
    @SerialName("id") val id: String,
    @SerialName("reason") val reason: ReproducerReason,
    @SerialName("failing_state_hash") val failingStateHash: String,
    @SerialName("failing_activity") val failingActivity: String = "",
    @SerialName("target_package") val targetPackage: String,
    @SerialName("step_count") val stepCount: Int,
    @SerialName("error_message") val errorMessage: String? = null,
    @SerialName("capture_annotated") val captureAnnotated: Boolean = false,
    @SerialName("replay_command") val replayCommand: String,
    @SerialName("files") val files: ReproducerBundleFiles = ReproducerBundleFiles()
)
