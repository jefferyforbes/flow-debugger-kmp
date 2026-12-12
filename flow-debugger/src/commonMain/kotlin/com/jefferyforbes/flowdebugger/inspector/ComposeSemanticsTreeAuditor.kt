package com.jefferyforbes.flowdebugger.inspector

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.SpacingInsets
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.ViewInspection
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerTextOverflowKey
import kotlin.math.roundToInt

/**
 * Pure Compose Multiplatform semantics tree auditor operating directly on [SemanticsOwner]
 * and [SemanticsNode] across Android, iOS, and Desktop without reflection.
 */
internal object ComposeSemanticsTreeAuditor {

    private const val MAX_INSPECTION_DEPTH = 48
    private const val MAX_INSPECTED_NODES = 1500
    private const val MAX_LABEL_DEPTH = 6
    private const val MAX_LABEL_NODES = 32
    private const val MAX_LABEL_CHARS = 128
    private const val MAX_BREADCRUMB_HOPS = 6
    private const val CLIP_TOLERANCE_PX = 2f
    private const val REDACTED_SECRET = "[REDACTED]"

    private val DEBUGGER_TAG_PREFIXES = listOf(
        "TAG_FLOW_DEBUGGER",
        "TAG_TOUCH_TARGET",
        "TAG_LAYOUT_BOUNDS",
        "flow_debugger_"
    )

    internal class TouchTargetEntry(
        val id: String,
        val className: String,
        val bounds: ComponentBounds,
        val threshold: Int,
        val remediation: String,
        val isEditable: Boolean = false,
        val actions: List<String> = emptyList(),
        val nodePath: String? = null,
        val contentDesc: String? = null,
        val text: String? = null,
        val testTag: String? = null,
        val windowLayer: String? = null
    )

    internal class AuditCollector(
        val views: MutableList<ViewInspection> = mutableListOf(),
        val interactive: MutableList<TouchTargetViolation> = mutableListOf(),
        val defectNodes: MutableList<LayoutDefectDetector.AuditedNodeRecord> = mutableListOf(),
        var violationsCount: Int = 0
    ) {
        fun recordTouchTarget(entry: TouchTargetEntry) {
            val bounds = entry.bounds
            val passes = bounds.width >= entry.threshold && bounds.height >= entry.threshold
            if (!passes) violationsCount++
            val deficit = if (passes) null else DeficitDp(
                widthDeficit = (entry.threshold - bounds.width).coerceAtLeast(0),
                heightDeficit = (entry.threshold - bounds.height).coerceAtLeast(0)
            )
            interactive.add(
                TouchTargetViolation(
                    id = entry.id,
                    className = entry.className,
                    widthDp = bounds.width,
                    heightDp = bounds.height,
                    passes48dp = passes,
                    targetThresholdDp = entry.threshold,
                    deficitDp = deficit,
                    suggestedRemediation = if (passes) null else entry.remediation,
                    boundsDp = bounds,
                    isEditable = entry.isEditable,
                    actions = entry.actions,
                    nodePath = entry.nodePath,
                    contentDesc = entry.contentDesc,
                    text = entry.text,
                    testTag = entry.testTag,
                    windowLayer = entry.windowLayer
                )
            )
        }
    }

    private class DefectRecordInput(
        val node: SemanticsNode,
        val config: SemanticsConfiguration,
        val nodeId: String,
        val className: String,
        val visualBox: Rect,
        val visualBoundsDp: ComponentBounds,
        val scope: TraversalScope,
        val entryOrder: Int,
        val isInteractive: Boolean,
        val isEditable: Boolean,
        val isPassword: Boolean
    )

    private class TraversalState(
        val density: Float,
        val threshold: Int,
        val windowId: Int,
        val windowLayer: WindowLayerInfo.WindowLayer,
        val collector: AuditCollector,
        val windowOffsetX: Float = 0f,
        val windowOffsetY: Float = 0f,
        val visitedIds: MutableSet<Int> = mutableSetOf(),
        val breadcrumbs: ArrayDeque<String> = ArrayDeque(),
        var orderCounter: Int = 0
    )

    private class TraversalScope(
        val parentKey: Int,
        val isRoot: Boolean,
        val depth: Int,
        val clipBoundsPx: Rect?,
        val insideScrollable: Boolean,
        val hasClickableAncestor: Boolean = false
    )

