@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.inspector

import androidx.compose.ui.semantics.SemanticsOwner
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.SpacingInsets
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.ViewInspection
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
import kotlin.math.roundToInt
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.Foundation.NSBundle
import platform.Foundation.NSSelectorFromString
import platform.Foundation.NSThread
import platform.Foundation.valueForKey
import platform.UIKit.UIAccessibilityElement
import platform.UIKit.UIAccessibilityIdentificationProtocol
import platform.UIKit.UIAccessibilityTraitButton
import platform.UIKit.UIAccessibilityTraitLink
import platform.UIKit.UIApplication
import platform.UIKit.UIButton
import platform.UIKit.UIControl
import platform.UIKit.UIGestureRecognizer
import platform.UIKit.UILabel
import platform.UIKit.UIScreen
import platform.UIKit.UITextField
import platform.UIKit.UITextView
import platform.UIKit.UIView
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.UIKit.accessibilityElements
import platform.UIKit.accessibilityFrame
import platform.UIKit.accessibilityLabel
import platform.UIKit.accessibilityTraits
import platform.UIKit.isAccessibilityElement

/**
 * Inspects UIKit [UIView] hierarchies, UIKit accessibility containers, and registered Compose
 * [androidx.compose.ui.semantics.SemanticsOwner] trees on iOS, evaluating interactive hit
 * targets against Apple HIG (default 44pt) and detecting layout defects.
 */
object IosLayoutAuditor {

    internal const val DEFAULT_MIN_TOUCH_TARGET_DP = 44
    private const val MAX_INSPECTION_DEPTH = 48
    private const val MAX_INSPECTED_NODES = 1500
    private const val MAX_BREADCRUMB_HOPS = 6

    private class TraversalState(
        val root: UIView,
        val threshold: Int,
        val collector: ComposeSemanticsTreeAuditor.AuditCollector = ComposeSemanticsTreeAuditor.AuditCollector(),
        val visitedAccessibilityRefs: HashSet<Any> = HashSet(),
        val breadcrumbs: ArrayDeque<String> = ArrayDeque(),
        var orderCounter: Int = 0
    )

    fun audit(
        rootView: UIView? = null,
        minTouchTargetDp: Int = DEFAULT_MIN_TOUCH_TARGET_DP
    ): LayoutAuditReport {
        val threshold = minTouchTargetDp.coerceAtLeast(1)
        val scale = resolveScreenScale()
        val resolvedRoot = rootView ?: findKeyWindow()
        val registryOwners = ComposeSemanticsRegistry.snapshotOwners()

        if (resolvedRoot == null) {
            if (registryOwners.isNotEmpty()) {
                return ComposeSemanticsTreeAuditor.auditOwners(
                    owners = registryOwners,
                    minTouchTargetDp = threshold,
                    activityName = "IosComposeHost"
                )
            }
            return emptyNoRootReport(scale, threshold)
        }

        val rootBounds = resolvedRoot.bounds.useContents {
            size.width.roundToInt().coerceAtLeast(0) to size.height.roundToInt().coerceAtLeast(0)
        }
        val state = TraversalState(root = resolvedRoot, threshold = threshold)
        traverse(resolvedRoot, depth = 0, parentKey = -1, state = state)

        val rootName = resolveRootName(resolvedRoot)
        val windowLayers = collectIosWindowLayers(
            owners = registryOwners,
            scale = scale,
            rootBounds = rootBounds,
            rootName = rootName,
            state = state
        )

        val capabilities = buildSet {
            add(HierarchyCapability.PADDING_INSETS)
            if (registryOwners.isNotEmpty()) {
                add(HierarchyCapability.COMPOSE_SEMANTICS)
                add(HierarchyCapability.CLIP_BOUNDS)
            }
            if (windowLayers.size > 1) {
                add(HierarchyCapability.MULTI_WINDOW)
            }
        }
        val defects = LayoutDefectDetector.detect(
            nodes = state.collector.defectNodes,
            screenWidthDp = rootBounds.first,
            screenHeightDp = rootBounds.second,
            capabilities = capabilities
        )
        val auditSource = if (registryOwners.isNotEmpty()) {
            "flow-debugger-ios-compose"
        } else {
            "flow-debugger-ios-uikit"
        }

        return LayoutAuditReport(
            activityName = rootName,
            density = scale,
            screenWidthDp = rootBounds.first,
            screenHeightDp = rootBounds.second,
            targetThresholdDp = threshold,
            touchTargetViolationsCount = state.collector.violationsCount,
            totalInteractiveElements = state.collector.interactive.size,
            totalViewsInspected = state.collector.views.size,
            interactiveElements = state.collector.interactive,
            views = state.collector.views,
            schemaVersion = 2,
            auditSource = auditSource,
            capabilities = capabilities,
            defects = defects,
            layoutIssuesCount = defects.size,
            windows = windowLayers
        )
    }

