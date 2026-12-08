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

    actual fun captureLayoutSignature(): Long? {
        val viewSig = PlatformDispatcher.currentActivityOrNull()?.let {
            FrameSettlementMonitor.captureLayoutSignature(it)
        }
        val owners = ComposeSemanticsRegistry.snapshotOwners()
        val composeSig = if (owners.isNotEmpty()) {
            CommonSettlementPoller.computeComposeOwnersSignature(owners)
        } else {
            null
        }
        return when {
            viewSig != null && composeSig != null -> viewSig xor (composeSig * 1099511628211L)
            viewSig != null -> viewSig
            else -> composeSig
        }
    }
}
