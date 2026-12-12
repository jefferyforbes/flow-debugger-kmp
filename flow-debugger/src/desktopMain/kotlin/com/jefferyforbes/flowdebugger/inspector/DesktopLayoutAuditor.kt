package com.jefferyforbes.flowdebugger.inspector

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.semantics.SemanticsOwner
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.SpacingInsets
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.ViewInspection
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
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
 * Inspects AWT/Swing component trees and Compose Multiplatform [SemanticsOwner] trees on Desktop JVM,
 * evaluating interactive hit targets (default 24dp) and layout defects.
 */
object DesktopLayoutAuditor {

    internal const val DEFAULT_MIN_TOUCH_TARGET_DP = 24
    private const val MAX_INSPECTION_DEPTH = 48
    private const val MAX_INSPECTED_NODES = 1500
    private const val MAX_BREADCRUMB_HOPS = 6

    private class TraversalState(
        val scale: Float,
        val threshold: Int,
        val collector: ComposeSemanticsTreeAuditor.AuditCollector = ComposeSemanticsTreeAuditor.AuditCollector(),
        val discoveredOwners: LinkedHashSet<SemanticsOwner> = linkedSetOf(),
        val breadcrumbs: ArrayDeque<String> = ArrayDeque(),
        var orderCounter: Int = 0
    )

    fun audit(
        root: Component? = null,
        minTouchTargetDp: Int = DEFAULT_MIN_TOUCH_TARGET_DP
    ): LayoutAuditReport {
        val threshold = minTouchTargetDp.coerceAtLeast(1)
        val resolvedRoot = root ?: findActiveWindow()
        val registryOwners = ComposeSemanticsRegistry.snapshotOwners()

        if (resolvedRoot == null) {
            if (registryOwners.isNotEmpty()) {
                return ComposeSemanticsTreeAuditor.auditOwners(
                    owners = registryOwners,
                    minTouchTargetDp = threshold,
                    activityName = "DesktopComposeHost"
                )
            }
            return emptyHeadlessReport(threshold)
        }

        val scale = resolveScale(resolvedRoot)
        val state = TraversalState(scale = scale, threshold = threshold)
        traverse(resolvedRoot, offsetX = 0, offsetY = 0, depth = 0, parentKey = -1, state = state)
        state.discoveredOwners.addAll(registryOwners)

        val composeCollector = state.collector
        val screenWidthDp = toDp(resolvedRoot.width, scale)
        val screenHeightDp = toDp(resolvedRoot.height, scale)
        val screenTitle = resolveScreenTitle(resolvedRoot)
        val windowLayers = collectDesktopWindowLayers(
            state = state,
            screenWidthDp = screenWidthDp,
            screenHeightDp = screenHeightDp,
            screenTitle = screenTitle
        )
        val capabilities = buildCapabilities(
            hasCompose = state.discoveredOwners.isNotEmpty(),
            hasMultipleWindows = windowLayers.size > 1
        )
        val defects = LayoutDefectDetector.detect(
            nodes = composeCollector.defectNodes,
            screenWidthDp = screenWidthDp,
            screenHeightDp = screenHeightDp,
            capabilities = capabilities
        )
        val auditSource = if (state.discoveredOwners.isNotEmpty()) {
            "flow-debugger-desktop-compose"
        } else {
            "flow-debugger-desktop-awt"
        }

        return LayoutAuditReport(
            activityName = screenTitle,
            density = scale,
            screenWidthDp = screenWidthDp,
            screenHeightDp = screenHeightDp,
            targetThresholdDp = threshold,
            touchTargetViolationsCount = composeCollector.violationsCount,
            totalInteractiveElements = composeCollector.interactive.size,
            totalViewsInspected = composeCollector.views.size,
            interactiveElements = composeCollector.interactive,
            views = composeCollector.views,
            schemaVersion = 2,
            auditSource = auditSource,
            capabilities = capabilities,
            defects = defects,
            layoutIssuesCount = defects.size,
            windows = windowLayers
        )
    }

