package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Discovered state transition graph representing all visited UI states, interactive elements,
 * action transitions, and layout accessibility violations.
 */
@Serializable
data class CrawlStateGraph(
    @SerialName("nodes") val nodes: Map<String, CrawlStateNode> = emptyMap(),
    @SerialName("transitions") val transitions: List<CrawlTransition> = emptyList()
) {
    fun hasNode(hash: String): Boolean = nodes.containsKey(hash)

    fun getNode(hash: String): CrawlStateNode? = nodes[hash]

    fun totalStates(): Int = nodes.size

    fun totalTransitions(): Int = transitions.size

    fun totalViolations(): Int = nodes.values.sumOf { it.touchTargetViolationsCount }

    fun withNode(node: CrawlStateNode): CrawlStateGraph {
        return copy(nodes = nodes + (node.hash to node))
    }

    fun withTransition(transition: CrawlTransition): CrawlStateGraph {
        return copy(transitions = transitions + transition)
    }

    /**
     * Renders a GitHub-Flavored Markdown state diagram conforming to the mermaid specification.
     */
    fun toMermaidDiagram(): String {
        val sb = StringBuilder()
        sb.appendLine("```mermaid")
        sb.appendLine("stateDiagram-v2")
        if (nodes.isEmpty()) {
            sb.appendLine("```")
            return sb.toString()
        }
        sb.appendLine("    [*] --> State_0")

        val stateAliases = formatNodeAliases(sb)
        formatTransitions(stateAliases, sb)

        sb.appendLine("```")
        return sb.toString()
    }

    private fun formatNodeAliases(sb: StringBuilder): Map<String, String> {
        val stateAliases = mutableMapOf<String, String>()
        var index = 0
        for ((hash, node) in nodes) {
            val alias = "State_$index"
            stateAliases[hash] = alias
            val cleanActivity = sanitizeMermaidLabel(node.activityName).ifEmpty { "Screen" }
            val violationSuffix = if (node.touchTargetViolationsCount > 0) " (${node.touchTargetViolationsCount} violations)" else ""
            sb.appendLine("    $alias: $cleanActivity$violationSuffix")
            index++
        }
        return stateAliases
    }

    private fun formatTransitions(stateAliases: Map<String, String>, sb: StringBuilder) {
        for (transition in transitions) {
            val from = stateAliases[transition.fromHash] ?: "Unknown"
            val to = stateAliases[transition.toHash] ?: "Unknown"
            val cleanAction = sanitizeMermaidLabel(transition.actionType).ifEmpty { "action" }
            val cleanTarget = sanitizeMermaidLabel(transition.targetElementId)
            val label = if (cleanTarget.isNotEmpty()) {
                "$cleanAction [$cleanTarget]"
            } else {
                cleanAction
            }
            sb.appendLine("    $from --> $to: $label")
        }
    }

    private fun sanitizeMermaidLabel(raw: String): String {
        return raw
            .replace("\r", " ")
            .replace("\n", " ")
            .replace("-->", "->")
            .replace(":", " ")
            .replace(";", " ")
            .replace("[", "(")
            .replace("]", ")")
            .trim()
    }
}
