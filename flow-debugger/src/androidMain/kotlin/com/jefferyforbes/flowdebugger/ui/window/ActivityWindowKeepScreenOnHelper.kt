package com.jefferyforbes.flowdebugger.ui.window

import android.app.Activity
import android.os.Looper
import android.view.Window
import android.view.WindowManager
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException

/**
 * Presentation helper that safely toggles [WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON]
 * and decorView.keepScreenOn on host Activities without clobbering host-owned flags.
 */
internal object ActivityWindowKeepScreenOnHelper {
    private data class HostKeepScreenOnState(
        val hadWindowFlag: Boolean,
        val hadDecorKeepScreenOn: Boolean
    )

    private class TrackedEntry(
        val activityRef: WeakReference<Activity>,
        var hostState: HostKeepScreenOnState? = null,
        var desiredEngaged: Boolean = false
    )

    private data class PendingUiSync(
        val desiredEngaged: Boolean,
        val hostState: HostKeepScreenOnState?
    )

    private val lock = Any()
    private val trackedEntries = mutableListOf<TrackedEntry>()

    fun apply(activity: Activity, enabled: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) {
            synchronized(lock) { removeEntryLocked(activity) }
            return
        }

        val shouldDispatchUi = synchronized(lock) {
            pruneDeadEntriesLocked()
            val existing = findEntryLocked(activity)
            if (enabled) {
                if (existing != null) {
                    existing.desiredEngaged = true
                } else {
                    trackedEntries.add(
                        TrackedEntry(
                            activityRef = WeakReference(activity),
                            desiredEngaged = true
                        )
                    )
                }
                true
            } else {
                when {
                    existing == null -> false
                    existing.hostState == null -> {
                        trackedEntries.remove(existing)
                        false
                    }
                    else -> {
                        existing.desiredEngaged = false
                        true
                    }
                }
            }
        }

        if (shouldDispatchUi) {
            runOnActivityUiThread(activity) { syncEntryOnUiThread(activity) }
        }
    }

    fun disableAll() {
        val activitiesToRestore = synchronized(lock) {
            val toRestore = mutableListOf<Activity>()
            val iterator = trackedEntries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val activity = entry.activityRef.get()
                if (activity == null || activity.isFinishing || activity.isDestroyed || entry.hostState == null) {
                    iterator.remove()
                } else {
                    entry.desiredEngaged = false
                    toRestore.add(activity)
                }
            }
            toRestore
        }
        activitiesToRestore.forEach { activity ->
            runOnActivityUiThread(activity) { syncEntryOnUiThread(activity) }
        }
    }

    fun removeActivity(activity: Activity) {
        synchronized(lock) { removeEntryLocked(activity) }
    }

    fun clear() {
        synchronized(lock) { trackedEntries.clear() }
    }

    internal fun trackedEntryCountForTesting(): Int = synchronized(lock) { trackedEntries.size }

    private fun syncEntryOnUiThread(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) {
            synchronized(lock) { removeEntryLocked(activity) }
            return
        }

        val pending = synchronized(lock) {
            pruneDeadEntriesLocked()
            val entry = findEntryLocked(activity) ?: return@synchronized null
            if (entry.desiredEngaged) {
                PendingUiSync(desiredEngaged = true, hostState = entry.hostState)
            } else {
                trackedEntries.remove(entry)
                PendingUiSync(desiredEngaged = false, hostState = entry.hostState)
            }
        } ?: return

        val window = runSafeOrNull { activity.window } ?: return
        if (pending.desiredEngaged) {
            captureAndApplyEngagedState(activity, window, pending.hostState)
        } else {
            restoreHostWindowState(window, pending.hostState)
        }
    }

    private fun captureAndApplyEngagedState(
        activity: Activity,
        window: Window,
        existingHostState: HostKeepScreenOnState?
    ) {
        if (existingHostState == null) {
            val capturedState = captureHostKeepScreenOnState(window)
            val stillEngaged = synchronized(lock) {
                pruneDeadEntriesLocked()
                val entry = findEntryLocked(activity) ?: return@synchronized false
                if (!entry.desiredEngaged) return@synchronized false
                if (entry.hostState == null) {
                    entry.hostState = capturedState
                }
                true
            }
            if (!stillEngaged) return
        }
        runSafeOrNull { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        runSafeOrNull { window.decorView.keepScreenOn = true }
    }

    private fun captureHostKeepScreenOnState(window: Window): HostKeepScreenOnState {
        val currentFlags = runSafeOrNull { window.attributes?.flags ?: 0 } ?: 0
        val hadWindowFlag = (currentFlags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        val hadDecorKeepScreenOn = runSafeOrNull { window.decorView.keepScreenOn } ?: false
        return HostKeepScreenOnState(
            hadWindowFlag = hadWindowFlag,
            hadDecorKeepScreenOn = hadDecorKeepScreenOn
        )
    }

    private fun restoreHostWindowState(window: Window, hostState: HostKeepScreenOnState?) {
        if (hostState == null) return
        if (!hostState.hadWindowFlag) {
            runSafeOrNull { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
        if (!hostState.hadDecorKeepScreenOn) {
            runSafeOrNull { window.decorView.keepScreenOn = false }
        }
    }

    private inline fun <T> runSafeOrNull(block: () -> T): T? {
        return try {
            block()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        }
    }

    private fun pruneDeadEntriesLocked() {
        trackedEntries.removeAll { it.activityRef.get() == null }
    }

    private fun findEntryLocked(activity: Activity): TrackedEntry? {
        return trackedEntries.firstOrNull { it.activityRef.get() === activity }
    }

    private fun removeEntryLocked(activity: Activity) {
        trackedEntries.removeAll { entry ->
            val tracked = entry.activityRef.get()
            tracked == null || tracked === activity
        }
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
