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

    private val boundsPaint = paintFactory().apply {
        color = COLOR_BOUNDS
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * densityFactor
        isAntiAlias = true
    }

    private val paddingPaint = paintFactory().apply {
        color = COLOR_PADDING
        style = Paint.Style.FILL
    }

    private val spacingLinePaint = paintFactory().apply {
        color = COLOR_SPACING_LINE
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * densityFactor
        pathEffect = DashPathEffect(floatArrayOf(6f, 4f), 0f)
        isAntiAlias = true
    }

    private val textPaint = paintFactory().apply {
        color = Color.WHITE
        textSize = 9f * densityFactor
        isAntiAlias = true
        setShadowLayer(3f, 0f, 0f, Color.BLACK)
    }

    private val badgeBackgroundPaint = paintFactory().apply {
        color = COLOR_BADGE_BG
        style = Paint.Style.FILL
    }

    private val spacingBadgePaint = paintFactory().apply {
        color = COLOR_SPACING_BADGE
        style = Paint.Style.FILL
    }

    private val siblingLocation1 = IntArray(2)
    private val siblingLocation2 = IntArray(2)
    private val tempRect = rectFFactory()
    private val siblingChildrenBuffer = mutableListOf<View>()
    private val cachedComposeSiblingGroups = mutableListOf<List<LayoutAuditor.ComposeNodeSnapshot>>()
    private val hostSiblingGroupsBuffer = HashMap<Int, MutableList<LayoutAuditor.ComposeNodeSnapshot>>()

    companion object {
        private const val COLOR_BOUNDS = 0xFF00BCD4.toInt()
        private const val COLOR_PADDING = 0x222196F3
        private const val COLOR_SPACING_LINE = 0xFFFF9800.toInt()
        private const val COLOR_BADGE_BG = 0xD900838F.toInt()
        private const val COLOR_SPACING_BADGE = 0xE6E65100.toInt()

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
        val bounds = BoundsRect(left, top, left + view.width, top + view.height)

        canvas.drawRect(bounds.left, bounds.top, bounds.right, bounds.bottom, boundsPaint)
        drawViewPaddingInset(canvas, view, bounds)
        drawViewDimensionBadgeIfEligible(canvas, view, bounds, density)

        if (view is ViewGroup && view.childCount > 1) {
            drawSiblingSpacing(canvas, view, rootLocation, density)
        }
    }

    private fun drawViewPaddingInset(
        canvas: Canvas,
        view: View,
        bounds: BoundsRect
    ) {
        val hasPadding = view.paddingLeft > 0 || view.paddingTop > 0 || view.paddingRight > 0 || view.paddingBottom > 0
        if (!hasPadding) return
        val padLeft = bounds.left + view.paddingLeft
        val padTop = bounds.top + view.paddingTop
        val padRight = bounds.right - view.paddingRight
        val padBottom = bounds.bottom - view.paddingBottom
        if (padRight > padLeft && padBottom > padTop) {
            canvas.drawRect(padLeft, padTop, padRight, padBottom, paddingPaint)
        }
    }

    private fun drawViewDimensionBadgeIfEligible(
        canvas: Canvas,
        view: View,
        bounds: BoundsRect,
        density: Float
    ) {
        val isLeaf = view !is ViewGroup || view.childCount == 0
        if (!isLeaf && !LayoutAuditor.isInteractiveView(view)) return
        drawDimensionBadgeIfFits(canvas, bounds, density)
    }

    private fun drawDimensionBadgeIfFits(
        canvas: Canvas,
        bounds: BoundsRect,
        density: Float
    ) {
        val widthDp = ((bounds.right - bounds.left) / density).roundToInt()
        val heightDp = ((bounds.bottom - bounds.top) / density).roundToInt()
        if (widthDp > 12 && heightDp > 10) {
            drawBadge(canvas, BadgeSpec("${widthDp}x${heightDp}dp", bounds.left + 2f, bounds.top + 2f, badgeBackgroundPaint))
        }
    }

    internal override fun onBeforeComposeCacheRebuild() {
        cachedComposeSiblingGroups.clear()
    }

    internal override fun onComposeHostNodesExtracted(hostNodes: List<LayoutAuditor.ComposeNodeSnapshot>) {
        hostSiblingGroupsBuffer.clear()
        for (node in hostNodes) {
            if (node.parentNodeId < 0) continue
            var group = hostSiblingGroupsBuffer[node.parentNodeId]
            if (group == null) {
                group = ArrayList()
                hostSiblingGroupsBuffer[node.parentNodeId] = group
            }
            group.add(node)
        }
        for (group in hostSiblingGroupsBuffer.values) {
            if (group.size >= 2) {
                cachedComposeSiblingGroups.add(group)
            }
        }
    }

    private fun drawCachedComposeHierarchy(canvas: Canvas, density: Float) {
        if (!isCacheValid) {
            updateComposeNodeCache()
        }
        for (composeNode in cachedComposeNodes) {
            val cLeft = composeNode.leftPx
            val cTop = composeNode.topPx
            val bounds = BoundsRect(cLeft, cTop, cLeft + composeNode.widthPx, cTop + composeNode.heightPx)
            canvas.drawRect(bounds.left, bounds.top, bounds.right, bounds.bottom, boundsPaint)
            drawDimensionBadgeIfFits(canvas, bounds, density)
        }
        if (cachedComposeSiblingGroups.isNotEmpty()) {
            drawComposeSiblingSpacing(canvas, density)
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
                first = BoundsRect(left1, top1, left1 + v1.width, top1 + v1.height),
                second = BoundsRect(left2, top2, left2 + v2.width, top2 + v2.height),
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

    private fun drawComposeSiblingSpacing(canvas: Canvas, density: Float) {
        for (siblings in cachedComposeSiblingGroups) {
            for (i in siblings.indices) {
                val n1 = siblings[i]
                val closestH = findClosestComposeSibling(n1, siblings, i, density, horizontal = true)
                val closestV = findClosestComposeSibling(n1, siblings, i, density, horizontal = false)
                if (closestH != null) {
                    drawComposeNodeGap(canvas, n1, closestH, density)
                }
                if (closestV != null) {
                    drawComposeNodeGap(canvas, n1, closestV, density)
                }
            }
        }
    }

    private fun findClosestComposeSibling(
        n1: LayoutAuditor.ComposeNodeSnapshot,
        siblings: List<LayoutAuditor.ComposeNodeSnapshot>,
        selfIndex: Int,
        density: Float,
        horizontal: Boolean
    ): LayoutAuditor.ComposeNodeSnapshot? {
        var closest: LayoutAuditor.ComposeNodeSnapshot? = null
        var minGap = Float.MAX_VALUE
        val maxGap = 80f * density
        for (j in siblings.indices) {
            if (j == selfIndex) continue
            val n2 = siblings[j]
            val gap = measureSiblingGapIfValid(n1, n2, maxGap, horizontal) ?: continue
            if (gap < minGap) {
                minGap = gap
                closest = n2
            }
        }
        return closest
    }

    private fun measureSiblingGapIfValid(
        n1: LayoutAuditor.ComposeNodeSnapshot,
        n2: LayoutAuditor.ComposeNodeSnapshot,
        maxGap: Float,
        horizontal: Boolean
    ): Float? {
        val gap = if (horizontal) n2.leftPx - (n1.leftPx + n1.widthPx) else n2.topPx - (n1.topPx + n1.heightPx)
        if (gap !in 2f..maxGap) return null
        val overlaps = if (horizontal) {
            hasOrthogonalOverlap(n1.topPx, n1.topPx + n1.heightPx, n2.topPx, n2.topPx + n2.heightPx)
        } else {
            hasOrthogonalOverlap(n1.leftPx, n1.leftPx + n1.widthPx, n2.leftPx, n2.leftPx + n2.widthPx)
        }
        return if (overlaps) gap else null
    }

    private fun drawComposeNodeGap(
        canvas: Canvas,
        n1: LayoutAuditor.ComposeNodeSnapshot,
        n2: LayoutAuditor.ComposeNodeSnapshot,
        density: Float
    ) {
        drawGapIfOrthogonal(
            canvas = canvas,
            first = BoundsRect(n1.leftPx, n1.topPx, n1.leftPx + n1.widthPx, n1.topPx + n1.heightPx),
            second = BoundsRect(n2.leftPx, n2.topPx, n2.leftPx + n2.widthPx, n2.topPx + n2.heightPx),
            density = density
        )
    }

    private data class BoundsRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    )

    private fun drawGapIfOrthogonal(
        canvas: Canvas,
        first: BoundsRect,
        second: BoundsRect,
        density: Float
    ) {
        drawVerticalGapIfOrthogonal(canvas, first, second, density)
        drawHorizontalGapIfOrthogonal(canvas, first, second, density)
    }

    private fun drawVerticalGapIfOrthogonal(
        canvas: Canvas,
        first: BoundsRect,
        second: BoundsRect,
        density: Float
    ) {
        val verticalGap = second.top - first.bottom
        if (verticalGap !in 2f..(80f * density) || !hasOrthogonalOverlap(first.left, first.right, second.left, second.right)) return
        val midX = (maxOf(first.left, second.left) + minOf(first.right, second.right)) / 2f
        canvas.drawLine(midX, first.bottom, midX, second.top, spacingLinePaint)
        val gapDp = (verticalGap / density).roundToInt()
        if (gapDp >= 2) {
            val text = "${gapDp}dp"
            val textWidth = textPaint.measureText(text)
            val padding = 3f * density
            val badgeWidth = textWidth + (padding * 2f)
            val badgeX = midX - (badgeWidth / 2f)
            val badgeY = first.bottom + (verticalGap / 2f) - ((textPaint.textSize + padding) / 2f)
            drawBadge(canvas, BadgeSpec(text, badgeX, badgeY, spacingBadgePaint))
        }
    }

    private fun drawHorizontalGapIfOrthogonal(
        canvas: Canvas,
        first: BoundsRect,
        second: BoundsRect,
        density: Float
    ) {
        val horizontalGap = second.left - first.right
        if (horizontalGap !in 2f..(80f * density) || !hasOrthogonalOverlap(first.top, first.bottom, second.top, second.bottom)) return
        val midY = (maxOf(first.top, second.top) + minOf(first.bottom, second.bottom)) / 2f
        canvas.drawLine(first.right, midY, second.left, midY, spacingLinePaint)
        val gapDp = (horizontalGap / density).roundToInt()
        if (gapDp >= 2) {
            val text = "${gapDp}dp"
            val textWidth = textPaint.measureText(text)
            val padding = 3f * density
            val badgeWidth = textWidth + (padding * 2f)
            val badgeHeight = textPaint.textSize + padding
            val midX = first.right + (horizontalGap / 2f)
            val badgeX = midX - (badgeWidth / 2f)
            val badgeY = midY - badgeHeight - (2f * density)
            drawBadge(canvas, BadgeSpec(text, badgeX, badgeY, spacingBadgePaint))
        }
    }

    private data class BadgeSpec(
        val text: String,
        val x: Float,
        val y: Float,
        val bgPaint: Paint
    )

    private fun drawBadge(canvas: Canvas, spec: BadgeSpec) {
        val textWidth = textPaint.measureText(spec.text)
        val textHeight = textPaint.textSize
        val padding = textHeight / 3f

        tempRect.set(
            spec.x,
            spec.y,
            spec.x + textWidth + (padding * 2f),
            spec.y + textHeight + padding
        )
        canvas.drawRoundRect(tempRect, 4f, 4f, spec.bgPaint)
        canvas.drawText(spec.text, spec.x + padding, spec.y + textHeight, textPaint)
    }
}

