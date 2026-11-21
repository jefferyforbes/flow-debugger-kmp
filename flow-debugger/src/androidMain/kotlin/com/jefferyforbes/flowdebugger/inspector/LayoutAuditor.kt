package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.SpacingInsets
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.ViewInspection
import java.io.File
import java.io.IOException
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Inspects the active Android View and Jetpack Compose semantics hierarchy to produce structured
 * `LayoutAuditReport` payloads with component bounds, padding/margins, and $48\times 48\text{dp}$
 * touch target accessibility violations.
 */
object LayoutAuditor {

    private const val TAG = "FLOW_DEBUGGER_AUDIT"
    private const val AUDIT_FILE_PATH = "/data/local/tmp/layout_audit.json"
    private const val MAX_CACHE_SIZE = 512
    private const val MAX_LABEL_DEPTH = 6
    private const val MAX_LABEL_NODES = 32
    private const val MAX_LABEL_CHARS = 128

    private val auditIoSupervisor = SupervisorJob()
    private val auditIoScope = CoroutineScope(Dispatchers.IO + auditIoSupervisor)

    @Volatile
    internal var auditIoDispatcher: CoroutineDispatcher = Dispatchers.IO

    private val auditIoMutex = Mutex()
    private val auditSeq = AtomicLong(0L)

    @Volatile
    private var lastAuditIoJob: Job? = null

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
        val actions: List<String> = emptyList()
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

