package com.jefferyforbes.flowdebugger.cli.compare.render

import com.jefferyforbes.flowdebugger.cli.ffmpeg.DrawGraph
import com.jefferyforbes.flowdebugger.cli.ffmpeg.FfmpegImage

/** Draws the static header, phone frames and callout panel (port of create_base_canvas). */
object BaseCanvasRenderer {
    data class CanvasHeaderSpec(
        val title: String,
        val subtitle: String,
        val badgeText: String,
        val brandAccent: String,
        val beforeLabel: String,
        val afterLabel: String
    )

    fun render(outputDir: String, spec: CanvasHeaderSpec): Boolean {
        val g = DrawGraph("$outputDir/.text", "base")
        val white = "0xFFFFFF@1.0"
        val slate = "0x1E293B@1.0"
        val sky = "0x38BDF8@1.0"
        g.fill(0, 0, FfmpegImage.WIDTH, 76, "0x0B0F19@1.0")
        g.fill(0, 74, FfmpegImage.WIDTH, 3, spec.brandAccent)
        g.text(spec.title, 40, 22, 26, white, bold = true)
        g.text(spec.subtitle, 580, 27, 18, "0x94A3B8@1.0")

        val badgeX = FfmpegImage.WIDTH - 340 - 40
        g.fill(badgeX, 20, 340, 36, slate)
        g.outline(badgeX, 20, 340, 36, sky, 1)
        g.text(spec.badgeText, badgeX + 16, 28, 14, sky, bold = true)

        val phoneW = 506
        val phoneH = 900
        val phoneY = 152
        val leftX = 50
        val rightX = 596
        g.fill(leftX, 98, phoneW, 44, slate)
        g.outline(leftX, 98, phoneW, 44, "0x475569@1.0", 1)
        g.text(spec.beforeLabel, leftX + 130, 109, 17, "0xE2E8F0@1.0", bold = true)
        g.fill(leftX - 3, phoneY - 3, phoneW + 6, phoneH + 6, "0x000000@1.0")
        g.outline(leftX - 3, phoneY - 3, phoneW + 6, phoneH + 6, "0x334155@1.0", 3)

        g.fill(rightX, 98, phoneW, 44, spec.brandAccent)
        g.outline(rightX, 98, phoneW, 44, sky, 2)
        g.text(spec.afterLabel, rightX + 120, 109, 17, white, bold = true)
        g.fill(rightX - 3, phoneY - 3, phoneW + 6, phoneH + 6, "0x000000@1.0")
        g.outline(rightX - 3, phoneY - 3, phoneW + 6, phoneH + 6, spec.brandAccent, 3)

        g.fill(1142, 98, 728, 954, "0x111827@0.96")
        g.outline(1142, 98, 728, 954, "0x1F2937@1.0", 2)
        return try {
            FfmpegImage.render(g, "0x0F172A@1.0", "$outputDir/base_canvas.png")
        } finally {
            g.cleanup()
        }
    }
}