    private class DescendantLabelState(
        val visitedIds: MutableSet<Int> = mutableSetOf(),
        val parts: LinkedHashSet<String> = linkedSetOf(),
        var visitedCount: Int = 0,
        var charCount: Int = 0
    )

    fun auditOwners(
        owners: List<SemanticsOwner>,
        minTouchTargetDp: Int,
        activityName: String = "ComposeScreen",
        densityOverride: Float? = null,
        windowLayer: WindowLayerInfo.WindowLayer = WindowLayerInfo.WindowLayer.PRIMARY
    ): LayoutAuditReport {
        val roots = owners.map { it.unmergedRootSemanticsNode }
        return auditRootNodes(
            roots = roots,
            minTouchTargetDp = minTouchTargetDp,
            activityName = activityName,
            densityOverride = densityOverride,
            windowLayer = windowLayer
        )
    }

    fun auditRootNodes(
        roots: List<SemanticsNode>,
        minTouchTargetDp: Int,
        activityName: String = "ComposeScreen",
        densityOverride: Float? = null,
        windowLayer: WindowLayerInfo.WindowLayer = WindowLayerInfo.WindowLayer.PRIMARY
    ): LayoutAuditReport {
        val threshold = minTouchTargetDp.coerceAtLeast(1)
        val classifiedRoots = classifyRoots(roots, windowLayer)
        val primaryOrFirstRoot = classifiedRoots
            .firstOrNull { it.second == WindowLayerInfo.WindowLayer.PRIMARY }
            ?.first ?: roots.firstOrNull()
        val density = resolveDensity(primaryOrFirstRoot, densityOverride)
        val (screenWidthDp, screenHeightDp) = resolveScreenDimensionsDp(classifiedRoots, density)

        val collector = AuditCollector()
        val windows = ArrayList<WindowLayerInfo>(classifiedRoots.size)
        for ((index, pair) in classifiedRoots.withIndex()) {
            val (root, resolvedLayer) = pair
            collectInto(
                rootNode = root,
                density = density,
                minTouchTargetDp = threshold,
                windowId = index,
                windowLayer = resolvedLayer,
                collector = collector
            )
            windows.add(buildSemanticsWindowLayerInfo(root, index, resolvedLayer, density))
        }
        val capabilities = buildSet {
            add(HierarchyCapability.COMPOSE_SEMANTICS)
            add(HierarchyCapability.CLIP_BOUNDS)
            if (windows.size > 1) add(HierarchyCapability.MULTI_WINDOW)
        }
        val defects = LayoutDefectDetector.detect(
            nodes = collector.defectNodes,
            screenWidthDp = screenWidthDp,
            screenHeightDp = screenHeightDp,
            capabilities = capabilities
        )
        return LayoutAuditReport(
            activityName = activityName,
            density = density,
            screenWidthDp = screenWidthDp,
            screenHeightDp = screenHeightDp,
            targetThresholdDp = threshold,
            touchTargetViolationsCount = collector.violationsCount,
            totalInteractiveElements = collector.interactive.size,
            totalViewsInspected = collector.views.size,
            interactiveElements = collector.interactive,
            views = collector.views,
            schemaVersion = 2,
            auditSource = "flow-debugger-compose-kmp",
            capabilities = capabilities,
            defects = defects,
            layoutIssuesCount = defects.size,
            windows = windows
        )
    }

    private const val MAX_LAYER_PROBE_DEPTH = 4
    private const val MAX_LAYER_PROBE_NODES = 24

    private fun classifyRoots(
        roots: List<SemanticsNode>,
        explicitDefault: WindowLayerInfo.WindowLayer
    ): List<Pair<SemanticsNode, WindowLayerInfo.WindowLayer>> =
        roots.map { root ->
            root to classifySemanticsRootLayer(rootNode = root, explicitDefault = explicitDefault)
        }

    internal fun classifySemanticsRootLayer(
        rootNode: SemanticsNode,
        explicitDefault: WindowLayerInfo.WindowLayer = WindowLayerInfo.WindowLayer.PRIMARY
    ): WindowLayerInfo.WindowLayer {
        findOverlayNode(rootNode, depth = 0, remainingBudget = intArrayOf(MAX_LAYER_PROBE_NODES))?.let { return it.second }
        return explicitDefault
    }

