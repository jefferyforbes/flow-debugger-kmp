package com.jefferyforbes.flowdebugger.fixtures

import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ComposeView
import com.jefferyforbes.flowdebugger.inspector.LayoutBoundsOverlayView
import com.jefferyforbes.flowdebugger.inspector.TouchTargetOverlayView

/** Standalone fake decor [ViewGroup] tracking attached overlays, listeners, and posted runnables. */
open class FakeDecorView : ViewGroup(null) {
    private val tagsByKey = mutableMapOf<Int, Any?>()
    private var viewTag: Any? = null
    val addedViews = mutableListOf<View>()
    val removedViews = mutableListOf<View>()
    val activeAttachListeners = mutableListOf<OnAttachStateChangeListener>()
    val postedRunnables = mutableListOf<Runnable>()
    var attachedToWindow: Boolean = false
    var addViewThrows: Throwable? = null
    var addAttachListenerThrows: Throwable? = null
    var removeAttachListenerThrows: Throwable? = null
    var addViewCallCount: Int = 0
    var removeViewCallCount: Int = 0
    var callCount: Int = 0

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = Unit

    override fun isAttachedToWindow(): Boolean = attachedToWindow

    override fun getTag(): Any? = viewTag

    override fun setTag(tag: Any?) {
        viewTag = tag
    }

    override fun getTag(key: Int): Any? = tagsByKey[key]

    override fun setTag(key: Int, tag: Any?) {
        tagsByKey[key] = tag
    }

    override fun addView(child: View?) {
        synchronized(this) {
            callCount++
            addViewCallCount++
            addViewThrows?.let { throw it }
            if (child != null) {
                addedViews.add(child)
            }
        }
    }

    override fun removeView(view: View?) {
        synchronized(this) {
            callCount++
            removeViewCallCount++
            if (view != null) {
                addedViews.remove(view)
                removedViews.add(view)
            }
        }
    }

    fun findAddedViewByTag(tag: Any?): View? {
        if (tag == null) return null
        synchronized(this) {
            return addedViews.firstOrNull { child ->
                child.tag == tag || when (tag) {
                    "TAG_TOUCH_TARGET_OVERLAY" -> child is TouchTargetOverlayView
                    "TAG_LAYOUT_BOUNDS_OVERLAY" -> child is LayoutBoundsOverlayView
                    "TAG_FLOW_DEBUGGER_COMPOSE_OVERLAY" -> child is ComposeView || child is FakeOverlayView
                    else -> false
                }
            }
        }
    }

    override fun addOnAttachStateChangeListener(listener: OnAttachStateChangeListener?) {
        synchronized(this) {
            callCount++
            addAttachListenerThrows?.let { throw it }
            if (listener != null) {
                activeAttachListeners.add(listener)
            }
        }
    }

    override fun removeOnAttachStateChangeListener(listener: OnAttachStateChangeListener?) {
        synchronized(this) {
            callCount++
            removeAttachListenerThrows?.let { throw it }
            if (listener != null) {
                activeAttachListeners.remove(listener)
            }
        }
    }

    override fun post(action: Runnable?): Boolean {
        synchronized(this) {
            callCount++
            if (action != null) {
                postedRunnables.add(action)
            }
            return true
        }
    }

    fun dispatchAttachedToWindow() {
        attachedToWindow = true
        val snapshot = activeAttachListeners.toList()
        snapshot.forEach { it.onViewAttachedToWindow(this) }
    }

    fun drainPostedRunnables() {
        while (postedRunnables.isNotEmpty()) {
            val batch = postedRunnables.toList()
            postedRunnables.clear()
            batch.forEach { it.run() }
        }
    }
}
