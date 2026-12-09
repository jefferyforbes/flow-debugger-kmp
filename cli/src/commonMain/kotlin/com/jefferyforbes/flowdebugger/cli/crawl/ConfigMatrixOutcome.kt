package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Per-configuration audit outcome returned by [ConfigMatrixSweeper].
 */
@Serializable
data class ConfigMatrixOutcome(
    @SerialName("cell") val cell: String,
    @SerialName("passed") val passed: Boolean,
    @SerialName("touch_violations_count") val touchViolationsCount: Int = 0,
    @SerialName("error_defects_count") val errorDefectsCount: Int = 0,
    @SerialName("failure_reason") val failureReason: String? = null
)
