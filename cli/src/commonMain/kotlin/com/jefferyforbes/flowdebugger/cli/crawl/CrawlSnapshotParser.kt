package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlinx.serialization.json.JsonObject

/**
 * Audit JSON snapshot parser and view-bounds pool matcher extracted from [AutonomousCrawlerEngine].
 */
internal object CrawlSnapshotParser {

    private const val DEFAULT_ELEMENT_SIZE_DP = 48
    private const val DEFAULT_SCREEN_WIDTH_DP = 412
    private const val DEFAULT_SCREEN_HEIGHT_DP = 892

    private data class ViewBoundsEntry(
        val id: String,
        val className: String?,
        val left: Int,
        val top: Int,
        val width: Int?,
        val height: Int?
    )

    private data class ElementBounds(val left: Int, val top: Int, val width: Int, val height: Int)

    fun parseAuditSnapshotFromJson(rawJson: String): AutonomousCrawlerEngine.ParsedAuditSnapshot? {
        val root = SafeJson.parseObjectOrNull(rawJson) ?: return null
        if ("error" in root) return null
        val viewPool = extractViewBoundsPool(root)
        val rawDensity = SafeJson.doubleOrNull(root["density"])?.toFloat() ?: 1.0f
        return AutonomousCrawlerEngine.ParsedAuditSnapshot(
            activity = root.str("activity") ?: "UnknownActivity",
            density = normalizeDensity(rawDensity),
            screenWidthDp = root.intField("screen_width_dp") ?: DEFAULT_SCREEN_WIDTH_DP,
            screenHeightDp = root.intField("screen_height_dp") ?: DEFAULT_SCREEN_HEIGHT_DP,
            violationsCount = root.intField("touch_target_violations_count") ?: 0,
            elements = extractInteractiveElements(root, viewPool),
            layoutDefectsCount = root.intField("layout_issues_count") ?: 0
        )
    }

    fun normalizeDensity(rawDensity: Float): Float =
        if (rawDensity.isFinite() && rawDensity > 0f) rawDensity else 1.0f

    private fun JsonObject.str(key: String): String? = SafeJson.strOrNull(this[key])
    private fun JsonObject.intField(key: String): Int? = SafeJson.intOrNull(this[key])

    private fun parseDirectBounds(b: JsonObject, fallbackWidth: Int?, fallbackHeight: Int?): ElementBounds {
        val left = b.intField("left") ?: 0
        val top = b.intField("top") ?: 0
        val width = b.intField("width") ?: b.intField("right")?.let { it - left } ?: fallbackWidth ?: DEFAULT_ELEMENT_SIZE_DP
        val height = b.intField("height") ?: b.intField("bottom")?.let { it - top } ?: fallbackHeight ?: DEFAULT_ELEMENT_SIZE_DP
        return ElementBounds(left, top, width, height)
    }

    private fun extractViewBoundsPool(root: JsonObject): MutableList<ViewBoundsEntry> {
        val viewsArray = SafeJson.arrayOrNull(root["views"]) ?: return mutableListOf()
        return viewsArray.mapNotNullTo(mutableListOf()) { v ->
            val vObj = SafeJson.objOrNull(v) ?: return@mapNotNullTo null
            val id = vObj.str("id") ?: return@mapNotNullTo null
            val b = SafeJson.objOrNull(vObj["bounds_dp"]) ?: return@mapNotNullTo null
            val left = b.intField("left") ?: 0
            val top = b.intField("top") ?: 0
            ViewBoundsEntry(
                id = id,
                className = vObj.str("class"),
                left = left,
                top = top,
                width = b.intField("width") ?: b.intField("right")?.let { it - left },
                height = b.intField("height") ?: b.intField("bottom")?.let { it - top }
            )
        }
    }

    private fun extractInteractiveElements(root: JsonObject, viewPool: MutableList<ViewBoundsEntry>): List<CrawlElement> {
        val arr = SafeJson.arrayOrNull(root["interactive_elements"])
            ?: SafeJson.arrayOrNull(root["elements"])
            ?: return emptyList()
        return arr.mapNotNull { SafeJson.objOrNull(it)?.let { obj -> parseElementFromJson(obj, viewPool) } }
    }

