package com.jefferyforbes.flowdebugger.diagnostics

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class DiagnosticsReport(
    val healthy: Boolean,
    @SerialName("active_screen") val activeScreen: String,
    @SerialName("failed_errors") val failedErrors: Int,
    @SerialName("failed_warnings") val failedWarnings: Int,
    @SerialName("failed_http_count") val failedHttpCount: Int,
    @SerialName("exception_count") val exceptionCount: Int,
    val checks: List<DiagnosticCheckResult>
)
