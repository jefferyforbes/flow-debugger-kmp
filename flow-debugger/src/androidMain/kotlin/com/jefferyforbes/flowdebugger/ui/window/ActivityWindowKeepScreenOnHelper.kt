package com.jefferyforbes.flowdebugger.ui.window

import android.app.Activity
import android.os.Looper
import android.view.Window
import android.view.WindowManager

/**
 * Presentation helper that safely toggles [WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON]
 * and decorView.keepScreenOn on host Activities.
 */
internal object ActivityWindowKeepScreenOnHelper {
    private val hostKeepScreenOnFlags = mutableMapOf<Int, Boolean>()

    fun applyKeepScreenOn(activity: Activity, enabled: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return
        val key = System.identityHashCode(activity)

        runOnActivityUiThread(activity) {
            val window = runCatching { activity.window }.getOrNull() ?: return@runOnActivityUiThread
            if (enabled) {
                enableKeepScreenOn(window, key)
            } else {
                disableKeepScreenOn(window, key)
            }
        }
    }

    fun removeActivity(activity: Activity) {
        hostKeepScreenOnFlags.remove(System.identityHashCode(activity))
    }

    fun clear() {
        hostKeepScreenOnFlags.clear()
    }

    private fun enableKeepScreenOn(window: Window, key: Int) {
        if (!hostKeepScreenOnFlags.containsKey(key)) {
            val currentFlags = runCatching { window.attributes?.flags ?: 0 }.getOrDefault(0)
            val hostAlreadyHadFlag = (currentFlags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
            hostKeepScreenOnFlags[key] = hostAlreadyHadFlag
        }
        runCatching { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        runCatching { window.decorView.keepScreenOn = true }
    }

    private fun disableKeepScreenOn(window: Window, key: Int) {
        val hostAlreadyHadFlag = hostKeepScreenOnFlags.remove(key) ?: false
        if (!hostAlreadyHadFlag) {
            runCatching { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
        runCatching { window.decorView.keepScreenOn = false }
    }

    private fun runOnActivityUiThread(activity: Activity, action: () -> Unit) {
        if (isHeadlessOrMainThread()) {
            action()
        } else {
            activity.runOnUiThread(action)
        }
    }

    private fun isHeadlessOrMainThread(): Boolean = try {
        val mainLooper = Looper.getMainLooper()
        mainLooper == null || Looper.myLooper() == mainLooper
    } catch (_: Throwable) {
        true
    }
}