    private fun collectDesktopWindowLayers(
        state: TraversalState,
        screenWidthDp: Int,
        screenHeightDp: Int,
        screenTitle: String
    ): List<WindowLayerInfo> {
        val owners = state.discoveredOwners
        val layers = ArrayList<WindowLayerInfo>(owners.size + 1)
        layers.add(
            WindowLayerInfo(
                windowId = 0,
                layer = WindowLayerInfo.WindowLayer.PRIMARY,
                boundsDp = ComponentBounds(0, 0, screenWidthDp, screenHeightDp, screenWidthDp, screenHeightDp),
                title = screenTitle
            )
        )
        var nextDefectWindowId = 1
        for (owner in owners) {
            val rootNode = owner.unmergedRootSemanticsNode
            val resolvedLayer = ComposeSemanticsTreeAuditor.classifySemanticsRootLayer(rootNode)
            val ownerDensity = ComposeSemanticsTreeAuditor.resolveOwnerDensity(rootNode, state.scale)
            val defectWindowId = nextDefectWindowId++
            ComposeSemanticsTreeAuditor.collectInto(
                rootNode = rootNode,
                density = ownerDensity,
                minTouchTargetDp = state.threshold,
                windowId = defectWindowId,
                windowLayer = resolvedLayer,
                collector = state.collector
            )
            if (resolvedLayer != WindowLayerInfo.WindowLayer.PRIMARY) {
                val manifestWindowId = layers.size
                layers.add(
                    ComposeSemanticsTreeAuditor.buildSemanticsWindowLayerInfo(
                        rootNode = rootNode,
                        windowId = manifestWindowId,
                        layer = resolvedLayer,
                        density = ownerDensity
                    )
                )
            }
        }
        return layers
    }

