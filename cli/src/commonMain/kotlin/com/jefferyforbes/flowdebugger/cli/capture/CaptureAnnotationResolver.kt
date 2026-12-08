package com.jefferyforbes.flowdebugger.cli.capture

import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * Resolves [CaptureHighlight] bounding boxes in pixel coordinates `[x1, y1, x2, y2]` either from
 * explicit `box` coordinates or by matching `target` against the `views` array in a layout audit report.
 */
object CaptureAnnotationResolver {

    fun resolveHighlights(
        highlights: List<CaptureHighlight>,
        auditJson: JsonObject?
    ): List<CaptureHighlight> {
        return highlights.mapNotNull { hl ->
            resolveSingleHighlight(hl, auditJson)
        }
    }

    private fun resolveSingleHighlight(
        hl: CaptureHighlight,
        auditJson: JsonObject?
    ): CaptureHighlight? {
        if (hl.box != null && hl.box.size == 4) {
            return hl
        }
        val targetQuery = hl.target?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val root = auditJson ?: return null
        val density = SafeJson.doubleOrNull(root["density"])?.takeIf { it > 0.0 } ?: 1.0
        val views = SafeJson.arrayOrNull(root["views"])
            ?: SafeJson.arrayOrNull(root["elements"])
            ?: return null

        val matchedView = findMatchingView(views, targetQuery) ?: return null
        val pixelBox = extractPixelBounds(matchedView, density) ?: return null
        val resolvedLabel = hl.label.ifEmpty {
            SafeJson.strOrNull(matchedView["id"])?.takeIf { it.isNotEmpty() } ?: targetQuery
        }
        return hl.copy(box = pixelBox, label = resolvedLabel)
    }

    internal fun findMatchingView(views: JsonArray, query: String): JsonObject? {
        val normalized = query.removePrefix("@id/").removePrefix("@+id/").trim()
        findExactIdMatch(views, normalized)?.let { return it }
        findCaseInsensitiveIdMatch(views, normalized)?.let { return it }
        return findSubstringMatch(views, normalized)
    }

    private fun findExactIdMatch(views: JsonArray, query: String): JsonObject? {
        for (element in views) {
            val obj = SafeJson.objOrNull(element) ?: continue
            val id = SafeJson.strOrNull(obj["id"]) ?: continue
            if (id == query || id.substringAfterLast('/') == query) return obj
        }
        return null
    }

    private fun findCaseInsensitiveIdMatch(views: JsonArray, query: String): JsonObject? {
        for (element in views) {
            val obj = SafeJson.objOrNull(element) ?: continue
            val id = SafeJson.strOrNull(obj["id"]) ?: continue
            if (id.equals(query, ignoreCase = true) || id.substringAfterLast('/').equals(query, ignoreCase = true)) {
                return obj
            }
        }
        return null
    }

    private fun findSubstringMatch(views: JsonArray, query: String): JsonObject? {
        for (element in views) {
            val obj = SafeJson.objOrNull(element) ?: continue
            val id = SafeJson.strOrNull(obj["id"]).orEmpty()
            val cls = SafeJson.strOrNull(obj["class"]).orEmpty()
            if (id.contains(query, ignoreCase = true) || cls.contains(query, ignoreCase = true)) {
                return obj
            }
        }
        return null
    }

    private fun extractPixelBounds(viewObj: JsonObject, density: Double): List<Int>? {
        val bounds = SafeJson.objOrNull(viewObj["bounds_dp"]) ?: return null
        val leftDp = SafeJson.intOrNull(bounds["left"]) ?: return null
        val topDp = SafeJson.intOrNull(bounds["top"]) ?: return null
        val rightDp = SafeJson.intOrNull(bounds["right"]) ?: return null
        val bottomDp = SafeJson.intOrNull(bounds["bottom"]) ?: return null
        if (rightDp <= leftDp || bottomDp <= topDp) return null
        return listOf(
            (leftDp * density).roundToInt(),
            (topDp * density).roundToInt(),
            (rightDp * density).roundToInt(),
            (bottomDp * density).roundToInt()
        )
    }
}
