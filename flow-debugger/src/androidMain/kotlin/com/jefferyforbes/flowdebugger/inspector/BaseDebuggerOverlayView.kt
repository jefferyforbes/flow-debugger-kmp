package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.content.Context
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference

/**
 * Shared base View for Flow Debugger inspection overlays (`LayoutBoundsOverlayView` and
 * `TouchTargetOverlayView`), managing `WeakReference<Activity>` access, `ViewTreeObserver`
 * lifecycle registration, and throttled Compose SemanticsNode caching.
 */
abstract class BaseDebuggerOverlayView(
    context: Context,
    activity: Activity
) : View(context),
    ViewTreeObserver.OnScrollChangedListener,
    ViewTreeObserver.OnGlobalLayoutListener {

    private val activityRef = WeakReference(activity)

    protected val hostActivity: Activity?
        get() = activityRef.get()

    protected val densityFactor: Float
        get() = resources?.displayMetrics?.density?.takeIf { it > 0f }
            ?: hostActivity?.resources?.displayMetrics?.density?.takeIf { it > 0f }
            ?: 1f

    protected val rootLocation = IntArray(2)
    protected val viewLocation = IntArray(2)
    protected val visibleViewsBuffer = mutableListOf<View>()
    internal val cachedComposeNodes = mutableListOf<LayoutAuditor.ComposeNodeSnapshot>()

    internal var clockMsProvider: () -> Long = { System.nanoTime() / 1_000_000L }

    private val composeViewsBuffer = mutableListOf<View>()
    protected var isCacheValid = false
    private var isTreeObserverAttached = false
    private var lastCacheUpdateMs = 0L
    private var hasCacheTimestamp = false
    private var hasTrailingRefreshPending = false
    private val trailingRefreshRunnable = Runnable {
        hasTrailingRefreshPending = false
        if (visibility != VISIBLE) return@Runnable
        updateComposeNodeCache()
        postInvalidate()
    }

    internal companion object {
        internal const val CACHE_THROTTLE_MS = 100L

        @Volatile
        internal var paintFactory: () -> Paint = { Paint() }

        @Volatile
        internal var rectFFactory: () -> RectF = { RectF() }

        internal fun resetGraphicsFactoriesForTesting() {
            paintFactory = { Paint() }
            rectFFactory = { RectF() }
        }
    }

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == VISIBLE) {
            attachTreeObserver()
            updateComposeNodeCache()
        }
    }

    private fun clearViewBuffers() {
        visibleViewsBuffer.clear()
        composeViewsBuffer.clear()
        cachedComposeNodes.clear()
    }

    override fun onDetachedFromWindow() {
        cancelTrailingRefresh()
        detachTreeObserver()
        hasCacheTimestamp = false
        isCacheValid = false
        clearViewBuffers()
        super.onDetachedFromWindow()
    }

    public override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView !== this) return
        if (visibility == VISIBLE) {
            attachTreeObserver()
            updateComposeNodeCache()
            postInvalidate()
        } else {
            cancelTrailingRefresh()
            detachTreeObserver()
            hasCacheTimestamp = false
            isCacheValid = false
            clearViewBuffers()
        }
    }

    private fun cancelTrailingRefresh() {
        removeCallbacks(trailingRefreshRunnable)
        hasTrailingRefreshPending = false
    }

    private fun attachTreeObserver() {
        if (isTreeObserverAttached) return
        val vto = viewTreeObserver
        if (vto.isAlive) {
            vto.addOnScrollChangedListener(this)
            vto.addOnGlobalLayoutListener(this)
            isTreeObserverAttached = true
        }
    }

    private fun detachTreeObserver() {
        if (!isTreeObserverAttached) return
        val vto = viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnScrollChangedListener(this)
            vto.removeOnGlobalLayoutListener(this)
        }
        isTreeObserverAttached = false
    }

    internal open fun onBeforeComposeCacheRebuild() {}

    internal open fun onComposeHostNodesExtracted(hostNodes: List<LayoutAuditor.ComposeNodeSnapshot>) {}

    internal fun updateComposeNodeCache() {
        val decorView = hostActivity?.window?.decorView as? ViewGroup ?: return
        cancelTrailingRefresh()
        lastCacheUpdateMs = clockMsProvider()
        hasCacheTimestamp = true
        getLocationInWindow(rootLocation)
        composeViewsBuffer.clear()
        collectVisibleViews(decorView, composeViewsBuffer)
        cachedComposeNodes.clear()
        onBeforeComposeCacheRebuild()
        for (v in composeViewsBuffer) {
            if (v == this || v == decorView || v.id == android.R.id.content) continue
            val hostNodes = LayoutAuditor.extractComposeNodes(v, rootLocation)
            if (hostNodes.isNotEmpty()) {
                cachedComposeNodes.addAll(hostNodes)
                onComposeHostNodesExtracted(hostNodes)
            }
        }
        isCacheValid = true
    }

    override fun onScrollChanged() {
        refreshCacheThrottledAndInvalidate()
    }

    override fun onGlobalLayout() {
        refreshCacheThrottledAndInvalidate()
    }

    private fun refreshCacheThrottledAndInvalidate() {
        if (visibility != VISIBLE) return
        val now = clockMsProvider()
        val elapsed = now - lastCacheUpdateMs
        if (!hasCacheTimestamp || elapsed >= CACHE_THROTTLE_MS) {
            updateComposeNodeCache()
            postInvalidate()
            return
        }
        postInvalidate()
        if (!hasTrailingRefreshPending) {
            val delayMs = (CACHE_THROTTLE_MS - elapsed).coerceIn(1L, CACHE_THROTTLE_MS)
            if (postDelayed(trailingRefreshRunnable, delayMs)) {
                hasTrailingRefreshPending = true
            }
        }
    }

    protected fun resolveActiveDensity(): Float {
        return hostActivity?.resources?.displayMetrics?.density?.takeIf { it > 0f } ?: densityFactor
    }

    protected fun collectVisibleViews(view: View?, result: MutableList<View>) {
        if (view == null || !view.isShown || LayoutAuditor.isDebuggerOverlayView(view)) return
        result.add(view)
        if (view !is ViewGroup) return
        for (i in 0 until view.childCount) {
            view.getChildAt(i)?.let { child ->
                collectVisibleViews(child, result)
            }
        }
    }
}
