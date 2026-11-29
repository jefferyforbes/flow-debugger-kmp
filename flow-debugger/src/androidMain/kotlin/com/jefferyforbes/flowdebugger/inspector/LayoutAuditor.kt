package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.SpacingInsets
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.ViewInspection
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
import java.io.File
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Inspects the active Android View and Jetpack Compose semantics hierarchy to produce structured
 * `LayoutAuditReport` payloads with component bounds, padding/margins, and touch-target
 * accessibility violations.
 */
object LayoutAuditor {

    internal var auditIoDispatcher: CoroutineDispatcher
        get() = AuditReportWriter.auditIoDispatcher
        set(value) {
            AuditReportWriter.auditIoDispatcher = value
        }

    private val jsonSerializer = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    internal data class ComposeNodeSnapshot(
        val id: String,
        val className: String,
        val parentNodeId: Int,
        val leftPx: Float,
        val topPx: Float,
        val widthPx: Float,
        val heightPx: Float,
        val touchLeftPx: Float,
        val touchTopPx: Float,
        val touchWidthPx: Float,
        val touchHeightPx: Float,
        val isInteractive: Boolean,
        val isEditable: Boolean = false,
        val actions: List<String> = emptyList(),
        val text: String? = null,
        val contentDesc: String? = null,
        val testTag: String? = null,
        val nodePath: String? = null,
        val isClipped: Boolean = false,
        val insideScrollable: Boolean = false,
        val entryOrder: Int = -1,
        val exitOrder: Int = -1
    )

    internal fun isInteractiveView(view: View): Boolean {
        if (isComposeView(view.javaClass)) {
            return false
        }
        return view.isClickable ||
            view.isLongClickable ||
            view.isFocusable ||
            view.hasOnClickListeners() ||
            isEditableView(view)
    }

    private fun isEditableView(view: View): Boolean {
        return view is EditText || hasEditableClassAncestor(view.javaClass)
    }

