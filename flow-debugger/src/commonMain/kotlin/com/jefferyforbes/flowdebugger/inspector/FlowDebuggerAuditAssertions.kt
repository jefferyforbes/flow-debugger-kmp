package com.jefferyforbes.flowdebugger.inspector

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect

/**
 * Cross-platform Compose Multiplatform audit and assertion entry points usable in both
 * runtime hosts and `commonTest` (`runComposeUiTest`) suites.
 */
object FlowDebuggerAuditAssertions {

    fun registerSemanticsOwner(key: Any, owner: SemanticsOwner) {
        ComposeSemanticsRegistry.registerOwner(key, owner)
    }

    fun unregisterSemanticsOwner(key: Any) {
        ComposeSemanticsRegistry.unregisterOwner(key)
    }

    fun auditSemanticsNode(
        rootNode: SemanticsNode,
        minTouchTargetDp: Int = 48,
        activityName: String = "ComposeTestScreen",
        densityOverride: Float? = null
    ): LayoutAuditReport = ComposeSemanticsTreeAuditor.auditRootNodes(
        roots = listOf(rootNode),
        minTouchTargetDp = minTouchTargetDp,
        activityName = activityName,
        densityOverride = densityOverride
    )

    fun auditSemanticsOwner(
        owner: SemanticsOwner,
        minTouchTargetDp: Int = 48,
        activityName: String = "ComposeTestScreen",
        densityOverride: Float? = null
    ): LayoutAuditReport = ComposeSemanticsTreeAuditor.auditOwners(
        owners = listOf(owner),
        minTouchTargetDp = minTouchTargetDp,
        activityName = activityName,
        densityOverride = densityOverride
    )

    fun assertNoTouchTargetViolations(report: LayoutAuditReport) {
        val failing = report.interactiveElements.filter { !it.passes48dp }
        if (failing.isEmpty()) return
        val details = failing.joinToString(separator = "\n") { element ->
            val remediation = element.suggestedRemediation?.let { " -> $it" }.orEmpty()
            " - ${element.id} (${element.className}): ${element.widthDp}x${element.heightDp}dp < ${element.targetThresholdDp}dp$remediation"
        }
        throw AssertionError(
            "Expected 0 touch target violations (< ${report.targetThresholdDp}dp) on '${report.activityName}', " +
                "but found ${failing.size}:\n$details"
        )
    }

    fun assertNoLayoutDefects(
        report: LayoutAuditReport,
        severities: Set<LayoutDefect.Severity> = setOf(LayoutDefect.Severity.ERROR)
    ) {
        val matching = report.defects.filter { it.severity in severities }
        if (matching.isEmpty()) return
        val details = matching.joinToString(separator = "\n") { defect ->
            val path = defect.nodePath?.let { " [$it]" }.orEmpty()
            " - [${defect.severity}/${defect.type}] ${defect.elementId}$path: ${defect.message}"
        }
        throw AssertionError(
            "Expected 0 layout defects (${severities.joinToString()}) on '${report.activityName}', " +
                "but found ${matching.size}:\n$details"
        )
    }

    fun assertScreenPassesAudit(
        rootNode: SemanticsNode,
        minTouchTargetDp: Int = 48,
        activityName: String = "ComposeTestScreen",
        failOnDefectSeverities: Set<LayoutDefect.Severity> = setOf(LayoutDefect.Severity.ERROR)
    ): LayoutAuditReport {
        val report = auditSemanticsNode(
            rootNode = rootNode,
            minTouchTargetDp = minTouchTargetDp,
            activityName = activityName
        )
        assertNoTouchTargetViolations(report)
        assertNoLayoutDefects(report, severities = failOnDefectSeverities)
        return report
    }

    fun assertRegisteredScreensPass(
        minTouchTargetDp: Int = 48,
        activityName: String = "RegisteredComposeScreens",
        densityOverride: Float? = null,
        failOnDefectSeverities: Set<LayoutDefect.Severity> = setOf(LayoutDefect.Severity.ERROR)
    ): LayoutAuditReport {
        val owners = ComposeSemanticsRegistry.snapshotOwners()
        check(owners.isNotEmpty()) {
            "Expected at least one registered SemanticsOwner in ComposeSemanticsRegistry for '$activityName'."
        }
        val report = ComposeSemanticsTreeAuditor.auditOwners(
            owners = owners,
            minTouchTargetDp = minTouchTargetDp,
            activityName = activityName,
            densityOverride = densityOverride
        )
        assertNoTouchTargetViolations(report)
        assertNoLayoutDefects(report, severities = failOnDefectSeverities)
        return report
    }
}
