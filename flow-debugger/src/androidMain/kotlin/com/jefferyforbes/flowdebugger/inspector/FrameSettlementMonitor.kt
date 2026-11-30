package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.Volatile
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Waits for consecutive quiet UI frames without fixed thread sleeps by comparing a fast
 * structural checksum across the active window hierarchy.
 */
internal object FrameSettlementMonitor {

    private const val FRAME_INTERVAL_MS = 16L

    @Volatile
    internal var tickDelayFn: suspend (Long) -> Unit = { ms -> delay(ms) }

    @Volatile
    internal var signatureProviderOverride: ((Activity) -> Long)? = null

    suspend fun awaitSettled(
        activity: Activity,
        timeoutMs: Long = 1_500L,
        minQuietFrames: Int = 2
    ): Boolean {
        val targetQuiet = minQuietFrames.coerceAtLeast(1)
        val deadline = System.nanoTime() + (timeoutMs.coerceAtLeast(16L) * 1_000_000L)
        var lastSignature: Long? = captureLayoutSignature(activity)
        var quietFrames = 0

        while (System.nanoTime() <= deadline) {
            val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L)
            awaitNextFrameOrTick(remainingMs)
            val currentSignature = captureLayoutSignature(activity)
            if (currentSignature != null && currentSignature == lastSignature) {
                quietFrames++
                if (quietFrames >= targetQuiet) return true
            } else {
                quietFrames = 0
                lastSignature = currentSignature
            }
        }
        return false
    }

    private suspend fun awaitNextFrameOrTick(remainingMs: Long) {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        val canAwaitChoreographer = signatureProviderOverride == null && mainLooper != null && Looper.myLooper() != mainLooper
        if (!canAwaitChoreographer) {
            tickDelayFn(minOf(FRAME_INTERVAL_MS, remainingMs))
            return
        }
        val posted = withTimeoutOrNull(remainingMs) {
            postChoreographerFrameAndAwait(mainLooper!!)
        } ?: false
        if (!posted) {
            val postDelayMs = minOf(FRAME_INTERVAL_MS, remainingMs)
            if (postDelayMs > 0L) tickDelayFn(postDelayMs)
        }
    }

    private suspend fun postChoreographerFrameAndAwait(mainLooper: Looper): Boolean =
        suspendCancellableCoroutine { cont ->
            val handler = Handler(mainLooper)
            val callbackLock = Any()
            var frameCallback: Choreographer.FrameCallback? = null
            var choreographerRef: Choreographer? = null
            cont.invokeOnCancellation {
                val (cb, ch) = synchronized(callbackLock) { frameCallback to choreographerRef }
                if (cb != null && ch != null) {
                    runCatching { handler.post { ch.removeFrameCallback(cb) } }
                }
            }
            val posted = runCatching {
                handler.post {
                    if (!cont.isActive) return@post
                    val choreographer = runCatching { Choreographer.getInstance() }.getOrNull()
                    if (choreographer == null) {
                        if (cont.isActive) cont.resume(false)
                        return@post
                    }
                    val cb = Choreographer.FrameCallback {
                        if (cont.isActive) cont.resume(true)
                    }
                    synchronized(callbackLock) {
                        choreographerRef = choreographer
                        frameCallback = cb
                    }
                    choreographer.postFrameCallback(cb)
                }
            }.getOrDefault(false)
            if (!posted && cont.isActive) {
                cont.resume(false)
            }
        }

    internal fun captureLayoutSignature(activity: Activity): Long? {
        signatureProviderOverride?.let { return it(activity) }
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && Looper.myLooper() != mainLooper) {
            val latch = CountDownLatch(1)
            var captured = 0L
            val posted = runCatching {
                Handler(mainLooper).post {
                    try {
                        captured = captureLayoutSignatureOnMain(activity)
                    } finally {
                        latch.countDown()
                    }
                }
            }.getOrDefault(false)
            if (posted && runCatching { latch.await(50, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                return captured
            }
            return null
        }
        return captureLayoutSignatureOnMain(activity)
    }

    private fun captureLayoutSignatureOnMain(activity: Activity): Long {
        val decor = runCatching { activity.window?.decorView }.getOrNull() ?: return 0L
        var hash = 17L
        val stack = ArrayDeque<View>()
        stack.addLast(decor)
        var visited = 0
        while (stack.isNotEmpty() && visited < 512) {
            val view = stack.removeLast()
            visited++
            if (LayoutAuditor.isDebuggerOverlayView(view)) continue
            hash = combineViewHash(hash, view)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    view.getChildAt(i)?.let(stack::addLast)
                }
            }
        }
        return hash
    }

    private fun combineViewHash(seed: Long, view: View): Long {
        var h = seed * 31L + view.id.toLong()
        h = h * 31L + view.visibility.toLong()
        h = h * 31L + view.left.toLong()
        h = h * 31L + view.top.toLong()
        h = h * 31L + view.width.toLong()
        h = h * 31L + view.height.toLong()
        val tv = view as? TextView
        val textHash = tv?.text?.toString()?.hashCode() ?: 0
        return h * 31L + textHash.toLong()
    }

    internal fun resetForTesting() {
        tickDelayFn = { ms -> delay(ms) }
        signatureProviderOverride = null
    }
}
