package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Deterministic BFS shortest-path generator emitting `:flow-debugger`-compatible `flow.json` manifests
 * (`FlowManifest` v1) ready for `flow_debugger push` + `play`.
 */
internal object FlowPathGenerator {

    private val FORWARD_ACTIONS = setOf(
        AutonomousCrawlerEngine.ACTION_TAP,
        AutonomousCrawlerEngine.ACTION_INPUT,
        AutonomousCrawlerEngine.ACTION_SCROLL
    )

    private val ALL_REPLAYABLE_ACTIONS = FORWARD_ACTIONS + AutonomousCrawlerEngine.ACTION_BACKTRACK

    private val prettyJson = Json { prettyPrint = true }

    internal data class FlowJsonPayload(
        val manifestJson: String,
        val stepCount: Int
    )

    /**
     * Finds the shortest path from the root state of [graph] to [targetStateHash],
     * preferring forward navigation edges (`tap`, `input`, `scroll`) and falling back to
     * include `backtrack` edges only when unreachable via forward edges alone.
     */
    fun findShortestPath(
        graph: CrawlStateGraph,
        targetStateHash: String,
        rootStateHash: String? = null
    ): List<CrawlTransition> {
        val rootHash = rootStateHash?.takeIf { graph.hasNode(it) } ?: graph.nodes.keys.firstOrNull() ?: return emptyList()
        if (rootHash == targetStateHash) return emptyList()
        bfsPath(graph, rootHash, targetStateHash, FORWARD_ACTIONS)?.let { return it }
        return bfsPath(graph, rootHash, targetStateHash, ALL_REPLAYABLE_ACTIONS) ?: emptyList()
    }

    data class ManifestOptions(
        val flowId: String = "repro_flow",
        val flowName: String = "Reproducer Flow",
        val rootStateHash: String? = null
    )

    /**
     * Generates a pretty-printed `FlowManifest` v1 JSON payload reproducing [targetStateHash]
     * (plus optional [terminalStep] when a crash/ANR occurred before a new state settled).
     */
    fun generateManifestJson(
        graph: CrawlStateGraph,
        targetPackage: String,
        targetStateHash: String,
        terminalStep: CrawlTransition? = null,
        options: ManifestOptions = ManifestOptions()
    ): FlowJsonPayload {
        val pathTargetHash = terminalStep?.fromHash ?: targetStateHash
        val basePath = findShortestPath(graph, pathTargetHash, options.rootStateHash)
        val transitions = if (terminalStep != null) {
            basePath + normalizeTerminalTransition(terminalStep)
        } else {
            basePath
        }
        val stepsArray = buildStepsArray(graph, transitions)
        val manifestObj = buildJsonObject {
            put("version", 1)
            put("app_id", targetPackage)
            putJsonArray("flows") {
                add(
                    buildJsonObject {
                        put("id", options.flowId)
                        put("name", options.flowName)
                        put("description", "Shortest-path reproducer flow (${transitions.size} steps)")
                        put("steps", stepsArray)
                    }
                )
            }
        }
        return FlowJsonPayload(
            manifestJson = prettyJson.encodeToString(JsonObject.serializer(), manifestObj),
            stepCount = transitions.size
        )
    }

    private fun bfsPath(
        graph: CrawlStateGraph,
        rootHash: String,
        targetStateHash: String,
        allowedActions: Set<String>
    ): List<CrawlTransition>? {
        val adjacency = buildTransitionAdjacency(graph, allowedActions)
        val queue = ArrayDeque<String>()
        val visited = HashSet<String>().apply { add(rootHash) }
        val parentEdge = HashMap<String, CrawlTransition>()
        queue.addLast(rootHash)
        while (queue.isNotEmpty()) {
            val found = expandBfsFrontier(adjacency[queue.removeFirst()].orEmpty(), targetStateHash, visited, parentEdge, queue)
            if (found) return reconstructPath(rootHash, targetStateHash, parentEdge)
        }
        return null
    }

    private fun buildTransitionAdjacency(
        graph: CrawlStateGraph,
        allowedActions: Set<String>
    ): Map<String, List<CrawlTransition>> {
        val adjacency = LinkedHashMap<String, MutableList<CrawlTransition>>()
        for (edge in graph.transitions) {
            if (edge.actionType in allowedActions && edge.fromHash != edge.toHash) {
                adjacency.getOrPut(edge.fromHash) { mutableListOf() }.add(edge)
            }
        }
        return adjacency
    }

    private fun expandBfsFrontier(
        edges: List<CrawlTransition>,
        targetStateHash: String,
        visited: MutableSet<String>,
        parentEdge: MutableMap<String, CrawlTransition>,
        queue: ArrayDeque<String>
    ): Boolean {
        for (edge in edges) {
            if (!visited.add(edge.toHash)) continue
            parentEdge[edge.toHash] = edge
            if (edge.toHash == targetStateHash) return true
            queue.addLast(edge.toHash)
        }
        return false
    }

    private fun reconstructPath(
        rootHash: String,
        targetHash: String,
        parentEdge: Map<String, CrawlTransition>
    ): List<CrawlTransition> {
        val reversed = mutableListOf<CrawlTransition>()
        var cursor = targetHash
        while (cursor != rootHash) {
            val edge = parentEdge[cursor] ?: break
            reversed.add(edge)
            cursor = edge.fromHash
        }
        return reversed.asReversed()
    }

