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

class TouchTargetOverlayView(
    context: Context,
    private val activity: Activity
) : View(context),
    ViewTreeObserver.OnPreDrawListener,
    ViewTreeObserver.OnScrollChangedListener,
    ViewTreeObserver.OnGlobalLayoutListener {

    private val greenPaint = Paint().apply {
        color = Color.parseColor("#00A859")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * resources.displayMetrics.density
        isAntiAlias = true
    }

    private val greenFillPaint = Paint().apply {
        color = Color.parseColor("#2200A859")
        style = Paint.Style.FILL
    }

    private val redPaint = Paint().apply {
        color = Color.parseColor("#EE1C2E")
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
        isAntiAlias = true
    }

    private val redFillPaint = Paint().apply {
        color = Color.parseColor("#33EE1C2E")
        style = Paint.Style.FILL
    }

    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 9.5f * resources.displayMetrics.density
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

        val interactiveViews = mutableListOf<View>()
        collectInteractiveViews(decorView, interactiveViews)

        for (v in interactiveViews) {
            if (v == this || v.id == android.R.id.content) continue
            val viewLocation = IntArray(2)
            v.getLocationInWindow(viewLocation)

            val left = (viewLocation[0] - rootLocation[0]).toFloat()
            val top = (viewLocation[1] - rootLocation[1]).toFloat()
            val right = left + v.width
            val bottom = top + v.height

            val widthDp = v.width / density
            val heightDp = v.height / density
            val passes = widthDp >= 48f && heightDp >= 48f

            val stroke = if (passes) greenPaint else redPaint
            val fill = if (passes) greenFillPaint else redFillPaint
            val badgePaint = if (passes) greenBadgePaint else redBadgePaint

            canvas.drawRect(left, top, right, bottom, fill)
            canvas.drawRect(left, top, right, bottom, stroke)

            val label = "${widthDp.toInt()}x${heightDp.toInt()}dp"
            val textWidth = textPaint.measureText(label)
            val textHeight = textPaint.textSize
            val badgePadding = 3f * density

            var badgeX = left + 2f
            if (badgeX + textWidth + (badgePadding * 2f) > width) {
                badgeX = maxOf(0f, right - textWidth - (badgePadding * 2f) - 2f)
            }
            val badgeY = maxOf(0f, top + 2f)

            val rect = RectF(
                badgeX,
                badgeY,
                badgeX + textWidth + (badgePadding * 2f),
                badgeY + textHeight + badgePadding
            )
            canvas.drawRoundRect(rect, 4f, 4f, badgePaint)
            canvas.drawText(label, badgeX + badgePadding, badgeY + textHeight, textPaint)
        }
    }

    private fun collectInteractiveViews(view: View, result: MutableList<View>) {
        if (!view.isShown) return

        val tagStr = view.tag?.toString().orEmpty()
        if (tagStr.startsWith("TAG_FLOW_DEBUGGER") ||
            tagStr.startsWith("TAG_TOUCH_TARGET") ||
            tagStr.startsWith("TAG_LAYOUT_BOUNDS")
        ) {
            return
        }

        val isInteractive = view.isClickable ||
            view.isLongClickable ||
            view.isFocusable ||
            view.hasOnClickListeners()

        if (isInteractive) {
            result.add(view)
        }

        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectInteractiveViews(view.getChildAt(i), result)
            }
        }
    }
}
