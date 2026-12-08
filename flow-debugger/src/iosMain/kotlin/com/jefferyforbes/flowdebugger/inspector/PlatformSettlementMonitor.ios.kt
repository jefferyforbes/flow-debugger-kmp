package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher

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
        val root = PlatformDispatcher.currentRootViewOrNull() ?: IosLayoutAuditor.findKeyWindow()
        if (root == null && owners.isEmpty()) return null
        val composeHash = CommonSettlementPoller.computeComposeOwnersSignature(owners)
        val viewCount = root?.subviews?.size?.toLong() ?: 0L
        return composeHash xor (viewCount * 1099511628211L)
    }
}
