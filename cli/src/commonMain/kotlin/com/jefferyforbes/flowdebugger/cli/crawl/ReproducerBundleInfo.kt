package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Summary metadata for an emitted reproducer bundle recorded in [CrawlResult].
 */
@Serializable
data class ReproducerBundleInfo(
    @SerialName("id") val id: String,
    @SerialName("reason") val reason: ReproducerReason,
    @SerialName("bundle_dir") val bundleDir: String,
    @SerialName("failing_state_hash") val failingStateHash: String,
    @SerialName("failing_activity") val failingActivity: String = "",
    @SerialName("step_count") val stepCount: Int = 0,
    @SerialName("flow_path") val flowPath: String,
    @SerialName("semantics_path") val semanticsPath: String,
    @SerialName("capture_path") val capturePath: String? = null,
    @SerialName("logs_path") val logsPath: String? = null,
    @SerialName("manifest_path") val manifestPath: String,
    @SerialName("error_summary") val errorSummary: String? = null,
    @SerialName("test_path") val testPath: String? = null
)
