package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Deterministic traversal helper for virtualized/scrollable containers
 * (LazyColumn, LazyRow, LazyVerticalGrid) via DevServer.
 */
internal object LazyScrollDriver {

    data class ScrollTraversalResult(
        val found: Boolean,
        val scrollsPerformed: Int,
        val visitedNodeKeys: Set<String>
    )

    /**
     * Scrolls a target container up to [maxScrolls] times, waiting for Compose
     * settlement after each scroll, until [predicate] matches a visible node.
     */
    fun scrollTo(
        endpoint: DevServerClient.EndpointConfig,
        minTouchTargetDp: Int = 48,
        maxScrolls: Int = 10,
        direction: String = "down",
        predicate: (JsonObject) -> Boolean
    ): ScrollTraversalResult {
        val visited = linkedSetOf<String>()
        for (attempt in 0..maxScrolls) {
            DevServerClient.waitForIdle(endpoint)
            val screenReply = DevServerClient.fetchScreenJson(endpoint, minTouchTargetDp)
            if (screenReply.statusCode !in 200..299) {
                return ScrollTraversalResult(found = false, scrollsPerformed = attempt, visitedNodeKeys = visited)
            }
            val nodes = extractNodes(screenReply.body)
            var newlySeen = 0
            for (node in nodes) {
                val key = node.toString()
                if (visited.add(key)) newlySeen++
                if (predicate(node)) {
                    return ScrollTraversalResult(found = true, scrollsPerformed = attempt, visitedNodeKeys = visited)
                }
            }
            if (attempt == maxScrolls || (attempt > 0 && newlySeen == 0)) {
                return ScrollTraversalResult(found = false, scrollsPerformed = attempt, visitedNodeKeys = visited)
            }
            val scrollPayload = buildJsonObject {
                put("action", "scroll")
                put("direction", direction)
            }.toString()
            val actReply = DevServerClient.execute(endpoint.port, "POST", "/v1/act", endpoint.token, scrollPayload)
            if (actReply.statusCode !in 200..299) {
                return ScrollTraversalResult(found = false, scrollsPerformed = attempt, visitedNodeKeys = visited)
            }
        }
        return ScrollTraversalResult(found = false, scrollsPerformed = maxScrolls, visitedNodeKeys = visited)
    }

    private fun extractNodes(body: String): List<JsonObject> = runCatching {
        val root = Json.parseToJsonElement(body).jsonObject
        root["nodes"]?.jsonArray?.mapNotNull { runCatching { it.jsonObject }.getOrNull() }.orEmpty()
    }.getOrDefault(emptyList())
}