    private fun findOverlayNode(
        node: SemanticsNode,
        depth: Int,
        remainingBudget: IntArray
    ): Pair<SemanticsNode, WindowLayerInfo.WindowLayer>? {
        if (depth > MAX_LAYER_PROBE_DEPTH || remainingBudget[0] <= 0 || !isPlacedAndAttached(node)) return null
        remainingBudget[0]--
        classifyConfigLayer(node.config)?.let { return node to it }
        for (child in node.children) {
            findOverlayNode(child, depth + 1, remainingBudget)?.let { return it }
        }
        return null
    }

    private fun isPlacedAndAttached(node: SemanticsNode): Boolean =
        node.layoutInfo.isAttached && node.layoutInfo.isPlaced

    private fun classifyConfigLayer(config: SemanticsConfiguration): WindowLayerInfo.WindowLayer? = when {
        SemanticsProperties.IsDialog in config -> WindowLayerInfo.WindowLayer.DIALOG
        SemanticsProperties.IsPopup in config -> WindowLayerInfo.WindowLayer.POPUP
        else -> null
    }

    internal fun buildSemanticsWindowLayerInfo(
        rootNode: SemanticsNode,
        windowId: Int,
        layer: WindowLayerInfo.WindowLayer,
        density: Float
    ): WindowLayerInfo {
        val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val (offX, offY) = resolveRootWindowOffsetPx(rootNode)
        val rawRect = resolveWindowLayerRectPx(rootNode, layer)
        val boundsDp = rectPxToDp(rawRect.translate(offX, offY), safeDensity)
        return WindowLayerInfo(windowId = windowId, layer = layer, boundsDp = boundsDp)
    }

    private fun resolveWindowLayerRectPx(
        rootNode: SemanticsNode,
        layer: WindowLayerInfo.WindowLayer
    ): Rect {
        val rootRect = safeRect(rootNode.boundsInRoot) ?: Rect.Zero
        if (layer == WindowLayerInfo.WindowLayer.PRIMARY) return rootRect
        val overlayNode = findOverlayNode(rootNode, depth = 0, remainingBudget = intArrayOf(MAX_LAYER_PROBE_NODES))?.first
            ?: rootNode
        return resolveTightOverlayRectPx(overlayNode, rootRect, depth = 0, remainingBudget = intArrayOf(MAX_LAYER_PROBE_NODES))
            ?: rootRect
    }

    private fun resolveTightOverlayRectPx(
        node: SemanticsNode,
        rootRect: Rect,
        depth: Int,
        remainingBudget: IntArray
    ): Rect? {
        if (remainingBudget[0] <= 0 || !canIncludeInOverlayBounds(node, depth)) return null
        remainingBudget[0]--
        val nodeRect = nonEmptyRect(node.boundsInRoot) ?: return null
        if (nodeRect != rootRect || depth >= MAX_LAYER_PROBE_DEPTH || node.children.isEmpty()) {
            return nodeRect
        }
        var union: Rect? = null
        for (child in node.children) {
            val childRect = resolveTightOverlayRectPx(child, rootRect, depth + 1, remainingBudget) ?: continue
            union = unionRects(union, childRect)
        }
        return union ?: nodeRect
    }

    private fun canIncludeInOverlayBounds(node: SemanticsNode, depth: Int): Boolean =
        isPlacedAndAttached(node) && (depth == 0 || !isExcludedNode(node.config))

    private fun nonEmptyRect(rect: Rect): Rect? =
        safeRect(rect)?.takeIf { it.width > 0f && it.height > 0f }

    private fun unionRects(a: Rect?, b: Rect): Rect =
        if (a == null) {
            b
        } else {
            Rect(
                left = minOf(a.left, b.left),
                top = minOf(a.top, b.top),
                right = maxOf(a.right, b.right),
                bottom = maxOf(a.bottom, b.bottom)
            )
        }

    internal fun resolveRootWindowOffsetPx(rootNode: SemanticsNode): Pair<Float, Float> {
        val pos = rootNode.positionInWindow
        val x = if (pos.x.isFinite()) pos.x else 0f
        val y = if (pos.y.isFinite()) pos.y else 0f
        return x to y
    }

