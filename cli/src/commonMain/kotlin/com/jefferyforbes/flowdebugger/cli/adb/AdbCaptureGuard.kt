package com.jefferyforbes.flowdebugger.cli.adb

/**
 * Brackets screenshot or recording workflows with lease-bounded `SUPPRESS_UI` / `RESTORE_UI`
 * broadcasts so the in-app `DebuggerPullTab` never contaminates captured frames.
 */
internal object AdbCaptureGuard {

    private const val DEFAULT_TTL_MS = 10_000L

    fun <T> withSuppressedPullTab(
        adbClient: AdbAuditClient,
        pkg: String?,
        suppress: Boolean = true,
        ttlMs: Long = DEFAULT_TTL_MS,
        block: () -> T
    ): T {
        if (!suppress || pkg.isNullOrBlank()) return block()
        val token = adbClient.nextCaptureToken(ttlMs)
        val suppressedOk = adbClient.sendOrderedSuppressUi(pkg, token, ttlMs)
        return try {
            block()
        } finally {
            if (suppressedOk) {
                adbClient.sendRestoreUi(pkg, token)
            }
        }
    }
}
