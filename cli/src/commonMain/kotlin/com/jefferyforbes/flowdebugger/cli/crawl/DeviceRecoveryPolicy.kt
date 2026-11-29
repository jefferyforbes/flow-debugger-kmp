package com.jefferyforbes.flowdebugger.cli.crawl

/**
 * Explicit escalation policy for autonomous crawl recovery when the target application navigates
 * externally or fails to yield a layout snapshot.
 */
internal object DeviceRecoveryPolicy {

    enum class RecoveryAction {
        WAIT_ONLY,
        KEYCODE_BACK,
        RELAUNCH_APP,
        ABORT
    }

    fun decide(
        isExternalPackage: Boolean,
        hasHistory: Boolean,
        consecutiveAttempts: Int,
        maxAttempts: Int
    ): RecoveryAction {
        if (consecutiveAttempts >= maxAttempts) return RecoveryAction.ABORT
        if (!isExternalPackage && !hasHistory) return RecoveryAction.WAIT_ONLY
        if (isExternalPackage && consecutiveAttempts >= maxAttempts - 1) return RecoveryAction.RELAUNCH_APP
        return RecoveryAction.KEYCODE_BACK
    }
}