    private fun resolveScreenDimensionsDp(
        classifiedRoots: List<Pair<SemanticsNode, WindowLayerInfo.WindowLayer>>,
        density: Float
    ): Pair<Int, Int> {
        if (classifiedRoots.isEmpty()) return 0 to 0
        val candidates = classifiedRoots
            .filter { it.second == WindowLayerInfo.WindowLayer.PRIMARY }
            .ifEmpty { classifiedRoots }
        var maxWidthPx = 0f
        var maxHeightPx = 0f
        for ((root, _) in candidates) {
            val rect = safeRect(root.boundsInRoot) ?: Rect.Zero
            val (offX, offY) = resolveRootWindowOffsetPx(root)
            val translated = rect.translate(offX, offY)
            val maxX = maxOf(rect.width, translated.right)
            val maxY = maxOf(rect.height, translated.bottom)
            if (maxX > maxWidthPx) maxWidthPx = maxX
            if (maxY > maxHeightPx) maxHeightPx = maxY
        }
        val widthDp = (maxWidthPx / density).roundToInt().coerceAtLeast(0)
        val heightDp = (maxHeightPx / density).roundToInt().coerceAtLeast(0)
        return widthDp to heightDp
    }

    fun collectInto(
        rootNode: SemanticsNode,
        density: Float,
        minTouchTargetDp: Int,
        windowId: Int = 0,
        windowLayer: WindowLayerInfo.WindowLayer = WindowLayerInfo.WindowLayer.PRIMARY,
        collector: AuditCollector
    ) {
        val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: resolveDensity(rootNode, null)
        val (offX, offY) = resolveRootWindowOffsetPx(rootNode)
        val state = TraversalState(
            density = safeDensity,
            threshold = minTouchTargetDp.coerceAtLeast(1),
            windowId = windowId,
            windowLayer = windowLayer,
            collector = collector,
            windowOffsetX = offX,
            windowOffsetY = offY
        )
        val rootScope = TraversalScope(
            parentKey = -1,
            isRoot = true,
            depth = 0,
            clipBoundsPx = safeRect(rootNode.boundsInRoot),
            insideScrollable = false
        )
        traverse(rootNode, rootScope, state)
    }

    internal fun resolveDensity(node: SemanticsNode?, override: Float?): Float {
        if (override != null && override.isFinite() && override > 0f) return override
        return extractTreeDensity(node) ?: 1f
    }

    internal fun resolveOwnerDensity(node: SemanticsNode?, fallbackScale: Float): Float {
        val treeDensity = extractTreeDensity(node)
        val safeFallback = fallbackScale.takeIf { it.isFinite() && it > 0f } ?: 1f
        if (treeDensity != null && (treeDensity != 1f || node?.children?.isNotEmpty() == true)) {
            return treeDensity
        }
        return safeFallback
    }

    private fun extractTreeDensity(root: SemanticsNode?): Float? {
        if (root == null) return null
        for (child in root.children) {
            val childDensity = child.layoutInfo.density.density
            if (childDensity.isFinite() && childDensity > 0f) return childDensity
        }
        val rootDensity = root.layoutInfo.density.density
        return rootDensity.takeIf { it.isFinite() && it > 0f }
    }

    private fun traverse(
        node: SemanticsNode,
        scope: TraversalScope,
        state: TraversalState
    ) {
        if (!canVisitNode(node, scope, state)) return
        val config = node.config
        if (!scope.isRoot && isExcludedNode(config)) return

        val entryOrder = state.orderCounter++
        val visualRectPx = safeRect(node.boundsInRoot)
        val defectIdx = if (scope.isRoot) -1 else recordNode(node, config, visualRectPx, scope, entryOrder, state)
        val breadcrumb = if (scope.isRoot) null else buildBreadcrumbLabel(node, config)
        traverseSubtree(node, config, visualRectPx, scope, breadcrumb, state)
        finalizeDefectExitOrder(defectIdx, state)
    }

    private fun canVisitNode(
        node: SemanticsNode,
        scope: TraversalScope,
        state: TraversalState
    ): Boolean {
        if (scope.depth > MAX_INSPECTION_DEPTH || state.collector.views.size >= MAX_INSPECTED_NODES) return false
        if (!state.visitedIds.add(node.id)) return false
        return node.layoutInfo.isAttached && node.layoutInfo.isPlaced
    }

