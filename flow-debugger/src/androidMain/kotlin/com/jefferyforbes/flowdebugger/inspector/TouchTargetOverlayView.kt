package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import kotlin.math.roundToInt

class TouchTargetOverlayView(
    context: Context,
    private val activity: Activity
) : View(context),
    ViewTreeObserver.OnScrollChangedListener,
    ViewTreeObserver.OnGlobalLayoutListener {

    private val densityFactor: Float
        get() = resources?.displayMetrics?.density?.takeIf { it > 0f } ?: 1f

    private val greenPaint = Paint().apply {
        color = Color.parseColor("#00A859")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * densityFactor
        isAntiAlias = true
    }

    private val greenFillPaint = Paint().apply {
        color = Color.parseColor("#2200A859")
        style = Paint.Style.FILL
    }

    private val redPaint = Paint().apply {
        color = Color.parseColor("#EE1C2E")
        style = Paint.Style.STROKE
        strokeWidth = 3f * densityFactor
        isAntiAlias = true
    }

    private val redFillPaint = Paint().apply {
        color = Color.parseColor("#33EE1C2E")
        style = Paint.Style.FILL
    }

    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 9.5f * densityFactor
        isAntiAlias = true
        setShadowLayer(3f, 0f, 0f, Color.BLACK)
    }

    private val greenBadgePaint = Paint().apply {
        color = Color.parseColor("#CC007A40")
        style = Paint.Style.FILL
    }

    private val redBadgePaint = Paint().apply {
        color = Color.parseColor("#D9B71C1C")
        style = Paint.Style.FILL
    }

    private val rootLocation = IntArray(2)
    private val viewLocation = IntArray(2)
    private val tempRect = RectF()
    private val visibleViewsBuffer = mutableListOf<View>()

    private var isTreeObserverAttached = false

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

    override fun onDetachedFromWindow() {
        detachTreeObserver()
        isCacheValid = false
        super.onDetachedFromWindow()
    }

    public override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this) {
            if (visibility == VISIBLE) {
                attachTreeObserver()
                updateComposeNodeCache()
                postInvalidate()
            } else {
                detachTreeObserver()
                isCacheValid = false
            }
        }
    }

    private fun attachTreeObserver() {
        if (!isTreeObserverAttached) {
            val vto = viewTreeObserver
            if (vto.isAlive) {
                vto.addOnScrollChangedListener(this)
                vto.addOnGlobalLayoutListener(this)
                isTreeObserverAttached = true
            }
        }
    }

    private fun detachTreeObserver() {
        if (isTreeObserverAttached) {
            val vto = viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnScrollChangedListener(this)
                vto.removeOnGlobalLayoutListener(this)
            }
            isTreeObserverAttached = false
        }
    }

    private val cachedComposeNodes = mutableListOf<LayoutAuditor.ComposeNodeSnapshot>()
    private val composeViewsBuffer = mutableListOf<View>()
    private var isCacheValid = false
    private var lastScrollUpdateMs = 0L

    internal fun updateComposeNodeCache() {
        val decorView = activity.window.decorView as? ViewGroup ?: return
        getLocationInWindow(rootLocation)
        composeViewsBuffer.clear()
        collectVisibleViews(decorView, composeViewsBuffer)
        cachedComposeNodes.clear()
        for (v in composeViewsBuffer) {
            if (v == this || v == decorView || v.id == android.R.id.content) continue
            cachedComposeNodes.addAll(LayoutAuditor.extractComposeNodes(v, rootLocation))
        }
        isCacheValid = true
    }

    override fun onScrollChanged() {
        if (visibility == VISIBLE) {
            val now = System.currentTimeMillis()
            if (now - lastScrollUpdateMs > 100L) {
                lastScrollUpdateMs = now
                updateComposeNodeCache()
            }
            postInvalidate()
        }
    }

    override fun onGlobalLayout() {
        if (visibility == VISIBLE) {
            updateComposeNodeCache()
            postInvalidate()
        }
    }

    public override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (visibility != VISIBLE) return

        val density = activity.resources?.displayMetrics?.density?.takeIf { it > 0f } ?: densityFactor
        val decorView = activity.window.decorView as? ViewGroup ?: return
        getLocationInWindow(rootLocation)

        visibleViewsBuffer.clear()
        collectVisibleViews(decorView, visibleViewsBuffer)

        for (v in visibleViewsBuffer) {
            if (v == this || v == decorView || v.id == android.R.id.content) continue

            if (LayoutAuditor.isInteractiveView(v)) {
                v.getLocationInWindow(viewLocation)
                val left = (viewLocation[0] - rootLocation[0]).toFloat()
                val top = (viewLocation[1] - rootLocation[1]).toFloat()
                val right = left + v.width
                val bottom = top + v.height

                drawTouchTargetBox(
                    canvas = canvas,
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    widthPx = v.width.toFloat(),
                    heightPx = v.height.toFloat(),
                    density = density
                )
            }
        }

        if (!isCacheValid) {
            updateComposeNodeCache()
        }

        for (composeNode in cachedComposeNodes) {
            if (!composeNode.isInteractive) continue
            if (composeNode.touchWidthPx <= 0f || composeNode.touchHeightPx <= 0f) continue
            drawTouchTargetBox(
                canvas = canvas,
                left = composeNode.touchLeftPx,
                top = composeNode.touchTopPx,
                right = composeNode.touchLeftPx + composeNode.touchWidthPx,
                bottom = composeNode.touchTopPx + composeNode.touchHeightPx,
                widthPx = composeNode.touchWidthPx,
                heightPx = composeNode.touchHeightPx,
                density = density
            )
        }
    }

    private fun drawTouchTargetBox(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        widthPx: Float,
        heightPx: Float,
        density: Float
    ) {
        val widthDp = (widthPx / density).roundToInt()
        val heightDp = (heightPx / density).roundToInt()
        val passes = widthDp >= 48 && heightDp >= 48

        val stroke = if (passes) greenPaint else redPaint
        val fill = if (passes) greenFillPaint else redFillPaint
        val badgePaint = if (passes) greenBadgePaint else redBadgePaint

        canvas.drawRect(left, top, right, bottom, fill)
        canvas.drawRect(left, top, right, bottom, stroke)

        val label = "${widthDp}x${heightDp}dp"
        val textWidth = textPaint.measureText(label)
        val textHeight = textPaint.textSize
        val badgePadding = 3f * density

        var badgeX = left + 2f
        if (width > 0 && badgeX + textWidth + (badgePadding * 2f) > width) {
            badgeX = maxOf(0f, right - textWidth - (badgePadding * 2f) - 2f)
        }
        val badgeY = maxOf(0f, top + 2f)

        tempRect.set(
            badgeX,
            badgeY,
            badgeX + textWidth + (badgePadding * 2f),
            badgeY + textHeight + badgePadding
        )
        canvas.drawRoundRect(tempRect, 4f, 4f, badgePaint)
        canvas.drawText(label, badgeX + badgePadding, badgeY + textHeight, textPaint)
    }

    private fun collectVisibleViews(view: View?, result: MutableList<View>) {
        if (view == null || !view.isShown) return
        if (LayoutAuditor.isDebuggerOverlayView(view)) return

        result.add(view)

        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                view.getChildAt(i)?.let { child ->
                    collectVisibleViews(child, result)
                }
            }
        }
    }
}
