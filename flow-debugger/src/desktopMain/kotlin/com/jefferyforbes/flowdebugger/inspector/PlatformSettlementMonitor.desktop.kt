package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher

actual object PlatformSettlementMonitor {

    actual suspend fun awaitSettled(timeoutMs: Long, minQuietFrames: Int): Boolean {
        val initialRoot = PlatformDispatcher.currentRootComponentOrNull() ?: DesktopLayoutAuditor.findActiveWindow()
        val initialOwners = DesktopLayoutAuditor.collectComposeSemanticsOwners(initialRoot)
        if (initialRoot == null && initialOwners.isEmpty()) return true
        return CommonSettlementPoller.awaitQuietSignature(
            timeoutMs = timeoutMs,
            minQuietFrames = minQuietFrames,
            signatureProvider = {
                val root = PlatformDispatcher.currentRootComponentOrNull() ?: DesktopLayoutAuditor.findActiveWindow()
                val owners = DesktopLayoutAuditor.collectComposeSemanticsOwners(root)
                val composeHash = CommonSettlementPoller.computeComposeOwnersSignature(owners)
                val rootHash = if (root != null) {
                    ((root.width.toLong() * 31L + root.height.toLong()) * 31L) +
                        (if (root.isShowing) 1L else 0L)
                } else {
                    0L
                }
                composeHash xor (rootHash * 1099511628211L)
            }
        )
    }
}