    private fun traverseSubtree(
        node: SemanticsNode,
        config: SemanticsConfiguration,
        visualRectPx: Rect?,
        scope: TraversalScope,
        breadcrumb: String?,
        state: TraversalState
    ) {
        breadcrumb?.let(state.breadcrumbs::addLast)
        val childScope = deriveChildScope(node.id, config, visualRectPx, scope)
        for (child in node.children) {
            traverse(child, childScope, state)
        }
        if (breadcrumb != null && state.breadcrumbs.isNotEmpty()) {
            state.breadcrumbs.removeLast()
        }
    }

    private fun finalizeDefectExitOrder(defectIdx: Int, state: TraversalState) {
        val exitOrder = state.orderCounter++
        if (defectIdx >= 0) {
            state.collector.defectNodes[defectIdx] = state.collector.defectNodes[defectIdx].copy(exitOrder = exitOrder)
        }
    }

    private fun recordNode(
        node: SemanticsNode,
        config: SemanticsConfiguration,
        visualRectPx: Rect?,
        scope: TraversalScope,
        entryOrder: Int,
        state: TraversalState
    ): Int {
        val visualBox = visualRectPx?.takeIf { it.width > 0f && it.height > 0f } ?: return -1
        val isDisabled = SemanticsProperties.Disabled in config
        val isEditable = !isDisabled && isEditableConfig(config)
        val isInteractive = !isDisabled && (isEditable || isNonEditableInteractiveConfig(config))
        val isPassword = isSensitiveConfig(config)
        val nodeId = resolveNodeId(node, config, isInteractive, isPassword) ?: return -1
        val className = formatRoleClassName(config.getOrNull(SemanticsProperties.Role)?.toString())
        val translatedBox = visualBox.translate(state.windowOffsetX, state.windowOffsetY)
        val visualBoundsDp = rectPxToDp(translatedBox, state.density)
        val text = resolveEffectiveNodeText(node, config, isInteractive, isPassword)
        val contentDesc = if (isPassword) null else extractContentDesc(config)
        val testTag = config.getOrNull(SemanticsProperties.TestTag)?.trim()?.takeIf { it.isNotEmpty() }
        val nodePath = formatBreadcrumbPath(state.breadcrumbs, buildBreadcrumbLabel(node, config))
        val isClipped = !scope.insideScrollable && isClippedNode(node, visualBox, scope.clipBoundsPx)
        val layerName = state.windowLayer.name.lowercase()

        state.collector.views.add(
            ViewInspection(
                id = nodeId,
                className = className,
                boundsDp = visualBoundsDp,
                paddingDp = SpacingInsets(0, 0, 0, 0),
                nodePath = nodePath,
                text = text,
                contentDesc = contentDesc,
                testTag = testTag,
                isClickable = isInteractive,
                isClipped = isClipped,
                windowLayer = layerName
            )
        )
        if (isInteractive) {
            state.collector.recordTouchTarget(
                TouchTargetEntry(
                    id = nodeId,
                    className = className,
                    bounds = visualBoundsDp,
                    threshold = state.threshold,
                    remediation = "Modifier.defaultMinSize(minWidth = ${state.threshold}.dp, minHeight = ${state.threshold}.dp)",
                    isEditable = isEditable,
                    actions = extractActions(config),
                    nodePath = nodePath,
                    contentDesc = contentDesc,
                    text = text,
                    testTag = testTag,
                    windowLayer = layerName
                )
            )
        }
        return appendDefectRecord(
            DefectRecordInput(
                node = node,
                config = config,
                nodeId = nodeId,
                className = className,
                visualBox = visualBox,
                visualBoundsDp = visualBoundsDp,
                scope = scope,
                entryOrder = entryOrder,
                isInteractive = isInteractive,
                isEditable = isEditable,
                isPassword = isPassword
            ),
            state
        )
    }

