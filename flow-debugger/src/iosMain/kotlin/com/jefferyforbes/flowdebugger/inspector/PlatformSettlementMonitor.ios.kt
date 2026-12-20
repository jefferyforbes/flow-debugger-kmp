@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import kotlin.math.roundToInt
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.Foundation.NSBundle
import platform.Foundation.NSThread
import platform.UIKit.UIView

actual object PlatformSettlementMonitor {

    private const val FNV_PRIME = 1099511628211L
    actual suspend fun awaitSettled(timeoutMs: Long, minQuietFrames: Int): Boolean {
        if (captureLayoutSignature() == null) return true
        return CommonSettlementPoller.awaitQuietSignature(
            timeoutMs = timeoutMs,
            minQuietFrames = minQuietFrames,
            signatureProvider = { captureLayoutSignature() ?: 0L }
        )
    }

    actual fun captureLayoutSignature(): Long? {
        val owners = ComposeSemanticsRegistry.snapshotOwners()
        val canUiKit = PlatformDispatcher.forceMainQueueSyncForTesting || NSThread.isMainThread || NSBundle.mainBundle.bundleIdentifier != null
        if (!canUiKit) return if (owners.isEmpty()) null else CommonSettlementPoller.computeComposeOwnersSignature(owners)
        return PlatformDispatcher.runOnMainSyncIfAppBundleOrNull(250L) {
            val root = PlatformDispatcher.currentRootViewOrNull() ?: IosLayoutAuditor.findKeyWindow()
            if (root == null && owners.isEmpty()) return@runOnMainSyncIfAppBundleOrNull null
            CommonSettlementPoller.computeComposeOwnersSignature(owners) xor ((root?.let(::hashUiViewHierarchy) ?: 0L) * FNV_PRIME)
        }
    }

    private fun hashUiViewHierarchy(root: UIView): Long {
        var h = -3750763034362895579L; var visited = 0; val queue = ArrayDeque<Pair<UIView, Int>>().apply { addLast(root to 0) }
        while (queue.isNotEmpty() && visited++ < 128) {
            val (v, depth) = queue.removeFirst()
            h = ((h xor (if (v.hidden) 0L else 1L)) * FNV_PRIME xor finiteRound(v.alpha * 1000.0)) * FNV_PRIME
            h = (h xor v.subviews.size.toLong()) * FNV_PRIME
            v.frame.useContents { for (n in doubleArrayOf(origin.x, origin.y, size.width, size.height)) h = (h xor finiteRound(n)) * FNV_PRIME }
            if (depth < 6) v.subviews.forEach { (it as? UIView)?.let { child -> queue.addLast(child to depth + 1) } }
        }
        return h
    }
    private fun finiteRound(v: Double): Long = if (v.isFinite()) v.roundToInt().toLong() else 0L
}