    private fun parseElementFromJson(obj: JsonObject, viewPool: MutableList<ViewBoundsEntry>): CrawlElement? {
        val id = obj.str("id") ?: "unknown"
        val className = obj.str("class") ?: "View"
        val bounds = resolveElementBounds(obj, viewPool, id, className)
        if (bounds.width <= 0 || bounds.height <= 0) return null
        val passes = SafeJson.boolOrNull(obj["passes_48dp"]) ?: SafeJson.boolOrNull(obj["passes_touch_target"]) ?: true
        val editable = resolveEditableFlag(obj, id, className)
        val actions = SafeJson.arrayOrNull(obj["actions"])?.mapNotNull { SafeJson.strOrNull(it) } ?: emptyList()
        return CrawlElement(
            id = id,
            className = className,
            leftDp = bounds.left,
            topDp = bounds.top,
            widthDp = bounds.width,
            heightDp = bounds.height,
            passes48dp = passes,
            isInputField = editable,
            isEditable = editable,
            actions = actions,
            text = obj.str("text"),
            contentDesc = obj.str("content_desc"),
            testTag = obj.str("test_tag")
        )
    }

    private fun resolveElementBounds(
        obj: JsonObject,
        viewPool: MutableList<ViewBoundsEntry>,
        id: String,
        className: String
    ): ElementBounds {
        val elemW = obj.intField("width_dp")
        val elemH = obj.intField("height_dp")
        SafeJson.objOrNull(obj["bounds_dp"])?.let { direct ->
            val parsed = parseDirectBounds(direct, elemW, elemH)
            removeMatchedViewEntry(viewPool, id, className, parsed)
            return parsed
        }
        val preferredSize = if (elemW != null && elemH != null) elemW to elemH else null
        val pooled = consumeMatchingViewEntry(viewPool, id, className, preferredSize)
        return ElementBounds(
            left = pooled?.left ?: 0,
            top = pooled?.top ?: 0,
            width = elemW ?: pooled?.width ?: DEFAULT_ELEMENT_SIZE_DP,
            height = elemH ?: pooled?.height ?: DEFAULT_ELEMENT_SIZE_DP
        )
    }

    private fun removeMatchedViewEntry(
        viewPool: MutableList<ViewBoundsEntry>,
        id: String,
        className: String,
        parsed: ElementBounds
    ) {
        val matchedIdx = viewPool.indexOfFirst {
            it.id == id && (it.className == null || it.className == className) &&
                it.left == parsed.left && it.top == parsed.top
        }
        if (matchedIdx >= 0) viewPool.removeAt(matchedIdx)
    }

    private fun consumeMatchingViewEntry(
        pool: MutableList<ViewBoundsEntry>,
        id: String,
        className: String,
        preferredSize: Pair<Int, Int>?
    ): ViewBoundsEntry? {
        val idx = listOfNotNull(
            preferredSize?.let { (w, h) -> pool.indexOfFirst { it.id == id && it.className == className && it.width == w && it.height == h }.takeIf { it >= 0 } },
            preferredSize?.let { (w, h) -> pool.indexOfFirst { it.id == id && it.width == w && it.height == h }.takeIf { it >= 0 } },
            pool.indexOfFirst { it.id == id && it.className == className }.takeIf { it >= 0 },
            pool.indexOfFirst { it.id == id }.takeIf { it >= 0 }
        ).firstOrNull() ?: return null
        return pool.removeAt(idx)
    }

    private fun resolveEditableFlag(obj: JsonObject, id: String, className: String): Boolean {
        SafeJson.boolOrNull(obj["is_editable"])?.let { return it }
        return className.contains("Edit", ignoreCase = true) ||
            className.contains("TextField", ignoreCase = true) ||
            id.contains("input", ignoreCase = true)
    }
}
