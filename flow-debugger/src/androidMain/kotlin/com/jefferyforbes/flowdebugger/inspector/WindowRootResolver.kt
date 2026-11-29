package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlinx.coroutines.CancellationException

/**
 * Resolves visible Android root views associated with a host [Activity] across primary and
 * secondary windows (e.g. dialogs, popups) and computes screen-space offsets relative to the
 * primary decor view.
 */
internal object WindowRootResolver {

    internal data class ResolvedWindowRoot(
        val view: View,
        val windowId: Int,
        val layer: WindowLayerInfo.WindowLayer,
        val title: String?
    )

    private const val MAX_CONTEXT_WRAPPER_DEPTH = 20

    private class WmgReflectionHandles(
        val wmgClass: Class<*>,
        val getInstanceMethod: Method?,
        val lockField: Field?,
        val viewsField: Field?,
        val paramsField: Field?
    )

    @Volatile
    private var cachedDefaultWmgHandles: WmgReflectionHandles? = null

    @Volatile
    internal var sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT }

    @Volatile
    internal var windowInspectorViewsProvider: () -> List<View> = { WindowInspector.getGlobalWindowViews() }

    internal fun resetForTesting() {
        cachedDefaultWmgHandles = null
        sdkIntProvider = { Build.VERSION.SDK_INT }
        windowInspectorViewsProvider = { WindowInspector.getGlobalWindowViews() }
    }

    fun resolveActiveRootViews(
        activity: Activity,
        customWmgClass: Class<*>? = null,
        customWmgInstance: Any? = null
    ): List<View> = resolveActiveWindowRoots(activity, customWmgClass, customWmgInstance).map { it.view }

    fun resolveActiveWindowRoots(
        activity: Activity,
        customWmgClass: Class<*>? = null,
        customWmgInstance: Any? = null
    ): List<ResolvedWindowRoot> {
        val primaryDecor = activity.window?.decorView
        if (customWmgClass == null && customWmgInstance == null && sdkIntProvider() >= Build.VERSION_CODES.Q) {
            resolveViaWindowInspector(activity, primaryDecor)?.let { return it }
        }
        return resolveViaWindowManagerGlobal(activity, primaryDecor, customWmgClass, customWmgInstance)
    }

    private fun resolveViaWindowInspector(activity: Activity, primaryDecor: View?): List<ResolvedWindowRoot>? {
        return try {
            if (sdkIntProvider() < Build.VERSION_CODES.Q) return null
            val rawViews = windowInspectorViewsProvider()
            val rawParams = rawViews.map { safeLayoutParams(it) }
            filterAndOrderRoots(rawViews, rawParams, activity, primaryDecor)
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private fun safeLayoutParams(view: View): WindowManager.LayoutParams? =
        runCatching { view.layoutParams as? WindowManager.LayoutParams }.getOrNull()

    private fun resolveViaWindowManagerGlobal(
        activity: Activity,
        primaryDecor: View?,
        customWmgClass: Class<*>?,
        customWmgInstance: Any?
    ): List<ResolvedWindowRoot> {
        try {
            val handles = resolveWmgHandles(customWmgClass) ?: return fallbackPrimaryList(primaryDecor)
            val wmgInstance = customWmgInstance ?: handles.getInstanceMethod?.invoke(null)
                ?: return fallbackPrimaryList(primaryDecor)
            val (rawViews, rawParams) = readWmgSnapshot(handles, wmgInstance)
            if (rawViews != null) {
                return filterAndOrderRoots(rawViews, rawParams, activity, primaryDecor)
            }
        } catch (t: Throwable) {
            rethrowIfFatalWmgError(t)
        }
        return fallbackPrimaryList(primaryDecor)
    }

    private fun fallbackPrimaryList(primaryDecor: View?): List<ResolvedWindowRoot> {
        val view = primaryDecor ?: return emptyList()
        return listOf(toResolvedWindowRoot(view, safeLayoutParams(view), index = 0, isPrimary = true))
    }

    private fun readWmgSnapshot(
        handles: WmgReflectionHandles,
        wmgInstance: Any
    ): Pair<List<*>?, List<*>?> {
        val lock = handles.lockField?.get(wmgInstance) ?: wmgInstance
        return synchronized(lock) {
            val views = (handles.viewsField?.get(wmgInstance) as? List<*>)?.let { ArrayList(it) }
            val params = (handles.paramsField?.get(wmgInstance) as? List<*>)?.let { ArrayList(it) }
            views to params
        }
    }

    private fun rethrowIfFatalWmgError(t: Throwable) {
        val target = if (t is InvocationTargetException) t.cause else t
        if (target is CancellationException) throw target
        if (target is VirtualMachineError) throw target
    }

    private fun resolveWmgHandles(customWmgClass: Class<*>?): WmgReflectionHandles? {
        if (customWmgClass == null) {
            cachedDefaultWmgHandles?.let { return it }
        }
        val wmgClass = customWmgClass ?: Class.forName("android.view.WindowManagerGlobal")
        val getInstanceMethod = runCatching { wmgClass.getMethod("getInstance") }.getOrNull()
        val lockField = declaredAccessibleField(wmgClass, "mLock")
        val viewsField = declaredAccessibleField(wmgClass, "mViews")
        val paramsField = declaredAccessibleField(wmgClass, "mParams")
        val handles = WmgReflectionHandles(wmgClass, getInstanceMethod, lockField, viewsField, paramsField)
        if (customWmgClass == null) {
            cachedDefaultWmgHandles = handles
        }
        return handles
    }

    private fun declaredAccessibleField(clazz: Class<*>, name: String): Field? {
        val field = runCatching { clazz.getDeclaredField(name) }.getOrNull() ?: return null
        field.isAccessible = true
        return field
    }

    private fun filterAndOrderRoots(
        rawViews: List<*>,
        rawParams: List<*>?,
        activity: Activity,
        primaryDecor: View?
    ): List<ResolvedWindowRoot> {
        val ordered = mutableListOf<ResolvedWindowRoot>()
        var sawPrimary = false
        for (i in rawViews.indices) {
            val view = rawViews[i] as? View ?: continue
            val params = rawParams?.getOrNull(i) as? WindowManager.LayoutParams
            if (view === primaryDecor) {
                ordered.add(toResolvedWindowRoot(view, params, i, isPrimary = true))
                sawPrimary = true
            } else if (isVisibleNonOverlaySecondary(view) &&
                isWindowAssociatedWithActivity(view, params, activity, primaryDecor)
            ) {
                ordered.add(toResolvedWindowRoot(view, params, i, isPrimary = false))
            }
        }
        if (primaryDecor != null && !sawPrimary) {
            ordered.add(0, toResolvedWindowRoot(primaryDecor, primaryDecor.layoutParams as? WindowManager.LayoutParams, 0, isPrimary = true))
        }
        return ordered.mapIndexed { idx, root ->
            if (root.windowId == idx) root else root.copy(windowId = idx)
        }
    }

    private fun toResolvedWindowRoot(
        view: View,
        params: WindowManager.LayoutParams?,
        index: Int,
        isPrimary: Boolean
    ): ResolvedWindowRoot {
        val layer = classifyWindowLayer(params, isPrimary)
        val title = params?.title?.toString()?.takeIf { it.isNotBlank() }
        return ResolvedWindowRoot(view = view, windowId = index, layer = layer, title = title)
    }

    internal fun classifyWindowLayer(
        params: WindowManager.LayoutParams?,
        isPrimary: Boolean
    ): WindowLayerInfo.WindowLayer {
        if (isPrimary) return WindowLayerInfo.WindowLayer.PRIMARY
        val type = params?.type ?: return WindowLayerInfo.WindowLayer.DIALOG
        return when {
            type == WindowManager.LayoutParams.TYPE_INPUT_METHOD ||
                type == WindowManager.LayoutParams.TYPE_INPUT_METHOD_DIALOG -> WindowLayerInfo.WindowLayer.IME
            type >= WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW -> WindowLayerInfo.WindowLayer.SYSTEM_OVERLAY
            type >= WindowManager.LayoutParams.FIRST_SUB_WINDOW -> WindowLayerInfo.WindowLayer.POPUP
            else -> WindowLayerInfo.WindowLayer.DIALOG
        }
    }

    private fun isVisibleNonOverlaySecondary(view: View): Boolean =
        view.isShown && view.visibility == View.VISIBLE && !LayoutAuditor.isDebuggerOverlayView(view)

    internal fun isWindowAssociatedWithActivity(
        view: View,
        params: WindowManager.LayoutParams?,
        activity: Activity,
        primaryDecor: View?
    ): Boolean {
        val activityDecor = primaryDecor ?: activity.window?.decorView
        val appToken = activityDecor?.applicationWindowToken
        val windowToken = activityDecor?.windowToken
        val viewAppToken = view.applicationWindowToken
        if (appToken != null && viewAppToken != null && viewAppToken != appToken) return false
        if (hasMatchingActivityContext(view.context, activity)) return true
        return matchesWindowTokens(viewAppToken, params, appToken, windowToken)
    }

    private fun matchesWindowTokens(
        viewAppToken: android.os.IBinder?,
        params: WindowManager.LayoutParams?,
        appToken: android.os.IBinder?,
        windowToken: android.os.IBinder?
    ): Boolean {
        if (appToken != null && viewAppToken == appToken) return true
        val paramToken = params?.token ?: return false
        return paramToken == windowToken || paramToken == appToken
    }

    private fun hasMatchingActivityContext(initialContext: Context?, activity: Activity): Boolean {
        var slow = initialContext
        var fast = initialContext
        var depth = 0
        while (fast is ContextWrapper && depth++ < MAX_CONTEXT_WRAPPER_DEPTH) {
            val step1 = fast.baseContext
            if (fast === activity || step1 === activity) return true
            val step2 = (step1 as? ContextWrapper)?.baseContext ?: return false
            if (step2 === activity) return true
            slow = (slow as? ContextWrapper)?.baseContext
            fast = step2
            if (slow === fast) return false
        }
        return false
    }

    fun resolveWindowOffset(rootView: View, activityDecor: View?): Pair<Int, Int> {
        if (activityDecor == null || rootView === activityDecor) return 0 to 0
        val rootLoc = IntArray(2)
        val primaryLoc = IntArray(2)
        return try {
            rootView.getLocationOnScreen(rootLoc)
            activityDecor.getLocationOnScreen(primaryLoc)
            (rootLoc[0] - primaryLoc[0]) to (rootLoc[1] - primaryLoc[1])
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            0 to 0
        }
    }
}
