package com.jefferyforbes.flowdebugger.cli.parity

import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Cross-platform parity diffing between two active DevServer endpoints
 * (e.g., Android vs. iOS or Desktop).
 */
internal object ParityCommand {

    data class ParityDiffResult(
        val inSync: Boolean,
        val missingInB: List<String>,
        val missingInA: List<String>,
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

        val keysA = extractNodeKeys(screenA.body)
        val keysB = extractNodeKeys(screenB.body)

        val missingInB = (keysA - keysB).sorted()
        val missingInA = (keysB - keysA).sorted()
        val inSync = missingInB.isEmpty() && missingInA.isEmpty()

        val report = buildJsonObject {
            put("in_sync", inSync)
            put("missing_in_b", buildJsonArray { missingInB.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            put("missing_in_a", buildJsonArray { missingInA.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        }.toString()

        return ParityDiffResult(
            inSync = inSync,
            missingInB = missingInB,
            missingInA = missingInA,
            reportJson = report
        )
    }

    private fun extractNodeKeys(body: String): Set<String> = runCatching {
        val root = Json.parseToJsonElement(body).jsonObject
        val nodes = root["nodes"]?.jsonArray.orEmpty()
        nodes.mapNotNull { elem ->
            val obj = elem.jsonObject
            val tag = obj["testTag"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            val label = obj["label"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            val role = obj["role"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            listOfNotNull(tag, label, role).joinToString("|").takeIf { it.isNotBlank() }
        }.toSet()
    }.getOrDefault(emptySet())
}
