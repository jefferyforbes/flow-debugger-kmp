package com.jefferyforbes.flowdebugger.inspector

/**
 * Cross-platform UI frame-settlement monitor awaiting quiet visual/semantics frames
 * after dispatching an interactive action.
 */
expect object PlatformSettlementMonitor {

    suspend fun awaitSettled(
        timeoutMs: Long = 1_500L,
        minQuietFrames: Int = 2
    ): Boolean

    fun captureLayoutSignature(): Long?
}
