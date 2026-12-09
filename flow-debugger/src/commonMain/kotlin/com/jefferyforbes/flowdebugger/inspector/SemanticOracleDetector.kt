package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.SemanticScreenSnapshot
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEvent
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind

/**
 * Zero-config semantic UX and copy oracles evaluated automatically on audited screens
 * and post-action states (leaked format placeholders, dead taps, and stuck spinners).
 */
internal object SemanticOracleDetector {

    private val STANDALONE_NULL_REGEX = Regex("""(?<![A-Za-z0-9_])(null|undefined)(?![A-Za-z0-9_])""")
    private val STANDALONE_NAN_REGEX = Regex("""(?<![A-Za-z0-9_])NaN(?![A-Za-z0-9_])""")
    private val FORMAT_SPECIFIER_REGEX = Regex("""(%\d+\$[sdfox]|%[sdfox](?![A-Za-z])|\{\d+\})""")
    private val EXCEPTION_LEAK_REGEX = Regex("""\b[A-Z][A-Za-z0-9_]*(Exception|Error):""")

    private val LOADING_TOKENS = listOf("progress", "spinner", "loading", "shimmer")

    fun findLeakedPlaceholder(text: String?): String? {
        val trimmed = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        STANDALONE_NAN_REGEX.find(trimmed)?.let { return "raw 'NaN' token" }
        STANDALONE_NULL_REGEX.find(trimmed)?.let { return "raw '${it.value}' token" }
        FORMAT_SPECIFIER_REGEX.find(trimmed)?.let { return "unformatted placeholder '${it.value}'" }
        EXCEPTION_LEAK_REGEX.find(trimmed)?.let { return "raw exception '${it.value}'" }
        return null
    }

    fun detectLeakedPlaceholderDefect(node: LayoutDefectDetector.AuditedNodeRecord): LayoutDefect? {
        val reason = findLeakedPlaceholder(node.text) ?: return null
        return LayoutDefect(
            type = LayoutDefectType.LEAKED_PLACEHOLDER,
            severity = LayoutDefect.Severity.ERROR,
            elementId = node.id,
            nodePath = node.nodePath,
            boundsDp = node.boundsDp,
            windowLayer = node.windowLayer.name.lowercase(),
            message = "Visible text on '${node.id}' contains $reason",
            suggestedRemediation = "Handle null/missing values and format string placeholders before rendering"
        )
    }

    fun detectDeadTap(
        stepType: StepType,
        targetId: String,
        beforeFingerprint: String,
        afterFingerprint: String,
        events: List<TelemetryEvent>
    ): SemanticScreenSnapshot.DefectSummary? {
        if (stepType != StepType.TAP) return null
        if (beforeFingerprint.isBlank() || beforeFingerprint != afterFingerprint) return null
        val hadSideEffect = events.any {
            it.kind == TelemetryEventKind.Http || it.kind == TelemetryEventKind.Navigation
        }
        if (hadSideEffect) return null
        return SemanticScreenSnapshot.DefectSummary(
            type = LayoutDefectType.DEAD_TAP,
            severity = LayoutDefect.Severity.WARNING,
            elementId = targetId.ifBlank { "unknown_target" },
            message = "Tap on '${targetId.ifBlank { "element" }}' produced no UI diff, navigation, or network activity"
        )
    }

    fun detectStuckLoading(
        settled: Boolean,
        snapshot: SemanticScreenSnapshot
    ): SemanticScreenSnapshot.DefectSummary? {
        if (settled) return null
        val spinner = snapshot.elements.firstOrNull { elem ->
            val combined = "${elem.id} ${elem.className} ${elem.testTag.orEmpty()} ${elem.contentDesc.orEmpty()}".lowercase()
            LOADING_TOKENS.any { token -> combined.contains(token) }
        } ?: return null
        return SemanticScreenSnapshot.DefectSummary(
            type = LayoutDefectType.STUCK_LOADING_INDICATOR,
            severity = LayoutDefect.Severity.WARNING,
            elementId = spinner.id,
            message = "Loading indicator '${spinner.id}' remained active past frame settlement timeout"
        )
    }
}
