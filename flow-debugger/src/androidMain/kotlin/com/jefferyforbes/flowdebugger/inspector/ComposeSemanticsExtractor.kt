package com.jefferyforbes.flowdebugger.inspector

import android.view.View
import java.util.IdentityHashMap
import kotlinx.coroutines.CancellationException

/**
 * Extracts Jetpack Compose semantics nodes from Android Compose host views via bounded
 * reflection traversal, preserving window vs. root coordinate space accuracy.
 */
internal object ComposeSemanticsExtractor {

    private const val MAX_LABEL_DEPTH = 6
    private const val MAX_LABEL_NODES = 32
    private const val MAX_LABEL_CHARS = 128
    private const val MAX_BREADCRUMB_HOPS = 6
    private const val REDACTED_SECRET = "[REDACTED]"
    private const val CLIP_TOLERANCE_PX = 2f

    private val EDITABLE_SEMANTICS_KEYS = setOf(
        "SetText",
        "EditableText",
        "InsertTextAtCursor",
        "OnImeAction"
    )

    private val NON_EDITABLE_INTERACTIVE_SEMANTICS_KEYS = setOf(
        "OnClick",
        "OnLongClick",
        "RequestFocus",
        "ToggleableState",
        "Selected",
        "ScrollBy"
    )

    private val INTERACTIVE_SEMANTICS_KEYS = EDITABLE_SEMANTICS_KEYS + NON_EDITABLE_INTERACTIVE_SEMANTICS_KEYS

    private val HIDDEN_SEMANTICS_KEYS = setOf(
        "InvisibleToUser",
        "HideFromAccessibility"
    )

    private val DEBUGGER_TAG_PREFIXES = listOf(
        "TAG_FLOW_DEBUGGER",
        "TAG_TOUCH_TARGET",
        "TAG_LAYOUT_BOUNDS",
        "flow_debugger_"
    )

    private class VisitedNodeTracker {
        private val refs = IdentityHashMap<Any, Boolean>()
        private val ids = mutableSetOf<Int>()

        fun tryVisit(node: Any): Boolean {
            if (refs.put(node, true) != null) return false
            val rawId = readRawNodeId(node)
            return rawId <= 0 || ids.add(rawId)
        }
    }

    private class SemanticsTraversalState(
        val offsetX: Float,
        val offsetY: Float,
        val windowOriginOffsetX: Float = 0f,
        val windowOriginOffsetY: Float = 0f,
        val visited: VisitedNodeTracker = VisitedNodeTracker(),
        val out: MutableList<LayoutAuditor.ComposeNodeSnapshot> = mutableListOf(),
        val breadcrumbs: ArrayDeque<String> = ArrayDeque(),
        var orderCounter: Int = 0
    )

    private class DescendantLabelState(
        val visited: VisitedNodeTracker = VisitedNodeTracker(),
        val parts: LinkedHashSet<String> = linkedSetOf(),
        var visitedCount: Int = 0,
        var charCount: Int = 0
    )

    private data class ComposeRectPx(
        val left: Float,
        val top: Float,
        val width: Float,
        val height: Float
    )

    fun extractComposeNodes(
        view: View,
        rootLocation: IntArray,
        seenOwners: IdentityHashMap<Any, Boolean>? = null,
        windowOffsetX: Float = 0f,
        windowOffsetY: Float = 0f
    ): List<LayoutAuditor.ComposeNodeSnapshot> {
        if (!ReflectionMemberCache.isComposeView(view.javaClass)) return emptyList()
        val semanticsOwner = resolveSemanticsOwner(view) ?: return emptyList()
        if (seenOwners != null && seenOwners.put(semanticsOwner, true) != null) return emptyList()
        val rootNode = ReflectionMemberCache.invokeNoArg(semanticsOwner, "getUnmergedRootSemanticsNode")
            ?: ReflectionMemberCache.invokeNoArg(semanticsOwner, "getRootSemanticsNode")
            ?: return emptyList()

        val hostLocation = IntArray(2)
        view.getLocationInWindow(hostLocation)
        val windowOriginOffsetX = windowOffsetX - rootLocation[0].toFloat()
        val windowOriginOffsetY = windowOffsetY - rootLocation[1].toFloat()
        val offsetX = (hostLocation[0] - rootLocation[0]).toFloat() + windowOffsetX
        val offsetY = (hostLocation[1] - rootLocation[1]).toFloat() + windowOffsetY

        val rootNodeId = (ReflectionMemberCache.invokeNoArg(rootNode, "getId") as? Number)?.toInt() ?: -1
        val state = SemanticsTraversalState(
            offsetX = offsetX,
            offsetY = offsetY,
            windowOriginOffsetX = windowOriginOffsetX,
            windowOriginOffsetY = windowOriginOffsetY
        )
        val viewHostRect = resolveViewBoundsInWindow(view, hostLocation, rootLocation, windowOffsetX, windowOffsetY)
        traverseSemanticsNode(
            node = rootNode,
            scope = TraversalScope(
                parentNodeId = rootNodeId,
                isRoot = true,
                clipBoundsPx = viewHostRect,
                insideScrollable = false
            ),
            state = state
        )
        return state.out
    }