    private fun collectIosWindowLayers(
        owners: List<SemanticsOwner>,
        scale: Float,
        rootBounds: Pair<Int, Int>,
        rootName: String,
        state: TraversalState
    ): List<WindowLayerInfo> {
        val (screenWidthDp, screenHeightDp) = rootBounds
        val layers = ArrayList<WindowLayerInfo>(owners.size + 1)
        layers.add(
            WindowLayerInfo(
                windowId = 0,
                layer = WindowLayerInfo.WindowLayer.PRIMARY,
                boundsDp = ComponentBounds(0, 0, screenWidthDp, screenHeightDp, screenWidthDp, screenHeightDp),
                title = rootName
            )
        )
        var nextDefectWindowId = 1
        for (owner in owners) {
            val rootNode = owner.unmergedRootSemanticsNode
            val resolvedLayer = ComposeSemanticsTreeAuditor.classifySemanticsRootLayer(rootNode)
            val ownerDensity = ComposeSemanticsTreeAuditor.resolveOwnerDensity(rootNode, scale)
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

    internal fun findKeyWindow(): UIWindow? {
        // Standalone Kotlin/Native test binaries have no CFBundleIdentifier or UIApplicationMain loop;
        // touching UIApplication.sharedApplication outside an app bundle segfaults UIKit.
        if (NSBundle.mainBundle.bundleIdentifier == null || !NSThread.isMainThread) return null
        return runCatching {
            val windows = UIApplication.sharedApplication.connectedScenes
                .mapNotNull { it as? UIWindowScene }
                .flatMap { it.windows }
                .mapNotNull { it as? UIWindow }
            windows.firstOrNull { it.keyWindow && !it.hidden }
                ?: windows.firstOrNull { !it.hidden }
        }.getOrNull()
    }

    private fun emptyNoRootReport(scale: Float, threshold: Int): LayoutAuditReport = LayoutAuditReport(
        activityName = "IosNoRootView",
        density = scale,
        screenWidthDp = 0,
        screenHeightDp = 0,
        targetThresholdDp = threshold,
        touchTargetViolationsCount = 0,
        totalInteractiveElements = 0,
        totalViewsInspected = 0,
        schemaVersion = 2,
        auditSource = "flow-debugger-ios-uikit"
    )

    private class TouchTargetInput(
        val id: String,
        val className: String,
        val bounds: ComponentBounds,
        val isEditable: Boolean,
        val actions: List<String>
    )

    private class DefectNodeMeta(
        val id: String,
        val className: String,
        val bounds: ComponentBounds,
        val depth: Int,
        val parentKey: Int,
        val entryOrder: Int,
        val isInteractive: Boolean,
        val hasChildren: Boolean
    )

    private fun traverse(
        view: UIView,
        depth: Int,
        parentKey: Int,
        state: TraversalState
    ) {
        if (!shouldInspectView(view, depth, state)) return
        val bounds = extractBounds(view, state.root)
        val id = resolveViewId(view)
        val className = view::class.simpleName ?: "UIView"
        val entryOrder = state.orderCounter++

        state.collector.views.add(
            ViewInspection(
                id = id,
                className = className,
                boundsDp = bounds,
                paddingDp = extractLayoutMargins(view),
                windowLayer = "primary"
            )
        )
        val isInteractive = isInteractiveView(view)
        if (isInteractive) {
            recordInteractiveView(view, id, className, bounds, state)
        }

        val subviews = view.subviews
        val a11yElements = if (subviews.isEmpty()) view.accessibilityElements.orEmpty() else emptyList<Any>()
        val nodeKey = state.collector.defectNodes.size + 1
        val defectIdx = appendViewDefectNode(
            view = view,
            meta = DefectNodeMeta(
                id = id,
                className = className,
                bounds = bounds,
                depth = depth,
                parentKey = parentKey,
                entryOrder = entryOrder,
                isInteractive = isInteractive,
                hasChildren = subviews.isNotEmpty() || a11yElements.isNotEmpty()
            ),
            state = state
        )

        traverseViewChildren(id, subviews, a11yElements, depth, nodeKey, state)
        finalizeDefectExitOrder(defectIdx, state)
    }

    private fun shouldInspectView(view: UIView, depth: Int, state: TraversalState): Boolean =
        !view.hidden &&
            view.alpha > 0.0 &&
            depth <= MAX_INSPECTION_DEPTH &&
            state.collector.views.size < MAX_INSPECTED_NODES

    private fun appendViewDefectNode(
        view: UIView,
        meta: DefectNodeMeta,
        state: TraversalState
    ): Int {
        if (meta.depth == 0) return -1
        val nodePath = (state.breadcrumbs.toList() + meta.id).takeLast(MAX_BREADCRUMB_HOPS).joinToString(" > ")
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
                isEditable = isEditableText(view),
                isClipped = view.clipsToBounds && isClippedOutside(meta.bounds, state.root),
                isLeafOrInteractive = meta.isInteractive || !meta.hasChildren,
                insideScrollable = false,
                text = extractViewText(view),
                contentDesc = view.accessibilityLabel()?.takeIf { it.isNotBlank() },
                nodePath = nodePath
            )
        )
        return state.collector.defectNodes.size - 1
    }

