package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.SpacingInsets
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.ViewInspection
import java.awt.Component
import java.awt.Container
import java.awt.Dialog
import java.awt.Frame
import java.awt.HeadlessException
import java.awt.Insets
import java.awt.Window
import javax.swing.AbstractButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JSlider
import javax.swing.JSpinner
import javax.swing.JTabbedPane
import javax.swing.text.JTextComponent
import kotlin.math.roundToInt

/**
 * Inspects AWT/Swing component trees on Desktop JVM and evaluates interactive hit targets
 * against the desktop touch/pointer threshold (default 24dp).
 */
object DesktopLayoutAuditor {

    internal const val DEFAULT_MIN_TOUCH_TARGET_DP = 24
    private const val MAX_INSPECTION_DEPTH = 48
    private const val MAX_INSPECTED_NODES = 1500

    private data class TraversalStats(
        val views: MutableList<ViewInspection> = mutableListOf(),
        val interactive: MutableList<TouchTargetViolation> = mutableListOf(),
        var violationsCount: Int = 0
    )

    fun audit(
        root: Component? = null,
        minTouchTargetDp: Int = DEFAULT_MIN_TOUCH_TARGET_DP
    ): LayoutAuditReport {
        val threshold = minTouchTargetDp.coerceAtLeast(1)
        val resolvedRoot = root ?: findActiveWindow()
            ?: return emptyHeadlessReport(threshold)
        val scale = resolveScale(resolvedRoot)
        val stats = TraversalStats()
        traverse(resolvedRoot, offsetX = 0, offsetY = 0, depth = 0, scale = scale, threshold = threshold, stats = stats)
        return LayoutAuditReport(
            activityName = resolveScreenTitle(resolvedRoot),
            density = scale,
            screenWidthDp = toDp(resolvedRoot.width, scale),
            screenHeightDp = toDp(resolvedRoot.height, scale),
            targetThresholdDp = threshold,
            touchTargetViolationsCount = stats.violationsCount,
            totalInteractiveElements = stats.interactive.size,
            totalViewsInspected = stats.views.size,
            interactiveElements = stats.interactive,
            views = stats.views
        )
    }

    private fun emptyHeadlessReport(threshold: Int): LayoutAuditReport = LayoutAuditReport(
        activityName = "DesktopHeadless",
        density = 1.0f,
        screenWidthDp = 0,
        screenHeightDp = 0,
        targetThresholdDp = threshold,
        touchTargetViolationsCount = 0,
        totalInteractiveElements = 0,
        totalViewsInspected = 0
    )

    internal fun findActiveWindow(): Window? {
        val windows = try {
            Window.getWindows()
        } catch (_: HeadlessException) {
            return null
        }
        return windows.firstOrNull { it.isShowing && it.isActive }
            ?: windows.firstOrNull { it.isShowing && it.isVisible }
    }

    private fun traverse(
        component: Component,
        offsetX: Int,
        offsetY: Int,
        depth: Int,
        scale: Float,
        threshold: Int,
        stats: TraversalStats
    ) {
        if (!component.isVisible || depth > MAX_INSPECTION_DEPTH || stats.views.size >= MAX_INSPECTED_NODES) {
            return
        }
        val relLeftPx = if (depth == 0) 0 else offsetX + component.x
        val relTopPx = if (depth == 0) 0 else offsetY + component.y
        val bounds = toComponentBounds(relLeftPx, relTopPx, component.width, component.height, scale)
        val id = resolveComponentId(component)
        val className = component.javaClass.simpleName.ifEmpty { "Component" }
        val padding = extractPadding(component, scale)

        stats.views.add(ViewInspection(id = id, className = className, boundsDp = bounds, paddingDp = padding))
        recordInteractiveIfApplicable(component, id, className, bounds, threshold, stats)

        if (component is Container) {
            for (child in component.components) {
                traverse(child, relLeftPx, relTopPx, depth + 1, scale, threshold, stats)
            }
        }
    }

    private fun recordInteractiveIfApplicable(
        component: Component,
        id: String,
        className: String,
        bounds: ComponentBounds,
        threshold: Int,
        stats: TraversalStats
    ) {
        if (!isInteractiveComponent(component) || !component.isEnabled) return
        val passes = bounds.width >= threshold && bounds.height >= threshold
        if (!passes) stats.violationsCount++
        val deficit = if (passes) null else DeficitDp(
            widthDeficit = (threshold - bounds.width).coerceAtLeast(0),
            heightDeficit = (threshold - bounds.height).coerceAtLeast(0)
        )
        val remediation = if (passes) null else "minimumSize = Dimension($threshold, $threshold)"
        stats.interactive.add(
            TouchTargetViolation(
                id = id,
                className = className,
                widthDp = bounds.width,
                heightDp = bounds.height,
                passes48dp = passes,
                targetThresholdDp = threshold,
                deficitDp = deficit,
                suggestedRemediation = remediation,
                boundsDp = bounds,
                isEditable = (component as? JTextComponent)?.isEditable == true,
                actions = resolveActions(component)
            )
        )
    }

    private fun isInteractiveComponent(component: Component): Boolean =
        component is AbstractButton ||
            component is JTextComponent ||
            component is JComboBox<*> ||
            component is JSlider ||
            component is JTabbedPane ||
            component is JSpinner ||
            component.mouseListeners.isNotEmpty()

    private fun resolveActions(component: Component): List<String> = when (component) {
        is JTextComponent -> listOf("click", "edit")
        is JComboBox<*>, is JSlider, is JTabbedPane, is JSpinner -> listOf("click", "select")
        else -> listOf("click")
    }

    private fun resolveScale(component: Component): Float {
        val scale = component.graphicsConfiguration?.defaultTransform?.scaleX?.toFloat()
        return if (scale != null && scale.isFinite() && scale > 0f) scale else 1.0f
    }

    private fun resolveScreenTitle(component: Component): String {
        val windowTitle = when (component) {
            is Frame -> component.title
            is Dialog -> component.title
            else -> null
        }
        return windowTitle?.takeIf { it.isNotBlank() }
            ?: component.name?.takeIf { it.isNotBlank() }
            ?: component.javaClass.simpleName.ifEmpty { "DesktopWindow" }
    }

    private fun resolveComponentId(component: Component): String =
        component.name?.takeIf { it.isNotBlank() }
            ?: component.accessibleContext?.accessibleName?.takeIf { it.isNotBlank() }
            ?: component.javaClass.simpleName.ifEmpty { "Component" }

    private fun extractPadding(component: Component, scale: Float): SpacingInsets {
        val insets: Insets = when (component) {
            is JComponent -> component.insets
            is Container -> component.insets
            else -> return SpacingInsets()
        }
        return SpacingInsets(
            left = toDp(insets.left, scale),
            top = toDp(insets.top, scale),
            right = toDp(insets.right, scale),
            bottom = toDp(insets.bottom, scale)
        )
    }

    private fun toComponentBounds(leftPx: Int, topPx: Int, widthPx: Int, heightPx: Int, scale: Float): ComponentBounds {
        val left = toDp(leftPx, scale)
        val top = toDp(topPx, scale)
        val width = toDp(widthPx.coerceAtLeast(0), scale)
        val height = toDp(heightPx.coerceAtLeast(0), scale)
        return ComponentBounds(
            left = left,
            top = top,
            right = left + width,
            bottom = top + height,
            width = width,
            height = height
        )
    }

    private fun toDp(px: Int, scale: Float): Int = (px / scale).roundToInt()
}
