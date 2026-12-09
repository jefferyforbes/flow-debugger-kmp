package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlinx.serialization.json.Json

/**
 * Executes a matrix of [FaultMatrixProfile] chaos configurations against a live DevServer
 * endpoint, asserting graceful degradation and always resetting injected faults on exit.
 */
internal object FaultMatrixRunner {

    private val json = Json { prettyPrint = true; encodeDefaults = true }

    fun runMatrix(
        endpoint: DevServerClient.EndpointConfig,
        profiles: List<FaultMatrixProfile>,
        minTouchTargetDp: Int = 48,
        bundleDir: String? = null
    ): List<FaultMatrixOutcome> {
        val outcomes = mutableListOf<FaultMatrixOutcome>()
        try {
            for (profile in profiles) {
                outcomes += evaluateSingleProfile(endpoint, profile, minTouchTargetDp, bundleDir)
            }
        } finally {
            DevServerClient.configureFaults(endpoint, reset = true)
        }
        return outcomes
    }

    private fun evaluateSingleProfile(
        endpoint: DevServerClient.EndpointConfig,
        profile: FaultMatrixProfile,
        minTouchTargetDp: Int,
        bundleDir: String?
    ): FaultMatrixOutcome {
        DevServerClient.clearEvents(endpoint)
        val faultReply = DevServerClient.configureFaults(
            endpoint = endpoint,
            clockOffsetMs = profile.clockOffsetMs,
            offlineMode = profile.offlineMode,
            httpOverrides = profile.toOverridesJsonOrNull(),
            reset = true
        )
        if (faultReply.statusCode !in 200..299) {
            return FaultMatrixOutcome(
                profile = profile.name,
                passed = false,
                settled = false,
                failureReason = "Failed to apply fault profile '${profile.name}': HTTP ${faultReply.statusCode} ${faultReply.error ?: faultReply.body}"
            )
        }
        val idleReply = DevServerClient.waitForIdle(endpoint)
        val idleObj = SafeJson.parseObjectOrNull(idleReply.body)
        val settled = idleReply.statusCode in 200..299 && (SafeJson.boolOrNull(idleObj?.get("idle")) ?: true)

        val screenReply = DevServerClient.fetchScreenJson(endpoint, minTouchTargetDp)
        if (screenReply.statusCode !in 200..299) {
            val savedDir = writeFailureBundle(bundleDir, profile, screenReply.body, eventsBody = "")
            return FaultMatrixOutcome(
                profile = profile.name,
                passed = false,
                settled = settled,
                failureReason = "Screen audit failed under '${profile.name}': HTTP ${screenReply.statusCode}",
                bundleDir = savedDir
            )
        }
        val eventsReply = DevServerClient.fetchEventsJson(endpoint, kind = "exception", limit = 50)
        return analyzeProfileSnapshot(profile, settled, screenReply.body, eventsReply.body, bundleDir)
    }

    private fun analyzeProfileSnapshot(
        profile: FaultMatrixProfile,
        settled: Boolean,
        screenBody: String,
        eventsBody: String,
        bundleDir: String?
    ): FaultMatrixOutcome {
        val screenObj = SafeJson.parseObjectOrNull(screenBody)
        val touchViolations = SafeJson.intOrNull(screenObj?.get("touch_target_violations_count")) ?: 0
        val errorDefects = SafeJson.arrayOrNull(screenObj?.get("defects")).orEmpty()
            .mapNotNull { SafeJson.objOrNull(it) }
            .count { SafeJson.strOrNull(it["severity"])?.uppercase() == "ERROR" }
        val exceptionCount = SafeJson.intOrNull(SafeJson.parseObjectOrNull(eventsBody)?.get("count"))
            ?: SafeJson.arrayOrNull(SafeJson.parseObjectOrNull(eventsBody)?.get("events"))?.size
            ?: 0

        val failureReason = buildFailureReason(settled, errorDefects, exceptionCount)
        val passed = failureReason == null
        val savedDir = if (!passed) writeFailureBundle(bundleDir, profile, screenBody, eventsBody) else null
        return FaultMatrixOutcome(
            profile = profile.name,
            passed = passed,
            settled = settled,
            touchViolationsCount = touchViolations,
            errorDefectsCount = errorDefects,
            exceptionEventsCount = exceptionCount,
            failureReason = failureReason,
            bundleDir = savedDir
        )
    }

    private fun buildFailureReason(settled: Boolean, errorDefects: Int, exceptionCount: Int): String? {
        val reasons = mutableListOf<String>()
        if (!settled) reasons += "UI failed to settle"
        if (exceptionCount > 0) reasons += "$exceptionCount unhandled exception event(s)"
        if (errorDefects > 0) reasons += "$errorDefects ERROR-severity layout defect(s)"
        return reasons.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    private fun writeFailureBundle(
        bundleDir: String?,
        profile: FaultMatrixProfile,
        screenBody: String,
        eventsBody: String
    ): String? {
        val root = bundleDir?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val safeName = profile.name.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val targetDir = "$root/fault_$safeName"
        CompareFiles.mkdirs(targetDir)
        CompareFiles.write("$targetDir/fault_profile.json", json.encodeToString(FaultMatrixProfile.serializer(), profile))
        if (screenBody.isNotBlank()) CompareFiles.write("$targetDir/screen.json", screenBody)
        if (eventsBody.isNotBlank()) CompareFiles.write("$targetDir/events.json", eventsBody)
        return targetDir
    }
}
