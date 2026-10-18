package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import kotlin.math.roundToInt

class LayoutBoundsOverlayView(
    context: Context,
    private val activity: Activity
) : View(context),
    ViewTreeObserver.OnScrollChangedListener,
    ViewTreeObserver.OnGlobalLayoutListener {

    private val densityFactor: Float
        get() = resources?.displayMetrics?.density?.takeIf { it > 0f } ?: 1f

    private val boundsPaint = Paint().apply {
        color = Color.parseColor("#00BCD4")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * densityFactor
        isAntiAlias = true
    }

    private val paddingPaint = Paint().apply {
        color = Color.parseColor("#222196F3")
        style = Paint.Style.FILL
    }

    private val spacingLinePaint = Paint().apply {
        color = Color.parseColor("#FF9800")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * densityFactor
        pathEffect = DashPathEffect(floatArrayOf(6f, 4f), 0f)
        isAntiAlias = true
    }

    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 9f * densityFactor
        isAntiAlias = true
        setShadowLayer(3f, 0f, 0f, Color.BLACK)
    }

    private val badgeBackgroundPaint = Paint().apply {
        color = Color.parseColor("#D900838F")
        style = Paint.Style.FILL
    }

    private val spacingBadgePaint = Paint().apply {
        color = Color.parseColor("#E6E65100")
        style = Paint.Style.FILL
    }

    private val rootLocation = IntArray(2)
    private val viewLocation = IntArray(2)
    private val siblingLocation1 = IntArray(2)
    private val siblingLocation2 = IntArray(2)
    private val tempRect = RectF()
    private val visibleViewsBuffer = mutableListOf<View>()
    private val siblingChildrenBuffer = mutableListOf<View>()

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
            if (v == this || v.id == android.R.id.content) continue
            v.getLocationInWindow(viewLocation)

            val left = (viewLocation[0] - rootLocation[0]).toFloat()
            val top = (viewLocation[1] - rootLocation[1]).toFloat()
            val right = left + v.width
            val bottom = top + v.height

            // 1. Draw Component Outer Bounding Box (Cyan)
            canvas.drawRect(left, top, right, bottom, boundsPaint)

            // 2. Draw Padding Inset (Blue) if padding exists
            if (v.paddingLeft > 0 || v.paddingTop > 0 || v.paddingRight > 0 || v.paddingBottom > 0) {
                val padLeft = left + v.paddingLeft
                val padTop = top + v.paddingTop
                val padRight = right - v.paddingRight
                val padBottom = bottom - v.paddingBottom
                if (padRight > padLeft && padBottom > padTop) {
                    canvas.drawRect(padLeft, padTop, padRight, padBottom, paddingPaint)
                }
            }

            // 3. Draw Size Badge for interactive / leaf elements
            val isLeaf = v !is ViewGroup || v.childCount == 0
            val isInteractive = LayoutAuditor.isInteractiveView(v)
            if (isLeaf || isInteractive) {
                val widthDp = (v.width / density).roundToInt()
                val heightDp = (v.height / density).roundToInt()
                if (widthDp > 12 && heightDp > 10) {
                    val sizeLabel = "${widthDp}x${heightDp}dp"
                    drawBadge(canvas, sizeLabel, left + 2f, top + 2f, badgeBackgroundPaint)
                }
            }

            // 4. Draw Inter-Component Sibling Spacing Lines
            if (v is ViewGroup && v.childCount > 1) {
                drawSiblingSpacing(canvas, v, rootLocation, density)
            }
        }

        // 5. Draw Compose SemanticsNodes from cache outside onDraw
        if (!isCacheValid) {
            updateComposeNodeCache()
        }

        for (composeNode in cachedComposeNodes) {
            val cLeft = composeNode.leftPx
            val cTop = composeNode.topPx
            val cRight = cLeft + composeNode.widthPx
            val cBottom = cTop + composeNode.heightPx
            canvas.drawRect(cLeft, cTop, cRight, cBottom, boundsPaint)

            val cWidthDp = (composeNode.widthPx / density).roundToInt()
            val cHeightDp = (composeNode.heightPx / density).roundToInt()
            if (cWidthDp > 12 && cHeightDp > 10) {
                val sizeLabel = "${cWidthDp}x${cHeightDp}dp"
                drawBadge(canvas, sizeLabel, cLeft + 2f, cTop + 2f, badgeBackgroundPaint)
            }
        }
        if (cachedComposeNodes.size > 1) {
            drawComposeSiblingSpacing(canvas, cachedComposeNodes, density)
        }
    }

    companion object {
        internal fun hasOrthogonalOverlap(start1: Float, end1: Float, start2: Float, end2: Float): Boolean {
            return minOf(end1, end2) > maxOf(start1, start2)
        }
    }

    private fun drawSiblingSpacing(
        canvas: Canvas,
        parent: ViewGroup,
        rootLocation: IntArray,
        density: Float
    ) {
        siblingChildrenBuffer.clear()
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i) ?: continue
            if (child.isShown &&
                child.visibility == VISIBLE &&
                child.width > 0 &&
                child.height > 0 &&
                !LayoutAuditor.isDebuggerOverlayView(child)
            ) {
                siblingChildrenBuffer.add(child)
            }
        }

        for (i in 0 until siblingChildrenBuffer.size - 1) {
            val v1 = siblingChildrenBuffer[i]
            val v2 = siblingChildrenBuffer[i + 1]

            v1.getLocationInWindow(siblingLocation1)
            v2.getLocationInWindow(siblingLocation2)

            val left1 = (siblingLocation1[0] - rootLocation[0]).toFloat()
            val top1 = (siblingLocation1[1] - rootLocation[1]).toFloat()
            val bottom1 = top1 + v1.height
            val right1 = left1 + v1.width

            val left2 = (siblingLocation2[0] - rootLocation[0]).toFloat()
            val top2 = (siblingLocation2[1] - rootLocation[1]).toFloat()
            val bottom2 = top2 + v2.height
            val right2 = left2 + v2.width

            // Vertical gap check (require horizontal overlap between sibling views)
            val verticalGap = top2 - bottom1
            val overlapLeft = maxOf(left1, left2)
            val overlapRight = minOf(right1, right2)
            if (verticalGap in 2f..(80f * density) && hasOrthogonalOverlap(left1, right1, left2, right2)) {
                val midX = (overlapLeft + overlapRight) / 2f
                canvas.drawLine(midX, bottom1, midX, top2, spacingLinePaint)
                val gapDp = (verticalGap / density).roundToInt()
                if (gapDp >= 2) {
                    val gapLabel = "${gapDp}dp"
                    val badgeY = bottom1 + (verticalGap / 2f) - (textPaint.textSize / 2f)
                    drawBadge(canvas, gapLabel, midX + 4f, badgeY, spacingBadgePaint)
                }
            }

            // Horizontal gap check (require vertical overlap between sibling views)
            val horizontalGap = left2 - right1
            val overlapTop = maxOf(top1, top2)
            val overlapBottom = minOf(bottom1, bottom2)
            if (horizontalGap in 2f..(80f * density) && hasOrthogonalOverlap(top1, bottom1, top2, bottom2)) {
                val midY = (overlapTop + overlapBottom) / 2f
                canvas.drawLine(right1, midY, left2, midY, spacingLinePaint)
                val gapDp = (horizontalGap / density).roundToInt()
                if (gapDp >= 2) {
                    val gapLabel = "${gapDp}dp"
                    drawBadge(
                        canvas,
                        gapLabel,
                        right1 + (horizontalGap / 2f) - 10f,
                        midY - textPaint.textSize - 2f,
                        spacingBadgePaint
                    )
                }
            }
        }
    }

    private fun drawComposeSiblingSpacing(
        canvas: Canvas,
        nodes: List<LayoutAuditor.ComposeNodeSnapshot>,
        density: Float
    ) {
        val size = nodes.size
        for (i in 0 until size - 1) {
            val n1 = nodes[i]
            val parentId = n1.parentNodeId
            var closestHorizontalSibling: LayoutAuditor.ComposeNodeSnapshot? = null
            var minHorizontalGap = Float.MAX_VALUE
            var closestVerticalSibling: LayoutAuditor.ComposeNodeSnapshot? = null
            var minVerticalGap = Float.MAX_VALUE

            for (j in i + 1 until size) {
                val n2 = nodes[j]
                if (n2.parentNodeId == parentId) {
                    val hGap = n2.leftPx - (n1.leftPx + n1.widthPx)
                    if (hGap in 2f..(80f * density) && hasOrthogonalOverlap(n1.topPx, n1.topPx + n1.heightPx, n2.topPx, n2.topPx + n2.heightPx)) {
                        if (hGap < minHorizontalGap) {
                            minHorizontalGap = hGap
                            closestHorizontalSibling = n2
                        }
                    }

                    val vGap = n2.topPx - (n1.topPx + n1.heightPx)
                    if (vGap in 2f..(80f * density) && hasOrthogonalOverlap(n1.leftPx, n1.leftPx + n1.widthPx, n2.leftPx, n2.leftPx + n2.widthPx)) {
                        if (vGap < minVerticalGap) {
                            minVerticalGap = vGap
                            closestVerticalSibling = n2
                        }
                    }
                }
            }

            closestHorizontalSibling?.let { n2 ->
                drawGapIfOrthogonal(
                    canvas = canvas,
                    left1 = n1.leftPx,
                    top1 = n1.topPx,
                    right1 = n1.leftPx + n1.widthPx,
                    bottom1 = n1.topPx + n1.heightPx,
                    left2 = n2.leftPx,
                    top2 = n2.topPx,
                    right2 = n2.leftPx + n2.widthPx,
                    bottom2 = n2.topPx + n2.heightPx,
                    density = density
                )
            }

            closestVerticalSibling?.let { n2 ->
                if (n2 != closestHorizontalSibling) {
                    drawGapIfOrthogonal(
                        canvas = canvas,
                        left1 = n1.leftPx,
                        top1 = n1.topPx,
                        right1 = n1.leftPx + n1.widthPx,
                        bottom1 = n1.topPx + n1.heightPx,
                        left2 = n2.leftPx,
                        top2 = n2.topPx,
                        right2 = n2.leftPx + n2.widthPx,
                        bottom2 = n2.topPx + n2.heightPx,
                        density = density
                    )
                }
            }
        }
    }

    private fun drawGapIfOrthogonal(
        canvas: Canvas,
        left1: Float,
        top1: Float,
        right1: Float,
        bottom1: Float,
        left2: Float,
        top2: Float,
        right2: Float,
        bottom2: Float,
        density: Float
    ) {
        val verticalGap = top2 - bottom1
        val overlapLeft = maxOf(left1, left2)
        val overlapRight = minOf(right1, right2)
        if (verticalGap in 2f..(80f * density) && hasOrthogonalOverlap(left1, right1, left2, right2)) {
            val midX = (overlapLeft + overlapRight) / 2f
            canvas.drawLine(midX, bottom1, midX, top2, spacingLinePaint)
            val gapDp = (verticalGap / density).roundToInt()
            if (gapDp >= 2) {
                val gapLabel = "${gapDp}dp"
                val badgeY = bottom1 + (verticalGap / 2f) - (textPaint.textSize / 2f)
                drawBadge(canvas, gapLabel, midX + 4f, badgeY, spacingBadgePaint)
            }
        }

        val horizontalGap = left2 - right1
        val overlapTop = maxOf(top1, top2)
        val overlapBottom = minOf(bottom1, bottom2)
        if (horizontalGap in 2f..(80f * density) && hasOrthogonalOverlap(top1, bottom1, top2, bottom2)) {
            val midY = (overlapTop + overlapBottom) / 2f
            canvas.drawLine(right1, midY, left2, midY, spacingLinePaint)
            val gapDp = (horizontalGap / density).roundToInt()
            if (gapDp >= 2) {
                val gapLabel = "${gapDp}dp"
                drawBadge(
                    canvas,
                    gapLabel,
                    right1 + (horizontalGap / 2f) - 10f,
                    midY - textPaint.textSize - 2f,
                    spacingBadgePaint
                )
            }
        }
    }

    private fun drawBadge(canvas: Canvas, text: String, x: Float, y: Float, bgPaint: Paint) {
        val textWidth = textPaint.measureText(text)
        val textHeight = textPaint.textSize
        val padding = 3f * densityFactor

        tempRect.set(
            x,
            y,
            x + textWidth + (padding * 2f),
            y + textHeight + padding
        )
        canvas.drawRoundRect(tempRect, 4f, 4f, bgPaint)
        canvas.drawText(text, x + padding, y + textHeight, textPaint)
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
