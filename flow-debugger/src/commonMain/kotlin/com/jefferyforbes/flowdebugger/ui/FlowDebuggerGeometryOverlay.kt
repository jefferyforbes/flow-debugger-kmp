package com.jefferyforbes.flowdebugger.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.ViewInspection

internal const val TAG_GEOMETRY_OVERLAY_CANVAS = "flow_debugger_desktop_geometry_canvas"

private val BoundsCyan = Color(0xFF00BCD4)
private val PaddingBlueFill = Color(0x222196F3)
private val TouchPassGreen = Color(0xFF4CAF50)
private val TouchFailRed = Color(0xFFF44336)
private val DefectOrange = Color(0xFFFF9800)
private val A11yDefectPurple = Color(0xFF9C27B0)
private val SelectionBlue = Color(0xFF00539F)

/**
 * Shared Compose Multiplatform geometry overlay rendering layout bounding boxes, padding insets,
 * layout defect highlights, pass/fail touch-target indicators, and interactive element picking.
 */
@Composable
internal fun FlowDebuggerGeometryOverlay(
    report: LayoutAuditReport,
    showLayoutBounds: Boolean,
    showTouchTargets: Boolean,
    minTouchTargetDp: Int,
    modifier: Modifier = Modifier,
    selectedBoundsDp: ComponentBounds? = null,
    inspectModeEnabled: Boolean = false,
    onInspectTap: ((Float, Float) -> Unit)? = null
) {
    Canvas(
        modifier = buildInspectOverlayModifier(modifier, report, inspectModeEnabled, onInspectTap)
            .testTag(TAG_GEOMETRY_OVERLAY_CANVAS)
            .semantics { hideFromAccessibility() }
    ) {
        val scale = resolveDrawScale(report)
        if (showLayoutBounds) {
            report.views.forEach { drawViewInspection(it, scale) }
            report.defects.forEach { drawLayoutDefect(it, scale) }
        }
        if (showTouchTargets) {
            report.interactiveElements.forEach { drawTouchTarget(it, scale, minTouchTargetDp) }
        }
        selectedBoundsDp?.let { drawSelectedHighlight(it, scale) }
    }
}

private fun buildInspectOverlayModifier(
    base: Modifier,
    report: LayoutAuditReport,
    inspectModeEnabled: Boolean,
    onInspectTap: ((Float, Float) -> Unit)?
): Modifier {
    if (!inspectModeEnabled || onInspectTap == null) return base.fillMaxSize()
    return base
        .fillMaxSize()
        .pointerInput(report, inspectModeEnabled, onInspectTap) {
            detectTapGestures { offset ->
                val scale = report.density.takeIf { it.isFinite() && it > 0f } ?: density.takeIf { it > 0f } ?: 1.0f
                onInspectTap(offset.x / scale, offset.y / scale)
            }
        }
}

private fun DrawScope.drawSelectedHighlight(bounds: ComponentBounds, scale: Float) {
    val left = bounds.left * scale
    val top = bounds.top * scale
    val width = bounds.width * scale
    val height = bounds.height * scale
    if (width <= 0f || height <= 0f) return
    drawRect(color = SelectionBlue.copy(alpha = 0.20f), topLeft = Offset(left, top), size = Size(width, height))
    drawRect(
        color = SelectionBlue,
        topLeft = Offset(left, top),
        size = Size(width, height),
        style = Stroke(width = 4f)
    )
}

private fun DrawScope.resolveDrawScale(report: LayoutAuditReport): Float {
    val reportScale = report.density.takeIf { it.isFinite() && it > 0f }
    val canvasScale = density.takeIf { it.isFinite() && it > 0f }
    return reportScale ?: canvasScale ?: 1.0f
}

private fun DrawScope.drawViewInspection(view: ViewInspection, scale: Float) {
    val bounds = view.boundsDp
    val left = bounds.left * scale
    val top = bounds.top * scale
    val width = bounds.width * scale
    val height = bounds.height * scale
    if (width <= 0f || height <= 0f) return

    val padding = view.paddingDp
    val innerLeft = left + padding.left * scale
    val innerTop = top + padding.top * scale
    val innerWidth = (width - (padding.left + padding.right) * scale).coerceAtLeast(0f)
    val innerHeight = (height - (padding.top + padding.bottom) * scale).coerceAtLeast(0f)
    if (padding.left > 0 || padding.top > 0 || padding.right > 0 || padding.bottom > 0) {
        drawRect(color = PaddingBlueFill, topLeft = Offset(left, top), size = Size(width, height))
        drawRect(
            color = BoundsCyan.copy(alpha = 0.45f),
            topLeft = Offset(innerLeft, innerTop),
            size = Size(innerWidth, innerHeight),
            style = Stroke(width = 1f)
        )
    }
    drawRect(
        color = BoundsCyan,
        topLeft = Offset(left, top),
        size = Size(width, height),
        style = Stroke(width = 1.5f)
    )
}

private fun DrawScope.drawLayoutDefect(defect: LayoutDefect, scale: Float) {
    val accent = defectColorFor(defect.type)
    val bounds = defect.boundsDp
    val left = bounds.left * scale
    val top = bounds.top * scale
    val width = bounds.width * scale
    val height = bounds.height * scale
    if (width <= 0f || height <= 0f) return

    drawRect(
        color = accent.copy(alpha = 0.14f),
        topLeft = Offset(left, top),
        size = Size(width, height)
    )
    drawRect(
        color = accent,
        topLeft = Offset(left, top),
        size = Size(width, height),
        style = Stroke(
            width = 2f,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f)
        )
    )
}

private fun defectColorFor(type: LayoutDefectType): Color = when (type) {
    LayoutDefectType.OVERLAP,
    LayoutDefectType.SIBLING_CROWDING,
    LayoutDefectType.CLIPPED,
    LayoutDefectType.OFF_SCREEN -> DefectOrange
    LayoutDefectType.MISSING_CONTENT_DESCRIPTION,
    LayoutDefectType.MISSING_SEMANTIC_ROLE_OR_STATE,
    LayoutDefectType.NESTED_CLICKABLE_TRAP,
    LayoutDefectType.TEXT_OVERFLOW,
    LayoutDefectType.LEAKED_PLACEHOLDER,
    LayoutDefectType.STUCK_LOADING_INDICATOR,
    LayoutDefectType.DEAD_TAP -> A11yDefectPurple
}

private fun DrawScope.drawTouchTarget(
    element: TouchTargetViolation,
    scale: Float,
    minTouchTargetDp: Int
) {
    val bounds = element.boundsDp ?: return
    val left = bounds.left * scale
    val top = bounds.top * scale
    val width = bounds.width * scale
    val height = bounds.height * scale
    if (width <= 0f || height <= 0f) return

    val threshold = minTouchTargetDp.coerceAtLeast(1)
    val passes = element.widthDp >= threshold && element.heightDp >= threshold
    val strokeColor = if (passes) TouchPassGreen else TouchFailRed
    drawRect(
        color = strokeColor.copy(alpha = 0.16f),
        topLeft = Offset(left, top),
        size = Size(width, height)
    )
    drawRect(
        color = strokeColor,
        topLeft = Offset(left, top),
        size = Size(width, height),
        style = Stroke(width = 2.5f)
    )
}