    private fun appendDefectRecord(input: DefectRecordInput, state: TraversalState): Int {
        val text = resolveEffectiveNodeText(input.node, input.config, input.isInteractive, input.isPassword)
        val contentDesc = if (input.isPassword) null else extractContentDesc(input.config)
        val nodePath = formatBreadcrumbPath(state.breadcrumbs, buildBreadcrumbLabel(input.node, input.config))
        val isClipped = !input.scope.insideScrollable &&
            isClippedNode(input.node, input.visualBox, input.scope.clipBoundsPx)
        state.collector.defectNodes.add(
            LayoutDefectDetector.AuditedNodeRecord(
                id = input.nodeId,
                className = input.className,
                boundsDp = input.visualBoundsDp,
                parentKey = input.scope.parentKey,
                windowId = state.windowId,
                windowLayer = state.windowLayer,
                entryOrder = input.entryOrder,
                exitOrder = input.entryOrder + 1,
                isInteractive = input.isInteractive,
                isEditable = input.isEditable,
                isClipped = isClipped,
                isLeafOrInteractive = input.isInteractive || input.node.children.isEmpty(),
                insideScrollable = input.scope.insideScrollable,
                text = text,
                contentDesc = contentDesc,
                nodePath = nodePath,
                hasTextOverflow = input.config.getOrNull(FlowDebuggerTextOverflowKey) == true,
                hasNestedClickableTrap = !input.scope.isRoot &&
                    input.scope.hasClickableAncestor &&
                    isClickTrapCandidate(input.config, input.isEditable),
                isMissingRoleOrState = isMissingStatefulRole(input.config, input.isEditable)
            )
        )
        return state.collector.defectNodes.size - 1
    }

    private fun resolveEffectiveNodeText(
        node: SemanticsNode,
        config: SemanticsConfiguration,
        isInteractive: Boolean,
        isPassword: Boolean
    ): String? {
        if (isPassword) return REDACTED_SECRET
        return extractText(config) ?: if (isInteractive) resolveDescendantLabel(node) else null
    }

    private fun deriveChildScope(
        nodeId: Int,
        config: SemanticsConfiguration,
        visualBoxPx: Rect?,
        parentScope: TraversalScope
    ): TraversalScope {
        val isScrollable = SemanticsActions.ScrollBy in config ||
            SemanticsProperties.HorizontalScrollAxisRange in config ||
            SemanticsProperties.VerticalScrollAxisRange in config
        val nextClip = when {
            isScrollable -> null
            parentScope.isRoot -> intersectRects(parentScope.clipBoundsPx, visualBoxPx)
            else -> parentScope.clipBoundsPx
        }
        return TraversalScope(
            parentKey = nodeId,
            isRoot = false,
            depth = parentScope.depth + 1,
            clipBoundsPx = nextClip,
            insideScrollable = parentScope.insideScrollable || isScrollable,
            hasClickableAncestor = (!isScrollable && parentScope.hasClickableAncestor) ||
                (!isScrollable && isClickTrapCandidate(config, isEditableConfig(config)))
        )
    }

    private fun isClickTrapCandidate(config: SemanticsConfiguration, isEditable: Boolean): Boolean =
        !isEditable &&
            SemanticsProperties.Disabled !in config &&
            (SemanticsActions.OnClick in config ||
                SemanticsActions.OnLongClick in config ||
                SemanticsProperties.ToggleableState in config)

    private fun isMissingStatefulRole(config: SemanticsConfiguration, isEditable: Boolean): Boolean {
        if (isEditable || SemanticsProperties.Disabled in config) return false
        val hasStatefulProp = SemanticsProperties.ToggleableState in config ||
            SemanticsProperties.Selected in config ||
            SemanticsActions.SetProgress in config
        return hasStatefulProp && config.getOrNull(SemanticsProperties.Role) == null
    }

    private fun isClippedNode(node: SemanticsNode, visualBox: Rect, clipBoundsPx: Rect?): Boolean {
        val unclippedLeft = node.positionInRoot.x
        val unclippedTop = node.positionInRoot.y
        val unclippedWidth = node.size.width.toFloat()
        val unclippedHeight = node.size.height.toFloat()
        val clippedByCoordinates = unclippedWidth > 0f && unclippedHeight > 0f && (
            visualBox.width + CLIP_TOLERANCE_PX < unclippedWidth ||
                visualBox.height + CLIP_TOLERANCE_PX < unclippedHeight ||
                visualBox.left > unclippedLeft + CLIP_TOLERANCE_PX ||
                visualBox.top > unclippedTop + CLIP_TOLERANCE_PX
            )
        if (clippedByCoordinates) return true
        val parentClip = clipBoundsPx ?: return false
        return visualBox.left + CLIP_TOLERANCE_PX < parentClip.left ||
            visualBox.top + CLIP_TOLERANCE_PX < parentClip.top ||
            visualBox.right - CLIP_TOLERANCE_PX > parentClip.right ||
            visualBox.bottom - CLIP_TOLERANCE_PX > parentClip.bottom
    }