    private fun traverseViewChildren(
        id: String,
        subviews: List<*>,
        a11yElements: List<*>,
        depth: Int,
        nodeKey: Int,
        state: TraversalState
    ) {
        state.breadcrumbs.addLast(id)
        for (child in subviews) {
            val childView = child as? UIView ?: continue
            traverse(childView, depth + 1, nodeKey, state)
        }
        for (element in a11yElements) {
            if (element != null) {
                traverseAccessibilityElement(element, depth + 1, nodeKey, state)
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

    private fun traverseAccessibilityElement(
        rawElement: Any,
        depth: Int,
        parentKey: Int,
        state: TraversalState
    ) {
        if (depth > MAX_INSPECTION_DEPTH || state.collector.views.size >= MAX_INSPECTED_NODES) return
        if (!state.visitedAccessibilityRefs.add(rawElement)) return
        val a11y = rawElement as? UIAccessibilityElement ?: return

        val bounds = extractAccessibilityBounds(a11y, state.root)
        val id = resolveAccessibilityId(a11y)
        val className = rawElement::class.simpleName ?: "UIAccessibilityElement"
        val isInteractive = isInteractiveAccessibilityElement(a11y)
        val entryOrder = state.orderCounter++
        val nested = a11y.accessibilityElements.orEmpty()
        val nodeKey = state.collector.defectNodes.size + 1

        recordAccessibilityViewAndTarget(id, className, bounds, isInteractive, state)
        val defectIdx = appendAccessibilityDefectNode(
            a11y = a11y,
            meta = DefectNodeMeta(
                id = id,
                className = className,
                bounds = bounds,
                depth = depth,
                parentKey = parentKey,
                entryOrder = entryOrder,
                isInteractive = isInteractive,
                hasChildren = nested.isNotEmpty()
            ),
            state = state
        )

        state.breadcrumbs.addLast(id)
        for (child in nested) {
            if (child != null) traverseAccessibilityElement(child, depth + 1, nodeKey, state)
        }
        state.breadcrumbs.removeLast()
        finalizeDefectExitOrder(defectIdx, state)
    }

    private fun resolveAccessibilityId(a11y: UIAccessibilityElement): String =
        a11y.accessibilityIdentifier?.takeIf { it.isNotBlank() }
            ?: a11y.accessibilityLabel?.takeIf { it.isNotBlank() }
            ?: "UIAccessibilityElement"

    private fun isInteractiveAccessibilityElement(a11y: UIAccessibilityElement): Boolean {
        if (!a11y.isAccessibilityElement) return false
        val traits = a11y.accessibilityTraits
        return (traits and UIAccessibilityTraitButton) != 0UL || (traits and UIAccessibilityTraitLink) != 0UL
    }

    private fun recordAccessibilityViewAndTarget(
        id: String,
        className: String,
        bounds: ComponentBounds,
        isInteractive: Boolean,
        state: TraversalState
    ) {
        if (bounds.width <= 0 || bounds.height <= 0) return
        state.collector.views.add(
            ViewInspection(
                id = id,
                className = className,
                boundsDp = bounds,
                paddingDp = SpacingInsets(),
                windowLayer = "primary"
            )
        )
        if (isInteractive) {
            recordTouchTarget(
                TouchTargetInput(id = id, className = className, bounds = bounds, isEditable = false, actions = listOf("tap")),
                state
            )
        }
    }

    private fun appendAccessibilityDefectNode(
        a11y: UIAccessibilityElement,
        meta: DefectNodeMeta,
        state: TraversalState
    ): Int {
        if (meta.bounds.width <= 0 || meta.bounds.height <= 0) return -1
        val nodePath = (state.breadcrumbs.toList() + meta.id).takeLast(MAX_BREADCRUMB_HOPS).joinToString(" > ")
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
                isEditable = false,
                isClipped = false,
                isLeafOrInteractive = meta.isInteractive || !meta.hasChildren,
                insideScrollable = false,
                text = a11y.accessibilityValue?.takeIf { it.isNotBlank() },
                contentDesc = a11y.accessibilityLabel?.takeIf { it.isNotBlank() },
                nodePath = nodePath
            )
        )
        return state.collector.defectNodes.size - 1
    }

    private fun recordInteractiveView(
        view: UIView,
        id: String,
        className: String,
        bounds: ComponentBounds,
        state: TraversalState
    ) {
        recordTouchTarget(
            TouchTargetInput(
                id = id,
                className = className,
                bounds = bounds,
                isEditable = isEditableText(view),
                actions = resolveActions(view)
            ),
            state
        )
    }

    private fun recordTouchTarget(
        input: TouchTargetInput,
        state: TraversalState
    ) {
        state.collector.recordTouchTarget(
            ComposeSemanticsTreeAuditor.TouchTargetEntry(
                id = input.id,
                className = input.className,
                bounds = input.bounds,
                threshold = state.threshold,
                remediation = "frame(minWidth: ${state.threshold}, minHeight: ${state.threshold})",
                isEditable = input.isEditable,
                actions = input.actions,
                windowLayer = "primary"
            )
        )
    }

    private fun isClippedOutside(bounds: ComponentBounds, root: UIView): Boolean {
        val rootSize = root.bounds.useContents { size.width.roundToInt() to size.height.roundToInt() }
        return bounds.left < 0 || bounds.top < 0 || bounds.right > rootSize.first || bounds.bottom > rootSize.second
    }

    private fun extractViewText(view: UIView): String? = when (view) {
        is UIButton -> view.currentTitle?.takeIf { it.isNotBlank() }
        is UILabel -> view.text?.takeIf { it.isNotBlank() }
        is UITextField -> view.text?.takeIf { it.isNotBlank() }
        is UITextView -> view.text.takeIf { it.isNotBlank() }
        else -> null
    }

    private fun isInteractiveView(view: UIView): Boolean {
        if (view is UIControl) return view.enabled
        if (view is UITextField) return view.enabled
        if (view is UITextView) return view.editable || view.userInteractionEnabled
        return view.userInteractionEnabled && hasEnabledGestureRecognizer(view)
    }

    private fun hasEnabledGestureRecognizer(view: UIView): Boolean =
        view.gestureRecognizers.orEmpty().any { (it as? UIGestureRecognizer)?.enabled == true }

    private fun isEditableText(view: UIView): Boolean = when (view) {
        is UITextField -> view.enabled
        is UITextView -> view.editable
        else -> false
    }

    private fun resolveActions(view: UIView): List<String> = when {
        isEditableText(view) -> listOf("tap", "edit")
        hasEnabledGestureRecognizer(view) && view !is UIControl -> listOf("gesture")
        else -> listOf("tap")
    }

    private fun extractBounds(view: UIView, root: UIView): ComponentBounds =
        view.convertRect(view.bounds, toView = root).useContents {
            val left = origin.x.roundToInt()
            val top = origin.y.roundToInt()
            val width = size.width.roundToInt().coerceAtLeast(0)
            val height = size.height.roundToInt().coerceAtLeast(0)
            ComponentBounds(left, top, left + width, top + height, width, height)
        }

    private fun extractAccessibilityBounds(element: UIAccessibilityElement, root: UIView): ComponentBounds =
        root.convertRect(element.accessibilityFrame, fromView = null).useContents {
            val left = origin.x.roundToInt()
            val top = origin.y.roundToInt()
            val width = size.width.roundToInt().coerceAtLeast(0)
            val height = size.height.roundToInt().coerceAtLeast(0)
            ComponentBounds(left, top, left + width, top + height, width, height)
        }

    private fun extractLayoutMargins(view: UIView): SpacingInsets =
        view.layoutMargins.useContents {
            SpacingInsets(
                left = left.roundToInt().coerceAtLeast(0),
                top = top.roundToInt().coerceAtLeast(0),
                right = right.roundToInt().coerceAtLeast(0),
                bottom = bottom.roundToInt().coerceAtLeast(0)
            )
        }

    private fun readAccessibilityIdentifier(view: UIView): String? {
        val fromProtocol = (view as? UIAccessibilityIdentificationProtocol)?.accessibilityIdentifier
        if (!fromProtocol.isNullOrBlank()) return fromProtocol
        val selector = NSSelectorFromString("accessibilityIdentifier")
        if (!view.respondsToSelector(selector)) return null
        return (view.valueForKey("accessibilityIdentifier") as? String)?.takeIf { it.isNotBlank() }
    }

    private fun resolveViewId(view: UIView): String =
        readAccessibilityIdentifier(view)
            ?: view.accessibilityLabel()?.takeIf { it.isNotBlank() }
            ?: view::class.simpleName
            ?: "UIView"

    private fun resolveRootName(root: UIView): String =
        readAccessibilityIdentifier(root)
            ?: root.accessibilityLabel()?.takeIf { it.isNotBlank() }
            ?: root::class.simpleName
            ?: "UIWindow"

    private fun resolveScreenScale(): Float {
        if (NSBundle.mainBundle.bundleIdentifier == null || !NSThread.isMainThread) return 1.0f
        val scale = runCatching { UIScreen.mainScreen.scale.toFloat() }.getOrNull()
        return if (scale != null && scale.isFinite() && scale > 0f) scale else 1.0f
    }
}
