package com.jefferyforbes.flowdebugger.ui

import com.jefferyforbes.flowdebugger.controller.JourneyRecorderController
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.ViewInspection

/**
 * Resolves the deepest UI element under a tap point in `dp` coordinates inside
 * [FlowDebuggerGeometryOverlay].
 */
internal object GeometryHitResolver {

    fun findElementAtDp(
        report: LayoutAuditReport,
        xDp: Float,
        yDp: Float
    ): JourneyRecorderController.SelectedInspectionItem? {
        val interactiveMatch = pickSmallestContainingTouchTarget(report.interactiveElements, xDp, yDp)
        if (interactiveMatch != null) {
            return buildFromTouchTarget(interactiveMatch, report)
        }
        val viewMatch = pickSmallestContainingView(report.views, xDp, yDp) ?: return null
        return buildFromView(viewMatch, report)
    }

    private fun pickSmallestContainingTouchTarget(
        elements: List<TouchTargetViolation>,
        xDp: Float,
        yDp: Float
    ): TouchTargetViolation? = elements
        .filter { elem -> elem.boundsDp?.let { containsPoint(it, xDp, yDp) } == true }
        .minByOrNull { elem -> areaDp(elem.boundsDp!!) }

    private fun pickSmallestContainingView(
        views: List<ViewInspection>,
        xDp: Float,
        yDp: Float
    ): ViewInspection? = views
        .filter { containsPoint(it.boundsDp, xDp, yDp) }
        .minByOrNull { areaDp(it.boundsDp) }

    private fun buildFromTouchTarget(
        elem: TouchTargetViolation,
        report: LayoutAuditReport
    ): JourneyRecorderController.SelectedInspectionItem {
        val bounds = elem.boundsDp ?: ComponentBounds(0, 0, elem.widthDp, elem.heightDp, elem.widthDp, elem.heightDp)
        val defects = matchingDefects(report.defects, elem.id, bounds)
        return JourneyRecorderController.SelectedInspectionItem(
            elementId = elem.id,
            className = elem.className,
            boundsDp = bounds,
            widthDp = elem.widthDp,
            heightDp = elem.heightDp,
            passesThreshold = elem.passes48dp,
            thresholdDp = elem.targetThresholdDp,
            deficitDp = elem.deficitDp,
            actions = elem.actions,
            matchingDefects = defects
        )
    }

    private fun buildFromView(
        view: ViewInspection,
        report: LayoutAuditReport
    ): JourneyRecorderController.SelectedInspectionItem {
        val b = view.boundsDp
        val defects = matchingDefects(report.defects, view.id, b)
        return JourneyRecorderController.SelectedInspectionItem(
            elementId = view.id,
            className = view.className,
            boundsDp = b,
            widthDp = b.width,
            heightDp = b.height,
            passesThreshold = true,
            thresholdDp = report.targetThresholdDp,
            matchingDefects = defects
        )
    }

    private fun matchingDefects(
        defects: List<LayoutDefect>,
        elementId: String,
        bounds: ComponentBounds
    ): List<LayoutDefect> = defects.filter { it.elementId == elementId || it.boundsDp == bounds }

    private fun containsPoint(b: ComponentBounds, xDp: Float, yDp: Float): Boolean =
        b.width > 0 && b.height > 0 && xDp >= b.left && xDp <= b.right && yDp >= b.top && yDp <= b.bottom

    private fun areaDp(b: ComponentBounds): Long = b.width.toLong() * b.height.toLong()
}
