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
import kotlin.math.roundToInt

/**
 * Custom overlay View that renders component outer bounding boxes, padding insets, dimension
 * badges, and sibling spacing lines across both Android Views and Jetpack Compose hierarchies.
 */
class LayoutBoundsOverlayView(
    context: Context,
    activity: Activity
) : BaseDebuggerOverlayView(context, activity) {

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

    private val siblingLocation1 = IntArray(2)
    private val siblingLocation2 = IntArray(2)
    private val tempRect = RectF()
    private val siblingChildrenBuffer = mutableListOf<View>()

    companion object {
        internal fun hasOrthogonalOverlap(start1: Float, end1: Float, start2: Float, end2: Float): Boolean {
            return minOf(end1, end2) > maxOf(start1, start2)
        }
    }

    public override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (visibility != VISIBLE) return
        val decorView = hostActivity?.window?.decorView as? ViewGroup ?: return

        val density = resolveActiveDensity()
        updatePaintScaling(density)
        getLocationInWindow(rootLocation)

        visibleViewsBuffer.clear()
        collectVisibleViews(decorView, visibleViewsBuffer)
        drawVisibleViewHierarchy(canvas, density)
        drawCachedComposeHierarchy(canvas, density)
    }

    private fun updatePaintScaling(density: Float) {
        boundsPaint.strokeWidth = 1.5f * density
        spacingLinePaint.strokeWidth = 1.5f * density
        textPaint.textSize = 9f * density
    }

    private fun drawVisibleViewHierarchy(canvas: Canvas, density: Float) {
        for (v in visibleViewsBuffer) {
            if (v == this || v.id == android.R.id.content) continue
            drawSingleViewBoundsAndSpacing(canvas, v, density)
        }
    }

    private fun drawSingleViewBoundsAndSpacing(canvas: Canvas, view: View, density: Float) {
        view.getLocationInWindow(viewLocation)
        val left = (viewLocation[0] - rootLocation[0]).toFloat()
        val top = (viewLocation[1] - rootLocation[1]).toFloat()
        val right = left + view.width
        val bottom = top + view.height

        canvas.drawRect(left, top, right, bottom, boundsPaint)
        drawViewPaddingInset(canvas, view, left, top, right, bottom)
        drawViewDimensionBadgeIfEligible(canvas, view, left, top, density)

        if (view is ViewGroup && view.childCount > 1) {
            drawSiblingSpacing(canvas, view, rootLocation, density)
        }
    }

    private fun drawViewPaddingInset(
        canvas: Canvas,
        view: View,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val hasPadding = view.paddingLeft > 0 || view.paddingTop > 0 || view.paddingRight > 0 || view.paddingBottom > 0
        if (!hasPadding) return
        val padLeft = left + view.paddingLeft
        val padTop = top + view.paddingTop
        val padRight = right - view.paddingRight
        val padBottom = bottom - view.paddingBottom
        if (padRight > padLeft && padBottom > padTop) {
            canvas.drawRect(padLeft, padTop, padRight, padBottom, paddingPaint)
        }
    }

    private fun drawViewDimensionBadgeIfEligible(
        canvas: Canvas,
        view: View,
        left: Float,
        top: Float,
        density: Float
    ) {
        val isLeaf = view !is ViewGroup || view.childCount == 0
        if (!isLeaf && !LayoutAuditor.isInteractiveView(view)) return
        drawDimensionBadgeIfFits(canvas, view.width.toFloat(), view.height.toFloat(), left, top, density)
    }

    private fun drawDimensionBadgeIfFits(
        canvas: Canvas,
        widthPx: Float,
        heightPx: Float,
        left: Float,
        top: Float,
        density: Float
    ) {
        val widthDp = (widthPx / density).roundToInt()
        val heightDp = (heightPx / density).roundToInt()
        if (widthDp > 12 && heightDp > 10) {
            drawBadge(canvas, "${widthDp}x${heightDp}dp", left + 2f, top + 2f, badgeBackgroundPaint, density)
        }
    }

    private fun drawCachedComposeHierarchy(canvas: Canvas, density: Float) {
        if (!isCacheValid) {
            updateComposeNodeCache()
        }
        for (composeNode in cachedComposeNodes) {
            val cLeft = composeNode.leftPx
            val cTop = composeNode.topPx
            canvas.drawRect(cLeft, cTop, cLeft + composeNode.widthPx, cTop + composeNode.heightPx, boundsPaint)
            drawDimensionBadgeIfFits(canvas, composeNode.widthPx, composeNode.heightPx, cLeft, cTop, density)
        }
        if (cachedComposeNodes.size > 1) {
            drawComposeSiblingSpacing(canvas, cachedComposeNodes, density)
        }
    }

    private fun drawSiblingSpacing(
        canvas: Canvas,
        parent: ViewGroup,
        rootLocation: IntArray,
        density: Float
    ) {
        collectEligibleDirectChildren(parent)
        for (i in 0 until siblingChildrenBuffer.size - 1) {
            val v1 = siblingChildrenBuffer[i]
            val v2 = siblingChildrenBuffer[i + 1]
            v1.getLocationInWindow(siblingLocation1)
            v2.getLocationInWindow(siblingLocation2)

            val left1 = (siblingLocation1[0] - rootLocation[0]).toFloat()
            val top1 = (siblingLocation1[1] - rootLocation[1]).toFloat()
            val left2 = (siblingLocation2[0] - rootLocation[0]).toFloat()
            val top2 = (siblingLocation2[1] - rootLocation[1]).toFloat()

            drawGapIfOrthogonal(
                canvas = canvas,
                left1 = left1,
                top1 = top1,
                right1 = left1 + v1.width,
                bottom1 = top1 + v1.height,
                left2 = left2,
                top2 = top2,
                right2 = left2 + v2.width,
                bottom2 = top2 + v2.height,
                density = density
            )
        }
    }

    private fun collectEligibleDirectChildren(parent: ViewGroup) {
        siblingChildrenBuffer.clear()
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i) ?: continue
            if (isMeasurableVisibleChild(child)) {
                siblingChildrenBuffer.add(child)
            }
        }
    }

    private fun isMeasurableVisibleChild(child: View): Boolean {
        return child.isShown &&
            child.visibility == VISIBLE &&
            child.width > 0 &&
            child.height > 0 &&
            !LayoutAuditor.isDebuggerOverlayView(child)
    }

    private fun drawComposeSiblingSpacing(
        canvas: Canvas,
        nodes: List<LayoutAuditor.ComposeNodeSnapshot>,
        density: Float
    ) {
        for (i in 0 until nodes.size - 1) {
            val n1 = nodes[i]
            val closestH = findClosestHorizontalComposeSibling(n1, nodes, i + 1, density)
            val closestV = findClosestVerticalComposeSibling(n1, nodes, i + 1, density)
            if (closestH != null) {
                drawComposeNodeGap(canvas, n1, closestH, density)
            }
            if (closestV != null && closestV != closestH) {
                drawComposeNodeGap(canvas, n1, closestV, density)
            }
        }
    }

    private fun findClosestHorizontalComposeSibling(
        n1: LayoutAuditor.ComposeNodeSnapshot,
        nodes: List<LayoutAuditor.ComposeNodeSnapshot>,
        startIndex: Int,
        density: Float
    ): LayoutAuditor.ComposeNodeSnapshot? {
        var closest: LayoutAuditor.ComposeNodeSnapshot? = null
        var minGap = Float.MAX_VALUE
        val maxGap = 80f * density
        for (j in startIndex until nodes.size) {
            val n2 = nodes[j]
            if (n2.parentNodeId != n1.parentNodeId) continue
            val hGap = n2.leftPx - (n1.leftPx + n1.widthPx)
            val overlapsY = hasOrthogonalOverlap(n1.topPx, n1.topPx + n1.heightPx, n2.topPx, n2.topPx + n2.heightPx)
            if (hGap in 2f..maxGap && overlapsY && hGap < minGap) {
                minGap = hGap
                closest = n2
            }
        }
        return closest
    }

    private fun findClosestVerticalComposeSibling(
        n1: LayoutAuditor.ComposeNodeSnapshot,
        nodes: List<LayoutAuditor.ComposeNodeSnapshot>,
        startIndex: Int,
        density: Float
    ): LayoutAuditor.ComposeNodeSnapshot? {
        var closest: LayoutAuditor.ComposeNodeSnapshot? = null
        var minGap = Float.MAX_VALUE
        val maxGap = 80f * density
        for (j in startIndex until nodes.size) {
            val n2 = nodes[j]
            if (n2.parentNodeId != n1.parentNodeId) continue
            val vGap = n2.topPx - (n1.topPx + n1.heightPx)
            val overlapsX = hasOrthogonalOverlap(n1.leftPx, n1.leftPx + n1.widthPx, n2.leftPx, n2.leftPx + n2.widthPx)
            if (vGap in 2f..maxGap && overlapsX && vGap < minGap) {
                minGap = vGap
                closest = n2
            }
        }
        return closest
    }

    private fun drawComposeNodeGap(
        canvas: Canvas,
        n1: LayoutAuditor.ComposeNodeSnapshot,
        n2: LayoutAuditor.ComposeNodeSnapshot,
        density: Float
    ) {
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
        drawVerticalGapIfOrthogonal(canvas, left1, right1, bottom1, left2, top2, right2, density)
        drawHorizontalGapIfOrthogonal(canvas, top1, right1, bottom1, left2, top2, bottom2, density)
    }

    private fun drawVerticalGapIfOrthogonal(
        canvas: Canvas,
        left1: Float,
        right1: Float,
        bottom1: Float,
        left2: Float,
        top2: Float,
        right2: Float,
        density: Float
    ) {
        val verticalGap = top2 - bottom1
        if (verticalGap !in 2f..(80f * density) || !hasOrthogonalOverlap(left1, right1, left2, right2)) return
        val midX = (maxOf(left1, left2) + minOf(right1, right2)) / 2f
        canvas.drawLine(midX, bottom1, midX, top2, spacingLinePaint)
        val gapDp = (verticalGap / density).roundToInt()
        if (gapDp >= 2) {
            val text = "${gapDp}dp"
            val textWidth = textPaint.measureText(text)
            val padding = 3f * density
            val badgeWidth = textWidth + (padding * 2f)
            val badgeX = midX - (badgeWidth / 2f)
            val badgeY = bottom1 + (verticalGap / 2f) - ((textPaint.textSize + padding) / 2f)
            drawBadge(canvas, text, badgeX, badgeY, spacingBadgePaint, density)
        }
    }

    private fun drawHorizontalGapIfOrthogonal(
        canvas: Canvas,
        top1: Float,
        right1: Float,
        bottom1: Float,
        left2: Float,
        top2: Float,
        bottom2: Float,
        density: Float
    ) {
        val horizontalGap = left2 - right1
        if (horizontalGap !in 2f..(80f * density) || !hasOrthogonalOverlap(top1, bottom1, top2, bottom2)) return
        val midY = (maxOf(top1, top2) + minOf(bottom1, bottom2)) / 2f
        canvas.drawLine(right1, midY, left2, midY, spacingLinePaint)
        val gapDp = (horizontalGap / density).roundToInt()
        if (gapDp >= 2) {
            val text = "${gapDp}dp"
            val textWidth = textPaint.measureText(text)
            val padding = 3f * density
            val badgeWidth = textWidth + (padding * 2f)
            val badgeHeight = textPaint.textSize + padding
            val midX = right1 + (horizontalGap / 2f)
            val badgeX = midX - (badgeWidth / 2f)
            val badgeY = midY - badgeHeight - (2f * density)
            drawBadge(canvas, text, badgeX, badgeY, spacingBadgePaint, density)
        }
    }

    private fun drawBadge(canvas: Canvas, text: String, x: Float, y: Float, bgPaint: Paint, density: Float) {
        val textWidth = textPaint.measureText(text)
        val textHeight = textPaint.textSize
        val padding = 3f * density

        tempRect.set(
            x,
            y,
            x + textWidth + (padding * 2f),
            y + textHeight + padding
        )
        canvas.drawRoundRect(tempRect, 4f, 4f, bgPaint)
        canvas.drawText(text, x + padding, y + textHeight, textPaint)
    }
}