    private fun resolveViewBoundsInWindow(
        view: View,
        hostLocation: IntArray,
        rootLocation: IntArray,
        windowOffsetX: Float,
        windowOffsetY: Float
    ): ComposeRectPx? {
        if (view.width <= 0 || view.height <= 0) return null
        val left = (hostLocation[0] - rootLocation[0]).toFloat() + windowOffsetX
        val top = (hostLocation[1] - rootLocation[1]).toFloat() + windowOffsetY
        return ComposeRectPx(left, top, view.width.toFloat(), view.height.toFloat())
    }

    fun extractSemanticsProperties(config: Any?): Map<String, Any?> {
        val iterable = config as? Iterable<*> ?: return emptyMap()
        val result = mutableMapOf<String, Any?>()
        for (entry in iterable) {
            if (entry == null) continue
            val keyObj = (entry as? Map.Entry<*, *>)?.key
                ?: ReflectionMemberCache.invokeNoArg(entry, "getKey")
                ?: continue
            val keyName = resolveSemanticsKeyName(keyObj)
            val value = (entry as? Map.Entry<*, *>)?.value
                ?: ReflectionMemberCache.invokeNoArg(entry, "getValue")
            result[keyName] = value
        }
        return result
    }

    fun resolveSemanticsKeyName(keyObj: Any): String {
        val nameFromMethod = ReflectionMemberCache.invokeNoArg(keyObj, "getName")
            ?.toString()
            ?.takeIf { it.isNotBlank() }
        if (nameFromMethod != null) {
            return stripSemanticsKeyPrefix(nameFromMethod)
        }
        val nameFromField = try {
            val field = ReflectionMemberCache.findFieldInHierarchy(keyObj.javaClass, "name")
            (field?.get(keyObj) as? String)?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            null
        }
        val raw = nameFromField ?: try {
            keyObj.toString()
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            ""
        }
        return stripSemanticsKeyPrefix(raw)
    }

    fun stripSemanticsKeyPrefix(rawName: String): String {
        val trimmed = rawName.trim()
        return if (trimmed.startsWith("SemanticsPropertyKey:", ignoreCase = true)) {
            trimmed.substring("SemanticsPropertyKey:".length).trim()
        } else {
            trimmed
        }
    }

