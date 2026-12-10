package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import platform.Foundation.NSBundle
import platform.Foundation.NSThread

actual object PlatformSettlementMonitor {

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
        val canInspectUiKit = NSThread.isMainThread || NSBundle.mainBundle.bundleIdentifier != null
        val (hasRoot, viewCount) = if (canInspectUiKit) {
            PlatformDispatcher.runOnMainSyncIfAppBundle {
                val root = PlatformDispatcher.currentRootViewOrNull() ?: IosLayoutAuditor.findKeyWindow()
                (root != null) to (root?.subviews?.size?.toLong() ?: 0L)
            }
        } else {
            false to 0L
        }
        if (!hasRoot && owners.isEmpty()) return null
        val composeHash = CommonSettlementPoller.computeComposeOwnersSignature(owners)
        return composeHash xor (viewCount * 1099511628211L)
    }
}
