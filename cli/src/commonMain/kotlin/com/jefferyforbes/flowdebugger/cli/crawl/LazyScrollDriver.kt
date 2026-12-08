package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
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
    private enum class ProbeOutcome { Found, Stop, Continue }

    fun scrollTo(
        endpoint: DevServerClient.EndpointConfig,
        minTouchTargetDp: Int = 48,
        maxScrolls: Int = 10,
        direction: String = "down",
        containerTag: String? = null,
        predicate: (JsonObject) -> Boolean
    ): ScrollTraversalResult {
        val visited = linkedSetOf<String>()
        for (attempt in 0..maxScrolls) {
            when (probeScrollAttempt(endpoint, minTouchTargetDp, attempt, maxScrolls, visited, predicate)) {
                ProbeOutcome.Found -> return ScrollTraversalResult(found = true, scrollsPerformed = attempt, visitedNodeKeys = visited)
                ProbeOutcome.Stop -> return ScrollTraversalResult(found = false, scrollsPerformed = attempt, visitedNodeKeys = visited)
                ProbeOutcome.Continue -> {
                    val actReply = DevServerClient.dispatchActJson(endpoint, buildScrollStepJson(attempt, direction, containerTag))
                    if (actReply.statusCode !in 200..299) {
                        return ScrollTraversalResult(found = false, scrollsPerformed = attempt, visitedNodeKeys = visited)
                    }
                }
            }
        }
        return ScrollTraversalResult(found = false, scrollsPerformed = maxScrolls, visitedNodeKeys = visited)
    }

    private fun probeScrollAttempt(
        endpoint: DevServerClient.EndpointConfig,
        minTouchTargetDp: Int,
        attempt: Int,
        maxScrolls: Int,
        visited: MutableSet<String>,
        predicate: (JsonObject) -> Boolean
    ): ProbeOutcome {
        DevServerClient.waitForIdle(endpoint)
        val screenReply = DevServerClient.fetchScreenJson(endpoint, minTouchTargetDp)
        if (screenReply.statusCode !in 200..299) return ProbeOutcome.Stop
        val (matched, newlySeen) = scanVisibleNodes(extractNodes(screenReply.body), visited, predicate)
        if (matched) return ProbeOutcome.Found
        val exhausted = attempt == maxScrolls || (attempt > 0 && newlySeen == 0)
        return if (exhausted) ProbeOutcome.Stop else ProbeOutcome.Continue
    }

    private fun scanVisibleNodes(
        nodes: List<JsonObject>,
        visited: MutableSet<String>,
        predicate: (JsonObject) -> Boolean
    ): Pair<Boolean, Int> {
        var newlySeen = 0
        for (node in nodes) {
            if (visited.add(node.toString())) newlySeen++
            if (predicate(node)) return true to newlySeen
        }
        return false to newlySeen
    }

    private fun buildScrollStepJson(attempt: Int, direction: String, containerTag: String?): String = buildJsonObject {
        put("name", "LazyScroll_${attempt + 1}")
        put("type", "scroll")
        put("direction", direction)
        containerTag?.takeIf { it.isNotBlank() }?.let { tag ->
            put("target", tag)
            put("selector", buildJsonObject { put("test_tag", tag) })
        }
    }.toString()

    private fun extractNodes(body: String): List<JsonObject> {
        val root = SafeJson.parseObjectOrNull(body) ?: return emptyList()
        val array = SafeJson.arrayOrNull(root["elements"])
            ?: SafeJson.arrayOrNull(root["nodes"])
            ?: return emptyList()
        return array.mapNotNull { SafeJson.objOrNull(it) }
    }
}
