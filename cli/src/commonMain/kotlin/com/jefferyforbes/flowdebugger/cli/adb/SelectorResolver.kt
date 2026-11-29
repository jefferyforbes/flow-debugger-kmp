package com.jefferyforbes.flowdebugger.cli.adb

import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * Resolves `UiSelector` criteria against Flow Debugger audit JSON (`views`, `interactive_elements`,
 * and `windows`) with window z-order & same-window occlusion checks.
 */
internal object SelectorResolver {

    data class BoundsDp(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val centerDpX: Int get() = (left + right) / 2
        val centerDpY: Int get() = (top + bottom) / 2
        fun containsDp(x: Int, y: Int): Boolean = x in left..right && y in top..bottom
    }

    data class SelectorQuery(
        val testTag: String? = null,
        val resourceId: String? = null,
        val contentDesc: String? = null,
        val text: String? = null,
        val className: String? = null,
        val exactText: Boolean = true,
        val index: Int = 0
    )

    data class ResolvedMatch(
        val id: String,
        val boundsDp: BoundsDp,
        val centerPxX: Int,
        val centerPxY: Int,
        val text: String?,
        val contentDesc: String?,
        val windowLayer: String
    )

    sealed interface Outcome {
        data class Found(val match: ResolvedMatch) : Outcome
        data class Occluded(val match: ResolvedMatch, val blockerId: String, val blockerLayer: String) : Outcome
        data object NotFound : Outcome
    }

    private data class CandidateNode(
        val order: Int,
        val id: String,
        val className: String,
        val boundsDp: BoundsDp,
        val text: String?,
        val contentDesc: String?,
        val testTag: String?,
        val windowLayer: String
    )

    fun parseSelector(stepObj: JsonObject): SelectorQuery {
        val selObj = SafeJson.objOrNull(stepObj["selector"])
        if (selObj != null) {
            return SelectorQuery(
                testTag = SafeJson.strOrNull(selObj["test_tag"]),
                resourceId = SafeJson.strOrNull(selObj["resource_id"]),
                contentDesc = SafeJson.strOrNull(selObj["content_desc"]),
                text = SafeJson.strOrNull(selObj["text"]),
                className = SafeJson.strOrNull(selObj["class_name"]),
                exactText = SafeJson.boolOrNull(selObj["exact_text"]) ?: true,
                index = (SafeJson.intOrNull(selObj["index"]) ?: 0).coerceAtLeast(0)
            )
        }
        val fallback = SafeJson.strOrNull(stepObj["target"])?.takeIf { it.isNotBlank() }
        return SelectorQuery(testTag = fallback, resourceId = fallback, contentDesc = fallback, text = fallback)
    }

    fun resolve(auditJson: String, query: SelectorQuery, matchAnyFallbackField: Boolean = false): Outcome {
        val root = SafeJson.parseObjectOrNull(auditJson) ?: return Outcome.NotFound
        val density = (SafeJson.doubleOrNull(root["density"]) ?: 1.0).takeIf { it > 0.0 } ?: 1.0
        val nodes = collectCandidates(root)
        if (nodes.isEmpty()) return Outcome.NotFound

        val matches = nodes.filter { matchesNode(it, query, matchAnyFallbackField) }
        val picked = matches.getOrNull(query.index.coerceAtLeast(0)) ?: return Outcome.NotFound
        val resolved = ResolvedMatch(
            id = picked.id,
            boundsDp = picked.boundsDp,
            centerPxX = (picked.boundsDp.centerDpX * density).roundToInt(),
            centerPxY = (picked.boundsDp.centerDpY * density).roundToInt(),
            text = picked.text,
            contentDesc = picked.contentDesc,
            windowLayer = picked.windowLayer
        )
        val blocker = findOccludingNode(picked, nodes)
        return if (blocker != null) {
            Outcome.Occluded(resolved, blocker.id, blocker.windowLayer)
        } else {
            Outcome.Found(resolved)
        }
    }

    private fun collectCandidates(root: JsonObject): List<CandidateNode> {
        val views = SafeJson.arrayOrNull(root["views"])
        val interactive = SafeJson.arrayOrNull(root["interactive_elements"])
        val out = ArrayList<CandidateNode>((views?.size ?: 0) + (interactive?.size ?: 0))
        appendFromArray(views, out, startOrder = 0)
        if (out.isEmpty()) {
            appendFromArray(interactive, out, startOrder = 0)
        }
        return out
    }

    private fun appendFromArray(array: JsonArray?, out: MutableList<CandidateNode>, startOrder: Int) {
        if (array == null) return
        var order = startOrder
        for (item in array) {
            val obj = SafeJson.objOrNull(item) ?: continue
            val bounds = parseBounds(obj) ?: continue
            out.add(
                CandidateNode(
                    order = order++,
                    id = SafeJson.strOrNull(obj["id"]) ?: "unknown",
                    className = SafeJson.strOrNull(obj["class"]) ?: "View",
                    boundsDp = bounds,
                    text = SafeJson.strOrNull(obj["text"]),
                    contentDesc = SafeJson.strOrNull(obj["content_desc"]),
                    testTag = SafeJson.strOrNull(obj["test_tag"]),
                    windowLayer = SafeJson.strOrNull(obj["window_layer"]) ?: "primary"
                )
            )
        }
    }

    private fun parseBounds(obj: JsonObject): BoundsDp? {
        val b = SafeJson.objOrNull(obj["bounds_dp"]) ?: return null
        val left = SafeJson.intOrNull(b["left"]) ?: return null
        val top = SafeJson.intOrNull(b["top"]) ?: return null
        val right = SafeJson.intOrNull(b["right"]) ?: return null
        val bottom = SafeJson.intOrNull(b["bottom"]) ?: return null
        if (right <= left || bottom <= top) return null
        return BoundsDp(left, top, right, bottom)
    }

    private fun matchesNode(node: CandidateNode, query: SelectorQuery, allowAnyField: Boolean): Boolean {
        if (allowAnyField) {
            val token = query.text ?: return false
            return matchField(node.testTag, token, true) ||
                matchField(node.id, token, true) ||
                matchField(node.text, token, true) ||
                matchField(node.contentDesc, token, true)
        }
        return checkOptional(node.testTag ?: node.id, query.testTag, exact = true) &&
            checkOptional(node.id, query.resourceId, exact = true) &&
            checkOptional(node.contentDesc, query.contentDesc, exact = query.exactText) &&
            checkOptional(node.text, query.text, exact = query.exactText) &&
            checkOptional(node.className, query.className, exact = false)
    }

    private fun checkOptional(actual: String?, expected: String?, exact: Boolean): Boolean {
        if (expected == null) return true
        return matchField(actual, expected, exact)
    }

    private fun matchField(actual: String?, expected: String, exact: Boolean): Boolean {
        if (actual == null) return false
        return if (exact) actual == expected else actual.contains(expected)
    }

    private fun findOccludingNode(target: CandidateNode, all: List<CandidateNode>): CandidateNode? {
        val targetRank = layerRank(target.windowLayer)
        val cx = target.boundsDp.centerDpX
        val cy = target.boundsDp.centerDpY
        for (other in all) {
            if (other.order == target.order) continue
            if (!other.boundsDp.containsDp(cx, cy)) continue
            val otherRank = layerRank(other.windowLayer)
            if (otherRank > targetRank) return other
        }
        return null
    }

    private fun layerRank(layer: String): Int = when (layer.trim().lowercase()) {
        "system_overlay" -> 4
        "ime" -> 3
        "popup" -> 2
        "dialog" -> 1
        else -> 0
    }
}