    private fun normalizeTerminalTransition(transition: CrawlTransition): CrawlTransition {
        val normalizedAction = when {
            transition.actionType == AutonomousCrawlerEngine.ACTION_TAP_FAILED && transition.inputValue != null ->
                AutonomousCrawlerEngine.ACTION_INPUT
            transition.actionType == AutonomousCrawlerEngine.ACTION_TAP_FAILED ->
                AutonomousCrawlerEngine.ACTION_TAP
            transition.actionType == AutonomousCrawlerEngine.ACTION_SCROLL_FAILED ->
                AutonomousCrawlerEngine.ACTION_SCROLL
            transition.actionType == AutonomousCrawlerEngine.ACTION_INPUT_SKIPPED && transition.inputValue != null ->
                AutonomousCrawlerEngine.ACTION_INPUT
            transition.actionType == AutonomousCrawlerEngine.ACTION_INPUT_SKIPPED ->
                AutonomousCrawlerEngine.ACTION_TAP
            else -> transition.actionType
        }
        return transition.copy(actionType = normalizedAction)
    }

    private fun buildStepsArray(graph: CrawlStateGraph, transitions: List<CrawlTransition>): JsonArray =
        buildJsonArray {
            transitions.forEachIndexed { idx, transition ->
                add(buildFlowStepObject(graph, transition, idx))
            }
        }

    private fun buildFlowStepObject(
        graph: CrawlStateGraph,
        transition: CrawlTransition,
        index: Int
    ): JsonObject {
        val stepNumber = index + 1
        if (transition.actionType == AutonomousCrawlerEngine.ACTION_BACKTRACK) {
            return buildJsonObject {
                put("name", "Step_${stepNumber}_backtrack")
                put("type", "route")
                put("target", "__back__")
                put("delay_sec", 1)
            }
        }
        val fromNode = graph.getNode(transition.fromHash)
        val element = resolveTargetElement(fromNode, transition)
        val (selectorField, selectorValue) = resolvePrimarySelector(element, transition.targetElementId)
        val matchIndex = computeSelectorMatchIndex(fromNode, element, selectorField, selectorValue)
        val selectorObj = buildJsonObject {
            put(selectorField, selectorValue)
            if (matchIndex > 0) put("index", matchIndex)
        }
        val stepType = when (transition.actionType) {
            AutonomousCrawlerEngine.ACTION_INPUT -> "input"
            AutonomousCrawlerEngine.ACTION_SCROLL -> "scroll"
            else -> "tap"
        }
        return buildJsonObject {
            put("name", "Step_${stepNumber}_${stepType}_${transition.targetElementId}")
            put("type", stepType)
            put("target", element?.testTag?.takeIf { it.isNotBlank() } ?: transition.targetElementId)
            put("delay_sec", 1)
            put("selector", selectorObj)
            if (stepType == "input") {
                put("input_text", transition.inputValue.orEmpty())
            }
            if (stepType == "scroll") {
                put("direction", "down")
            }
        }
    }

    private fun resolveTargetElement(node: CrawlStateNode?, transition: CrawlTransition): CrawlElement? {
        if (node == null) return null
        transition.targetElementKey?.let { key ->
            node.interactiveElements.firstOrNull { it.uniqueKey() == key }?.let { return it }
        }
        return node.interactiveElements.firstOrNull { it.id == transition.targetElementId }
    }

    private fun resolvePrimarySelector(element: CrawlElement?, fallbackId: String): Pair<String, String> {
        val tag = element?.testTag?.takeIf { it.isNotBlank() }
        if (tag != null) return "test_tag" to tag
        val desc = element?.contentDesc?.takeIf { it.isNotBlank() }
        if (desc != null) return "content_desc" to desc
        val txt = element?.text?.takeIf { it.isNotBlank() }
        if (txt != null) return "text" to txt
        val id = element?.id?.takeIf { it.isNotBlank() && it != "unknown" && it != "no-id" }
        if (id != null) {
            val field = if (element.className.startsWith("ComposeSemanticsNode")) "test_tag" else "resource_id"
            return field to id
        }
        val cls = element?.className?.takeIf { it.isNotBlank() }
        if (cls != null) return "class_name" to cls
        return "test_tag" to fallbackId
    }

    private fun computeSelectorMatchIndex(
        node: CrawlStateNode?,
        target: CrawlElement?,
        selectorField: String,
        selectorValue: String
    ): Int {
        if (node == null || target == null) return 0
        val targetKey = target.uniqueKey()
        var index = 0
        for (candidate in node.interactiveElements) {
            if (candidate.uniqueKey() == targetKey) return index
            if (matchesSingleSelector(candidate, selectorField, selectorValue)) {
                index++
            }
        }
        return 0
    }

    private fun matchesSingleSelector(element: CrawlElement, field: String, value: String): Boolean =
        when (field) {
            "test_tag" -> (element.testTag?.takeIf { it.isNotBlank() } ?: element.id) == value
            "resource_id" -> element.id == value
            "content_desc" -> element.contentDesc == value
            "text" -> element.text == value
            "class_name" -> element.className.contains(value)
            else -> false
        }
}
