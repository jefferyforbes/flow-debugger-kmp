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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

object LayoutAuditor {

    private const val TAG = "FLOW_DEBUGGER_AUDIT"
    private const val AUDIT_FILE_PATH = "/data/local/tmp/layout_audit.json"

    private val jsonSerializer = Json {
        prettyPrint = true
        encodeDefaults = true
    }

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

    fun audit(activity: Activity): String {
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
        var violationCount = 0
        val location = IntArray(2)

        for (v in allViews) {
            if (v.width <= 0 || v.height <= 0) continue
            v.getLocationInWindow(location)

            val leftDp = ((location[0] - rootLocation[0]) / density).roundToInt()
            val topDp = ((location[1] - rootLocation[1]) / density).roundToInt()
            val widthDp = (v.width / density).roundToInt()
            val heightDp = (v.height / density).roundToInt()
            if (widthDp <= 0 || heightDp <= 0) continue

            val entryName = getViewIdName(v)
            val className = v.javaClass.simpleName.ifEmpty { "View" }

            val lp = v.layoutParams as? ViewGroup.MarginLayoutParams
            val marginInsets = if (lp != null) {
                SpacingInsets(
                    left = (lp.leftMargin / density).roundToInt(),
                    top = (lp.topMargin / density).roundToInt(),
                    right = (lp.rightMargin / density).roundToInt(),
                    bottom = (lp.bottomMargin / density).roundToInt()
                )
            } else {
                null
            }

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
                        left = (v.paddingLeft / density).roundToInt(),
                        top = (v.paddingTop / density).roundToInt(),
                        right = (v.paddingRight / density).roundToInt(),
                        bottom = (v.paddingBottom / density).roundToInt()
                    ),
                    marginDp = marginInsets
                )
            )

            if (isInteractiveView(v) && v != decorView && v.id != android.R.id.content) {
                recordInteractiveElement(
                    entryName = entryName,
                    className = className,
                    widthDp = widthDp,
                    heightDp = heightDp,
                    interactiveList = interactiveList
                ).also { isViolation ->
                    if (isViolation) violationCount++
                }
            }

            for (composeNode in extractComposeNodes(v, rootLocation)) {
                val cLeftDp = (composeNode.leftPx / density).roundToInt()
                val cTopDp = (composeNode.topPx / density).roundToInt()
                val cWidthDp = (composeNode.widthPx / density).roundToInt()
                val cHeightDp = (composeNode.heightPx / density).roundToInt()
                if (cWidthDp <= 0 || cHeightDp <= 0) continue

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

                if (composeNode.isInteractive) {
                    val touchWidthDp = (composeNode.touchWidthPx / density).roundToInt().takeIf { it > 0 } ?: cWidthDp
                    val touchHeightDp = (composeNode.touchHeightPx / density).roundToInt().takeIf { it > 0 } ?: cHeightDp
                    val isViolation = recordInteractiveElement(
                        entryName = composeNode.id,
                        className = composeNode.className,
                        widthDp = touchWidthDp,
                        heightDp = touchHeightDp,
                        interactiveList = interactiveList
                    )
                    if (isViolation) violationCount++
                }
            }
        }

        val report = LayoutAuditReport(
            activityName = activity.javaClass.simpleName,
            density = density,
            screenWidthDp = screenWidthDp,
            screenHeightDp = screenHeightDp,
            touchTargetViolationsCount = violationCount,
            totalInteractiveElements = interactiveList.size,
            totalViewsInspected = viewList.size,
            interactiveElements = interactiveList,
            views = viewList
        )

        FlowDebuggerController.updateLastAuditReport(report)

        val jsonString = jsonSerializer.encodeToString(report)
        try {
            val maxLineLength = 3500
            for (line in jsonString.lines()) {
                if (line.length > maxLineLength) {
                    for (part in line.chunked(maxLineLength)) {
                        Log.i(TAG, part)
                    }
                } else {
                    Log.i(TAG, line)
                }
            }
        } catch (_: Throwable) {
            println(jsonString)
        }

        // Offload disk file writing to Dispatchers.IO to avoid StrictMode violations on main thread
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            try {
                activity.getExternalFilesDir(null)?.let { dir ->
                    if (dir.path.isNotBlank()) {
                        File(dir, "layout_audit.json").writeText(jsonString)
                    }
                }
            } catch (_: Throwable) {
                // Ignored if external storage is inaccessible
            }

            try {
                val filesDir = activity.filesDir
                if (filesDir != null && filesDir.path.isNotBlank()) {
                    File(filesDir, "layout_audit.json").writeText(jsonString)
                }
            } catch (_: Throwable) {
                // Ignored
            }

            try {
                val tmpFile = File(AUDIT_FILE_PATH)
                val parent = tmpFile.parentFile
                val canWriteToTmp = (parent != null && parent.exists() && parent.canWrite()) ||
                    (tmpFile.exists() && tmpFile.canWrite())
                if (canWriteToTmp) {
                    tmpFile.writeText(jsonString)
                }
            } catch (_: Throwable) {
                // Best effort file write on device; inaccessible on non-rooted Android 10+
            }
        }

        return jsonString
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

    private fun recordInteractiveElement(
        entryName: String,
        className: String,
        widthDp: Int,
        heightDp: Int,
        interactiveList: MutableList<TouchTargetViolation>
    ): Boolean {
        val passes = widthDp >= 48 && heightDp >= 48
        val deficit = if (!passes) {
            DeficitDp(
                widthDeficit = if (widthDp < 48) 48 - widthDp else 0,
                heightDeficit = if (heightDp < 48) 48 - heightDp else 0
            )
        } else {
            null
        }

        val remediation = if (!passes) {
            if (className.startsWith("ComposeSemanticsNode") || className.contains("Compose")) {
                "Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)"
            } else {
                "android:minWidth=\"48dp\" android:minHeight=\"48dp\""
            }
        } else {
            null
        }

        interactiveList.add(
            TouchTargetViolation(
                id = entryName,
                className = className,
                widthDp = widthDp,
                heightDp = heightDp,
                passes48dp = passes,
                deficitDp = deficit,
                suggestedRemediation = remediation
            )
        )
        return !passes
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
        traverseSemanticsNode(
            node = rootNode,
            parentNodeId = rootNodeId,
            offsetX = offsetX,
            offsetY = offsetY,
            isRoot = true,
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
        out: MutableList<ComposeNodeSnapshot>
    ) {
        val nodeIdNum = (invokeNoArg(node, "getId") as? Number)?.toInt() ?: 0
        if (!isRoot) {
            val visualBounds = invokeNoArg(node, "getBoundsInRoot")
                ?: invokeNoArg(node, "getBoundsInWindow")
                ?: invokeNoArg(node, "getTouchBoundsInRoot")
            val touchBounds = invokeNoArg(node, "getTouchBoundsInRoot") ?: visualBounds

            if (visualBounds != null) {
                val left = readFloatProperty(visualBounds, "getLeft", "left")
                val top = readFloatProperty(visualBounds, "getTop", "top")
                val right = readFloatProperty(visualBounds, "getRight", "right")
                val bottom = readFloatProperty(visualBounds, "getBottom", "bottom")
                val width = right - left
                val height = bottom - top

                val tLeft = if (touchBounds != null) readFloatProperty(touchBounds, "getLeft", "left") else left
                val tTop = if (touchBounds != null) readFloatProperty(touchBounds, "getTop", "top") else top
                val tRight = if (touchBounds != null) readFloatProperty(touchBounds, "getRight", "right") else right
                val tBottom = if (touchBounds != null) readFloatProperty(touchBounds, "getBottom", "bottom") else bottom
                val tWidth = (tRight - tLeft).takeIf { it > 0f } ?: width
                val tHeight = (tBottom - tTop).takeIf { it > 0f } ?: height

                if (width > 0f && height > 0f) {
                    val config = invokeNoArg(node, "getConfig")
                        ?: invokeNoArg(node, "getUnmergedConfig")
                    val semanticsProps = extractSemanticsProperties(config)
                    val testTag = semanticsProps["TestTag"]?.toString()?.takeIf { it.isNotBlank() }
                    val contentDesc = extractFirstStringItem(semanticsProps["ContentDescription"])
                    val textLabel = extractFirstStringItem(semanticsProps["Text"])
                    val role = semanticsProps["Role"]?.toString()?.takeIf { it.isNotBlank() }
                    val isInteractive = INTERACTIVE_SEMANTICS_KEYS.any { it in semanticsProps }

                    if (testTag != null || isInteractive || semanticsProps.isNotEmpty()) {
                        val resolvedId = testTag
                            ?: contentDesc
                            ?: textLabel
                            ?: "compose_node_$nodeIdNum"
                        val resolvedClass = if (role != null) {
                            "ComposeSemanticsNode($role)"
                        } else {
                            "ComposeSemanticsNode"
                        }
                        out.add(
                            ComposeNodeSnapshot(
                                id = resolvedId,
                                className = resolvedClass,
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
                        )
                    }
                }
            }
        }

        val children = (invokeNoArg(node, "getReplacedChildren") as? Iterable<*>)
            ?: (invokeNoArg(node, "getChildren") as? Iterable<*>)
            ?: emptyList<Any>()

        for (child in children) {
            if (child != null) {
                traverseSemanticsNode(
                    node = child,
                    parentNodeId = nodeIdNum,
                    offsetX = offsetX,
                    offsetY = offsetY,
                    isRoot = false,
                    out = out
                )
            }
        }
    }

    private fun extractFirstStringItem(value: Any?): String? {
        if (value == null) return null
        if (value is Iterable<*>) {
            val first = value.firstOrNull { it != null }?.toString()?.trim()
            return first?.takeIf { it.isNotBlank() }
        }
        return value.toString().trim().takeIf { it.isNotBlank() }
    }

    private fun extractSemanticsProperties(config: Any?): Map<String, Any?> {
        if (config == null) return emptyMap()
        val result = mutableMapOf<String, Any?>()
        val iterable = config as? Iterable<*> ?: return emptyMap()
        for (entry in iterable) {
            if (entry == null) continue
            val keyObj = invokeNoArg(entry, "getKey") ?: continue
            val keyName = invokeNoArg(keyObj, "getName")?.toString()
                ?: keyObj.toString()
            val valueObj = invokeNoArg(entry, "getValue")
            result[keyName] = valueObj
        }
        return result
    }

    private val NO_METHOD_SENTINEL = Any()
    private val NO_FIELD_SENTINEL = Any()

    private val methodCache = ConcurrentHashMap<String, Any>()
    private val fieldCache = ConcurrentHashMap<String, Any>()
    private val composeClassCache = ConcurrentHashMap<Class<*>, Boolean>()

    internal fun isComposeView(clazz: Class<*>): Boolean {
        val cached = composeClassCache[clazz]
        if (cached != null) return cached
        var curr: Class<*>? = clazz
        var isCompose = false
        while (curr != null && curr != Any::class.java) {
            if (curr.name.contains("Compose")) {
                isCompose = true
                break
            }
            curr = curr.superclass
        }
        composeClassCache[clazz] = isCompose
        return isCompose
    }

    internal fun clearCacheForTesting() {
        methodCache.clear()
        fieldCache.clear()
        composeClassCache.clear()
    }

    private fun getCachedMethod(clazz: Class<*>, methodName: String): Method? {
        val key = "${clazz.name}#$methodName"
        val cached = methodCache[key]
        if (cached != null) {
            return if (cached === NO_METHOD_SENTINEL) null else cached as Method
        }
        val found = clazz.methods.firstOrNull {
            it.name == methodName && it.parameterCount == 0
        } ?: run {
            var current: Class<*>? = clazz
            var match: Method? = null
            while (current != null && current != Any::class.java) {
                match = current.declaredMethods.firstOrNull {
                    it.name == methodName && it.parameterCount == 0
                }
                if (match != null) break
                current = current.superclass
            }
            match
        }
        if (found != null) {
            found.isAccessible = true
            methodCache[key] = found
            return found
        } else {
            methodCache[key] = NO_METHOD_SENTINEL
            return null
        }
    }

    private fun getCachedField(clazz: Class<*>?, fieldName: String): Field? {
        if (clazz == null || clazz == Any::class.java) return null
        val key = "${clazz.name}#$fieldName"
        val cached = fieldCache[key]
        if (cached != null) {
            return if (cached === NO_FIELD_SENTINEL) null else cached as Field
        }
        var current: Class<*>? = clazz
        var match: Field? = null
        while (current != null && current != Any::class.java) {
            try {
                match = current.getDeclaredField(fieldName)
                break
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        if (match != null) {
            match.isAccessible = true
            fieldCache[key] = match
            return match
        } else {
            fieldCache[key] = NO_FIELD_SENTINEL
            return null
        }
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
        if (view == null || !view.isShown) return
        if (isDebuggerOverlayView(view)) return

        result.add(view)

        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                view.getChildAt(i)?.let { child ->
                    collectVisibleViews(child, result)
                }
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
