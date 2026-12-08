package com.jefferyforbes.flowdebugger.cli.parity

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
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

    private fun extractNodeKeys(body: String): Set<String> {
        val root = SafeJson.parseObjectOrNull(body) ?: return emptySet()
        val elements = SafeJson.arrayOrNull(root["elements"])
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
