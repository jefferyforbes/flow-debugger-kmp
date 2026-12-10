package com.jefferyforbes.flowdebugger.cli.parity

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Cross-platform parity diffing between two active DevServer endpoints
 * (e.g., Android vs. iOS or Desktop), supporting both static screen checks and
 * lockstep multi-step journey replay.
 */
internal object ParityCommand {

    data class ParityDiffResult(
        val inSync: Boolean,
        val missingInB: List<String>,
        val missingInA: List<String>,
        val reportJson: String
    )

    data class LockstepStepReport(
        val stepIndex: Int,
        val inSync: Boolean,
        val dispatchedA: Boolean,
        val dispatchedB: Boolean,
        val missingInB: List<String>,
        val missingInA: List<String>,
        val errorDefectsA: Int,
        val errorDefectsB: Int
    )

    data class LockstepParityResult(
        val inSync: Boolean,
        val stepsExecuted: Int,
        val firstDivergenceStep: Int?,
        val stepReports: List<LockstepStepReport>,
        val reportJson: String
    )

    fun compareEndpoints(
        endpointA: DevServerClient.EndpointConfig,
        endpointB: DevServerClient.EndpointConfig,
        minTouchTargetDp: Int = 48
    ): ParityDiffResult {
        DevServerClient.waitForIdle(endpointA)
        DevServerClient.waitForIdle(endpointB)

        val screenA = DevServerClient.fetchScreenJson(endpointA, minTouchTargetDp)
        val screenB = DevServerClient.fetchScreenJson(endpointB, minTouchTargetDp)

        val okA = screenA.statusCode in 200..299
        val okB = screenB.statusCode in 200..299
        val errors = listOfNotNull(
            formatEndpointFailure("endpoint_a", screenA, okA),
            formatEndpointFailure("endpoint_b", screenB, okB)
        )

        val keysA = if (okA) extractNodeKeys(screenA.body) else emptySet()
        val keysB = if (okB) extractNodeKeys(screenB.body) else emptySet()

        val missingInB = (keysA - keysB).sorted()
        val missingInA = (keysB - keysA).sorted()
        val inSync = errors.isEmpty() && missingInB.isEmpty() && missingInA.isEmpty()

        val report = buildJsonObject {
            put("in_sync", inSync)
            put("status_a", screenA.statusCode)
            put("status_b", screenB.statusCode)
            if (errors.isNotEmpty()) {
                put("error", errors.joinToString("; "))
            }
            put("missing_in_b", buildJsonArray { missingInB.forEach { add(JsonPrimitive(it)) } })
            put("missing_in_a", buildJsonArray { missingInA.forEach { add(JsonPrimitive(it)) } })
        }.toString()

        return ParityDiffResult(
            inSync = inSync,
            missingInB = missingInB,
            missingInA = missingInA,
            reportJson = report
        )
    }

    private fun formatEndpointFailure(
        label: String,
        reply: LoopbackHttpReply,
        ok: Boolean
    ): String? {
        if (ok) return null
        val detail = reply.error?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
        return "$label failed (HTTP ${reply.statusCode}$detail)"
    }

    fun compareJourneyLockstep(
        endpointA: DevServerClient.EndpointConfig,
        endpointB: DevServerClient.EndpointConfig,
        stepJsons: List<String>,
        minTouchA: Int = 48,
        minTouchB: Int = 44
    ): LockstepParityResult {
        val reports = mutableListOf<LockstepStepReport>()
        var firstDivergence: Int? = null

        for ((idx, stepJson) in stepJsons.withIndex()) {
            val replyA = DevServerClient.dispatchActJson(
                endpointA,
                stepJson,
                DevServerClient.ActOptions(minTouchTargetDp = minTouchA, includeEvents = true)
            )
            val replyB = DevServerClient.dispatchActJson(
                endpointB,
                stepJson,
                DevServerClient.ActOptions(minTouchTargetDp = minTouchB, includeEvents = true)
            )
            val stepReport = buildLockstepStepReport(idx, replyA.statusCode in 200..299, replyA.body, replyB.statusCode in 200..299, replyB.body)
            reports += stepReport
            if (!stepReport.inSync && firstDivergence == null) {
                firstDivergence = idx
            }
        }

        val allInSync = firstDivergence == null
        val reportJson = buildJsonObject {
            put("in_sync", allInSync)
            put("steps_executed", reports.size)
            firstDivergence?.let { put("first_divergence_step", it) }
            put("step_reports", buildJsonArray {
                reports.forEach { r ->
                    add(buildJsonObject {
                        put("step_index", r.stepIndex)
                        put("in_sync", r.inSync)
                        put("dispatched_a", r.dispatchedA)
                        put("dispatched_b", r.dispatchedB)
                        put("error_defects_a", r.errorDefectsA)
                        put("error_defects_b", r.errorDefectsB)
                        put("missing_in_b", buildJsonArray { r.missingInB.forEach { add(JsonPrimitive(it)) } })
                        put("missing_in_a", buildJsonArray { r.missingInA.forEach { add(JsonPrimitive(it)) } })
                    })
                }
            })
        }.toString()

        return LockstepParityResult(
            inSync = allInSync,
            stepsExecuted = reports.size,
            firstDivergenceStep = firstDivergence,
            stepReports = reports,
            reportJson = reportJson
        )
    }

