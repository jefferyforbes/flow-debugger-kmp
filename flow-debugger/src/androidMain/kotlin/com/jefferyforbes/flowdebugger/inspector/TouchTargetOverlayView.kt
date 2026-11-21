package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import kotlin.math.roundToInt

/**
 * Custom overlay View that highlights interactive elements across Android Views and Jetpack Compose
 * hierarchies, coloring compliant touch targets ($\ge 48\times 48\text{dp}$) green and violations red.
 */
class TouchTargetOverlayView(
    context: Context,
    activity: Activity
) : BaseDebuggerOverlayView(context, activity) {

    private companion object {
        private const val COLOR_GREEN = 0xFF00A859.toInt()
        private const val COLOR_GREEN_FILL = 0x2200A859
        private const val COLOR_RED = 0xFFEE1C2E.toInt()
        private const val COLOR_RED_FILL = 0x33EE1C2E
        private const val COLOR_GREEN_BADGE = 0xCC007A40.toInt()
        private const val COLOR_RED_BADGE = 0xD9B71C1C.toInt()
    }

    var minTouchTargetDp: Int = 48
        set(value) {
            if (field != value && value > 0) {
                field = value
                invalidate()
            }
        }

    private val greenPaint = paintFactory().apply {
        color = COLOR_GREEN
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * densityFactor
        isAntiAlias = true
    }

    private val greenFillPaint = paintFactory().apply {
        color = COLOR_GREEN_FILL
        style = Paint.Style.FILL
    }

    private val redPaint = paintFactory().apply {
        color = COLOR_RED
        style = Paint.Style.STROKE
        strokeWidth = 3f * densityFactor
        isAntiAlias = true
    }

    private val redFillPaint = paintFactory().apply {
        color = COLOR_RED_FILL
        style = Paint.Style.FILL
    }

    private val textPaint = paintFactory().apply {
        color = Color.WHITE
        textSize = 9.5f * densityFactor
        isAntiAlias = true
        setShadowLayer(3f, 0f, 0f, Color.BLACK)
    }

    private val greenBadgePaint = paintFactory().apply {
        color = COLOR_GREEN_BADGE
        style = Paint.Style.FILL
    }

    private val redBadgePaint = paintFactory().apply {
        color = COLOR_RED_BADGE
        style = Paint.Style.FILL
    }

    private val tempRect = rectFFactory()

    public override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (visibility != VISIBLE) return
        val decorView = hostActivity?.window?.decorView as? ViewGroup ?: return

        val density = resolveActiveDensity()
        updatePaintScaling(density)
        getLocationInWindow(rootLocation)

        visibleViewsBuffer.clear()
        collectVisibleViews(decorView, visibleViewsBuffer)
        drawInteractiveAndroidViews(canvas, decorView, density)
        drawInteractiveComposeNodes(canvas, density)
    }

    private fun updatePaintScaling(density: Float) {
        greenPaint.strokeWidth = 2.5f * density
        redPaint.strokeWidth = 3f * density
        textPaint.textSize = 9.5f * density
    }

    private fun drawInteractiveAndroidViews(canvas: Canvas, decorView: ViewGroup, density: Float) {
        for (v in visibleViewsBuffer) {
            if (v == this || v == decorView || v.id == android.R.id.content) continue
            if (!LayoutAuditor.isInteractiveView(v)) continue

            v.getLocationInWindow(viewLocation)
            val left = (viewLocation[0] - rootLocation[0]).toFloat()
            val top = (viewLocation[1] - rootLocation[1]).toFloat()
            drawTouchTargetBox(
                canvas = canvas,
                bounds = TouchTargetBox(
                    left = left,
                    top = top,
                    right = left + v.width,
                    bottom = top + v.height,
                    widthPx = v.width.toFloat(),
                    heightPx = v.height.toFloat()
                ),
                density = density
            )
        }
    }

    private fun drawInteractiveComposeNodes(canvas: Canvas, density: Float) {
        if (!isCacheValid) {
            updateComposeNodeCache()
        }
        for (composeNode in cachedComposeNodes) {
            if (!composeNode.isInteractive || composeNode.touchWidthPx <= 0f || composeNode.touchHeightPx <= 0f) {
                continue
            }
            drawTouchTargetBox(
                canvas = canvas,
                bounds = TouchTargetBox(
                    left = composeNode.touchLeftPx,
                    top = composeNode.touchTopPx,
                    right = composeNode.touchLeftPx + composeNode.touchWidthPx,
                    bottom = composeNode.touchTopPx + composeNode.touchHeightPx,
                    widthPx = composeNode.touchWidthPx,
                    heightPx = composeNode.touchHeightPx
                ),
                density = density
            )
        }
    }

    private data class TouchTargetBox(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val widthPx: Float,
        val heightPx: Float
    )

    private fun drawTouchTargetBox(
        canvas: Canvas,
        bounds: TouchTargetBox,
        density: Float
    ) {
        val widthDp = (bounds.widthPx / density).roundToInt()
        val heightDp = (bounds.heightPx / density).roundToInt()
        val passes = widthDp >= minTouchTargetDp && heightDp >= minTouchTargetDp

        val stroke = if (passes) greenPaint else redPaint
        val fill = if (passes) greenFillPaint else redFillPaint
        val badgePaint = if (passes) greenBadgePaint else redBadgePaint

        canvas.drawRect(bounds.left, bounds.top, bounds.right, bounds.bottom, fill)
        canvas.drawRect(bounds.left, bounds.top, bounds.right, bounds.bottom, stroke)

        val label = "${widthDp}x${heightDp}dp"
        val textWidth = textPaint.measureText(label)
        val textHeight = textPaint.textSize
        val badgePadding = 3f * density

        var badgeX = bounds.left + 2f
        if (width > 0 && badgeX + textWidth + (badgePadding * 2f) > width) {
            badgeX = maxOf(0f, bounds.right - textWidth - (badgePadding * 2f) - 2f)
        }
        val badgeY = maxOf(0f, bounds.top + 2f)

        tempRect.set(
            badgeX,
            badgeY,
            badgeX + textWidth + (badgePadding * 2f),
            badgeY + textHeight + badgePadding
        )
        canvas.drawRoundRect(tempRect, 4f, 4f, badgePaint)
        canvas.drawText(label, badgeX + badgePadding, badgeY + textHeight, textPaint)
    }
}

