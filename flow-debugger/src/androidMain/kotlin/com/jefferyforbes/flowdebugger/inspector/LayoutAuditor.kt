package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.util.Log
import android.view.View
import android.view.ViewGroup
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.SpacingInsets
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.model.ViewInspection
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Inspects the active Android View and Jetpack Compose semantics hierarchy to produce structured
 * `LayoutAuditReport` payloads with component bounds, padding/margins, and $48\times 48\text{dp}$
 * touch target accessibility violations.
 */
object LayoutAuditor {

    private const val TAG = "FLOW_DEBUGGER_AUDIT"
    private const val AUDIT_FILE_PATH = "/data/local/tmp/layout_audit.json"
    private const val MAX_CACHE_SIZE = 512

    private val auditIoScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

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
        val isInteractive: Boolean
    )

    internal fun isInteractiveView(view: View): Boolean {
        if (isComposeView(view.javaClass)) {
            return false
        }
        return view.isClickable ||
            view.isLongClickable ||
            view.isFocusable ||
            view.hasOnClickListeners()
    }

    internal fun isDebuggerOverlayView(view: View): Boolean {
        val tagStr = view.tag?.toString().orEmpty()
        return tagStr.startsWith("TAG_FLOW_DEBUGGER") ||
            tagStr.startsWith("TAG_TOUCH_TARGET") ||
            tagStr.startsWith("TAG_LAYOUT_BOUNDS")
    }

    fun audit(activity: Activity, minTouchTargetDp: Int = 48): String {
        val decorView = activity.window.decorView as? ViewGroup
            ?: return """{"error": "DecorView is not a ViewGroup"}"""

        val density = activity.resources.displayMetrics.density
        val screenWidthDp = (activity.resources.displayMetrics.widthPixels / density).roundToInt()
        val screenHeightDp = (activity.resources.displayMetrics.heightPixels / density).roundToInt()

        val rootLocation = IntArray(2)
        decorView.getLocationInWindow(rootLocation)

        val allViews = mutableListOf<View>()
        collectVisibleViews(decorView, allViews)

        val interactiveList = mutableListOf<TouchTargetViolation>()
        val viewList = mutableListOf<ViewInspection>()
        val violationCount = inspectAllViews(
            allViews = allViews,
            decorView = decorView,
            rootLocation = rootLocation,
            density = density,
            viewList = viewList,
            interactiveList = interactiveList,
            minTouchTargetDp = minTouchTargetDp
        )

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
        logAuditJsonChunked(jsonString)
        writeAuditReportToDiskAsync(activity, jsonString)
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

    private fun inspectAllViews(
        allViews: List<View>,
        decorView: ViewGroup,
        rootLocation: IntArray,
        density: Float,
        viewList: MutableList<ViewInspection>,
        interactiveList: MutableList<TouchTargetViolation>,
        minTouchTargetDp: Int = 48
    ): Int {
        var violationCount = 0
        val location = IntArray(2)
        for (v in allViews) {
            violationCount += inspectSingleView(v, decorView, rootLocation, location, density, viewList, interactiveList, minTouchTargetDp)
            violationCount += inspectViewComposeNodes(v, rootLocation, density, viewList, interactiveList, minTouchTargetDp)
        }
        return violationCount
    }

    private fun inspectSingleView(
        view: View,
        decorView: ViewGroup,
        rootLocation: IntArray,
        location: IntArray,
        density: Float,
        viewList: MutableList<ViewInspection>,
        interactiveList: MutableList<TouchTargetViolation>,
        minTouchTargetDp: Int = 48
    ): Int {
        if (view.width <= 0 || view.height <= 0) return 0
        view.getLocationInWindow(location)

        val leftDp = ((location[0] - rootLocation[0]) / density).roundToInt()
        val topDp = ((location[1] - rootLocation[1]) / density).roundToInt()
        val widthDp = (view.width / density).roundToInt()
        val heightDp = (view.height / density).roundToInt()
        if (widthDp <= 0 || heightDp <= 0) return 0

        val entryName = getViewIdName(view)
        val className = view.javaClass.simpleName.ifEmpty { "View" }

        viewList.add(
            ViewInspection(
                id = entryName,
                className = className,
                boundsDp = ComponentBounds(
                    left = leftDp,
                    top = topDp,
                    right = leftDp + widthDp,
                    bottom = topDp + heightDp,
                    width = widthDp,
                    height = heightDp
                ),
                paddingDp = SpacingInsets(
                    left = (view.paddingLeft / density).roundToInt(),
                    top = (view.paddingTop / density).roundToInt(),
                    right = (view.paddingRight / density).roundToInt(),
                    bottom = (view.paddingBottom / density).roundToInt()
                ),
                marginDp = extractMarginInsets(view, density)
            )
        )

        if (!isInteractiveView(view) || view == decorView || view.id == android.R.id.content) {
            return 0
        }
        val isViolation = recordInteractiveElement(entryName, className, widthDp, heightDp, interactiveList, minTouchTargetDp)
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
        rootLocation: IntArray,
        density: Float,
        viewList: MutableList<ViewInspection>,
        interactiveList: MutableList<TouchTargetViolation>,
        minTouchTargetDp: Int = 48
    ): Int {
        var violations = 0
        for (composeNode in extractComposeNodes(view, rootLocation)) {
            if (recordSingleComposeNode(composeNode, density, viewList, interactiveList, minTouchTargetDp)) {
                violations++
            }
        }
        return violations
    }

    private fun recordSingleComposeNode(
        composeNode: ComposeNodeSnapshot,
        density: Float,
        viewList: MutableList<ViewInspection>,
        interactiveList: MutableList<TouchTargetViolation>,
        minTouchTargetDp: Int = 48
    ): Boolean {
        val cLeftDp = (composeNode.leftPx / density).roundToInt()
        val cTopDp = (composeNode.topPx / density).roundToInt()
        val cWidthDp = (composeNode.widthPx / density).roundToInt()
        val cHeightDp = (composeNode.heightPx / density).roundToInt()
        if (cWidthDp <= 0 || cHeightDp <= 0) return false

        viewList.add(
            ViewInspection(
                id = composeNode.id,
                className = composeNode.className,
                boundsDp = ComponentBounds(
                    left = cLeftDp,
                    top = cTopDp,
                    right = cLeftDp + cWidthDp,
                    bottom = cTopDp + cHeightDp,
                    width = cWidthDp,
                    height = cHeightDp
                ),
                paddingDp = SpacingInsets(left = 0, top = 0, right = 0, bottom = 0),
                marginDp = null
            )
        )

        if (!composeNode.isInteractive) return false
        val touchWidthDp = (composeNode.touchWidthPx / density).roundToInt().takeIf { it > 0 } ?: cWidthDp
        val touchHeightDp = (composeNode.touchHeightPx / density).roundToInt().takeIf { it > 0 } ?: cHeightDp
        return recordInteractiveElement(
            entryName = composeNode.id,
            className = composeNode.className,
            widthDp = touchWidthDp,
            heightDp = touchHeightDp,
            interactiveList = interactiveList,
            minTargetDp = minTouchTargetDp
        )
    }

    private fun logAuditJsonChunked(jsonString: String) {
        try {
            val maxLineLength = 3500
            for (line in jsonString.lines()) {
                for (part in line.chunked(maxLineLength)) {
                    Log.i(TAG, part)
                }
            }
        } catch (_: Throwable) {
            println(jsonString)
        }
    }

    private fun writeAuditReportToDiskAsync(activity: Activity, jsonString: String) {
        val externalDir = try { activity.getExternalFilesDir(null) } catch (_: Throwable) { null }
        val internalDir = try { activity.filesDir } catch (_: Throwable) { null }
        auditIoScope.launch {
            if (externalDir != null && externalDir.path.isNotBlank()) {
                writeAtomicallySafely(File(externalDir, "layout_audit.json"), jsonString)
            }
            if (internalDir != null && internalDir.path.isNotBlank()) {
                writeAtomicallySafely(File(internalDir, "layout_audit.json"), jsonString)
            }
            writeTmpAuditFileIfPermitted(jsonString)
        }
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
        } catch (_: Throwable) {
            // Best effort file write on device; inaccessible on non-rooted Android 10+
        }
    }

    internal fun writeAtomicallySafely(targetFile: File, content: String) {
        try {
            val parent = targetFile.parentFile
            val tempFile = if (parent != null) {
                File(parent, "${targetFile.name}.tmp")
            } else {
                File("${targetFile.path}.tmp")
            }
            tempFile.writeText(content)
            if (!tempFile.renameTo(targetFile)) {
                targetFile.writeText(content)
                tempFile.delete()
            }
        } catch (_: Throwable) {
            try {
                targetFile.writeText(content)
            } catch (_: Throwable) {
                // Best effort
            }
        }
    }

    private fun recordInteractiveElement(
        entryName: String,
        className: String,
        widthDp: Int,
        heightDp: Int,
        interactiveList: MutableList<TouchTargetViolation>,
        minTargetDp: Int = 48
    ): Boolean {
        val passes = widthDp >= minTargetDp && heightDp >= minTargetDp
        val deficit = if (passes) {
            null
        } else {
            DeficitDp(
                widthDeficit = (minTargetDp - widthDp).coerceAtLeast(0),
                heightDeficit = (minTargetDp - heightDp).coerceAtLeast(0)
            )
        }
        val remediation = if (passes) null else resolveSuggestedRemediation(className, minTargetDp)

        interactiveList.add(
            TouchTargetViolation(
                id = entryName,
                className = className,
                widthDp = widthDp,
                heightDp = heightDp,
                passes48dp = passes,
                targetThresholdDp = minTargetDp,
                deficitDp = deficit,
                suggestedRemediation = remediation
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

    internal fun extractComposeNodes(view: View, rootLocation: IntArray): List<ComposeNodeSnapshot> {
        if (!isComposeView(view.javaClass)) return emptyList()
        val semanticsOwner = resolveSemanticsOwner(view) ?: return emptyList()
        val rootNode = invokeNoArg(semanticsOwner, "getUnmergedRootSemanticsNode")
            ?: invokeNoArg(semanticsOwner, "getRootSemanticsNode")
            ?: return emptyList()

        val hostLocation = IntArray(2)
        view.getLocationInWindow(hostLocation)
        val offsetX = (hostLocation[0] - rootLocation[0]).toFloat()
        val offsetY = (hostLocation[1] - rootLocation[1]).toFloat()

        val rootNodeId = (invokeNoArg(rootNode, "getId") as? Number)?.toInt() ?: -1
        val snapshots = mutableListOf<ComposeNodeSnapshot>()
        val visitedIds = mutableSetOf<Int>()
        traverseSemanticsNode(
            node = rootNode,
            parentNodeId = rootNodeId,
            offsetX = offsetX,
            offsetY = offsetY,
            isRoot = true,
            visitedIds = visitedIds,
            out = snapshots
        )
        return snapshots
    }

    private fun resolveSemanticsOwner(view: Any): Any? {
        invokeNoArg(view, "getSemanticsOwner")?.let { return it }
        return try {
            val field = findFieldInHierarchy(view.javaClass, "semanticsOwner")
            field?.isAccessible = true
            field?.get(view)
        } catch (_: Throwable) {
            null
        }
    }

    private fun traverseSemanticsNode(
        node: Any,
        parentNodeId: Int,
        offsetX: Float,
        offsetY: Float,
        isRoot: Boolean,
        visitedIds: MutableSet<Int>,
        out: MutableList<ComposeNodeSnapshot>
    ) {
        val nodeIdNum = (invokeNoArg(node, "getId") as? Number)?.toInt() ?: 0
        if (!visitedIds.add(nodeIdNum)) return

        if (!isRoot) {
            buildComposeNodeSnapshot(node, nodeIdNum, parentNodeId, offsetX, offsetY)?.let { out.add(it) }
        }

        val children = resolveSemanticsChildren(node)
        for (child in children) {
            if (child != null) {
                traverseSemanticsNode(
                    node = child,
                    parentNodeId = nodeIdNum,
                    offsetX = offsetX,
                    offsetY = offsetY,
                    isRoot = false,
                    visitedIds = visitedIds,
                    out = out
                )
            }
        }
    }

    private fun resolveSemanticsChildren(node: Any): Iterable<*> {
        return (invokeNoArg(node, "getReplacedChildren") as? Iterable<*>)
            ?: (invokeNoArg(node, "getChildren") as? Iterable<*>)
            ?: emptyList<Any>()
    }

    private fun buildComposeNodeSnapshot(
        node: Any,
        nodeIdNum: Int,
        parentNodeId: Int,
        offsetX: Float,
        offsetY: Float
    ): ComposeNodeSnapshot? {
        val visualBounds = resolveSemanticsVisualBounds(node) ?: return null
        val left = readFloatProperty(visualBounds, "getLeft", "left")
        val top = readFloatProperty(visualBounds, "getTop", "top")
        val width = readFloatProperty(visualBounds, "getRight", "right") - left
        val height = readFloatProperty(visualBounds, "getBottom", "bottom") - top
        if (width <= 0f || height <= 0f) return null

        val semanticsProps = extractSemanticsProperties(resolveSemanticsConfig(node))
        val isInteractive = INTERACTIVE_SEMANTICS_KEYS.any { it in semanticsProps }
        val resolvedId = resolveComposeNodeId(semanticsProps, nodeIdNum, isInteractive) ?: return null

        val touchBounds = invokeNoArg(node, "getTouchBoundsInRoot") ?: visualBounds
        val tLeft = readFloatProperty(touchBounds, "getLeft", "left")
        val tTop = readFloatProperty(touchBounds, "getTop", "top")
        val tWidth = resolvePositiveSpan(readFloatProperty(touchBounds, "getRight", "right") - tLeft, width)
        val tHeight = resolvePositiveSpan(readFloatProperty(touchBounds, "getBottom", "bottom") - tTop, height)

        return ComposeNodeSnapshot(
            id = resolvedId,
            className = formatComposeRoleClassName(semanticsProps["Role"]),
            parentNodeId = parentNodeId,
            leftPx = offsetX + left,
            topPx = offsetY + top,
            widthPx = width,
            heightPx = height,
            touchLeftPx = offsetX + tLeft,
            touchTopPx = offsetY + tTop,
            touchWidthPx = tWidth,
            touchHeightPx = tHeight,
            isInteractive = isInteractive
        )
    }

    private fun resolveSemanticsVisualBounds(node: Any): Any? {
        return invokeNoArg(node, "getBoundsInRoot")
            ?: invokeNoArg(node, "getBoundsInWindow")
            ?: invokeNoArg(node, "getTouchBoundsInRoot")
    }

    private fun resolveSemanticsConfig(node: Any): Any? {
        return invokeNoArg(node, "getConfig") ?: invokeNoArg(node, "getUnmergedConfig")
    }

    private fun resolvePositiveSpan(candidate: Float, fallback: Float): Float {
        return if (candidate > 0f) candidate else fallback
    }

    private fun formatComposeRoleClassName(roleValue: Any?): String {
        val role = roleValue?.toString()?.takeIf { it.isNotBlank() }
        return if (role != null) "ComposeSemanticsNode($role)" else "ComposeSemanticsNode"
    }

    private fun resolveComposeNodeId(
        semanticsProps: Map<String, Any?>,
        nodeIdNum: Int,
        isInteractive: Boolean
    ): String? {
        val testTag = semanticsProps["TestTag"]?.toString()?.takeIf { it.isNotBlank() }
        if (testTag == null && !isInteractive && semanticsProps.isEmpty()) return null
        return testTag
            ?: extractFirstStringItem(semanticsProps["ContentDescription"])
            ?: extractFirstStringItem(semanticsProps["Text"])
            ?: "compose_node_$nodeIdNum"
    }

    private fun extractFirstStringItem(value: Any?): String? {
        if (value == null) return null
        if (value is Iterable<*>) {
            val first = value.firstOrNull { it != null }?.toString()?.trim()
            return first?.takeIf { it.isNotBlank() }
        }
        return value.toString().trim().takeIf { it.isNotBlank() }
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
        } catch (_: Throwable) {
            null
        }
        val raw = nameFromField ?: try {
            keyObj.toString()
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

    internal fun clearCacheForTesting() {
        methodCache.clear()
        fieldCache.clear()
        composeClassCache.clear()
    }

    private fun getCachedMethod(clazz: Class<*>, methodName: String): Method? {
        val key = "${clazz.name}#$methodName"
        val existing = methodCache[key]
        if (existing != null) {
            return existing as? Method
        }
        val found = findZeroArgMethod(clazz, methodName)?.apply { isAccessible = true }
        storeInBoundedCache(methodCache, key, found ?: NO_METHOD_SENTINEL)
        return found
    }

    private fun findZeroArgMethod(clazz: Class<*>, methodName: String): Method? {
        findMatchingZeroArgMethod(clazz.methods, methodName)?.let { return it }
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            findMatchingZeroArgMethod(current.declaredMethods, methodName)?.let { return it }
            current = current.superclass
        }
        return null
    }

    private fun findMatchingZeroArgMethod(methods: Array<Method>, methodName: String): Method? {
        for (method in methods) {
            if (method.name == methodName && method.parameterCount == 0) return method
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
        val match = findDeclaredFieldInHierarchy(clazz, fieldName)?.apply { isAccessible = true }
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
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        return null
    }

    private fun invokeNoArg(target: Any, methodName: String): Any? {
        val method = getCachedMethod(target.javaClass, methodName) ?: return null
        return try {
            method.invoke(target)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readFloatProperty(target: Any, getterName: String, fieldName: String): Float {
        (invokeNoArg(target, getterName) as? Number)?.let { return it.toFloat() }
        return try {
            val field = findFieldInHierarchy(target.javaClass, fieldName)
            (field?.get(target) as? Number)?.toFloat() ?: 0f
        } catch (_: Throwable) {
            0f
        }
    }

    private fun findFieldInHierarchy(clazz: Class<*>?, fieldName: String): Field? {
        return getCachedField(clazz, fieldName)
    }

    private val INTERACTIVE_SEMANTICS_KEYS = setOf(
        "OnClick",
        "OnLongClick",
        "SetText",
        "OnImeAction",
        "RequestFocus",
        "ToggleableState",
        "Selected",
        "ScrollBy"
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

