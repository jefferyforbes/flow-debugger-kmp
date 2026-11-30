package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher

actual object PlatformSettlementMonitor {

    actual suspend fun awaitSettled(timeoutMs: Long, minQuietFrames: Int): Boolean {
        val initialOwners = ComposeSemanticsRegistry.snapshotOwners()
        val initialRoot = PlatformDispatcher.currentRootViewOrNull() ?: IosLayoutAuditor.findKeyWindow()
        if (initialRoot == null && initialOwners.isEmpty()) return true
        return CommonSettlementPoller.awaitQuietSignature(
            timeoutMs = timeoutMs,
            minQuietFrames = minQuietFrames,
            signatureProvider = {
                val owners = ComposeSemanticsRegistry.snapshotOwners()
                val composeHash = CommonSettlementPoller.computeComposeOwnersSignature(owners)
                val root = PlatformDispatcher.currentRootViewOrNull() ?: IosLayoutAuditor.findKeyWindow()
                val viewCount = root?.subviews?.size?.toLong() ?: 0L
                composeHash xor (viewCount * 1099511628211L)
            }
        )
    }
}
