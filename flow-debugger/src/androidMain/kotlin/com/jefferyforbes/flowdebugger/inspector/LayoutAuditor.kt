package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.SpacingInsets
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.ViewInspection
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

        val activeRoots = getActiveRootViews(activity)
        val interactiveList = mutableListOf<TouchTargetViolation>()
        val viewList = mutableListOf<ViewInspection>()
        val context = AuditTraversalContext(
            decorView = primaryDecor,
            density = density,
            viewList = viewList,
            interactiveList = interactiveList,
            minTouchTargetDp = minTouchTargetDp
        )

        var violationCount = 0
        for (root in activeRoots) {
            context.currentRoot = root
            root.getLocationInWindow(context.currentRootLocation)
            context.currentWindowOffset = resolveWindowOffset(root, primaryDecor)
            val rootViews = mutableListOf<View>()
            collectVisibleViews(root, rootViews)
            violationCount += inspectAllViews(rootViews, context)
        }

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
            views = viewList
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

    private class AuditTraversalContext(
        val decorView: ViewGroup,
        val density: Float,
        val viewList: MutableList<ViewInspection>,
        val interactiveList: MutableList<TouchTargetViolation>,
        val minTouchTargetDp: Int = 48,
        var currentRoot: View = decorView,
        var currentWindowOffset: Pair<Int, Int> = 0 to 0
    ) {
        val currentRootLocation = IntArray(2)
        val locationBuffer = IntArray(2)
        val seenSemanticsOwners: IdentityHashMap<Any, Boolean> = IdentityHashMap()
    }

    private fun inspectAllViews(allViews: List<View>, context: AuditTraversalContext): Int {
        var violationCount = 0
        for (v in allViews) {
            violationCount += inspectSingleView(v, context)
            violationCount += inspectViewComposeNodes(v, context)
        }
        return violationCount
    }

    private fun inspectSingleView(view: View, context: AuditTraversalContext): Int {
        if (view.width <= 0 || view.height <= 0) return 0
        view.getLocationInWindow(context.locationBuffer)

        val density = context.density
        val (offX, offY) = context.currentWindowOffset
        val leftDp = ((context.locationBuffer[0] - context.currentRootLocation[0] + offX) / density).roundToInt()
        val topDp = ((context.locationBuffer[1] - context.currentRootLocation[1] + offY) / density).roundToInt()
        val widthDp = (view.width / density).roundToInt()
        val heightDp = (view.height / density).roundToInt()
        if (widthDp <= 0 || heightDp <= 0) return 0

        val entryName = getViewIdName(view)
        val className = view.javaClass.simpleName.ifEmpty { "View" }
        val visualBoundsDp = ComponentBounds(
            left = leftDp,
            top = topDp,
            right = leftDp + widthDp,
            bottom = topDp + heightDp,
            width = widthDp,
            height = heightDp
        )
        context.viewList.add(
            ViewInspection(
                id = entryName,
                className = className,
                boundsDp = visualBoundsDp,
                paddingDp = SpacingInsets(
                    left = (view.paddingLeft / density).roundToInt(),
                    top = (view.paddingTop / density).roundToInt(),
                    right = (view.paddingRight / density).roundToInt(),
                    bottom = (view.paddingBottom / density).roundToInt()
                ),
                marginDp = extractMarginInsets(view, density)
            )
        )

        if (!isInteractiveView(view) || view === context.currentRoot || view == context.decorView || view.id == android.R.id.content) {
            return 0
        }
        val isViolation = recordInteractiveElement(
            candidate = InteractiveTargetCandidate(
                entryName = entryName,
                className = className,
                widthDp = widthDp,
                heightDp = heightDp,
                boundsDp = visualBoundsDp,
                isEditable = isEditableView(view)
            ),
            context = context
        )
        return if (isViolation) 1 else 0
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

    private fun inspectViewComposeNodes(view: View, context: AuditTraversalContext): Int {
        var violations = 0
        val (offX, offY) = context.currentWindowOffset
        for (composeNode in extractComposeNodes(view, context.currentRootLocation, context.seenSemanticsOwners, offX.toFloat(), offY.toFloat())) {
            if (recordSingleComposeNode(composeNode, context)) {
                violations++
            }
        }
        return violations
    }

    private fun recordSingleComposeNode(composeNode: ComposeNodeSnapshot, context: AuditTraversalContext): Boolean {
        val density = context.density
        val cLeftDp = (composeNode.leftPx / density).roundToInt()
        val cTopDp = (composeNode.topPx / density).roundToInt()
        val cWidthDp = (composeNode.widthPx / density).roundToInt()
        val cHeightDp = (composeNode.heightPx / density).roundToInt()
        val hasVisualBounds = cWidthDp > 0 && cHeightDp > 0
        val visualBoundsDp = if (hasVisualBounds) {
            ComponentBounds(
                left = cLeftDp,
                top = cTopDp,
                right = cLeftDp + cWidthDp,
                bottom = cTopDp + cHeightDp,
                width = cWidthDp,
                height = cHeightDp
            ).also { visualBounds ->
                context.viewList.add(
                    ViewInspection(
                        id = composeNode.id,
                        className = composeNode.className,
                        boundsDp = visualBounds,
                        paddingDp = SpacingInsets(left = 0, top = 0, right = 0, bottom = 0),
                        marginDp = null
                    )
                )
            }
        } else {
            null
        }
        if (!composeNode.isInteractive) return false

        val touchBoundsDp = resolveComposeTouchBoundsDp(composeNode, density)
        val effectiveWidthDp = touchBoundsDp?.width ?: cWidthDp
        val effectiveHeightDp = touchBoundsDp?.height ?: cHeightDp
        if (effectiveWidthDp <= 0 && effectiveHeightDp <= 0) return false

        return recordInteractiveElement(
            candidate = InteractiveTargetCandidate(
                entryName = composeNode.id,
                className = composeNode.className,
                widthDp = effectiveWidthDp,
                heightDp = effectiveHeightDp,
                boundsDp = touchBoundsDp ?: visualBoundsDp,
                isEditable = composeNode.isEditable,
                actions = composeNode.actions
            ),
            context = context
        )
    }

    private fun resolveComposeTouchBoundsDp(composeNode: ComposeNodeSnapshot, density: Float): ComponentBounds? {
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
        val actions: List<String> = emptyList()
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
                actions = candidate.actions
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

    private val EDITABLE_VIEW_CLASS_NAMES = setOf(
        "EditText",
        "AutoCompleteTextView",
        "MultiAutoCompleteTextView",
        "TextInputEditText",
        "AppCompatEditText"
    )

    private fun collectVisibleViews(view: View?, result: MutableList<View>) {
        if (view == null || !view.isShown || isDebuggerOverlayView(view)) return
        result.add(view)
        if (view !is ViewGroup) return
        for (i in 0 until view.childCount) {
            view.getChildAt(i)?.let { child ->
                collectVisibleViews(child, result)
            }
        }
    }

    private fun getViewIdName(view: View): String {
        if (view.id == View.NO_ID) return "no-id"
        return try {
            view.resources.getResourceEntryName(view.id)
        } catch (_: Exception) {
            "0x${Integer.toHexString(view.id)}"
        }
    }
}
