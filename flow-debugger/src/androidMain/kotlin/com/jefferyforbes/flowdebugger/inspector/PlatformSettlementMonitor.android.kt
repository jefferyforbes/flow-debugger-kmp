package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher

actual object PlatformSettlementMonitor {

    actual suspend fun awaitSettled(timeoutMs: Long, minQuietFrames: Int): Boolean {
        val activity = PlatformDispatcher.currentActivityOrNull()
        if (activity != null) {
            return FrameSettlementMonitor.awaitSettled(
                activity = activity,
                timeoutMs = timeoutMs,
                minQuietFrames = minQuietFrames
            )
        }
        val owners = ComposeSemanticsRegistry.snapshotOwners()
        if (owners.isEmpty()) return true
        return CommonSettlementPoller.awaitQuietSignature(
            timeoutMs = timeoutMs,
            minQuietFrames = minQuietFrames,
            signatureProvider = { CommonSettlementPoller.computeComposeOwnersSignature(ComposeSemanticsRegistry.snapshotOwners()) }
        )
    }
}