    fun extractStepJsonsFromManifest(manifestJson: String): List<String> {
        val root = SafeJson.parseObjectOrNull(manifestJson) ?: return emptyList()
        val firstFlow = SafeJson.arrayOrNull(root["flows"])?.firstOrNull()?.let { SafeJson.objOrNull(it) }
            ?: return emptyList()
        return SafeJson.arrayOrNull(firstFlow["steps"]).orEmpty()
            .mapNotNull { SafeJson.objOrNull(it)?.toString() }
    }

    private fun buildLockstepStepReport(
        idx: Int,
        okA: Boolean,
        bodyA: String,
        okB: Boolean,
        bodyB: String
    ): LockstepStepReport {
        val objA = SafeJson.parseObjectOrNull(bodyA)
        val objB = SafeJson.parseObjectOrNull(bodyB)
        val screenA = SafeJson.objOrNull(objA?.get("screen")) ?: objA
        val screenB = SafeJson.objOrNull(objB?.get("screen")) ?: objB
        val keysA = extractNodeKeysFromObject(screenA)
        val keysB = extractNodeKeysFromObject(screenB)
        val missingInB = (keysA - keysB).sorted()
        val missingInA = (keysB - keysA).sorted()
        val defectsA = countErrorDefects(screenA)
        val defectsB = countErrorDefects(screenB)
        val inSync = okA == okB && okA && missingInB.isEmpty() && missingInA.isEmpty() && defectsA == defectsB
        return LockstepStepReport(
            stepIndex = idx,
            inSync = inSync,
            dispatchedA = okA,
            dispatchedB = okB,
            missingInB = missingInB,
            missingInA = missingInA,
            errorDefectsA = defectsA,
            errorDefectsB = defectsB
        )
    }

    private fun countErrorDefects(screenObj: JsonObject?): Int =
        SafeJson.arrayOrNull(screenObj?.get("defects")).orEmpty()
            .mapNotNull { SafeJson.objOrNull(it) }
            .count { SafeJson.strOrNull(it["severity"])?.uppercase() == "ERROR" }

    private fun extractNodeKeys(body: String): Set<String> =
        extractNodeKeysFromObject(SafeJson.parseObjectOrNull(body))

    private fun extractNodeKeysFromObject(root: JsonObject?): Set<String> {
        if (root == null) return emptySet()
        val elements: JsonArray = SafeJson.arrayOrNull(root["elements"])
            ?: SafeJson.arrayOrNull(root["nodes"])
            ?: return emptySet()
        return elements.mapNotNull { elem ->
            val obj = SafeJson.objOrNull(elem) ?: return@mapNotNull null
            val tag = (SafeJson.strOrNull(obj["test_tag"]) ?: SafeJson.strOrNull(obj["testTag"]))
                ?.takeIf { it.isNotBlank() }
            val label = (SafeJson.strOrNull(obj["text"])
                ?: SafeJson.strOrNull(obj["content_desc"])
                ?: SafeJson.strOrNull(obj["label"])
                ?: SafeJson.strOrNull(obj["id"]))
                ?.takeIf { it.isNotBlank() }
            val role = (SafeJson.strOrNull(obj["class"]) ?: SafeJson.strOrNull(obj["role"]))
                ?.takeIf { it.isNotBlank() }
            listOfNotNull(tag, label, role).joinToString("|").takeIf { it.isNotBlank() }
        }.toSet()
    }
}