    @OptIn(ExperimentalComposeUiApi::class)
    internal fun collectComposeSemanticsOwners(root: Component?): List<SemanticsOwner> {
        val owners = LinkedHashSet<SemanticsOwner>()
        if (root != null) {
            collectOwnersFromComponent(root, owners)
        }
        owners.addAll(ComposeSemanticsRegistry.snapshotOwners())
        return owners.toList()
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun collectOwnersFromComponent(component: Component, out: MutableSet<SemanticsOwner>) {
        if (!component.isVisible) return
        when (component) {
            is ComposeWindow -> out.addAll(component.semanticsOwners)
            is ComposePanel -> out.addAll(component.semanticsOwners)
        }
        if (component is Container) {
            for (child in component.components) {
                collectOwnersFromComponent(child, out)
            }
        }
    }

    private fun buildCapabilities(hasCompose: Boolean, hasMultipleWindows: Boolean): Set<HierarchyCapability> = buildSet {
        add(HierarchyCapability.CLIP_BOUNDS)
        add(HierarchyCapability.PADDING_INSETS)
        if (hasCompose) add(HierarchyCapability.COMPOSE_SEMANTICS)
        if (hasMultipleWindows) add(HierarchyCapability.MULTI_WINDOW)
    }

    private fun emptyHeadlessReport(threshold: Int): LayoutAuditReport = LayoutAuditReport(
        activityName = "DesktopHeadless",
        density = 1.0f,
        screenWidthDp = 0,
        screenHeightDp = 0,
        targetThresholdDp = threshold,
        touchTargetViolationsCount = 0,
        totalInteractiveElements = 0,
        totalViewsInspected = 0,
        schemaVersion = 2,
        auditSource = "flow-debugger-desktop-awt"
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
        parentKey: Int,
        state: TraversalState
    ) {
        if (!component.isVisible || depth > MAX_INSPECTION_DEPTH || state.collector.views.size >= MAX_INSPECTED_NODES) {
            return
        }
        collectDiscoverableComposeOwners(component, state)

        val relLeftPx = if (depth == 0) 0 else offsetX + component.x
        val relTopPx = if (depth == 0) 0 else offsetY + component.y
        val bounds = toComponentBounds(relLeftPx, relTopPx, component.width, component.height, state.scale)
        val id = resolveComponentId(component)
        val className = component.javaClass.simpleName.ifEmpty { "Component" }
        val padding = extractPadding(component, state.scale)

        val entryOrder = state.orderCounter++
        state.collector.views.add(
            ViewInspection(
                id = id,
                className = className,
                boundsDp = bounds,
                paddingDp = padding,
                windowLayer = "primary"
            )
        )
        val isInteractive = isInteractiveComponent(component) && component.isEnabled
        if (isInteractive) {
            recordInteractiveElement(component, id, className, bounds, state)
        }

        val nodeKey = state.collector.defectNodes.size + 1
        val defectIdx = appendComponentDefectNode(
            component = component,
            meta = DefectNodeMeta(id, className, bounds, depth, parentKey, entryOrder, isInteractive),
            state = state
        )
        traverseChildren(component, id, ChildContext(relLeftPx, relTopPx, depth, nodeKey), state)
        finalizeDefectExitOrder(defectIdx, state)
    }

    private class DefectNodeMeta(
        val id: String,
        val className: String,
        val bounds: ComponentBounds,
        val depth: Int,
        val parentKey: Int,
        val entryOrder: Int,
        val isInteractive: Boolean
    )

    private class ChildContext(
        val relLeftPx: Int,
        val relTopPx: Int,
        val depth: Int,
        val nodeKey: Int
    )

    @OptIn(ExperimentalComposeUiApi::class)
    private fun collectDiscoverableComposeOwners(component: Component, state: TraversalState) {
        when (component) {
            is ComposeWindow -> state.discoveredOwners.addAll(component.semanticsOwners)
            is ComposePanel -> state.discoveredOwners.addAll(component.semanticsOwners)
        }
    }

    private fun appendComponentDefectNode(
        component: Component,
        meta: DefectNodeMeta,
        state: TraversalState
    ): Int {
        if (meta.depth == 0) return -1
        val nodePath = (state.breadcrumbs.toList() + meta.id).takeLast(MAX_BREADCRUMB_HOPS).joinToString(" > ")
        val hasChildren = component is Container && component.componentCount > 0
        val editable = (component as? JTextComponent)?.isEditable == true
        val accessibleName = component.accessibleContext?.accessibleName?.takeIf { it.isNotBlank() }
        state.collector.defectNodes.add(
            LayoutDefectDetector.AuditedNodeRecord(
                id = meta.id,
                className = meta.className,
                boundsDp = meta.bounds,
                parentKey = meta.parentKey,
                windowId = 0,
                windowLayer = WindowLayerInfo.WindowLayer.PRIMARY,
                entryOrder = meta.entryOrder,
                exitOrder = meta.entryOrder + 1,
                isInteractive = meta.isInteractive,
                isEditable = editable,
                isClipped = false,
                isLeafOrInteractive = meta.isInteractive || !hasChildren,
                insideScrollable = false,
                text = extractComponentText(component),
                contentDesc = accessibleName,
                nodePath = nodePath
            )
        )
        return state.collector.defectNodes.size - 1
    }

    private fun traverseChildren(
        component: Component,
        id: String,
        ctx: ChildContext,
        state: TraversalState
    ) {
        state.breadcrumbs.addLast(id)
        if (component is Container) {
            for (child in component.components) {
                traverse(child, ctx.relLeftPx, ctx.relTopPx, ctx.depth + 1, ctx.nodeKey, state)
            }
        }
        state.breadcrumbs.removeLast()
    }

    private fun finalizeDefectExitOrder(defectIdx: Int, state: TraversalState) {
        val exitOrder = state.orderCounter++
        if (defectIdx >= 0) {
            state.collector.defectNodes[defectIdx] = state.collector.defectNodes[defectIdx].copy(exitOrder = exitOrder)
        }
    }

    private fun recordInteractiveElement(
        component: Component,
        id: String,
        className: String,
        bounds: ComponentBounds,
        state: TraversalState
    ) {
        state.collector.recordTouchTarget(
            ComposeSemanticsTreeAuditor.TouchTargetEntry(
                id = id,
                className = className,
                bounds = bounds,
                threshold = state.threshold,
                remediation = "minimumSize = Dimension(${state.threshold}, ${state.threshold})",
                isEditable = (component as? JTextComponent)?.isEditable == true,
                actions = resolveActions(component),
                windowLayer = "primary"
            )
        )
    }

    private fun extractComponentText(component: Component): String? = when (component) {
        is AbstractButton -> component.text?.takeIf { it.isNotBlank() }
        is JTextComponent -> component.text?.takeIf { it.isNotBlank() }
        else -> null
    }

    private fun isInteractiveComponent(component: Component): Boolean {
        if (isComposeOrSkikoHostComponent(component)) return false
        return component is AbstractButton ||
            component is JTextComponent ||
            component is JComboBox<*> ||
            component is JSlider ||
            component is JTabbedPane ||
            component is JSpinner ||
            component.mouseListeners.isNotEmpty()
    }

    private fun isComposeOrSkikoHostComponent(component: Component): Boolean {
        if (component is ComposePanel || component is ComposeWindow || component is ComposeDialog) return true
        val className = component.javaClass.name
        return className.startsWith("org.jetbrains.skiko.") || className.startsWith("androidx.compose.ui.")
    }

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