    private fun resolveSemanticsOwner(view: Any): Any? {
        ReflectionMemberCache.invokeNoArg(view, "getSemanticsOwner")?.let { return it }
        return try {
            val field = ReflectionMemberCache.findFieldInHierarchy(view.javaClass, "semanticsOwner")
            field?.isAccessible = true
            field?.get(view)
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private data class TraversalScope(
        val parentNodeId: Int,
        val isRoot: Boolean,
        val clipBoundsPx: ComposeRectPx?,
        val insideScrollable: Boolean
    )

    private fun traverseSemanticsNode(
        node: Any,
        scope: TraversalScope,
        state: SemanticsTraversalState
    ) {
        if (!state.visited.tryVisit(node)) return
        val semanticsProps = if (scope.isRoot) emptyMap() else extractSemanticsProperties(resolveSemanticsConfig(node))
        if (!scope.isRoot && isExcludedNode(semanticsProps)) return

        val entryOrder = state.orderCounter++
        val built = if (scope.isRoot) null else buildNodeEntry(node, scope, semanticsProps, entryOrder, state)
        val snapshotIndex = appendSnapshotEntry(built, state)

        val childScope = deriveChildScope(readRawNodeId(node), semanticsProps, built?.visualBoxPx, scope)
        traverseSemanticsChildren(node, childScope, built?.breadcrumb, state)

        popBreadcrumbIfPresent(built?.breadcrumb, state)
        finalizeExitOrder(snapshotIndex, state)
    }

    private fun appendSnapshotEntry(built: BuiltComposeEntry?, state: SemanticsTraversalState): Int {
        val entry = built ?: return -1
        state.out.add(entry.snapshot)
        entry.breadcrumb?.let(state.breadcrumbs::addLast)
        return state.out.size - 1
    }

    private fun traverseSemanticsChildren(
        node: Any,
        childScope: TraversalScope,
        breadcrumb: String?,
        state: SemanticsTraversalState
    ) {
        for (child in resolveSemanticsChildren(node)) {
            if (child != null) traverseSemanticsNode(child, childScope, state)
        }
    }

    private fun popBreadcrumbIfPresent(breadcrumb: String?, state: SemanticsTraversalState) {
        if (breadcrumb != null && state.breadcrumbs.isNotEmpty()) {
            state.breadcrumbs.removeLast()
        }
    }

    private fun finalizeExitOrder(snapshotIndex: Int, state: SemanticsTraversalState) {
        val exitOrder = state.orderCounter++
        if (snapshotIndex >= 0) {
            state.out[snapshotIndex] = state.out[snapshotIndex].copy(exitOrder = exitOrder)
        }
    }

    private fun isExcludedNode(props: Map<String, Any?>): Boolean {
        if (isHiddenSemantics(props)) return true
        val tag = props["TestTag"]?.toString()?.trim().orEmpty()
        return DEBUGGER_TAG_PREFIXES.any { tag.startsWith(it, ignoreCase = true) }
    }

    private fun deriveChildScope(
        nodeIdNum: Int,
        props: Map<String, Any?>,
        visualBoxPx: ComposeRectPx?,
        parentScope: TraversalScope
    ): TraversalScope {
        val isScrollable = "ScrollBy" in props || "ScrollAxisRange" in props
        val childScrollable = parentScope.insideScrollable || isScrollable
        val explicitClip = props["IsClipped"] == true
        val nextClip = when {
            isScrollable -> null
            parentScope.isRoot || explicitClip -> intersectRects(parentScope.clipBoundsPx, visualBoxPx)
            else -> parentScope.clipBoundsPx
        }
        return TraversalScope(
            parentNodeId = nodeIdNum,
            isRoot = false,
            clipBoundsPx = nextClip,
            insideScrollable = childScrollable
        )
    }

    private fun intersectRects(a: ComposeRectPx?, b: ComposeRectPx?): ComposeRectPx? {
        if (a == null) return b
        if (b == null) return a
        val left = maxOf(a.left, b.left)
        val top = maxOf(a.top, b.top)
        val right = minOf(a.left + a.width, b.left + b.width)
        val bottom = minOf(a.top + a.height, b.top + b.height)
        return ComposeRectPx(left, top, (right - left).coerceAtLeast(0f), (bottom - top).coerceAtLeast(0f))
    }

    private fun readRawNodeId(node: Any): Int =
        (ReflectionMemberCache.invokeNoArg(node, "getId") as? Number)?.toInt() ?: 0

    private fun resolveSemanticsChildren(node: Any): Iterable<*> {
        return try {
            (ReflectionMemberCache.invokeNoArg(node, "getReplacedChildren") as? Iterable<*>)
                ?: (ReflectionMemberCache.invokeNoArg(node, "getChildren") as? Iterable<*>)
                ?: emptyList<Any>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            emptyList<Any>()
        }
    }

    private data class ResolvedComposeBounds(
        val visualLeftPx: Float,
        val visualTopPx: Float,
        val visualWidthPx: Float,
        val visualHeightPx: Float,
        val touchLeftPx: Float,
        val touchTopPx: Float,
        val touchWidthPx: Float,
        val touchHeightPx: Float
    )

    private fun SemanticsTraversalState.resolveOffsets(isRootRelative: Boolean): Pair<Float, Float> =
        if (isRootRelative) offsetX to offsetY else windowOriginOffsetX to windowOriginOffsetY

    private fun readVisualBounds(node: Any): Pair<ComposeRectPx?, Boolean> {
        val rootBoundsObj = ReflectionMemberCache.invokeNoArg(node, "getBoundsInRoot")
        val isRootRelative = rootBoundsObj != null
        val rawVisual = readRectPx(rootBoundsObj ?: ReflectionMemberCache.invokeNoArg(node, "getBoundsInWindow"))
        val visualRect = rawVisual?.takeIf { it.width > 0f && it.height > 0f }
        return visualRect to isRootRelative
    }

    private fun resolveComposeBounds(
        node: Any,
        state: SemanticsTraversalState,
        isInteractive: Boolean
    ): ResolvedComposeBounds? {
        val (visualRect, isRootRelative) = readVisualBounds(node)
        val explicitTouch = readRectPx(ReflectionMemberCache.invokeNoArg(node, "getTouchBoundsInRoot"))
        val hasPositiveTouchSpan = explicitTouch != null && (explicitTouch.width > 0f || explicitTouch.height > 0f)
        if (visualRect == null && (!isInteractive || !hasPositiveTouchSpan)) return null

        val touchRect = resolveComposeTouchPx(explicitTouch, visualRect) ?: return null
        val (touchOffsetX, touchOffsetY) = state.resolveOffsets(explicitTouch != null || isRootRelative)
        val (visualOffsetX, visualOffsetY) = if (visualRect != null) {
            state.resolveOffsets(isRootRelative)
        } else {
            touchOffsetX to touchOffsetY
        }
        val baseVisual = visualRect ?: ComposeRectPx(touchRect.left, touchRect.top, 0f, 0f)
        return ResolvedComposeBounds(
            visualLeftPx = visualOffsetX + baseVisual.left,
            visualTopPx = visualOffsetY + baseVisual.top,
            visualWidthPx = baseVisual.width,
            visualHeightPx = baseVisual.height,
            touchLeftPx = touchOffsetX + touchRect.left,
            touchTopPx = touchOffsetY + touchRect.top,
            touchWidthPx = touchRect.width,
            touchHeightPx = touchRect.height
        )
    }

    private data class BuiltComposeEntry(
        val snapshot: LayoutAuditor.ComposeNodeSnapshot,
        val visualBoxPx: ComposeRectPx?,
        val breadcrumb: String?
    )

    private fun buildNodeEntry(
        node: Any,
        scope: TraversalScope,
        semanticsProps: Map<String, Any?>,
        entryOrder: Int,
        state: SemanticsTraversalState
    ): BuiltComposeEntry? {
        val isEditable = isEditableSemantics(semanticsProps)
        val isInteractive = isEditable || isInteractiveSemantics(semanticsProps)
        val bounds = resolveComposeBounds(node, state, isInteractive) ?: return null
        val isPassword = "Password" in semanticsProps
        val nodeIdNum = readRawNodeId(node)
        val rawTag = semanticsProps["TestTag"]?.toString()?.trim()?.takeIf { it.isNotBlank() }
        val resolvedId = resolveComposeNodeId(node, semanticsProps, nodeIdNum, isInteractive, isPassword)
            ?: return null
        val breadcrumb = resolveBreadcrumbSegment(semanticsProps, rawTag)
        val nodePath = formatNodePath(state.breadcrumbs, breadcrumb)
        val visualBox = if (bounds.visualWidthPx > 0f && bounds.visualHeightPx > 0f) {
            ComposeRectPx(bounds.visualLeftPx, bounds.visualTopPx, bounds.visualWidthPx, bounds.visualHeightPx)
        } else {
            null
        }
        val clipped = isClippedAgainstAncestor(semanticsProps, visualBox, scope)
        val textVal = extractRedactedText(semanticsProps, isPassword)
        val descVal = extractRedactedContentDesc(semanticsProps, isPassword)
        val snapshot = LayoutAuditor.ComposeNodeSnapshot(
            id = resolvedId,
            className = formatComposeRoleClassName(semanticsProps["Role"]),
            parentNodeId = scope.parentNodeId,
            leftPx = bounds.visualLeftPx,
            topPx = bounds.visualTopPx,
            widthPx = bounds.visualWidthPx,
            heightPx = bounds.visualHeightPx,
            touchLeftPx = bounds.touchLeftPx,
            touchTopPx = bounds.touchTopPx,
            touchWidthPx = bounds.touchWidthPx,
            touchHeightPx = bounds.touchHeightPx,
            isInteractive = isInteractive,
            isEditable = isEditable,
            actions = semanticsProps.keys.filter { it in INTERACTIVE_SEMANTICS_KEYS },
            text = textVal,
            contentDesc = descVal,
            testTag = rawTag,
            nodePath = nodePath,
            isClipped = clipped,
            insideScrollable = scope.insideScrollable,
            entryOrder = entryOrder,
            exitOrder = entryOrder + 1
        )
        return BuiltComposeEntry(snapshot, visualBox, breadcrumb)
    }

    private fun extractRedactedText(props: Map<String, Any?>, isPassword: Boolean): String? {
        val raw = extractFirstStringItem(props["Text"]) ?: extractFirstStringItem(props["EditableText"]) ?: return null
        return if (isPassword) REDACTED_SECRET else raw
    }

    private fun extractRedactedContentDesc(props: Map<String, Any?>, isPassword: Boolean): String? {
        val raw = extractFirstStringItem(props["ContentDescription"]) ?: return null
        return if (isPassword) REDACTED_SECRET else raw
    }

    private fun isClippedAgainstAncestor(
        props: Map<String, Any?>,
        visualBox: ComposeRectPx?,
        scope: TraversalScope
    ): Boolean {
        if ((props["IsClipped"] as? Boolean) == true) return true
        if (scope.insideScrollable || visualBox == null) return false
        val parentClip = scope.clipBoundsPx ?: return false
        return visualBox.left < parentClip.left - CLIP_TOLERANCE_PX ||
            visualBox.top < parentClip.top - CLIP_TOLERANCE_PX ||
            visualBox.left + visualBox.width > parentClip.left + parentClip.width + CLIP_TOLERANCE_PX ||
            visualBox.top + visualBox.height > parentClip.top + parentClip.height + CLIP_TOLERANCE_PX
    }

    private fun resolveBreadcrumbSegment(props: Map<String, Any?>, rawTag: String?): String? {
        if (rawTag != null) return rawTag
        val role = props["Role"]?.toString()?.trim()?.takeIf { it.isNotBlank() }
        if (role != null) return role
        if (props.isEmpty()) return null
        return if ("ScrollBy" in props) "Scrollable" else null
    }

    private fun formatNodePath(ancestors: ArrayDeque<String>, current: String?): String? {
        val segments = ArrayList<String>(ancestors.size + 1)
        for (segment in ancestors) {
            segments.add(segment)
        }
        if (current != null && segments.lastOrNull() != current) {
            segments.add(current)
        }
        if (segments.isEmpty()) return null
        val tailStart = maxOf(0, segments.size - MAX_BREADCRUMB_HOPS)
        return segments.subList(tailStart, segments.size).joinToString(" > ")
    }

    private fun readRectPx(bounds: Any?): ComposeRectPx? {
        if (bounds == null) return null
        val left = ReflectionMemberCache.readFloatProperty(bounds, "getLeft", "left")
        val top = ReflectionMemberCache.readFloatProperty(bounds, "getTop", "top")
        val right = ReflectionMemberCache.readFloatProperty(bounds, "getRight", "right")
        val bottom = ReflectionMemberCache.readFloatProperty(bounds, "getBottom", "bottom")
        if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) return null
        return ComposeRectPx(left, top, right - left, bottom - top)
    }

    private fun resolveComposeTouchPx(
        explicitTouch: ComposeRectPx?,
        visualRect: ComposeRectPx?
    ): ComposeRectPx? {
        if (explicitTouch != null && (explicitTouch.width > 0f || explicitTouch.height > 0f)) {
            return ComposeRectPx(
                left = explicitTouch.left,
                top = explicitTouch.top,
                width = explicitTouch.width.coerceAtLeast(0f),
                height = explicitTouch.height.coerceAtLeast(0f)
            )
        }
        return visualRect
    }

    private fun isEditableSemantics(props: Map<String, Any?>): Boolean {
        val explicit = props["IsEditable"] as? Boolean
        if (explicit == false) return false
        return explicit == true || EDITABLE_SEMANTICS_KEYS.any { it in props }
    }

    private fun isInteractiveSemantics(props: Map<String, Any?>): Boolean {
        val explicitEditable = props["IsEditable"] as? Boolean
        if (explicitEditable == true) return true
        if (explicitEditable == false) {
            return NON_EDITABLE_INTERACTIVE_SEMANTICS_KEYS.any { it in props }
        }
        return INTERACTIVE_SEMANTICS_KEYS.any { it in props }
    }

    private fun isHiddenSemantics(props: Map<String, Any?>): Boolean =
        HIDDEN_SEMANTICS_KEYS.any { it in props }

    private fun resolveSemanticsConfig(node: Any): Any? =
        ReflectionMemberCache.invokeNoArg(node, "getConfig")
            ?: ReflectionMemberCache.invokeNoArg(node, "getUnmergedConfig")

    private fun formatComposeRoleClassName(roleValue: Any?): String {
        val role = roleValue?.toString()?.takeIf { it.isNotBlank() }
        return if (role != null) "ComposeSemanticsNode($role)" else "ComposeSemanticsNode"
    }

    private fun resolveComposeNodeId(
        node: Any,
        semanticsProps: Map<String, Any?>,
        nodeIdNum: Int,
        isInteractive: Boolean,
        isPassword: Boolean = false
    ): String? {
        val testTag = semanticsProps["TestTag"]?.toString()?.takeIf { it.isNotBlank() }
        if (isPassword) return testTag ?: "password_field_$nodeIdNum"
        if (testTag == null && !isInteractive && semanticsProps.isEmpty()) return null
        val directLabel = testTag
            ?: extractFirstStringItem(semanticsProps["ContentDescription"])
            ?: extractFirstStringItem(semanticsProps["Text"])
        if (directLabel != null) return directLabel
        if (isInteractive) {
            resolveDescendantLabel(node)?.let { return it }
        }
        return "compose_node_$nodeIdNum"
    }

    private fun resolveDescendantLabel(node: Any): String? {
        val state = DescendantLabelState()
        state.visited.tryVisit(node)
        descendIntoLabelChildren(node, nextDepth = 1, state = state)
        if (state.parts.isEmpty()) return null
        val joined = state.parts.joinToString(" ")
        return if (joined.length > MAX_LABEL_CHARS) {
            joined.substring(0, MAX_LABEL_CHARS).trimEnd()
        } else {
            joined
        }
    }

    private fun collectDescendantLabelParts(
        node: Any,
        depth: Int,
        state: DescendantLabelState
    ) {
        if (!canVisitDescendantNode(node, depth, state)) return
        state.visitedCount++
        val props = extractSemanticsProperties(resolveSemanticsConfig(node))
        if (isDescendantLabelBarrier(props)) return
        appendLabelValues(props["ContentDescription"], state)
        appendLabelValues(props["Text"], state)
        if (!hasLabelBudget(state)) return
        descendIntoLabelChildren(node, depth + 1, state)
    }

    private fun canVisitDescendantNode(node: Any, depth: Int, state: DescendantLabelState): Boolean {
        if (depth > MAX_LABEL_DEPTH || !hasLabelBudget(state)) return false
        return state.visited.tryVisit(node)
    }

    private fun descendIntoLabelChildren(node: Any, nextDepth: Int, state: DescendantLabelState) {
        for (child in resolveSemanticsChildren(node)) {
            if (!hasLabelBudget(state)) break
            if (child != null) collectDescendantLabelParts(child, nextDepth, state)
        }
    }

    private fun hasLabelBudget(state: DescendantLabelState): Boolean =
        state.visitedCount < MAX_LABEL_NODES && state.charCount < MAX_LABEL_CHARS

    private fun isDescendantLabelBarrier(props: Map<String, Any?>): Boolean =
        isInteractiveSemantics(props) || isHiddenSemantics(props) || "Password" in props

    private fun appendLabelValues(value: Any?, state: DescendantLabelState) {
        for (item in extractStringItems(value)) {
            if (state.charCount >= MAX_LABEL_CHARS) break
            if (state.parts.add(item)) {
                val sep = if (state.charCount > 0) 1 else 0
                state.charCount += sep + item.length
            }
        }
    }

    private fun extractFirstStringItem(value: Any?): String? =
        extractStringItems(value).firstOrNull()

    private fun extractStringItems(value: Any?): List<String> {
        if (value == null) return emptyList()
        if (value is Iterable<*>) {
            return value.mapNotNull { item ->
                item?.toString()?.trim()?.takeIf { it.isNotBlank() }
            }
        }
        val single = value.toString().trim()
        return if (single.isNotBlank()) listOf(single) else emptyList()
    }
}
