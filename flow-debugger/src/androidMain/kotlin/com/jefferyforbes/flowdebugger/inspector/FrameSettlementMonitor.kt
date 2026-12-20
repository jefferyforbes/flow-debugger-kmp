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
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Waits for consecutive quiet UI frames without fixed thread sleeps by comparing a fast
 * structural checksum across the active window hierarchy.
 */
internal object FrameSettlementMonitor {

    private const val FRAME_INTERVAL_MS = 16L
    private const val MAIN_SIGNATURE_TIMEOUT_MS = 250L
    private const val FNV_OFFSET_BASIS = -3750763034362895579L
    private const val FNV_PRIME = 1099511628211L
    private const val MAX_NODES = 512
    private const val MAX_COMPOSE_DEPTH = 32
    private class SignatureState(var hash: Long = FNV_OFFSET_BASIS, var visited: Int = 0)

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

    internal fun captureLayoutSignature(activity: Activity): Long? =
        signatureProviderOverride?.invoke(activity) ?: runOnMainSyncOrNull { captureLayoutSignatureOnMain(activity) }

    internal fun runOnMainSyncOrNull(block: () -> Long): Long? {
        val main = runCatching { Looper.getMainLooper() }.getOrNull() ?: return block()
        if (runCatching { Looper.myLooper() }.getOrNull() == main) return block()
        val latch = CountDownLatch(1); var out: Long? = null; var err: Throwable? = null
        val posted = runCatching { Handler(main).post { try { out = block() } catch (t: Throwable) { err = t } finally { latch.countDown() } } }.getOrDefault(false)
        val ok = posted && try { latch.await(MAIN_SIGNATURE_TIMEOUT_MS, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
        if (!ok) return null
        val thrown = err; if (thrown is CancellationException || thrown is VirtualMachineError) throw thrown
        return out
    }
    private fun captureLayoutSignatureOnMain(activity: Activity): Long {
        val roots = WindowRootResolver.resolveActiveRootViews(activity).ifEmpty { listOfNotNull(runCatching { activity.window?.decorView }.getOrNull()) }
        if (roots.isEmpty()) return 0L
        val state = SignatureState(); val stack = ArrayDeque(roots)
        while (stack.isNotEmpty() && state.visited < MAX_NODES) {
            val view = stack.removeLast(); state.visited++
            if (!LayoutAuditor.isDebuggerOverlayView(view)) visitView(view, state, stack)
        }
        return state.hash
    }
    private fun visitView(view: View, state: SignatureState, stack: ArrayDeque<View>) {
        state.hash = sampleChars(intArrayOf(view.id, view.visibility, view.left, view.top, view.width, view.height).fold(state.hash) { h, v -> mix(h, v.toLong()) }, (view as? TextView)?.text)
        if (ReflectionMemberCache.isComposeView(view.javaClass)) hashComposeOwner(view, state)
        if (view is ViewGroup) for (i in 0 until view.childCount) view.getChildAt(i)?.let(stack::addLast)
    }
    private fun hashComposeOwner(view: View, state: SignatureState) {
        val owner = ReflectionMemberCache.invokeNoArg(view, "getSemanticsOwner") ?: try {
            ReflectionMemberCache.findFieldInHierarchy(view.javaClass, "semanticsOwner")?.apply { isAccessible = true }?.get(view)
        } catch (e: CancellationException) { throw e } catch (e: VirtualMachineError) { throw e } catch (_: Throwable) { null } ?: return
        val root = ReflectionMemberCache.invokeNoArg(owner, "getUnmergedRootSemanticsNode") ?: ReflectionMemberCache.invokeNoArg(owner, "getRootSemanticsNode") ?: return
        hashComposeNode(root, 0, state)
    }
    private fun hashComposeNode(node: Any, depth: Int, state: SignatureState) {
        if (depth > MAX_COMPOSE_DEPTH || state.visited >= MAX_NODES) return; state.visited++
        val idHash = mix(state.hash, ((ReflectionMemberCache.invokeNoArg(node, "getId") as? Number)?.toInt() ?: 0).toLong())
        state.hash = ReflectionMemberCache.invokeNoArg(node, "getBoundsInRoot")?.let { b ->
            arrayOf("getLeft" to "left", "getTop" to "top", "getRight" to "right", "getBottom" to "bottom").fold(idHash) { h, (g, f) -> mix(h, finiteRound(ReflectionMemberCache.readFloatProperty(b, g, f))) }
        } ?: idHash
        (ReflectionMemberCache.invokeNoArg(node, "getConfig") ?: ReflectionMemberCache.invokeNoArg(node, "getUnmergedConfig"))?.let { hashConfig(it, state) }
        val children = (ReflectionMemberCache.invokeNoArg(node, "getReplacedChildren") ?: ReflectionMemberCache.invokeNoArg(node, "getChildren")) as? Iterable<*> ?: return
        for (child in children) if (child != null) hashComposeNode(child, depth + 1, state)
    }
    private fun hashConfig(config: Any, state: SignatureState) {
        val entries = config as? Iterable<*> ?: return; var count = 0L; var h = state.hash
        for (entry in entries) {
            if (entry == null) continue; count++
            val k = (entry as? Map.Entry<*, *>)?.key ?: ReflectionMemberCache.invokeNoArg(entry, "getKey") ?: continue
            val v = (entry as? Map.Entry<*, *>)?.value ?: ReflectionMemberCache.invokeNoArg(entry, "getValue")
            h = hashConfigValue(h, ComposeSemanticsExtractor.resolveSemanticsKeyName(k), v)
        }
        state.hash = mix(h, count)
    }
    private fun hashConfigValue(seed: Long, key: String, v: Any?): Long = when (key) {
        "Text", "EditableText", "ContentDescription", "TestTag" -> sampleValue(seed, v)
        "HorizontalScrollAxisRange", "VerticalScrollAxisRange", "ScrollAxisRange" -> hashScroll(seed, v)
        "ToggleableState", "Selected" -> hashToggle(seed, v)
        else -> seed
    }
    private fun hashToggle(seed: Long, v: Any?): Long = if (v == null) seed else mix(seed, (v as? Enum<*>)?.ordinal?.toLong() ?: if (v == true) 1L else 0L)
    private fun hashScroll(seed: Long, v: Any?): Long = if (v == null) seed else try {
        val fn = ReflectionMemberCache.invokeNoArg(v, "getValue"); val num = (fn as? Function0<*>)?.invoke() as? Number
        if (num != null) mix(seed, num.toDouble().toBits()) else if (fn != null && fn !is Function<*>) mix(seed, fn.hashCode().toLong()) else seed
    } catch (e: CancellationException) { throw e } catch (e: VirtualMachineError) { throw e } catch (_: Throwable) { seed }
    private fun sampleValue(seed: Long, raw: Any?): Long = when (raw) {
        is CharSequence -> sampleChars(seed, raw)
        is Iterable<*> -> raw.fold(seed) { acc, it -> sampleValue(acc, it) }
        else -> sampleChars(seed, raw?.let { ReflectionMemberCache.invokeNoArg(it, "getText") as? CharSequence })
    }
    private fun sampleChars(seed: Long, cs: CharSequence?): Long {
        val len = cs?.length ?: return seed; var h = mix(seed, len.toLong())
        if (len > 0) for (idx in intArrayOf(0, len / 2, len - 1)) h = mix(h, cs[idx].code.toLong())
        return h
    }
    private fun finiteRound(v: Float): Long = if (v.isFinite()) v.roundToInt().toLong() else 0L
    private fun mix(seed: Long, value: Long): Long = (seed xor value) * FNV_PRIME

    internal fun resetForTesting() {
        tickDelayFn = { ms -> delay(ms) }
        signatureProviderOverride = null
    }
}