    private fun hasEditableClassAncestor(clazz: Class<*>?): Boolean {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            if (current.simpleName in EDITABLE_VIEW_CLASS_NAMES) return true
            current = current.superclass
        }
        return false
    }

    internal fun isDebuggerOverlayView(view: View): Boolean {
        val tagStr = view.tag?.toString() ?: return false
        return tagStr.startsWith("TAG_FLOW_DEBUGGER") ||
            tagStr.startsWith("TAG_TOUCH_TARGET") ||
            tagStr.startsWith("TAG_LAYOUT_BOUNDS")
    }

    @Volatile
    internal var reportSink: ((LayoutAuditReport) -> Unit)? = null

    internal fun audit(
        activity: Activity,
        minTouchTargetDp: Int = 48,
        publishToController: Boolean
    ): String {
        return runOnMainThreadIfNeeded {
            auditInternal(activity, minTouchTargetDp, publishToController)
        }
    }

    fun audit(activity: Activity, minTouchTargetDp: Int = 48): String =
        audit(activity, minTouchTargetDp, publishToController = true)

    private fun runOnMainThreadIfNeeded(block: () -> String): String {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return block()
        val currentLooper = runCatching { Looper.myLooper() }.getOrNull()
        if (currentLooper == mainLooper) return block()

        val latch = CountDownLatch(1)
        var result: String? = null
        var failure: Throwable? = null
        val posted = Handler(mainLooper).post {
            try {
                result = block()
            } catch (t: Throwable) {
                failure = t
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return block()
        val completed = try {
            latch.await(5, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return buildJsonObject {
                put("error", "Layout audit interrupted waiting for main thread")
            }.toString()
        }
        failure?.let {
            if (it is CancellationException) throw it
            if (it is VirtualMachineError) throw it
            return buildJsonObject {
                put("error", "Layout audit failed on main thread: ${it.message ?: it.javaClass.simpleName}")
            }.toString()
        }
        if (!completed) {
            return buildJsonObject {
                put("error", "Layout audit timed out waiting for main thread")
            }.toString()
        }
        return result ?: buildJsonObject {
            put("error", "Layout audit timed out waiting for main thread")
        }.toString()
    }

    private fun auditInternal(
        activity: Activity,
        minTouchTargetDp: Int,
        publishToController: Boolean = true
    ): String {
        val primaryDecor = activity.window.decorView as? ViewGroup
            ?: return buildJsonObject { put("error", "DecorView is not a ViewGroup") }.toString()

        val rawDensity = activity.resources.displayMetrics.density
        val density = if (rawDensity.isFinite() && rawDensity > 0f) rawDensity else 1f
        val screenWidthDp = (activity.resources.displayMetrics.widthPixels / density).roundToInt()
        val screenHeightDp = (activity.resources.displayMetrics.heightPixels / density).roundToInt()

        val windowRoots = resolveWindowRootsForAudit(activity)
        val windowLayers = buildWindowLayerInfos(primaryDecor, windowRoots, density, screenWidthDp, screenHeightDp)
        val interactiveList = mutableListOf<TouchTargetViolation>()
        val viewList = mutableListOf<ViewInspection>()
        val auditedNodes = mutableListOf<LayoutDefectDetector.AuditedNodeRecord>()
        val context = AuditTraversalContext(
            decorView = primaryDecor,
            density = density,
            viewList = viewList,
            interactiveList = interactiveList,
            auditedNodes = auditedNodes,
            minTouchTargetDp = minTouchTargetDp
        )

        var violationCount = 0
        for (windowRoot in windowRoots) {
            violationCount += inspectWindowRoot(windowRoot, context)
        }

        val capabilities = buildCapabilities(context.sawCompose, windowRoots.size)
        val defects = LayoutDefectDetector.detect(auditedNodes, screenWidthDp, screenHeightDp, capabilities)

        val report = LayoutAuditReport(
            activityName = resolveCleanActivityName(activity),
            density = density,
            screenWidthDp = screenWidthDp,
            screenHeightDp = screenHeightDp,
            targetThresholdDp = minTouchTargetDp,
            touchTargetViolationsCount = violationCount,
            totalInteractiveElements = interactiveList.size,
            totalViewsInspected = viewList.size,
            interactiveElements = interactiveList,
            views = viewList,
            schemaVersion = 2,
            auditSource = "flow-debugger-sdk",
            capabilities = capabilities,
            defects = defects,
            layoutIssuesCount = defects.size,
            windows = windowLayers
        )

        if (publishToController) {
            reportSink?.invoke(report)
        }
        val jsonString = jsonSerializer.encodeToString(report)
        AuditReportWriter.dispatchAuditOutputAsync(activity, jsonString)
        return jsonString
    }

    internal fun resolveCleanActivityName(activity: Activity): String {
        return activity.javaClass.name
            .substringBefore("\$ByteBuddy\$")
            .substringBefore("\$Subclass")
            .substringAfterLast('.')
            .substringAfterLast('$')
            .ifEmpty { "Activity" }
    }

    @Volatile
    internal var activeRootViewsProvider: ((Activity) -> List<View>)? = null

    internal fun getActiveRootViews(
        activity: Activity,
        customWmgClass: Class<*>? = null,
        customWmgInstance: Any? = null
    ): List<View> {
        activeRootViewsProvider?.let { return it(activity) }
        return WindowRootResolver.resolveActiveRootViews(activity, customWmgClass, customWmgInstance)
    }

    internal fun resolveWindowOffset(rootView: View, activityDecor: View?): Pair<Int, Int> =
        WindowRootResolver.resolveWindowOffset(rootView, activityDecor)

    private data class ViewTraversalScope(
        val parentKey: Int,
        val parentId: String?,
        val clipRectDp: ComponentBounds?,
        val insideScrollable: Boolean
    )

    private class AuditTraversalContext(
        val decorView: ViewGroup,
        val density: Float,
        val viewList: MutableList<ViewInspection>,
        val interactiveList: MutableList<TouchTargetViolation>,
        val auditedNodes: MutableList<LayoutDefectDetector.AuditedNodeRecord>,
        val minTouchTargetDp: Int = 48,
        var currentRoot: View = decorView,
        var currentWindowId: Int = 0,
        var currentWindowLayer: WindowLayerInfo.WindowLayer = WindowLayerInfo.WindowLayer.PRIMARY,
        var currentWindowOffset: Pair<Int, Int> = 0 to 0,
        var orderCounter: Int = 0,
        var sawCompose: Boolean = false
    ) {
        val currentRootLocation = IntArray(2)
        val locationBuffer = IntArray(2)
        val seenSemanticsOwners: IdentityHashMap<Any, Boolean> = IdentityHashMap()
        val breadcrumbs: ArrayDeque<String> = ArrayDeque()
    }

    private fun resolveWindowRootsForAudit(activity: Activity): List<WindowRootResolver.ResolvedWindowRoot> {
        val override = activeRootViewsProvider
        if (override != null) {
            return override(activity).mapIndexed { index, view ->
                WindowRootResolver.ResolvedWindowRoot(
                    view = view,
                    windowId = index,
                    layer = if (index == 0) WindowLayerInfo.WindowLayer.PRIMARY else WindowLayerInfo.WindowLayer.DIALOG,
                    title = null
                )
            }
        }
        return WindowRootResolver.resolveActiveWindowRoots(activity)
    }

    private fun buildWindowLayerInfos(
        primaryDecor: View,
        roots: List<WindowRootResolver.ResolvedWindowRoot>,
        density: Float,
        screenWidthDp: Int,
        screenHeightDp: Int
    ): List<WindowLayerInfo> {
        return roots.mapIndexed { idx, root ->
            val bounds = computeWindowBoundsDp(root.view, primaryDecor, density, screenWidthDp, screenHeightDp)
            WindowLayerInfo(
                windowId = if (root.windowId >= 0) root.windowId else idx,
                layer = root.layer,
                boundsDp = bounds,
                title = root.title
            )
        }
    }

    private fun computeWindowBoundsDp(
        view: View,
        primaryDecor: View,
        density: Float,
        fallbackWidthDp: Int,
        fallbackHeightDp: Int
    ): ComponentBounds {
        val (offX, offY) = if (view === primaryDecor) 0 to 0 else resolveWindowOffset(view, primaryDecor)
        val wDp = if (view.width > 0) (view.width / density).roundToInt() else fallbackWidthDp
        val hDp = if (view.height > 0) (view.height / density).roundToInt() else fallbackHeightDp
        val lDp = (offX / density).roundToInt()
        val tDp = (offY / density).roundToInt()
        return ComponentBounds(lDp, tDp, lDp + wDp, tDp + hDp, wDp, hDp)
    }

    private fun buildCapabilities(sawCompose: Boolean, windowCount: Int): Set<HierarchyCapability> {
        val caps = linkedSetOf(HierarchyCapability.CLIP_BOUNDS, HierarchyCapability.PADDING_INSETS)
        if (sawCompose) caps.add(HierarchyCapability.COMPOSE_SEMANTICS)
        if (windowCount > 1) caps.add(HierarchyCapability.MULTI_WINDOW)
        return caps
    }

    private fun inspectWindowRoot(
        windowRoot: WindowRootResolver.ResolvedWindowRoot,
        context: AuditTraversalContext
    ): Int {
        context.currentRoot = windowRoot.view
        context.currentWindowId = windowRoot.windowId
        context.currentWindowLayer = windowRoot.layer
        windowRoot.view.getLocationInWindow(context.currentRootLocation)
        context.currentWindowOffset = resolveWindowOffset(windowRoot.view, context.decorView)
        context.breadcrumbs.clear()
        val initialScope = ViewTraversalScope(parentKey = -1, parentId = null, clipRectDp = null, insideScrollable = false)
        return traverseViewHierarchy(windowRoot.view, initialScope, context)
    }

    private fun traverseViewHierarchy(
        view: View,
        scope: ViewTraversalScope,
        context: AuditTraversalContext
    ): Int {
        if (!view.isShown || isDebuggerOverlayView(view)) return 0
        val entryOrder = context.orderCounter++
        val outcome = inspectSingleView(view, scope, entryOrder, context)
        var violations = outcome.violations
        val viewName = outcome.idName
        val pushedBreadcrumb = outcome.breadcrumb?.let { label ->
            context.breadcrumbs.addLast(label)
            true
        } ?: false

        violations += inspectViewComposeNodes(view, viewName, entryOrder, context)

        if (view is ViewGroup) {
            val childScrollable = scope.insideScrollable || isScrollableViewGroup(view)
            val childClip = resolveChildClipRect(view, outcome.boundsDp, scope.clipRectDp, childScrollable, context)
            val childScope = ViewTraversalScope(
                parentKey = System.identityHashCode(view),
                parentId = viewName,
                clipRectDp = childClip,
                insideScrollable = childScrollable
            )
            for (i in 0 until view.childCount) {
                view.getChildAt(i)?.let { child ->
                    violations += traverseViewHierarchy(child, childScope, context)
                }
            }
        }

        if (pushedBreadcrumb) context.breadcrumbs.removeLast()
        val exitOrder = context.orderCounter++
        if (outcome.auditedRecordIndex >= 0) {
            val prev = context.auditedNodes[outcome.auditedRecordIndex]
            context.auditedNodes[outcome.auditedRecordIndex] = prev.copy(exitOrder = exitOrder)
        }
        return violations
    }

    private fun resolveChildClipRect(
        view: ViewGroup,
        boundsDp: ComponentBounds?,
        parentClip: ComponentBounds?,
        childScrollable: Boolean,
        context: AuditTraversalContext
    ): ComponentBounds? {
        if (childScrollable || boundsDp == null || view === context.currentRoot || view == context.decorView) {
            return if (childScrollable) null else parentClip
        }
        val clips = runCatching { view.clipChildren }.getOrDefault(false)
        if (!clips) return parentClip
        if (parentClip == null) return boundsDp
        val l = maxOf(parentClip.left, boundsDp.left)
        val t = maxOf(parentClip.top, boundsDp.top)
        val r = minOf(parentClip.right, boundsDp.right)
        val b = minOf(parentClip.bottom, boundsDp.bottom)
        return ComponentBounds(l, t, r, b, (r - l).coerceAtLeast(0), (b - t).coerceAtLeast(0))
    }

    private fun isScrollableViewGroup(view: View): Boolean {
        var current: Class<*>? = view.javaClass
        while (current != null && current != Any::class.java) {
            if (current.simpleName in SCROLLABLE_VIEW_CLASS_NAMES) return true
            current = current.superclass
        }
        return false
    }

    private data class SingleViewOutcome(
        val idName: String,
        val violations: Int,
        val boundsDp: ComponentBounds?,
        val auditedRecordIndex: Int,
        val breadcrumb: String?
    )

    private fun inspectSingleView(
        view: View,
        scope: ViewTraversalScope,
        entryOrder: Int,
        context: AuditTraversalContext
    ): SingleViewOutcome {
        val entryName = getViewIdName(view)
        if (view.width <= 0 || view.height <= 0) {
            return SingleViewOutcome(entryName, 0, null, -1, null)
        }
        view.getLocationInWindow(context.locationBuffer)
        val visualBoundsDp = computeViewBoundsDp(view, context)
            ?: return SingleViewOutcome(entryName, 0, null, -1, null)

        val className = view.javaClass.simpleName.ifEmpty { "View" }
        val breadcrumb = resolveViewBreadcrumb(entryName, className, view, context)
        val nodePath = formatViewNodePath(context.breadcrumbs, breadcrumb)
        val windowLayerName = context.currentWindowLayer.name.lowercase()
        val textVal = extractViewTextSafe(view)
        val contentDescVal = extractViewContentDescSafe(view)
        val clickable = isInteractiveView(view)
        val isLeaf = view !is ViewGroup || view.childCount == 0
        val clipped = isViewClipped(visualBoundsDp, scope)

        context.viewList.add(
            ViewInspection(
                id = entryName,
                className = className,
                boundsDp = visualBoundsDp,
                paddingDp = computeViewPaddingDp(view, context.density),
                marginDp = extractMarginInsets(view, context.density),
                nodePath = nodePath,
                text = textVal,
                contentDesc = contentDescVal,
                isClickable = clickable,
                isClipped = clipped,
                windowLayer = windowLayerName,
                parentId = scope.parentId
            )
        )

        val editable = isEditableView(view)
        val eligibleInteractive = isEligibleInteractiveView(clickable, view, context)
        val recordIdx = context.auditedNodes.size
        context.auditedNodes.add(
            LayoutDefectDetector.AuditedNodeRecord(
                id = entryName,
                className = className,
                boundsDp = visualBoundsDp,
                parentKey = scope.parentKey,
                windowId = context.currentWindowId,
                windowLayer = context.currentWindowLayer,
                entryOrder = entryOrder,
                exitOrder = entryOrder + 1,
                isInteractive = eligibleInteractive,
                isEditable = editable,
                isClipped = clipped,
                isLeafOrInteractive = isLeaf || eligibleInteractive,
                insideScrollable = scope.insideScrollable,
                text = textVal,
                contentDesc = contentDescVal,
                nodePath = nodePath
            )
        )

        if (!eligibleInteractive) {
            return SingleViewOutcome(entryName, 0, visualBoundsDp, recordIdx, breadcrumb)
        }
        val isViolation = recordInteractiveElement(
            candidate = InteractiveTargetCandidate(
                entryName = entryName,
                className = className,
                widthDp = visualBoundsDp.width,
                heightDp = visualBoundsDp.height,
                boundsDp = visualBoundsDp,
                isEditable = editable,
                nodePath = nodePath,
                contentDesc = contentDescVal,
                text = textVal,
                windowLayer = windowLayerName
            ),
            context = context
        )
        return SingleViewOutcome(entryName, if (isViolation) 1 else 0, visualBoundsDp, recordIdx, breadcrumb)
    }

    private fun computeViewBoundsDp(view: View, context: AuditTraversalContext): ComponentBounds? {
        val density = context.density
        val (offX, offY) = context.currentWindowOffset
        val leftDp = ((context.locationBuffer[0] - context.currentRootLocation[0] + offX) / density).roundToInt()
        val topDp = ((context.locationBuffer[1] - context.currentRootLocation[1] + offY) / density).roundToInt()
        val widthDp = (view.width / density).roundToInt()
        val heightDp = (view.height / density).roundToInt()
        if (widthDp <= 0 || heightDp <= 0) return null
        return ComponentBounds(leftDp, topDp, leftDp + widthDp, topDp + heightDp, widthDp, heightDp)
    }

    private fun computeViewPaddingDp(view: View, density: Float): SpacingInsets = SpacingInsets(
        left = (view.paddingLeft / density).roundToInt(),
        top = (view.paddingTop / density).roundToInt(),
        right = (view.paddingRight / density).roundToInt(),
        bottom = (view.paddingBottom / density).roundToInt()
    )

    private fun isEligibleInteractiveView(clickable: Boolean, view: View, context: AuditTraversalContext): Boolean =
        clickable && view !== context.currentRoot && view != context.decorView && view.id != android.R.id.content

    private fun isViewClipped(boundsDp: ComponentBounds, scope: ViewTraversalScope): Boolean {
        if (scope.insideScrollable) return false
        val clip = scope.clipRectDp ?: return false
        return boundsDp.left < clip.left - 1 ||
            boundsDp.top < clip.top - 1 ||
            boundsDp.right > clip.right + 1 ||
            boundsDp.bottom > clip.bottom + 1
    }

    private fun resolveViewBreadcrumb(entryName: String, className: String, view: View, context: AuditTraversalContext): String? {
        if (view === context.currentRoot || view == context.decorView || view.id == android.R.id.content) return null
        return if (entryName != "no-id" && !entryName.startsWith("0x")) entryName else className
    }

    private fun formatViewNodePath(ancestors: ArrayDeque<String>, current: String?): String? {
        val list = ArrayList<String>(ancestors.size + 1)
        for (segment in ancestors) list.add(segment)
        if (current != null && list.lastOrNull() != current) list.add(current)
        if (list.isEmpty()) return null
        val start = maxOf(0, list.size - 6)
        return list.subList(start, list.size).joinToString(" > ")
    }

    private fun extractViewTextSafe(view: View): String? {
        val tv = view as? TextView ?: return null
        val raw = runCatching { tv.text?.toString()?.trim() }.getOrNull()?.takeIf { !it.isNullOrEmpty() } ?: return null
        return if (isPasswordTextView(tv)) "[REDACTED]" else raw
    }

    private fun extractViewContentDescSafe(view: View): String? {
        val raw = runCatching { view.contentDescription?.toString()?.trim() }.getOrNull()?.takeIf { !it.isNullOrEmpty() }
            ?: return null
        val tv = view as? TextView
        return if (tv != null && isPasswordTextView(tv)) "[REDACTED]" else raw
    }

    private fun isPasswordTextView(tv: TextView): Boolean =
        isPasswordInputType(tv.inputType) || tv.transformationMethod is PasswordTransformationMethod

    private fun isPasswordInputType(inputType: Int): Boolean {
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val cls = inputType and InputType.TYPE_MASK_CLASS
        if (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) return true
        return cls == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            )
    }

    private fun extractMarginInsets(view: View, density: Float): SpacingInsets? {
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return null
        return SpacingInsets(
            left = (lp.leftMargin / density).roundToInt(),
            top = (lp.topMargin / density).roundToInt(),
            right = (lp.rightMargin / density).roundToInt(),
            bottom = (lp.bottomMargin / density).roundToInt()
        )
    }

    private fun inspectViewComposeNodes(
        view: View,
        hostViewId: String,
        parentHostEntry: Int,
        context: AuditTraversalContext
    ): Int {
        var violations = 0
        val (offX, offY) = context.currentWindowOffset
        val nodes = extractComposeNodes(view, context.currentRootLocation, context.seenSemanticsOwners, offX.toFloat(), offY.toFloat())
        if (nodes.isEmpty()) return 0
        context.sawCompose = true
        val hostSeed = System.identityHashCode(view)
        val orderBase = context.orderCounter
        var maxExit = 0
        for (composeNode in nodes) {
            if (composeNode.exitOrder > maxExit) maxExit = composeNode.exitOrder
            if (recordSingleComposeNode(composeNode, hostViewId, hostSeed, orderBase, parentHostEntry, context)) {
                violations++
            }
        }
        context.orderCounter += maxOf(maxExit + 1, nodes.size * 2)
        return violations
    }

    private fun recordSingleComposeNode(
        composeNode: ComposeNodeSnapshot,
        hostViewId: String,
        hostSeed: Int,
        orderBase: Int,
        parentHostEntry: Int,
        context: AuditTraversalContext
    ): Boolean {
        if (!hasFiniteVisualCoords(composeNode)) return false
        val visualBoundsDp = computeComposeVisualBoundsDp(composeNode, context.density)
        val windowLayerName = context.currentWindowLayer.name.lowercase()
        visualBoundsDp?.let { vb -> recordComposeViewInspection(composeNode, vb, windowLayerName, hostViewId, context) }

        val touchBoundsDp = resolveComposeTouchBoundsDp(composeNode, context.density)
        val effectiveBoundsDp = touchBoundsDp ?: visualBoundsDp
        if (effectiveBoundsDp != null && effectiveBoundsDp.width > 0 && effectiveBoundsDp.height > 0) {
            recordComposeAuditedNode(
                composeNode = composeNode,
                boundsDp = visualBoundsDp ?: effectiveBoundsDp,
                hostSeed = hostSeed,
                orderBase = orderBase,
                parentHostEntry = parentHostEntry,
                context = context
            )
        }
        if (!composeNode.isInteractive) return false

        val effectiveWidthDp = touchBoundsDp?.width ?: ((composeNode.widthPx / context.density).roundToInt())
        val effectiveHeightDp = touchBoundsDp?.height ?: ((composeNode.heightPx / context.density).roundToInt())
        if (effectiveWidthDp <= 0 && effectiveHeightDp <= 0) return false

        return recordInteractiveElement(
            candidate = InteractiveTargetCandidate(
                entryName = composeNode.id,
                className = composeNode.className,
                widthDp = effectiveWidthDp,
                heightDp = effectiveHeightDp,
                boundsDp = effectiveBoundsDp,
                isEditable = composeNode.isEditable,
                actions = composeNode.actions,
                nodePath = composeNode.nodePath,
                contentDesc = composeNode.contentDesc,
                text = composeNode.text,
                testTag = composeNode.testTag,
                windowLayer = windowLayerName
            ),
            context = context
        )
    }

    private fun computeComposeVisualBoundsDp(composeNode: ComposeNodeSnapshot, density: Float): ComponentBounds? {
        val cWidthDp = (composeNode.widthPx / density).roundToInt()
        val cHeightDp = (composeNode.heightPx / density).roundToInt()
        if (cWidthDp <= 0 || cHeightDp <= 0) return null
        val cLeftDp = (composeNode.leftPx / density).roundToInt()
        val cTopDp = (composeNode.topPx / density).roundToInt()
        return ComponentBounds(cLeftDp, cTopDp, cLeftDp + cWidthDp, cTopDp + cHeightDp, cWidthDp, cHeightDp)
    }

    private fun recordComposeViewInspection(
        composeNode: ComposeNodeSnapshot,
        visualBoundsDp: ComponentBounds,
        windowLayerName: String,
        hostViewId: String,
        context: AuditTraversalContext
    ) {
        context.viewList.add(
            ViewInspection(
                id = composeNode.id,
                className = composeNode.className,
                boundsDp = visualBoundsDp,
                paddingDp = SpacingInsets(left = 0, top = 0, right = 0, bottom = 0),
                marginDp = null,
                nodePath = composeNode.nodePath,
                text = composeNode.text,
                contentDesc = composeNode.contentDesc,
                testTag = composeNode.testTag,
                isClickable = composeNode.isInteractive,
                isClipped = composeNode.isClipped,
                windowLayer = windowLayerName,
                parentId = hostViewId
            )
        )
    }

    private fun recordComposeAuditedNode(
        composeNode: ComposeNodeSnapshot,
        boundsDp: ComponentBounds,
        hostSeed: Int,
        orderBase: Int,
        parentHostEntry: Int,
        context: AuditTraversalContext
    ) {
        val nodeEntry = if (composeNode.entryOrder >= 0) orderBase + composeNode.entryOrder else parentHostEntry
        val nodeExit = if (composeNode.exitOrder > composeNode.entryOrder) orderBase + composeNode.exitOrder else nodeEntry + 1
        context.auditedNodes.add(
            LayoutDefectDetector.AuditedNodeRecord(
                id = composeNode.id,
                className = composeNode.className,
                boundsDp = boundsDp,
                parentKey = (hostSeed * 31) xor composeNode.parentNodeId,
                windowId = context.currentWindowId,
                windowLayer = context.currentWindowLayer,
                entryOrder = nodeEntry,
                exitOrder = nodeExit,
                isInteractive = composeNode.isInteractive,
                isEditable = composeNode.isEditable,
                isClipped = composeNode.isClipped,
                isLeafOrInteractive = composeNode.isInteractive || composeNode.text != null || composeNode.contentDesc != null,
                insideScrollable = composeNode.insideScrollable,
                text = composeNode.text,
                contentDesc = composeNode.contentDesc,
                nodePath = composeNode.nodePath
            )
        )
    }

    private fun hasFiniteVisualCoords(composeNode: ComposeNodeSnapshot): Boolean =
        composeNode.leftPx.isFinite() &&
            composeNode.topPx.isFinite() &&
            composeNode.widthPx.isFinite() &&
            composeNode.heightPx.isFinite()

    private fun resolveComposeTouchBoundsDp(composeNode: ComposeNodeSnapshot, density: Float): ComponentBounds? {
        if (!composeNode.touchLeftPx.isFinite() ||
            !composeNode.touchTopPx.isFinite() ||
            !composeNode.touchWidthPx.isFinite() ||
            !composeNode.touchHeightPx.isFinite()
        ) {
            return null
        }
        val rawTouchWidthDp = (composeNode.touchWidthPx / density).roundToInt()
        val rawTouchHeightDp = (composeNode.touchHeightPx / density).roundToInt()
        if (rawTouchWidthDp <= 0 && rawTouchHeightDp <= 0) return null
        val tLeftDp = (composeNode.touchLeftPx / density).roundToInt()
        val tTopDp = (composeNode.touchTopPx / density).roundToInt()
        return ComponentBounds(
            left = tLeftDp,
            top = tTopDp,
            right = tLeftDp + rawTouchWidthDp,
            bottom = tTopDp + rawTouchHeightDp,
            width = rawTouchWidthDp,
            height = rawTouchHeightDp
        )
    }

    private data class InteractiveTargetCandidate(
        val entryName: String,
        val className: String,
        val widthDp: Int,
        val heightDp: Int,
        val boundsDp: ComponentBounds? = null,
        val isEditable: Boolean = false,
        val actions: List<String> = emptyList(),
        val nodePath: String? = null,
        val contentDesc: String? = null,
        val text: String? = null,
        val testTag: String? = null,
        val windowLayer: String? = null
    )

    private fun recordInteractiveElement(
        candidate: InteractiveTargetCandidate,
        context: AuditTraversalContext
    ): Boolean {
        val minTargetDp = context.minTouchTargetDp
        val passes = candidate.widthDp >= minTargetDp && candidate.heightDp >= minTargetDp
        val deficit = if (passes) {
            null
        } else {
            DeficitDp(
                widthDeficit = (minTargetDp - candidate.widthDp).coerceAtLeast(0),
                heightDeficit = (minTargetDp - candidate.heightDp).coerceAtLeast(0)
            )
        }
        val remediation = if (passes) null else resolveSuggestedRemediation(candidate.className, minTargetDp)

        context.interactiveList.add(
            TouchTargetViolation(
                id = candidate.entryName,
                className = candidate.className,
                widthDp = candidate.widthDp,
                heightDp = candidate.heightDp,
                passes48dp = passes,
                targetThresholdDp = minTargetDp,
                deficitDp = deficit,
                suggestedRemediation = remediation,
                boundsDp = candidate.boundsDp,
                isEditable = candidate.isEditable,
                actions = candidate.actions,
                nodePath = candidate.nodePath,
                contentDesc = candidate.contentDesc,
                text = candidate.text,
                testTag = candidate.testTag,
                windowLayer = candidate.windowLayer
            )
        )
        return !passes
    }

    private fun resolveSuggestedRemediation(className: String, minTargetDp: Int = 48): String {
        val isCompose = className.startsWith("ComposeSemanticsNode") || className.contains("Compose")
        return if (isCompose) {
            "Modifier.defaultMinSize(minWidth = ${minTargetDp}.dp, minHeight = ${minTargetDp}.dp)"
        } else {
            "android:minWidth=\"${minTargetDp}dp\" android:minHeight=\"${minTargetDp}dp\""
        }
    }

    internal fun extractComposeNodes(
        view: View,
        rootLocation: IntArray,
        seenOwners: IdentityHashMap<Any, Boolean>? = null,
        windowOffsetX: Float = 0f,
        windowOffsetY: Float = 0f
    ): List<ComposeNodeSnapshot> = ComposeSemanticsExtractor.extractComposeNodes(
        view = view,
        rootLocation = rootLocation,
        seenOwners = seenOwners,
        windowOffsetX = windowOffsetX,
        windowOffsetY = windowOffsetY
    )

    internal fun extractSemanticsProperties(config: Any?): Map<String, Any?> =
        ComposeSemanticsExtractor.extractSemanticsProperties(config)

    internal fun resolveSemanticsKeyName(keyObj: Any): String =
        ComposeSemanticsExtractor.resolveSemanticsKeyName(keyObj)

    internal fun stripSemanticsKeyPrefix(rawName: String): String =
        ComposeSemanticsExtractor.stripSemanticsKeyPrefix(rawName)

    internal fun isComposeView(clazz: Class<*>): Boolean =
        ReflectionMemberCache.isComposeView(clazz)

    internal fun awaitAuditIoForTesting() = AuditReportWriter.awaitAuditIoForTesting()

    internal fun shutdown() = AuditReportWriter.shutdown()

    internal fun clearCacheForTesting() {
        AuditReportWriter.resetForTesting()
        activeRootViewsProvider = null
        ReflectionMemberCache.clear()
        WindowRootResolver.resetForTesting()
    }

    internal fun atomicTempPrefix(fileName: String): String =
        AuditReportWriter.atomicTempPrefix(fileName)

    internal fun writeAtomicallySafely(targetFile: File, content: String) =
        AuditReportWriter.writeAtomicallySafely(targetFile, content)

    private val SCROLLABLE_VIEW_CLASS_NAMES = setOf(
        "ScrollView",
        "HorizontalScrollView",
        "NestedScrollView",
        "RecyclerView",
        "AbsListView",
        "ListView",
        "GridView",
        "ViewPager",
        "ViewPager2"
    )

    private val EDITABLE_VIEW_CLASS_NAMES = setOf(
        "EditText",
        "AutoCompleteTextView",
        "MultiAutoCompleteTextView",
        "TextInputEditText",
        "AppCompatEditText"
    )

    private fun getViewIdName(view: View): String {
        if (view.id == View.NO_ID) return "no-id"
        return try {
            view.resources.getResourceEntryName(view.id)
        } catch (_: Exception) {
            "0x${Integer.toHexString(view.id)}"
        }
    }
}
