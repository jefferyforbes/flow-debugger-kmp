package com.jefferyforbes.flowdebugger.fixtures

import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.view.View
import android.view.ViewTreeObserver
import com.jefferyforbes.flowdebugger.inspector.BaseDebuggerOverlayView
import com.jefferyforbes.flowdebugger.inspector.LayoutAuditor

/** Standalone test subclass of [BaseDebuggerOverlayView] exposing protected hooks and buffers. */
class TestDebuggerOverlayView(
    context: Context,
    activity: Activity
) : BaseDebuggerOverlayView(context, activity) {

    var beforeRebuildCount = 0
        private set
    var hostNodesExtractedCalls = 0
        private set
    val lastExtractedHostSizes = mutableListOf<Int>()

    var fakeVisibility: Int = VISIBLE
    var fakeVto: ViewTreeObserver? = null
    var fakeResources: Resources? = null
    var fakeRootX: Int = 0
    var fakeRootY: Int = 0
    var postDelayedResult: Boolean = true
    var postInvalidateCount: Int = 0
        private set
    var removedCount: Int = 0
        private set
    val scheduledRunnables = mutableListOf<Pair<Runnable, Long>>()

    companion object {
        val lastClickableCalls = mutableListOf<Boolean>()
        val lastFocusableCalls = mutableListOf<Boolean>()
    }

    override fun setClickable(clickable: Boolean) {
        lastClickableCalls.add(clickable)
        super.setClickable(clickable)
    }

    override fun setFocusable(focusable: Boolean) {
        lastFocusableCalls.add(focusable)
        super.setFocusable(focusable)
    }

    override fun getVisibility(): Int = fakeVisibility

    override fun setVisibility(visibility: Int) {
        fakeVisibility = visibility
    }

    override fun getViewTreeObserver(): ViewTreeObserver = fakeVto ?: super.getViewTreeObserver()

    override fun getResources(): Resources? = fakeResources

    override fun getLocationInWindow(outLocation: IntArray) {
        outLocation[0] = fakeRootX
        outLocation[1] = fakeRootY
    }

    override fun postInvalidate() {
        postInvalidateCount++
    }

    override fun postDelayed(action: Runnable?, delayMillis: Long): Boolean {
        if (action != null && postDelayedResult) {
            scheduledRunnables.add(action to delayMillis)
        }
        return postDelayedResult
    }

    override fun removeCallbacks(action: Runnable?): Boolean {
        removedCount++
        return if (action != null) {
            scheduledRunnables.removeAll { it.first === action }
        } else {
            false
        }
    }

    override fun onBeforeComposeCacheRebuild() {
        beforeRebuildCount++
    }

    override fun onComposeHostNodesExtracted(hostNodes: List<LayoutAuditor.ComposeNodeSnapshot>) {
        hostNodesExtractedCalls++
        lastExtractedHostSizes.add(hostNodes.size)
    }

    fun exposedDensityFactor(): Float = densityFactor

    fun exposedResolveActiveDensity(): Float = resolveActiveDensity()

    fun exposedIsCacheValid(): Boolean = isCacheValid

    fun exposedRootLocation(): IntArray = rootLocation

    fun exposedVisibleViewsBuffer(): MutableList<View> = visibleViewsBuffer

    fun exposedCollectVisibleViews(view: View?, result: MutableList<View>) {
        collectVisibleViews(view, result)
    }

    fun triggerAttachedToWindow() = onAttachedToWindow()

    fun triggerDetachedFromWindow() = onDetachedFromWindow()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
    }
}
