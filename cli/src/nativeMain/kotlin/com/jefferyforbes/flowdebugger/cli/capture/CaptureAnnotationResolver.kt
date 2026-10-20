package com.jefferyforbes.flowdebugger.cli.capture

import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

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
        val density = root["density"]?.jsonPrimitive?.doubleOrNull ?: 1.0
        val views = root["views"]?.jsonArray ?: return null

        val matchedView = findMatchingView(views, targetQuery) ?: return null
        val pixelBox = extractPixelBounds(matchedView, density) ?: return null
        val resolvedLabel = hl.label.ifEmpty {
            matchedView["id"]?.jsonPrimitive?.contentOrNull ?: targetQuery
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
            val obj = element.jsonObject
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: continue
            if (id == query || id.substringAfterLast('/') == query) return obj
        }
        return null
    }

    private fun findCaseInsensitiveIdMatch(views: JsonArray, query: String): JsonObject? {
        for (element in views) {
            val obj = element.jsonObject
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: continue
            if (id.equals(query, ignoreCase = true) || id.substringAfterLast('/').equals(query, ignoreCase = true)) {
                return obj
            }
        }
        return null
    }

    private fun findSubstringMatch(views: JsonArray, query: String): JsonObject? {
        for (element in views) {
            val obj = element.jsonObject
            val id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val cls = obj["class"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (id.contains(query, ignoreCase = true) || cls.contains(query, ignoreCase = true)) {
                return obj
            }
        }
        return null
    }

    private fun extractPixelBounds(viewObj: JsonObject, density: Double): List<Int>? {
        val bounds = viewObj["bounds_dp"]?.jsonObject ?: return null
        val leftDp = bounds["left"]?.jsonPrimitive?.intOrNull ?: return null
        val topDp = bounds["top"]?.jsonPrimitive?.intOrNull ?: return null
        val rightDp = bounds["right"]?.jsonPrimitive?.intOrNull ?: return null
        val bottomDp = bounds["bottom"]?.jsonPrimitive?.intOrNull ?: return null
        if (rightDp <= leftDp || bottomDp <= topDp) return null
        return listOf(
            (leftDp * density).roundToInt(),
            (topDp * density).roundToInt(),
            (rightDp * density).roundToInt(),
            (bottomDp * density).roundToInt()
        )
    }
}
