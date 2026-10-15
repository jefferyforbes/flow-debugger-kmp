package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.util.Log
import android.view.View
import android.view.ViewGroup
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object LayoutAuditor {

    private const val TAG = "FLOW_DEBUGGER_AUDIT"
    private const val AUDIT_FILE_PATH = "/data/local/tmp/layout_audit.json"

    fun audit(activity: Activity): String {
        val decorView = activity.window.decorView as? ViewGroup
            ?: return """{"error": "DecorView is not a ViewGroup"}"""

        val density = activity.resources.displayMetrics.density
        val screenWidthDp = (activity.resources.displayMetrics.widthPixels / density).toInt()
        val screenHeightDp = (activity.resources.displayMetrics.heightPixels / density).toInt()

        val rootLocation = IntArray(2)
        decorView.getLocationInWindow(rootLocation)

        val allViews = mutableListOf<View>()
        collectVisibleViews(decorView, allViews)

        val interactiveList = JSONArray()
        val viewList = JSONArray()
        var violationCount = 0

        for (v in allViews) {
            val location = IntArray(2)
            v.getLocationInWindow(location)

            val leftDp = ((location[0] - rootLocation[0]) / density).toInt()
            val topDp = ((location[1] - rootLocation[1]) / density).toInt()
            val widthDp = (v.width / density).toInt()
            val heightDp = (v.height / density).toInt()

            val entryName = getViewIdName(v)
            val className = v.javaClass.simpleName.ifEmpty { "View" }

            val viewJson = JSONObject().apply {
                put("id", entryName)
                put("class", className)
                put("bounds_dp", JSONObject().apply {
                    put("left", leftDp)
                    put("top", topDp)
                    put("right", leftDp + widthDp)
                    put("bottom", topDp + heightDp)
                    put("width", widthDp)
                    put("height", heightDp)
                })
                put("padding_dp", JSONObject().apply {
                    put("left", (v.paddingLeft / density).toInt())
                    put("top", (v.paddingTop / density).toInt())
                    put("right", (v.paddingRight / density).toInt())
                    put("bottom", (v.paddingBottom / density).toInt())
                })
                val lp = v.layoutParams as? ViewGroup.MarginLayoutParams
                if (lp != null) {
                    put("margin_dp", JSONObject().apply {
                        put("left", (lp.leftMargin / density).toInt())
                        put("top", (lp.topMargin / density).toInt())
                        put("right", (lp.rightMargin / density).toInt())
                        put("bottom", (lp.bottomMargin / density).toInt())
                    })
                }
            }
            viewList.put(viewJson)

            val isInteractive = v.isClickable || v.isLongClickable || v.isFocusable
            if (isInteractive && v != decorView && v.id != android.R.id.content) {
                val passes = widthDp >= 48 && heightDp >= 48
                if (!passes) {
                    violationCount++
                }

                val interactiveJson = JSONObject().apply {
                    put("id", entryName)
                    put("class", className)
                    put("width_dp", widthDp)
                    put("height_dp", heightDp)
                    put("passes_48dp", passes)
                    if (!passes) {
                        val missingWidth = if (widthDp < 48) 48 - widthDp else 0
                        val missingHeight = if (heightDp < 48) 48 - heightDp else 0
                        put("deficit_dp", JSONObject().apply {
                            put("width_deficit", missingWidth)
                            put("height_deficit", missingHeight)
                        })
                    }
                }
                interactiveList.put(interactiveJson)
            }
        }

        val resultJson = JSONObject().apply {
            put("activity", activity.javaClass.simpleName)
            put("density", density)
            put("screen_width_dp", screenWidthDp)
            put("screen_height_dp", screenHeightDp)
            put("touch_target_violations_count", violationCount)
            put("total_interactive_elements", interactiveList.length())
            put("total_views_inspected", viewList.length())
            put("interactive_elements", interactiveList)
            put("views", viewList)
        }

        val jsonString = resultJson.toString(2)
        try {
            Log.i(TAG, jsonString)
        } catch (_: Throwable) {
            println(jsonString)
        }

        try {
            activity.getExternalFilesDir(null)?.let { dir ->
                File(dir, "layout_audit.json").writeText(jsonString)
            }
        } catch (_: Exception) {
            // Ignored if external storage is inaccessible
        }

        try {
            File(activity.filesDir, "layout_audit.json").writeText(jsonString)
        } catch (_: Exception) {
            // Ignored
        }

        try {
            File(AUDIT_FILE_PATH).writeText(jsonString)
        } catch (_: Exception) {
            // Best effort file write on device
        }

        return jsonString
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

    private fun getViewIdName(view: View): String {
        if (view.id == View.NO_ID) return "no-id"
        return try {
            view.resources.getResourceEntryName(view.id)
        } catch (_: Exception) {
            "0x${Integer.toHexString(view.id)}"
        }
    }
}
