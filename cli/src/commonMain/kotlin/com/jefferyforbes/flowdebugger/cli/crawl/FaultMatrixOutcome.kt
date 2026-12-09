package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Per-profile verification outcome emitted by [FaultMatrixRunner].
 */
@Serializable
data class FaultMatrixOutcome(
    @SerialName("profile") val profile: String,
    @SerialName("passed") val passed: Boolean,
    @SerialName("settled") val settled: Boolean,
    @SerialName("touch_violations_count") val touchViolationsCount: Int = 0,
    @SerialName("error_defects_count") val errorDefectsCount: Int = 0,
    @SerialName("exception_events_count") val exceptionEventsCount: Int = 0,
    @SerialName("failure_reason") val failureReason: String? = null,
    @SerialName("bundle_dir") val bundleDir: String? = null
)
