package com.jefferyforbes.flowdebugger.cli.compare.render

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Draws one step's transparent overlay: badge, titles, callout cards, highlight boxes. */
object StepOverlayRenderer {
    private const val PANEL_X = 1142

    data class StepOverlayInput(
        val index: Int,
        val step: JsonObject,
        val evidenceLine: String? = null,
        val atlasFile: String? = null
    )

    fun render(
        outputDir: String,
        input: StepOverlayInput
    ): Boolean {
        val index = input.index
        val step = input.step
        val g = DrawGraph("$outputDir/.text", "overlay$index")
        var y = 126
        val tag = step["step_tag"]?.jsonPrimitive?.contentOrNull ?: "STEP ${index + 1}"
        g.fill(PANEL_X + 32, y, 138, 32, "0x1E293B@1.0")
        g.outline(PANEL_X + 32, y, 138, 32, "0x64748B@1.0", 1)
        g.text(tag, PANEL_X + 44, y + 7, 14, "0x94A3B8@1.0", bold = true)
        y += 44
        g.text(step["screen_name"]?.jsonPrimitive?.contentOrNull ?: "Journey Step ${index + 1}", PANEL_X + 32, y, 28, "0xFFFFFF@1.0", bold = true)
        y += 38
        val sub = step["screen_sub"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (sub.isNotEmpty()) {
            g.text(sub, PANEL_X + 32, y, 16, "0x94A3B8@1.0")
            y += 36
        }
        g.fill(PANEL_X + 32, y, 696, 1, "0x334155@1.0")
        y += 24

        val cards = mutableListOf<OverlayCard>()
        step["callouts"]?.jsonArray?.forEach {
            val c = it.jsonObject
            cards += OverlayCard(
                title = c["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                badge = c["badge"]?.jsonPrimitive?.contentOrNull ?: "POLISH",
                badgeColor = c["badge_color"]?.jsonPrimitive?.contentOrNull ?: "#003ADC",
                desc = c["desc"]?.jsonPrimitive?.contentOrNull.orEmpty()
            )
        }
        val evidenceDesc = listOfNotNull(input.evidenceLine, input.atlasFile?.let { "Source: $it" }).joinToString(" ")
        if (evidenceDesc.isNotEmpty()) cards += OverlayCard("Layout Evidence", "AUDIT", "#0F766E", evidenceDesc)

        for (card in cards) {
            if (y + 136 > 1052) break
            drawCard(g, y, card)
            y += 152
        }

        step["highlights"]?.jsonArray?.forEach { drawHighlight(g, it.jsonObject) }
        return FfmpegImage.render(g, "black@0.0", "$outputDir/overlay_step$index.png")
    }

    private data class OverlayCard(
        val title: String,
        val badge: String,
        val badgeColor: String,
        val desc: String
    )

    private fun drawCard(g: DrawGraph, top: Int, card: OverlayCard) {
        g.fill(PANEL_X + 32, top, 664, 136, "0x1E293B@0.70")
        g.outline(PANEL_X + 32, top, 664, 136, "0x334155@1.0", 1)
        g.text(card.title, PANEL_X + 52, top + 16, 18, "0xF1F5F9@1.0", bold = true)
        val bw = card.badge.length * 9 + 20
        val bx = 1818 - bw
        g.fill(bx, top + 14, bw, 24, FfmpegColor.parseToFfmpegColor(card.badgeColor, "#003ADC"))
        g.text(card.badge, bx + 10, top + 18, 12, "0xFFFFFF@1.0", bold = true)
        var ly = top + 48
        for (line in TextWrap.wrap(card.desc)) {
            g.text(line, PANEL_X + 52, ly, 15, "0xCBD5E1@1.0")
            ly += 24
        }
    }

    private fun drawHighlight(g: DrawGraph, hl: JsonObject) {
        val box = hl["box"]?.jsonArray?.mapNotNull { it.jsonPrimitive.doubleOrNull?.toInt() } ?: return
        if (box.size != 4) return
        val (x1, y1, x2, y2) = box
        val color = FfmpegColor.parseToFfmpegColor(hl["color"]?.jsonPrimitive?.contentOrNull, "#38BDF8")
        g.outline(x1 - 1, y1 - 1, x2 - x1 + 2, y2 - y1 + 2, color, 3)
        val label = hl["label"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (label.isEmpty()) return
        val lw = label.length * 9 + 22
        val chipY = if (hl["chip_pos"]?.jsonPrimitive?.contentOrNull == "bottom") y2 + 8 else maxOf(10, y1 - 34)
        g.fill(x1 + 12, chipY, lw, 28, "0x0F172A@0.94")
        g.outline(x1 + 12, chipY, lw, 28, color, 2)
        g.text(label, x1 + 22, chipY + 5, 13, color, bold = true)
    }
}
