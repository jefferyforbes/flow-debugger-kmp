package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect

/**
 * Evaluates a named configuration matrix (e.g., compact phone, tablet, RTL, and font-scale cells)
 * against [ComposeSemanticsTreeAuditor] / [LayoutAuditReport] assertions and aggregates failures
 * across every cell rather than stopping on the first violation.
 */
object ScreenMatrixAuditRunner {

    data class MatrixCell(
        val label: String,
        val minTouchTargetDp: Int = 48,
        val failOnDefectSeverities: Set<LayoutDefect.Severity> = setOf(LayoutDefect.Severity.ERROR)
    )

    data class MatrixFailure(
        val cellLabel: String,
        val report: LayoutAuditReport,
        val reason: String
    )

    fun assertMatrixPasses(
        cells: List<MatrixCell>,
        evaluator: (MatrixCell) -> LayoutAuditReport
    ): List<LayoutAuditReport> {
        require(cells.isNotEmpty()) { "Matrix evaluation requires at least one cell." }
        val reports = ArrayList<LayoutAuditReport>(cells.size)
        val failures = mutableListOf<MatrixFailure>()
        for (cell in cells) {
            val report = evaluator(cell)
            reports.add(report)
            collectCellFailure(cell, report)?.let { failures.add(it) }
        }
        if (failures.isNotEmpty()) {
            val summary = failures.joinToString(separator = "\n\n") { failure ->
                "[${failure.cellLabel}] ${failure.reason}"
            }
            throw AssertionError(
                "Layout audit matrix failed on ${failures.size}/${cells.size} configuration(s):\n\n$summary"
            )
        }
        return reports
    }

    private fun collectCellFailure(cell: MatrixCell, report: LayoutAuditReport): MatrixFailure? {
        val touchViolations = report.interactiveElements.filter { !it.passes48dp }
        val defects = report.defects.filter { it.severity in cell.failOnDefectSeverities }
        if (touchViolations.isEmpty() && defects.isEmpty()) return null
        val lines = mutableListOf<String>()
        touchViolations.forEach { v ->
            val fix = v.suggestedRemediation?.let { " -> $it" }.orEmpty()
            lines.add("TouchViolation ${v.id} (${v.className}): ${v.widthDp}x${v.heightDp}dp < ${v.targetThresholdDp}dp$fix")
        }
        defects.forEach { d ->
            lines.add("Defect[${d.severity}/${d.type}] ${d.elementId}: ${d.message}")
        }
        return MatrixFailure(cell.label, report, lines.joinToString("\n"))
    }
}
