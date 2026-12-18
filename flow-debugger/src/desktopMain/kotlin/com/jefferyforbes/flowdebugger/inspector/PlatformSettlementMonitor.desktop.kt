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

    actual fun captureLayoutSignature(): Long? = PlatformDispatcher.runOnEdtSyncOrNull(250L) {
        val root = PlatformDispatcher.currentRootComponentOrNull() ?: DesktopLayoutAuditor.findActiveWindow()
        val owners = DesktopLayoutAuditor.collectComposeSemanticsOwners(root)
        if (root == null && owners.isEmpty()) return@runOnEdtSyncOrNull null
        val composeHash = CommonSettlementPoller.computeComposeOwnersSignature(owners)
        val rootHash = if (root != null) {
            ((root.width.toLong() * 31L + root.height.toLong()) * 31L) +
                (if (root.isShowing) 1L else 0L)
        } else {
            0L
        }
        composeHash xor (rootHash * 1099511628211L)
    }
}
