package com.jefferyforbes.flowdebugger.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.ViewInspection

internal const val TAG_DESKTOP_GEOMETRY_CANVAS = "flow_debugger_desktop_geometry_canvas"

private val BoundsCyan = Color(0xFF00BCD4)
private val PaddingBlueFill = Color(0x222196F3)
private val TouchPassGreen = Color(0xFF4CAF50)
private val TouchFailRed = Color(0xFFF44336)

/**
 * Desktop wrapper composable providing keyboard shortcuts (`Cmd+M`/`Ctrl+M`, `F12`, `F2`, `Esc`),
 * layout/touch-target geometry overlays, and the shared [FlowDebuggerOverlay] drawer.
 */
@Composable
fun FlowDebuggerDesktopOverlay(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val isOpen by FlowDebuggerController.isOpen.collectAsStateWithLifecycle()
    val isLayoutBoundsEnabled by FlowDebuggerController.isLayoutBoundsEnabled.collectAsStateWithLifecycle()
    val isTouchTargetEnabled by FlowDebuggerController.isTouchTargetOverlayEnabled.collectAsStateWithLifecycle()
    val lastAuditReport by FlowDebuggerController.lastAuditReport.collectAsStateWithLifecycle()
    val minTouchTargetDp by FlowDebuggerController.minTouchTargetDp.collectAsStateWithLifecycle()

    Box(
        modifier = modifier
            .fillMaxSize()
            .onPreviewKeyEvent { handleDesktopDebuggerKeyEvent(it, isOpen) }
    ) {
        content()
        if ((isLayoutBoundsEnabled || isTouchTargetEnabled) && lastAuditReport != null) {
            DesktopGeometryOverlayCanvas(
                report = lastAuditReport!!,
                showLayoutBounds = isLayoutBoundsEnabled,
                showTouchTargets = isTouchTargetEnabled,
                minTouchTargetDp = minTouchTargetDp
            )
        }
        FlowDebuggerOverlay()
    }
}

@Composable
private fun DesktopGeometryOverlayCanvas(
    report: LayoutAuditReport,
    showLayoutBounds: Boolean,
    showTouchTargets: Boolean,
    minTouchTargetDp: Int
) {
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .testTag(TAG_DESKTOP_GEOMETRY_CANVAS)
    ) {
        val scale = report.density.takeIf { it > 0f } ?: 1.0f
        if (showLayoutBounds) {
            report.views.forEach { drawViewInspection(it, scale) }
        }
        if (showTouchTargets) {
            report.interactiveElements.forEach { drawTouchTarget(it, scale, minTouchTargetDp) }
        }
    }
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

internal fun handleDesktopDebuggerKeyEvent(event: KeyEvent, isOpen: Boolean): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    val isToggleShortcut = event.key == Key.F12 ||
        event.key == Key.F2 ||
        (event.key == Key.M && (event.isCtrlPressed || event.isMetaPressed))
    if (isToggleShortcut) {
        FlowDebuggerController.toggle()
        return true
    }
    if (event.key == Key.Escape && isOpen) {
        FlowDebuggerController.close()
        return true
    }
    return false
}
