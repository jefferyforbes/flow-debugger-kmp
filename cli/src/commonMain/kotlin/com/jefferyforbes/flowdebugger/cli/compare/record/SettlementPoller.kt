package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.SelectorResolver
import kotlin.math.abs

/**
 * Adaptive settlement polling helpers eliminating hardcoded blind sleeps and destructive `logcat -c`.
 */
internal object SettlementPoller {

    private const val STABILITY_DRIFT_TOLERANCE_DP = 2
    private const val DEFAULT_POLL_INTERVAL_MS = 100L
    private const val RELOAD_POLL_ATTEMPTS = 8
    private const val RELOAD_POLL_INTERVAL_MS = 50L

    fun awaitStepReady(
        auditClient: AdbAuditClient,
        pkg: String,
        expectedStep: Int,
        maxAttempts: Int = 40,
        intervalMs: Long = DEFAULT_POLL_INTERVAL_MS
    ): Boolean {
        for (attempt in 0 until maxAttempts) {
            val statusJson = auditClient.fetchStatusJson(pkg, maxAttempts = 1, intervalMs = 0L)
            val root = statusJson?.let { SafeJson.parseObjectOrNull(it) }
            val activePreset = SafeJson.objOrNull(root?.get("activePreset"))
            val currentStep = SafeJson.intOrNull(activePreset?.get("currentStep"))
            if (currentStep == expectedStep) return true
            if (attempt < maxAttempts - 1) CliRuntime.sleepMs(intervalMs)
        }
        return false
    }

    fun awaitHotReloadAck(auditClient: AdbAuditClient, pkg: String): Boolean {
        for (attempt in 0 until RELOAD_POLL_ATTEMPTS) {
            val statusJson = auditClient.fetchStatusJson(pkg, maxAttempts = 1, intervalMs = 0L)
            if (statusJson != null) return true
            if (attempt < RELOAD_POLL_ATTEMPTS - 1) CliRuntime.sleepMs(RELOAD_POLL_INTERVAL_MS)
        }
        return false
    }

    private class ProbeTracker(
        var previousMatch: SelectorResolver.ResolvedMatch? = null,
        var lastOutcome: SelectorResolver.Outcome = SelectorResolver.Outcome.NotFound,
        var confirmedStable: Boolean = false
    )

    fun awaitStableTarget(
        auditClient: AdbAuditClient,
        pkg: String,
        query: SelectorResolver.SelectorQuery,
        matchAnyFallbackField: Boolean,
        timeoutMs: Long = 4_000L,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS
    ): SelectorResolver.Outcome {
        val maxAttempts = ((timeoutMs / pollIntervalMs).toInt()).coerceAtLeast(2)
        val tracker = ProbeTracker()
        for (attempt in 0 until maxAttempts) {
            probeOnce(auditClient, pkg, query, matchAnyFallbackField, tracker)?.let { return it }
            if (attempt < maxAttempts - 1) CliRuntime.sleepMs(pollIntervalMs)
        }
        return if (tracker.confirmedStable || tracker.lastOutcome is SelectorResolver.Outcome.Occluded) {
            tracker.lastOutcome
        } else {
            SelectorResolver.Outcome.NotFound
        }
    }

    private fun probeOnce(
        auditClient: AdbAuditClient,
        pkg: String,
        query: SelectorResolver.SelectorQuery,
        matchAnyFallbackField: Boolean,
        tracker: ProbeTracker
    ): SelectorResolver.Outcome? {
        val auditJson = auditClient.captureAuditJson(pkg, maxAttempts = 1, intervalMs = 0L) ?: return null
        val outcome = SelectorResolver.resolve(auditJson, query, matchAnyFallbackField)
        tracker.lastOutcome = outcome
        if (outcome is SelectorResolver.Outcome.Occluded) return outcome
        if (outcome !is SelectorResolver.Outcome.Found) {
            tracker.previousMatch = null
            tracker.confirmedStable = false
            return null
        }
        val prev = tracker.previousMatch
        if (prev != null && isWithinTolerance(prev.boundsDp, outcome.match.boundsDp)) {
            tracker.confirmedStable = true
            return outcome
        }
        tracker.previousMatch = outcome.match
        return null
    }

    private fun isWithinTolerance(a: SelectorResolver.BoundsDp, b: SelectorResolver.BoundsDp): Boolean =
        abs(a.left - b.left) <= STABILITY_DRIFT_TOLERANCE_DP &&
            abs(a.top - b.top) <= STABILITY_DRIFT_TOLERANCE_DP &&
            abs(a.right - b.right) <= STABILITY_DRIFT_TOLERANCE_DP &&
            abs(a.bottom - b.bottom) <= STABILITY_DRIFT_TOLERANCE_DP
}
