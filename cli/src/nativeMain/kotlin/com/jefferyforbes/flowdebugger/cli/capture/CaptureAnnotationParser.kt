package com.jefferyforbes.flowdebugger.cli.capture

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Parses CLI inline annotation flags (`--banner`, `--highlight`, `--callout`) and JSON annotation
 * files (`--annotations <file.json>`) into a unified [CaptureAnnotationSpec].
 */
object CaptureAnnotationParser {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val COORD_BOX_REGEX = Regex("""^\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*$""")
    private val HEX_COLOR_REGEX = Regex("""^#?[0-9a-fA-F]{6}([0-9a-fA-F]{2})?$""")

    fun parseJsonSpec(rawJson: String): CaptureAnnotationSpec? {
        val root = runCatching { json.parseToJsonElement(rawJson.trim()).jsonObject }.getOrNull() ?: return null
        val banner = parseBannerFromJson(root)
        val highlights = root["highlights"]?.jsonArray?.mapNotNull { parseHighlightFromJson(it.jsonObject) }.orEmpty()
        val callouts = root["callouts"]?.jsonArray?.mapNotNull { parseCalloutFromJson(it.jsonObject) }.orEmpty()
        return CaptureAnnotationSpec(banner = banner, highlights = highlights, callouts = callouts)
    }

    private fun parseBannerFromJson(root: JsonObject): CaptureBanner? {
        val bannerObj = resolveBannerContainer(root) ?: return null
        val title = firstString(bannerObj, "title", "screen_name") ?: return null
        return CaptureBanner(
            title = title,
            subtitle = firstString(bannerObj, "subtitle", "screen_sub"),
            tag = firstString(bannerObj, "tag", "step_tag"),
            badge = firstString(bannerObj, "badge", "badge_text"),
            accentColor = firstString(bannerObj, "accent_color", "brand_accent") ?: "#003ADC",
            position = firstString(bannerObj, "position")?.lowercase() ?: "top"
        )
    }

    private fun resolveBannerContainer(root: JsonObject): JsonObject? {
        root["banner"]?.jsonObject?.let { return it }
        val hasBannerKeys = root.containsKey("screen_name") || root.containsKey("title") || root.containsKey("step_tag")
        return if (hasBannerKeys) root else null
    }

    private fun firstString(obj: JsonObject, vararg keys: String): String? {
        for (k in keys) {
            val v = obj[k]?.jsonPrimitive?.contentOrNull
            if (!v.isNullOrBlank()) return v
        }
        return null
    }

    private fun parseHighlightFromJson(obj: JsonObject): CaptureHighlight? {
        val box = obj["box"]?.jsonArray?.mapNotNull { it.jsonPrimitive.doubleOrNull?.toInt() }?.takeIf { it.size == 4 }
        val target = firstString(obj, "target", "id", "element")
        if (box == null && target == null) return null

        return CaptureHighlight(
            box = box,
            target = target,
            label = firstString(obj, "label").orEmpty(),
            color = firstString(obj, "color") ?: "#38BDF8",
            chipPos = firstString(obj, "chip_pos")?.lowercase() ?: "top"
        )
    }

    private fun parseCalloutFromJson(obj: JsonObject): CaptureCallout? {
        val title = firstString(obj, "title") ?: return null
        return CaptureCallout(
            title = title,
            badge = firstString(obj, "badge") ?: "NOTE",
            badgeColor = firstString(obj, "badge_color") ?: "#003ADC",
            desc = firstString(obj, "desc").orEmpty()
        )
    }

    fun parseInlineBanner(raw: String): CaptureBanner? {
        val parts = raw.split("|").map { it.trim() }.filter { it.isNotBlank() }
        if (parts.isEmpty()) return null
        return when (parts.size) {
            1 -> CaptureBanner(title = parts[0])
            2 -> CaptureBanner(title = parts[0], subtitle = parts[1])
            3 -> CaptureBanner(tag = parts[0], title = parts[1], subtitle = parts[2])
            else -> CaptureBanner(
                tag = parts[0],
                title = parts[1],
                subtitle = parts[2],
                badge = parts.drop(3).joinToString("|").trim().ifEmpty { null }
            )
        }
    }

    fun parseInlineHighlight(raw: String): CaptureHighlight? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val delimiter = if (trimmed.contains("|")) "|" else ":"
        val parts = trimmed.split(delimiter).map { it.trim() }.filter { it.isNotBlank() }
        val selector = parts.firstOrNull() ?: return null

        val box = parseCoordinateBox(selector)
        val target = if (box == null) selector else null
        val (label, color, chipPos) = parseHighlightModifiers(parts.drop(1))
        return CaptureHighlight(box = box, target = target, label = label, color = color, chipPos = chipPos)
    }

    private fun parseCoordinateBox(selector: String): List<Int>? {
        val match = COORD_BOX_REGEX.matchEntire(selector) ?: return null
        return match.groupValues.drop(1).mapNotNull { it.toIntOrNull() }.takeIf { it.size == 4 }
    }

    private fun parseHighlightModifiers(tokens: List<String>): Triple<String, String, String> {
        var label = ""
        var color = "#38BDF8"
        var chipPos = "top"
        for (token in tokens) {
            when {
                HEX_COLOR_REGEX.matches(token) -> color = normalizeHexColor(token)
                token.lowercase() in setOf("top", "bottom") -> chipPos = token.lowercase()
                label.isEmpty() -> label = token
                else -> label = "$label:$token"
            }
        }
        return Triple(label, color, chipPos)
    }

    fun parseInlineCallout(raw: String): CaptureCallout? {
        val parts = raw.split("|").map { it.trim() }.filter { it.isNotBlank() }
        if (parts.isEmpty()) return null
        return when (parts.size) {
            1 -> CaptureCallout(title = parts[0])
            2 -> CaptureCallout(title = parts[0], desc = parts[1])
            3 -> CaptureCallout(title = parts[0], badge = parts[1], desc = parts[2])
            else -> parseMultiPartCallout(parts)
        }
    }

    private fun parseMultiPartCallout(parts: List<String>): CaptureCallout {
        val badge = parts[1].ifEmpty { "NOTE" }
        val colorCandidate = parts[2]
        return if (HEX_COLOR_REGEX.matches(colorCandidate)) {
            CaptureCallout(
                title = parts[0],
                badge = badge,
                badgeColor = normalizeHexColor(colorCandidate),
                desc = parts.drop(3).joinToString(" | ")
            )
        } else {
            CaptureCallout(
                title = parts[0],
                badge = badge,
                desc = parts.drop(2).joinToString(" | ")
            )
        }
    }

    private fun normalizeHexColor(raw: String): String =
        if (raw.startsWith("#")) raw else "#$raw"

    fun merge(base: CaptureAnnotationSpec?, inlineSpec: CaptureAnnotationSpec): CaptureAnnotationSpec {
        if (base == null) return inlineSpec
        return CaptureAnnotationSpec(
            banner = inlineSpec.banner ?: base.banner,
            highlights = base.highlights + inlineSpec.highlights,
            callouts = base.callouts + inlineSpec.callouts
        )
    }
}