    @Suppress("DEPRECATION")
    internal fun isExcludedNode(config: SemanticsConfiguration): Boolean {
        if (SemanticsProperties.InvisibleToUser in config || SemanticsProperties.HideFromAccessibility in config) {
            return true
        }
        val tag = config.getOrNull(SemanticsProperties.TestTag)?.trim().orEmpty()
        return DEBUGGER_TAG_PREFIXES.any { tag.startsWith(it, ignoreCase = true) }
    }

    private fun isEditableConfig(config: SemanticsConfiguration): Boolean =
        SemanticsActions.SetText in config ||
            SemanticsProperties.EditableText in config ||
            SemanticsActions.InsertTextAtCursor in config ||
            SemanticsActions.OnImeAction in config ||
            config.getOrNull(SemanticsProperties.IsEditable) == true

    private fun isNonEditableInteractiveConfig(config: SemanticsConfiguration): Boolean =
        SemanticsActions.OnClick in config ||
            SemanticsActions.OnLongClick in config ||
            SemanticsActions.RequestFocus in config ||
            SemanticsProperties.ToggleableState in config ||
            SemanticsProperties.Selected in config ||
            SemanticsActions.ScrollBy in config

    private fun isSensitiveConfig(config: SemanticsConfiguration): Boolean =
        SemanticsProperties.Password in config || config.getOrNull(SemanticsProperties.IsSensitiveData) == true

    private fun extractActions(config: SemanticsConfiguration): List<String> = buildList {
        if (SemanticsActions.OnClick in config) add("OnClick")
        if (SemanticsActions.OnLongClick in config) add("OnLongClick")
        if (SemanticsActions.SetText in config) add("SetText")
        if (SemanticsActions.InsertTextAtCursor in config) add("InsertTextAtCursor")
        if (SemanticsActions.OnImeAction in config) add("OnImeAction")
        if (SemanticsActions.ScrollBy in config) add("ScrollBy")
        if (SemanticsActions.RequestFocus in config) add("RequestFocus")
    }

    internal fun extractText(config: SemanticsConfiguration): String? {
        val textList = config.getOrNull(SemanticsProperties.Text)
        val firstText = textList?.firstNotNullOfOrNull { it.text.trim().takeIf { s -> s.isNotEmpty() } }
        if (firstText != null) return firstText
        return config.getOrNull(SemanticsProperties.EditableText)?.text?.trim()?.takeIf { it.isNotEmpty() }
    }

    internal fun extractContentDesc(config: SemanticsConfiguration): String? =
        config.getOrNull(SemanticsProperties.ContentDescription)
            ?.firstNotNullOfOrNull { it.trim().takeIf { s -> s.isNotEmpty() } }

    private fun resolveNodeId(
        node: SemanticsNode,
        config: SemanticsConfiguration,
        isInteractive: Boolean,
        isPassword: Boolean
    ): String? {
        val testTag = config.getOrNull(SemanticsProperties.TestTag)?.trim()?.takeIf { it.isNotEmpty() }
        if (isPassword) return testTag ?: "password_field_${node.id}"
        if (testTag == null && !isInteractive && (config.none() || isStructuralOverlayContainer(config))) return null
        val direct = testTag ?: extractContentDesc(config) ?: extractText(config)
        if (direct != null) return direct
        if (isInteractive) {
            resolveDescendantLabel(node)?.let { return it }
        }
        return "compose_node_${node.id}"
    }

    private fun isStructuralOverlayContainer(config: SemanticsConfiguration): Boolean {
        val isOverlayMarker = SemanticsProperties.IsPopup in config || SemanticsProperties.IsDialog in config
        if (!isOverlayMarker) return false
        return config.getOrNull(SemanticsProperties.Role) == null &&
            extractContentDesc(config) == null &&
            extractText(config) == null
    }

