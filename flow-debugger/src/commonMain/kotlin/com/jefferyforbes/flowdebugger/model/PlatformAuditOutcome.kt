package com.jefferyforbes.flowdebugger.model

/**
 * Typed outcome of invoking platform layout auditing.
 */
sealed interface PlatformAuditOutcome {
    /** Audit succeeded and produced a [report] and serialized [rawJson]. */
    data class Supported(
        val report: LayoutAuditReport,
        val rawJson: String
    ) : PlatformAuditOutcome

    /** Platform target does not support runtime layout auditing. */
    data class Unsupported(
        val capabilities: PlatformCapabilities,
        val reason: String,
        val rawJson: String
    ) : PlatformAuditOutcome

    /** Audit failed due to missing active window/activity or runtime error. */
    data class Error(
        val reason: String,
        val rawJson: String
    ) : PlatformAuditOutcome
}
