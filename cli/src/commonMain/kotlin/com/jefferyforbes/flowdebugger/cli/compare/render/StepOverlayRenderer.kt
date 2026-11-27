package com.jefferyforbes.flowdebugger.cli.compare.render

import com.jefferyforbes.flowdebugger.cli.ffmpeg.DrawGraph
import com.jefferyforbes.flowdebugger.cli.ffmpeg.FfmpegColor
import com.jefferyforbes.flowdebugger.cli.ffmpeg.FfmpegImage
import com.jefferyforbes.flowdebugger.cli.ffmpeg.TextWrap
import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlinx.serialization.json.JsonObject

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
        var graph: DrawGraph? = null
        return try {
            val created = buildGraph(outputDir, input)
            graph = created
            FfmpegImage.render(created, "black@0.0", "$outputDir/overlay_step${input.index}.png")
        } finally {
            graph?.cleanup()
        }
    }

    internal fun buildGraph(
        outputDir: String,
        input: StepOverlayInput
    ): DrawGraph {
        val index = input.index
        val step = input.step
        val g = DrawGraph("$outputDir/.text", "overlay$index")
        var y = 126
        val tag = SafeJson.strOrNull(step["step_tag"]) ?: "STEP ${index + 1}"
        g.fill(PANEL_X + 32, y, 138, 32, "0x1E293B@1.0")
        g.outline(PANEL_X + 32, y, 138, 32, "0x64748B@1.0", 1)
        g.text(tag, PANEL_X + 44, y + 7, 14, "0x94A3B8@1.0", bold = true)
        y += 44
        g.text(SafeJson.strOrNull(step["screen_name"]) ?: "Journey Step ${index + 1}", PANEL_X + 32, y, 28, "0xFFFFFF@1.0", bold = true)
        y += 38
        val sub = SafeJson.strOrNull(step["screen_sub"]).orEmpty()
        if (sub.isNotEmpty()) {
            g.text(sub, PANEL_X + 32, y, 16, "0x94A3B8@1.0")
            y += 36
        }
        g.fill(PANEL_X + 32, y, 696, 1, "0x334155@1.0")
        y += 24

        val cards = mutableListOf<OverlayCard>()
        SafeJson.arrayOrNull(step["callouts"])?.forEach { item ->
            val c = SafeJson.objOrNull(item) ?: return@forEach
            cards += OverlayCard(
                title = SafeJson.strOrNull(c["title"]).orEmpty(),
                badge = SafeJson.strOrNull(c["badge"]) ?: "POLISH",
                badgeColor = SafeJson.strOrNull(c["badge_color"]) ?: "#003ADC",
                desc = SafeJson.strOrNull(c["desc"]).orEmpty()
            )
        }
        val evidenceDesc = listOfNotNull(input.evidenceLine, input.atlasFile?.let { "Source: $it" }).joinToString(" ")
        if (evidenceDesc.isNotEmpty()) cards += OverlayCard("Layout Evidence", "AUDIT", "#0F766E", evidenceDesc)

        for (card in cards) {
            if (y + 136 > 1052) break
            drawCard(g, y, card)
            y += 152
        }

        SafeJson.arrayOrNull(step["highlights"])?.forEach { item ->
            SafeJson.objOrNull(item)?.let { drawHighlight(g, it) }
        }
        return g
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
        val boxArr = SafeJson.arrayOrNull(hl["box"]) ?: return
        if (boxArr.size != 4) return
        val box = boxArr.mapNotNull { SafeJson.numberToIntOrNull(it) }
        if (box.size != 4) return
        val (rawX1, rawY1, rawX2, rawY2) = box
        if (rawX2 <= rawX1 || rawY2 <= rawY1) return
        if (rawX2 <= 0 || rawX1 >= FfmpegImage.WIDTH || rawY2 <= 0 || rawY1 >= FfmpegImage.HEIGHT) return

        val x1 = rawX1.coerceIn(0, FfmpegImage.WIDTH - 1)
        val y1 = rawY1.coerceIn(0, FfmpegImage.HEIGHT - 1)
        val x2 = rawX2.coerceIn(x1 + 1, FfmpegImage.WIDTH)
        val y2 = rawY2.coerceIn(y1 + 1, FfmpegImage.HEIGHT)

        val color = FfmpegColor.parseToFfmpegColor(SafeJson.strOrNull(hl["color"]), "#38BDF8")
        val outlineX = (x1 - 1).coerceAtLeast(0)
        val outlineY = (y1 - 1).coerceAtLeast(0)
        val outlineW = ((x2 + 1).coerceAtMost(FfmpegImage.WIDTH) - outlineX).coerceAtLeast(1)
        val outlineH = ((y2 + 1).coerceAtMost(FfmpegImage.HEIGHT) - outlineY).coerceAtLeast(1)
        g.outline(outlineX, outlineY, outlineW, outlineH, color, 3)

        val label = SafeJson.strOrNull(hl["label"]).orEmpty()
        if (label.isEmpty()) return
        val chipW = (label.length * 9 + 22).coerceIn(1, FfmpegImage.WIDTH)
        val chipX = (x1 + 12).coerceIn(0, FfmpegImage.WIDTH - chipW)
        val rawChipY = if (SafeJson.strOrNull(hl["chip_pos"]) == "bottom") y2 + 8 else maxOf(10, y1 - 34)
        val chipY = rawChipY.coerceIn(0, FfmpegImage.HEIGHT - 28)
        g.fill(chipX, chipY, chipW, 28, "0x0F172A@0.94")
        g.outline(chipX, chipY, chipW, 28, color, 2)
        g.text(label, chipX + 10, chipY + 5, 13, color, bold = true)
    }
}
