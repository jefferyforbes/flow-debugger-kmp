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

class LayoutBoundsOverlayView(
    context: Context,
    private val activity: Activity
) : View(context),
    ViewTreeObserver.OnPreDrawListener,
    ViewTreeObserver.OnScrollChangedListener,
    ViewTreeObserver.OnGlobalLayoutListener {

    private val boundsPaint = Paint().apply {
        color = Color.parseColor("#00BCD4")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * resources.displayMetrics.density
        isAntiAlias = true
    }

    private val paddingPaint = Paint().apply {
        color = Color.parseColor("#222196F3")
        style = Paint.Style.FILL
    }

    private val spacingLinePaint = Paint().apply {
        color = Color.parseColor("#FF9800")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * resources.displayMetrics.density
        pathEffect = DashPathEffect(floatArrayOf(6f, 4f), 0f)
        isAntiAlias = true
    }

    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 9f * resources.displayMetrics.density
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

    private var isTreeObserverAttached = false

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attachTreeObserver()
    }

    override fun onDetachedFromWindow() {
        detachTreeObserver()
        super.onDetachedFromWindow()
    }

    private fun attachTreeObserver() {
        if (!isTreeObserverAttached) {
            val vto = activity.window.decorView.viewTreeObserver
            if (vto.isAlive) {
                vto.addOnPreDrawListener(this)
                vto.addOnScrollChangedListener(this)
                vto.addOnGlobalLayoutListener(this)
                isTreeObserverAttached = true
            }
        }
    }

    private fun detachTreeObserver() {
        if (isTreeObserverAttached) {
            val vto = activity.window.decorView.viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnPreDrawListener(this)
                vto.removeOnScrollChangedListener(this)
                vto.removeOnGlobalLayoutListener(this)
            }
            isTreeObserverAttached = false
        }
    }

    override fun onPreDraw(): Boolean {
        if (visibility == VISIBLE) postInvalidate()
        return true
    }

    override fun onScrollChanged() {
        if (visibility == VISIBLE) postInvalidate()
    }

    override fun onGlobalLayout() {
        if (visibility == VISIBLE) postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (visibility != VISIBLE) return

        val density = resources.displayMetrics.density
        val decorView = activity.window.decorView as? ViewGroup ?: return
        val rootLocation = IntArray(2)
        getLocationInWindow(rootLocation)

        val visibleViews = mutableListOf<View>()
        collectVisibleViews(decorView, visibleViews)

        for (v in visibleViews) {
            if (v == this || v.id == android.R.id.content) continue
            val viewLocation = IntArray(2)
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
            val isInteractive = v.isClickable || v.isLongClickable || v.isFocusable
            if (isLeaf || isInteractive) {
                val widthDp = (v.width / density).toInt()
                val heightDp = (v.height / density).toInt()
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
    }

    private fun drawSiblingSpacing(
        canvas: Canvas,
        parent: ViewGroup,
        rootLocation: IntArray,
        density: Float
    ) {
        val children = mutableListOf<View>()
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            if (child.isShown && child.visibility == VISIBLE && child.width > 0 && child.height > 0) {
                children.add(child)
            }
        }

        for (i in 0 until children.size - 1) {
            val v1 = children[i]
            val v2 = children[i + 1]

            val loc1 = IntArray(2).also { v1.getLocationInWindow(it) }
            val loc2 = IntArray(2).also { v2.getLocationInWindow(it) }

            val left1 = (loc1[0] - rootLocation[0]).toFloat()
            val top1 = (loc1[1] - rootLocation[1]).toFloat()
            val bottom1 = top1 + v1.height
            val right1 = left1 + v1.width

            val left2 = (loc2[0] - rootLocation[0]).toFloat()
            val top2 = (loc2[1] - rootLocation[1]).toFloat()
            val right2 = left2 + v2.width

            // Vertical gap check
            val verticalGap = top2 - bottom1
            if (verticalGap in 2f..(80f * density)) {
                val midX = (maxOf(left1, left2) + minOf(right1, right2)) / 2f
                if (midX > 0) {
                    canvas.drawLine(midX, bottom1, midX, top2, spacingLinePaint)
                    val gapDp = (verticalGap / density).toInt()
                    if (gapDp >= 2) {
                        val gapLabel = "${gapDp}dp"
                        val badgeY = bottom1 + (verticalGap / 2f) - (textPaint.textSize / 2f)
                        drawBadge(canvas, gapLabel, midX + 4f, badgeY, spacingBadgePaint)
                    }
                }
            }

            // Horizontal gap check
            val horizontalGap = left2 - right1
            if (horizontalGap in 2f..(80f * density)) {
                val midY = (top1 + bottom1) / 2f
                canvas.drawLine(right1, midY, left2, midY, spacingLinePaint)
                val gapDp = (horizontalGap / density).toInt()
                if (gapDp >= 2) {
                    val gapLabel = "${gapDp}dp"
                    drawBadge(canvas, gapLabel, right1 + (horizontalGap / 2f) - 10f, midY - textPaint.textSize - 2f, spacingBadgePaint)
                }
            }
        }
    }

    private fun drawBadge(canvas: Canvas, text: String, x: Float, y: Float, bgPaint: Paint) {
        val textWidth = textPaint.measureText(text)
        val textHeight = textPaint.textSize
        val padding = 3f * resources.displayMetrics.density

        val rect = RectF(
            x,
            y,
            x + textWidth + (padding * 2f),
            y + textHeight + padding
        )
        canvas.drawRoundRect(rect, 4f, 4f, bgPaint)
        canvas.drawText(text, x + padding, y + textHeight, textPaint)
    }

    private fun collectVisibleViews(view: View, result: MutableList<View>) {
        if (!view.isShown) return

        val tagStr = view.tag?.toString().orEmpty()
        if (tagStr.startsWith("TAG_FLOW_DEBUGGER") ||
            tagStr.startsWith("TAG_TOUCH_TARGET") ||
            tagStr.startsWith("TAG_LAYOUT_BOUNDS")
        ) {
            return
        }

        result.add(view)

        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectVisibleViews(view.getChildAt(i), result)
            }
        }
    }
}
