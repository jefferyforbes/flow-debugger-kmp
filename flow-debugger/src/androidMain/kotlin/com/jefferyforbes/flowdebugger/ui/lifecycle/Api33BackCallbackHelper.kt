package com.jefferyforbes.flowdebugger.ui.lifecycle

import android.app.Activity
import android.os.Build
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.RequiresApi
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException

/**
 * Thread-safe wrapper around Android 13+ [OnBackInvokedDispatcher] registration for closing
 * the Flow Debugger drawer on predictive back gestures.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class Api33BackCallbackHelper(
    private val activityRef: WeakReference<Activity>,
    private val onBack: () -> Unit
) {
    private val lock = Any()
    private var isRegistered = false
    private val callback = OnBackInvokedCallback { onBack() }

    fun register() {
        synchronized(lock) {
            val activity = activityRef.get() ?: return
            if (!isRegistered && !activity.isFinishing && !activity.isDestroyed) {
                try {
                    activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                        callback
                    )
                    isRegistered = true
                } catch (t: Throwable) {
                    if (t is VirtualMachineError || t is CancellationException) throw t
                    // Ignored on mock/unsupported environments
                }
            }
        }
    }

    fun unregister() {
        synchronized(lock) {
            if (isRegistered) {
                val activity = activityRef.get()
                if (activity != null) {
                    try {
                        activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
                    } catch (t: Throwable) {
                        if (t is VirtualMachineError || t is CancellationException) throw t
                        // Ignored if dispatcher was already released
                    }
                }
                isRegistered = false
            }
        }
    }
}
