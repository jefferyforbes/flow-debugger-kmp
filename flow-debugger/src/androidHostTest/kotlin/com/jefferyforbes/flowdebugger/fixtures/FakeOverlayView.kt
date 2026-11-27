package com.jefferyforbes.flowdebugger.fixtures

import android.content.Context
import android.view.View

/** Standalone fake overlay [View] tracking tags by key and value. */
class FakeOverlayView(context: Context) : View(context) {
    private val tagsByKey = mutableMapOf<Int, Any?>()
    private var viewTag: Any? = null

    override fun getTag(): Any? = viewTag
    override fun setTag(tag: Any?) {
        viewTag = tag
    }

    override fun getTag(key: Int): Any? = tagsByKey[key]
    override fun setTag(key: Int, tag: Any?) {
        tagsByKey[key] = tag
    }
}