    private fun hasEditableClassAncestor(clazz: Class<*>): Boolean {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            if (current.simpleName in EDITABLE_VIEW_CLASS_NAMES) return true
            current = current.superclass
        }
        return false
    }

    internal fun isDebuggerOverlayView(view: View): Boolean {
        val tagStr = view.tag?.toString().orEmpty()
        return tagStr.startsWith("TAG_FLOW_DEBUGGER") ||
            tagStr.startsWith("TAG_TOUCH_TARGET") ||
            tagStr.startsWith("TAG_LAYOUT_BOUNDS")
    }

    fun audit(activity: Activity, minTouchTargetDp: Int = 48): String {
        return runOnMainThreadIfNeeded {
            auditInternal(activity, minTouchTargetDp)
        }
    }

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
        latch.await(5, TimeUnit.SECONDS)
        failure?.let {
            if (it is CancellationException) throw it
            if (it is VirtualMachineError) throw it
            return buildJsonObject {
                put("error", "Layout audit failed on main thread: ${it.message ?: it.javaClass.simpleName}")
            }.toString()
        }
        return result ?: buildJsonObject {
            put("error", "Layout audit timed out waiting for main thread")
        }.toString()
    }

    private fun auditInternal(activity: Activity, minTouchTargetDp: Int): String {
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

        FlowDebuggerController.updateLastAuditReport(report)
        val jsonString = jsonSerializer.encodeToString(report)
        dispatchAuditOutputAsync(activity, jsonString)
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

    private fun inspectAllViews(
        allViews: List<View>,
        context: AuditTraversalContext
    ): Int {
        var violationCount = 0
        for (v in allViews) {
            violationCount += inspectSingleView(v, context)
            violationCount += inspectViewComposeNodes(v, context)
        }
        return violationCount
    }

    private fun inspectSingleView(
        view: View,
        context: AuditTraversalContext
    ): Int {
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

    private fun inspectViewComposeNodes(
        view: View,
        context: AuditTraversalContext
    ): Int {
        var violations = 0
        val (offX, offY) = context.currentWindowOffset
        for (composeNode in extractComposeNodes(view, context.currentRootLocation, context.seenSemanticsOwners, offX.toFloat(), offY.toFloat())) {
            if (recordSingleComposeNode(composeNode, context)) {
                violations++
            }
        }
        return violations
    }

    private fun recordSingleComposeNode(
        composeNode: ComposeNodeSnapshot,
        context: AuditTraversalContext
    ): Boolean {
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
        val touchBoundsDp = resolveComposeTouchBoundsDp(composeNode, visualBoundsDp, density)
            ?: return false
        return recordInteractiveElement(
            candidate = InteractiveTargetCandidate(
                entryName = composeNode.id,
                className = composeNode.className,
                widthDp = touchBoundsDp.width,
                heightDp = touchBoundsDp.height,
                boundsDp = touchBoundsDp,
                isEditable = composeNode.isEditable,
                actions = composeNode.actions
            ),
            context = context
        )
    }

    private fun resolveComposeTouchBoundsDp(
        composeNode: ComposeNodeSnapshot,
        visualBoundsDp: ComponentBounds?,
        density: Float
    ): ComponentBounds? {
        if (composeNode.touchWidthPx <= 0f && composeNode.touchHeightPx <= 0f) {
            return visualBoundsDp
        }
        val rawTouchWidthDp = (composeNode.touchWidthPx / density).roundToInt().coerceAtLeast(0)
        val rawTouchHeightDp = (composeNode.touchHeightPx / density).roundToInt().coerceAtLeast(0)
        if (rawTouchWidthDp <= 0 && rawTouchHeightDp <= 0) {
            return visualBoundsDp
        }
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

    private fun logAuditJsonChunked(jsonString: String) {
        try {
            val maxLineLength = 3500
            var lineStart = 0
            val len = jsonString.length
            while (lineStart < len) {
                val nl = jsonString.indexOf('\n', lineStart)
                val lineEnd = if (nl >= 0) nl else len
                var pos = lineStart
                while (pos < lineEnd) {
                    val end = minOf(pos + maxLineLength, lineEnd)
                    Log.i(TAG, jsonString.substring(pos, end))
                    pos = end
                }
                lineStart = if (nl >= 0) nl + 1 else len
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            println(jsonString)
        }
    }

    private fun dispatchAuditOutputAsync(activity: Activity, jsonString: String) {
        val externalDir = try { activity.getExternalFilesDir(null) } catch (_: Exception) { null }
        val internalDir = try { activity.filesDir } catch (_: Exception) { null }
        val seq = auditSeq.incrementAndGet()
        lastAuditIoJob = auditIoScope.launch(auditIoDispatcher) {
            auditIoMutex.withLock {
                if (seq != auditSeq.get()) return@withLock
                logAuditJsonChunked(jsonString)
                if (seq != auditSeq.get()) return@withLock
                writeAuditReportToDisk(externalDir, internalDir, jsonString)
            }
        }
    }

    private fun writeAuditReportToDisk(externalDir: File?, internalDir: File?, jsonString: String) {
        if (externalDir != null && externalDir.path.isNotBlank()) {
            writeAtomicallySafely(File(externalDir, "layout_audit.json"), jsonString)
        }
        if (internalDir != null && internalDir.path.isNotBlank()) {
            writeAtomicallySafely(File(internalDir, "layout_audit.json"), jsonString)
        }
        writeTmpAuditFileIfPermitted(jsonString)
    }

    private fun writeTmpAuditFileIfPermitted(jsonString: String) {
        try {
            val tmpFile = File(AUDIT_FILE_PATH)
            val parent = tmpFile.parentFile
            val canWriteToTmp = (parent != null && parent.exists() && parent.canWrite()) ||
                (tmpFile.exists() && tmpFile.canWrite())
            if (canWriteToTmp) {
                writeAtomicallySafely(tmpFile, jsonString)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best effort file write on device; inaccessible on non-rooted Android 10+
        }
    }

    internal fun atomicTempPrefix(fileName: String): String {
        return if (fileName.length >= 2) "$fileName." else "audit_$fileName."
    }

    internal fun writeAtomicallySafely(targetFile: File, content: String) {
        var tempFile: File? = null
        try {
            val parent = targetFile.parentFile ?: targetFile.absoluteFile.parentFile
            val prefix = atomicTempPrefix(targetFile.name)
            tempFile = File.createTempFile(prefix, ".tmp", parent)
            tempFile.writeText(content)
            if (!tempFile.renameTo(targetFile)) {
                targetFile.writeText(content)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            writeFallbackBestEffort(targetFile, content)
        } catch (_: SecurityException) {
            writeFallbackBestEffort(targetFile, content)
        } finally {
            if (tempFile != null && tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    private fun writeFallbackBestEffort(targetFile: File, content: String) {
        try {
            targetFile.writeText(content)
        } catch (nested: CancellationException) {
            throw nested
        } catch (_: IOException) {
            // Best effort
        } catch (_: SecurityException) {
            // Best effort
        }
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
    ): List<ComposeNodeSnapshot> {
        if (!isComposeView(view.javaClass)) return emptyList()
        val semanticsOwner = resolveSemanticsOwner(view) ?: return emptyList()
        if (seenOwners != null && seenOwners.put(semanticsOwner, true) != null) return emptyList()
        val rootNode = invokeNoArg(semanticsOwner, "getUnmergedRootSemanticsNode")
            ?: invokeNoArg(semanticsOwner, "getRootSemanticsNode")
            ?: return emptyList()

        val hostLocation = IntArray(2)
        view.getLocationInWindow(hostLocation)
        val offsetX = (hostLocation[0] - rootLocation[0]).toFloat() + windowOffsetX
        val offsetY = (hostLocation[1] - rootLocation[1]).toFloat() + windowOffsetY

        val rootNodeId = (invokeNoArg(rootNode, "getId") as? Number)?.toInt() ?: -1
        val state = SemanticsTraversalState(
            offsetX = offsetX,
            offsetY = offsetY
        )
        traverseSemanticsNode(
            node = rootNode,
            parentNodeId = rootNodeId,
            isRoot = true,
            state = state
        )
        return state.out
    }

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
        val visited: VisitedNodeTracker = VisitedNodeTracker(),
        val out: MutableList<ComposeNodeSnapshot> = mutableListOf()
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

    private fun resolveSemanticsOwner(view: Any): Any? {
        invokeNoArg(view, "getSemanticsOwner")?.let { return it }
        return try {
            val field = findFieldInHierarchy(view.javaClass, "semanticsOwner")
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

    private fun traverseSemanticsNode(
        node: Any,
        parentNodeId: Int,
        isRoot: Boolean,
        state: SemanticsTraversalState
    ) {
        if (!state.visited.tryVisit(node)) return
        val nodeIdNum = readRawNodeId(node)

        if (!isRoot) {
            val semanticsProps = extractSemanticsProperties(resolveSemanticsConfig(node))
            if (isHiddenSemantics(semanticsProps)) return
            buildComposeNodeSnapshot(node, parentNodeId, semanticsProps, state)?.let { state.out.add(it) }
        }

        val children = resolveSemanticsChildren(node)
        for (child in children) {
            if (child != null) {
                traverseSemanticsNode(
                    node = child,
                    parentNodeId = nodeIdNum,
                    isRoot = false,
                    state = state
                )
            }
        }
    }

    private fun readRawNodeId(node: Any): Int {
        return (invokeNoArg(node, "getId") as? Number)?.toInt() ?: 0
    }

    private fun resolveSemanticsChildren(node: Any): Iterable<*> {
        return try {
            (invokeNoArg(node, "getReplacedChildren") as? Iterable<*>)
                ?: (invokeNoArg(node, "getChildren") as? Iterable<*>)
                ?: emptyList<Any>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            emptyList<Any>()
        }
    }

    private fun buildComposeNodeSnapshot(
        node: Any,
        parentNodeId: Int,
        semanticsProps: Map<String, Any?>,
        state: SemanticsTraversalState
    ): ComposeNodeSnapshot? {
        val nodeIdNum = readRawNodeId(node)
        val isEditable = isEditableSemantics(semanticsProps)
        val isInteractive = isEditable || isInteractiveSemantics(semanticsProps)
        val rawVisual = readRectPx(invokeNoArg(node, "getBoundsInRoot") ?: invokeNoArg(node, "getBoundsInWindow"))
        val visualRect = rawVisual?.takeIf { it.width > 0f && it.height > 0f }
        val explicitTouch = readRectPx(invokeNoArg(node, "getTouchBoundsInRoot"))
        val hasPositiveTouchSpan = explicitTouch != null && (explicitTouch.width > 0f || explicitTouch.height > 0f)
        if (visualRect == null && (!isInteractive || !hasPositiveTouchSpan)) return null

        val resolvedId = resolveComposeNodeId(node, semanticsProps, nodeIdNum, isInteractive) ?: return null
        val touchRect = resolveComposeTouchPx(explicitTouch, visualRect) ?: return null
        val baseVisual = visualRect ?: ComposeRectPx(touchRect.left, touchRect.top, 0f, 0f)
        val interactiveActions = semanticsProps.keys.filter { it in INTERACTIVE_SEMANTICS_KEYS }
        return ComposeNodeSnapshot(
            id = resolvedId,
            className = formatComposeRoleClassName(semanticsProps["Role"]),
            parentNodeId = parentNodeId,
            leftPx = state.offsetX + baseVisual.left,
            topPx = state.offsetY + baseVisual.top,
            widthPx = baseVisual.width,
            heightPx = baseVisual.height,
            touchLeftPx = state.offsetX + touchRect.left,
            touchTopPx = state.offsetY + touchRect.top,
            touchWidthPx = touchRect.width,
            touchHeightPx = touchRect.height,
            isInteractive = isInteractive,
            isEditable = isEditable,
            actions = interactiveActions
        )
    }

    private fun readRectPx(bounds: Any?): ComposeRectPx? {
        if (bounds == null) return null
        val left = readFloatProperty(bounds, "getLeft", "left")
        val top = readFloatProperty(bounds, "getTop", "top")
        val right = readFloatProperty(bounds, "getRight", "right")
        val bottom = readFloatProperty(bounds, "getBottom", "bottom")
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

    private fun isHiddenSemantics(props: Map<String, Any?>): Boolean {
        return HIDDEN_SEMANTICS_KEYS.any { it in props }
    }

    private fun resolveSemanticsConfig(node: Any): Any? {
        return invokeNoArg(node, "getConfig") ?: invokeNoArg(node, "getUnmergedConfig")
    }

    private fun formatComposeRoleClassName(roleValue: Any?): String {
        val role = roleValue?.toString()?.takeIf { it.isNotBlank() }
        return if (role != null) "ComposeSemanticsNode($role)" else "ComposeSemanticsNode"
    }

    private fun resolveComposeNodeId(
        node: Any,
        semanticsProps: Map<String, Any?>,
        nodeIdNum: Int,
        isInteractive: Boolean
    ): String? {
        val testTag = semanticsProps["TestTag"]?.toString()?.takeIf { it.isNotBlank() }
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

    private fun canVisitDescendantNode(
        node: Any,
        depth: Int,
        state: DescendantLabelState
    ): Boolean {
        if (depth > MAX_LABEL_DEPTH || !hasLabelBudget(state)) return false
        return state.visited.tryVisit(node)
    }

    private fun descendIntoLabelChildren(
        node: Any,
        nextDepth: Int,
        state: DescendantLabelState
    ) {
        for (child in resolveSemanticsChildren(node)) {
            if (!hasLabelBudget(state)) break
            if (child != null) {
                collectDescendantLabelParts(child, nextDepth, state)
            }
        }
    }

    private fun hasLabelBudget(state: DescendantLabelState): Boolean {
        return state.visitedCount < MAX_LABEL_NODES && state.charCount < MAX_LABEL_CHARS
    }

    private fun isDescendantLabelBarrier(props: Map<String, Any?>): Boolean {
        return isInteractiveSemantics(props) || isHiddenSemantics(props)
    }

    private fun appendLabelValues(value: Any?, state: DescendantLabelState) {
        for (item in extractStringItems(value)) {
            if (state.charCount >= MAX_LABEL_CHARS) break
            if (state.parts.add(item)) {
                val sep = if (state.charCount > 0) 1 else 0
                state.charCount += sep + item.length
            }
        }
    }

    private fun extractFirstStringItem(value: Any?): String? {
        return extractStringItems(value).firstOrNull()
    }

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

    internal fun extractSemanticsProperties(config: Any?): Map<String, Any?> {
        val iterable = config as? Iterable<*> ?: return emptyMap()
        val result = mutableMapOf<String, Any?>()
        for (entry in iterable) {
            if (entry == null) continue
            val keyObj = (entry as? Map.Entry<*, *>)?.key ?: invokeNoArg(entry, "getKey") ?: continue
            val keyName = resolveSemanticsKeyName(keyObj)
            val value = (entry as? Map.Entry<*, *>)?.value ?: invokeNoArg(entry, "getValue")
            result[keyName] = value
        }
        return result
    }

    internal fun resolveSemanticsKeyName(keyObj: Any): String {
        val nameFromMethod = invokeNoArg(keyObj, "getName")?.toString()?.takeIf { it.isNotBlank() }
        if (nameFromMethod != null) {
            return stripSemanticsKeyPrefix(nameFromMethod)
        }
        val nameFromField = try {
            val field = findFieldInHierarchy(keyObj.javaClass, "name")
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

    internal fun stripSemanticsKeyPrefix(rawName: String): String {
        val trimmed = rawName.trim()
        return if (trimmed.startsWith("SemanticsPropertyKey:", ignoreCase = true)) {
            trimmed.substring("SemanticsPropertyKey:".length).trim()
        } else {
            trimmed
        }
    }

    private val NO_METHOD_SENTINEL = Any()
    private val NO_FIELD_SENTINEL = Any()

    private val methodCache = ConcurrentHashMap<String, Any>()
    private val fieldCache = ConcurrentHashMap<String, Any>()
    private val composeClassCache = ConcurrentHashMap<Class<*>, Boolean>()

    internal fun isComposeView(clazz: Class<*>): Boolean {
        composeClassCache[clazz]?.let { return it }
        val isCompose = checkHierarchyForCompose(clazz)
        if (composeClassCache.size >= MAX_CACHE_SIZE) {
            composeClassCache.clear()
        }
        composeClassCache[clazz] = isCompose
        return isCompose
    }

    private fun checkHierarchyForCompose(clazz: Class<*>): Boolean {
        var curr: Class<*>? = clazz
        while (curr != null && curr != Any::class.java) {
            if (curr.name.contains("Compose")) return true
            curr = curr.superclass
        }
        return false
    }

    internal fun awaitAuditIoForTesting() {
        runBlocking {
            lastAuditIoJob?.join()
            for (child in auditIoSupervisor.children.toList()) {
                child.join()
            }
        }
    }

    internal fun shutdown() {
        auditIoSupervisor.cancelChildren()
        lastAuditIoJob = null
    }

    internal fun clearCacheForTesting() {
        shutdown()
        auditIoDispatcher = Dispatchers.IO
        activeRootViewsProvider = null
        methodCache.clear()
        fieldCache.clear()
        composeClassCache.clear()
        WindowRootResolver.resetForTesting()
    }

    private fun getCachedMethod(clazz: Class<*>, methodName: String): Method? {
        val key = "${clazz.name}#$methodName"
        val existing = methodCache[key]
        if (existing != null) {
            return existing as? Method
        }
        val found = try {
            findZeroArgMethod(clazz, methodName)?.also { it.isAccessible = true }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            null
        }
        storeInBoundedCache(methodCache, key, found ?: NO_METHOD_SENTINEL)
        return found
    }

    private fun findZeroArgMethod(clazz: Class<*>, methodName: String): Method? {
        try {
            findMatchingZeroArgMethod(clazz.methods, methodName)?.let { return it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            // Ignore NoClassDefFoundError / LinkageError / SecurityException on clazz.methods
        }
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            try {
                findMatchingZeroArgMethod(current.declaredMethods, methodName)?.let { return it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: VirtualMachineError) {
                throw e
            } catch (_: Throwable) {
                // Ignore NoClassDefFoundError / LinkageError / SecurityException on declaredMethods
            }
            current = current.superclass
        }
        return null
    }

    private fun findMatchingZeroArgMethod(methods: Array<Method>, methodName: String): Method? {
        for (method in methods) {
            if (method.name == methodName && method.parameterTypes.isEmpty()) return method
        }
        return null
    }

    private fun getCachedField(clazz: Class<*>?, fieldName: String): Field? {
        if (clazz == null || clazz == Any::class.java) return null
        val key = "${clazz.name}#$fieldName"
        val existing = fieldCache[key]
        if (existing != null) {
            return existing as? Field
        }
        val match = try {
            findDeclaredFieldInHierarchy(clazz, fieldName)?.also { it.isAccessible = true }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            null
        }
        storeInBoundedCache(fieldCache, key, match ?: NO_FIELD_SENTINEL)
        return match
    }

    private fun storeInBoundedCache(cache: ConcurrentHashMap<String, Any>, key: String, value: Any) {
        if (cache.size >= MAX_CACHE_SIZE) {
            cache.clear()
        }
        cache[key] = value
    }

    private fun findDeclaredFieldInHierarchy(clazz: Class<*>, fieldName: String): Field? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            try {
                return current.getDeclaredField(fieldName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: VirtualMachineError) {
                throw e
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            } catch (_: Throwable) {
                current = current.superclass
            }
        }
        return null
    }

    private fun invokeNoArg(target: Any, methodName: String): Any? {
        return try {
            val method = getCachedMethod(target.javaClass, methodName) ?: return null
            method.invoke(target)
        } catch (e: InvocationTargetException) {
            when (val cause = e.cause) {
                is CancellationException -> throw cause
                is VirtualMachineError -> throw cause
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private fun readFloatProperty(target: Any, getterName: String, fieldName: String): Float {
        (invokeNoArg(target, getterName) as? Number)?.let { return it.toFloat() }
        return try {
            val field = findFieldInHierarchy(target.javaClass, fieldName)
            (field?.get(target) as? Number)?.toFloat() ?: 0f
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            0f
        }
    }

    private fun findFieldInHierarchy(clazz: Class<*>?, fieldName: String): Field? {
        return getCachedField(clazz, fieldName)
    }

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

