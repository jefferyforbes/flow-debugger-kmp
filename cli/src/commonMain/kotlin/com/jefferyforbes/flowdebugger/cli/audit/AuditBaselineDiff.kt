package com.jefferyforbes.flowdebugger.cli.audit

import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Computes structural diffs between a baseline [LayoutAuditReport] JSON snapshot and the
 * current audit report so CI gates can fail only on new or worsened layout/a11y regressions.
 */
internal object AuditBaselineDiff {

    data class DiffSummary(
        val newTouchViolations: List<JsonObject>,
        val worsenedTouchViolations: List<JsonObject>,
        val unchangedTouchViolationCount: Int,
        val fixedTouchViolationCount: Int,
        val newDefects: List<JsonObject>,
        val worsenedDefects: List<JsonObject>,
        val unchangedDefectCount: Int,
        val fixedDefectCount: Int
    ) {
        val hasTouchRegressions: Boolean
            get() = newTouchViolations.isNotEmpty() || worsenedTouchViolations.isNotEmpty()

        val hasDefectRegressions: Boolean
            get() = newDefects.isNotEmpty() || worsenedDefects.isNotEmpty()

        val hasAnyRegressions: Boolean
            get() = hasTouchRegressions || hasDefectRegressions

        fun toJsonObject(): JsonObject = buildJsonObject {
            put("new_touch_violations_count", newTouchViolations.size)
            put("worsened_touch_violations_count", worsenedTouchViolations.size)
            put("unchanged_touch_violations_count", unchangedTouchViolationCount)
            put("fixed_touch_violations_count", fixedTouchViolationCount)
            put("new_defects_count", newDefects.size)
            put("worsened_defects_count", worsenedDefects.size)
            put("unchanged_defects_count", unchangedDefectCount)
            put("fixed_defects_count", fixedDefectCount)
            put("has_regressions", hasAnyRegressions)
            put("new_touch_violations", JsonArray(newTouchViolations))
            put("worsened_touch_violations", JsonArray(worsenedTouchViolations))
            put("new_defects", JsonArray(newDefects))
            put("worsened_defects", JsonArray(worsenedDefects))
        }
    }

    fun compare(baseline: JsonObject, current: JsonObject): DiffSummary {
        val baseTouch = indexTouchViolations(baseline)
        val currTouch = indexTouchViolations(current)
        val touchDelta = diffFingerprintedMaps(baseTouch, currTouch, ::touchDeficitMagnitude)

        val baseDefects = indexDefects(baseline)
        val currDefects = indexDefects(current)
        val defectDelta = diffFingerprintedMaps(baseDefects, currDefects, ::defectSeverityRank)

        return DiffSummary(
            newTouchViolations = touchDelta.newItems,
            worsenedTouchViolations = touchDelta.worsenedItems,
            unchangedTouchViolationCount = touchDelta.unchangedCount,
            fixedTouchViolationCount = touchDelta.fixedCount,
            newDefects = defectDelta.newItems,
            worsenedDefects = defectDelta.worsenedItems,
            unchangedDefectCount = defectDelta.unchangedCount,
            fixedDefectCount = defectDelta.fixedCount
        )
    }

    private data class MapDelta(
        val newItems: List<JsonObject>,
        val worsenedItems: List<JsonObject>,
        val unchangedCount: Int,
        val fixedCount: Int
    )

    private fun diffFingerprintedMaps(
        base: Map<String, JsonObject>,
        current: Map<String, JsonObject>,
        severityScore: (JsonObject) -> Int
    ): MapDelta {
        val newItems = mutableListOf<JsonObject>()
        val worsened = mutableListOf<JsonObject>()
        var unchanged = 0

        for ((key, item) in current) {
            val prev = base[key]
            if (prev == null) {
                newItems.add(item)
            } else if (severityScore(item) > severityScore(prev)) {
                worsened.add(item)
            } else {
                unchanged++
            }
        }
        val fixed = base.keys.count { it !in current }
        return MapDelta(newItems, worsened, unchanged, fixed)
    }

    private fun indexTouchViolations(root: JsonObject): Map<String, JsonObject> {
        val elements = SafeJson.arrayOrNull(root["interactive_elements"]) ?: return emptyMap()
        val threshold = SafeJson.intOrNull(root["target_threshold_dp"]) ?: 48
        val indexed = LinkedHashMap<String, JsonObject>()
        val counts = HashMap<String, Int>()
        for (raw in elements) {
            val obj = SafeJson.objOrNull(raw) ?: continue
            val passes = SafeJson.boolOrNull(obj["passes_48dp"]) ?: true
            if (passes) continue
            val id = SafeJson.strOrNull(obj["id"]) ?: "unknown"
            val cls = SafeJson.strOrNull(obj["class"]) ?: "unknown"
            val baseKey = "$id|$cls|$threshold"
            val seq = (counts[baseKey] ?: 0) + 1
            counts[baseKey] = seq
            indexed["$baseKey#$seq"] = obj
        }
        return indexed
    }

    private fun indexDefects(root: JsonObject): Map<String, JsonObject> {
        val defects = SafeJson.arrayOrNull(root["defects"]) ?: return emptyMap()
        val indexed = LinkedHashMap<String, JsonObject>()
        val counts = HashMap<String, Int>()
        for (raw in defects) {
            val obj = SafeJson.objOrNull(raw) ?: continue
            val type = SafeJson.strOrNull(obj["type"]) ?: "unknown"
            val elementId = SafeJson.strOrNull(obj["element_id"]) ?: "unknown"
            val related = SafeJson.strOrNull(obj["related_element_id"]).orEmpty()
            val path = SafeJson.strOrNull(obj["node_path"]).orEmpty()
            val baseKey = "$type|$elementId|$related|$path"
            val seq = (counts[baseKey] ?: 0) + 1
            counts[baseKey] = seq
            indexed["$baseKey#$seq"] = obj
        }
        return indexed
    }

    private fun touchDeficitMagnitude(obj: JsonObject): Int {
        val deficit = SafeJson.objOrNull(obj["deficit_dp"])
        if (deficit != null) {
            val wDef = SafeJson.intOrNull(deficit["width_deficit"]) ?: 0
            val hDef = SafeJson.intOrNull(deficit["height_deficit"]) ?: 0
            return maxOf(wDef, hDef)
        }
        val threshold = SafeJson.intOrNull(obj["target_threshold_dp"]) ?: 48
        val w = SafeJson.intOrNull(obj["width_dp"]) ?: threshold
        val h = SafeJson.intOrNull(obj["height_dp"]) ?: threshold
        return maxOf((threshold - w).coerceAtLeast(0), (threshold - h).coerceAtLeast(0))
    }

    private fun defectSeverityRank(obj: JsonObject): Int = when (SafeJson.strOrNull(obj["severity"])?.lowercase()) {
        "error" -> 3
        "warning" -> 2
        else -> 1
    }
}