    internal fun resolveDescendantLabel(root: SemanticsNode): String? {
        val state = DescendantLabelState()
        state.visitedIds.add(root.id)
        for (child in root.children) {
            if (!hasLabelBudget(state)) break
            collectDescendantLabel(child, depth = 1, state = state)
        }
        if (state.parts.isEmpty()) return null
        val joined = state.parts.joinToString(" ")
        return if (joined.length > MAX_LABEL_CHARS) joined.substring(0, MAX_LABEL_CHARS).trimEnd() else joined
    }

    @Suppress("DEPRECATION")
    private fun collectDescendantLabel(node: SemanticsNode, depth: Int, state: DescendantLabelState) {
        if (depth > MAX_LABEL_DEPTH || !hasLabelBudget(state) || !state.visitedIds.add(node.id)) return
        state.visitedCount++
        val config = node.config
        val hidden = SemanticsProperties.InvisibleToUser in config || SemanticsProperties.HideFromAccessibility in config
        val interactive = isEditableConfig(config) || isNonEditableInteractiveConfig(config)
        if (hidden || interactive || isSensitiveConfig(config)) return

        config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { item ->
            appendLabelPart(item.trim(), state)
        }
        config.getOrNull(SemanticsProperties.Text)?.forEach { item ->
            appendLabelPart(item.text.trim(), state)
        }
        for (child in node.children) {
            if (!hasLabelBudget(state)) break
            collectDescendantLabel(child, depth + 1, state)
        }
    }

    private fun appendLabelPart(part: String, state: DescendantLabelState) {
        if (part.isEmpty() || state.charCount >= MAX_LABEL_CHARS) return
        if (state.parts.add(part)) {
            val sep = if (state.charCount > 0) 1 else 0
            state.charCount += sep + part.length
        }
    }

    private fun hasLabelBudget(state: DescendantLabelState): Boolean =
        state.visitedCount < MAX_LABEL_NODES && state.charCount < MAX_LABEL_CHARS

    private fun buildBreadcrumbLabel(node: SemanticsNode, config: SemanticsConfiguration): String {
        val tag = config.getOrNull(SemanticsProperties.TestTag)?.trim()?.takeIf { it.isNotEmpty() }
        if (tag != null) return tag
        val role = config.getOrNull(SemanticsProperties.Role)?.toString()?.takeIf { it.isNotBlank() }
        val desc = if (isSensitiveConfig(config)) null else extractContentDesc(config) ?: extractText(config)
        return when {
            role != null && desc != null -> "$role('$desc')"
            role != null -> role
            desc != null -> "'$desc'"
            else -> "Node#${node.id}"
        }
    }

    private fun formatBreadcrumbPath(breadcrumbs: ArrayDeque<String>, current: String): String {
        val combined = (breadcrumbs.toList() + current).takeLast(MAX_BREADCRUMB_HOPS)
        return combined.joinToString(" > ")
    }

    private fun formatRoleClassName(role: String?): String {
        val clean = role?.trim()?.takeIf { it.isNotEmpty() }
        return if (clean != null) "ComposeSemanticsNode($clean)" else "ComposeSemanticsNode"
    }

    private fun safeRect(rect: Rect): Rect? {
        val valid = rect.left.isFinite() && rect.top.isFinite() && rect.right.isFinite() && rect.bottom.isFinite()
        return if (valid) rect else null
    }

    private fun intersectRects(a: Rect?, b: Rect?): Rect? {
        if (a == null) return b
        if (b == null) return a
        val left = maxOf(a.left, b.left)
        val top = maxOf(a.top, b.top)
        val right = minOf(a.right, b.right)
        val bottom = minOf(a.bottom, b.bottom)
        return Rect(left, top, maxOf(left, right), maxOf(top, bottom))
    }

    private fun rectPxToDp(rect: Rect, density: Float): ComponentBounds {
        val leftDp = (rect.left / density).roundToInt()
        val topDp = (rect.top / density).roundToInt()
        val rightDp = (rect.right / density).roundToInt()
        val bottomDp = (rect.bottom / density).roundToInt()
        val widthDp = (rightDp - leftDp).coerceAtLeast(0)
        val heightDp = (bottomDp - topDp).coerceAtLeast(0)
        return ComponentBounds(leftDp, topDp, leftDp + widthDp, topDp + heightDp, widthDp, heightDp)
    }
}
