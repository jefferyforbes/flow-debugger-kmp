package com.jefferyforbes.flowdebugger.diagnostics

import kotlinx.serialization.Serializable

@Serializable
data class DiagnosticCheckResult(
    val id: String,
    val passed: Boolean,
    val severity: DiagnosticSeverity = DiagnosticSeverity.Error,
    val summary: String,
    val attributes: Map<String, String> = emptyMap()
)
