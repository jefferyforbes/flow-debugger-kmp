package com.jefferyforbes.flowdebugger.cli.capture

import com.jefferyforbes.flowdebugger.cli.compare.evidence.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator
import com.jefferyforbes.flowdebugger.cli.compare.render.DrawGraph
import com.jefferyforbes.flowdebugger.cli.compare.render.FfmpegColor
import com.jefferyforbes.flowdebugger.cli.compare.render.TextWrap

/**
 * Renders custom banner, highlight boxes, and callout cards directly onto a captured screenshot PNG
 * using FFmpeg `drawbox` and `drawtext` filters.
 */
object CaptureAnnotationRenderer {

    private const val DEFAULT_WIDTH = 1080
    private const val DEFAULT_HEIGHT = 1920

    fun renderOntoImage(
        imagePath: String,
        spec: CaptureAnnotationSpec
    ): Boolean {
        if (!spec.hasAnnotations()) return true
        val ffmpeg = ToolLocator.ffmpeg() ?: return false
        val (imgW, imgH) = probeDimensions(imagePath)
        val parentDir = imagePath.substringBeforeLast('/', ".").ifEmpty { "." }
        val textDir = "$parentDir/.flow_debugger_text"
        val graph = buildGraph(spec, imgW, imgH, textDir)
        val filterStr = graph.build()
        if (filterStr == "null") return true

        val tempOut = "$imagePath.annotated.png"
        val argv = listOf(
            ffmpeg, "-y", "-v", "error",
            "-i", imagePath,
            "-vf", filterStr,
            "-frames:v", "1", tempOut
        )
        val res = ArgvProcess.run(argv)
        if (!res.ok) return false
        return replaceImageFile(tempOut, imagePath)
    }

    internal fun buildGraph(
        spec: CaptureAnnotationSpec,
        imageWidth: Int,
        imageHeight: Int,
        textDir: String,
        prefix: String = "cap"
    ): DrawGraph {
        val g = DrawGraph(textDir, prefix)
        spec.banner?.let { drawBanner(g, it, imageWidth, imageHeight) }
        spec.highlights.forEach { drawHighlight(g, it, imageWidth, imageHeight) }
        drawCalloutStack(g, spec.callouts, spec.banner, imageWidth, imageHeight)
        return g
    }

    private fun drawBanner(
        g: DrawGraph,
        banner: CaptureBanner,
        imageWidth: Int,
        imageHeight: Int
    ) {
        val subtitleText = banner.subtitle?.takeIf { it.isNotBlank() }
        val barHeight = if (subtitleText != null) 108 else 78
        val topY = if (banner.position == "bottom") (imageHeight - barHeight).coerceAtLeast(0) else 0
        val accent = FfmpegColor.parseToFfmpegColor(banner.accentColor, "#003ADC")

        drawBannerBackground(g, banner.position, topY, imageWidth, barHeight, accent)
        val textX = drawBannerTagIfPresent(g, banner.tag, topY)
        val titleY = if (subtitleText != null) topY + 18 else topY + 24
        g.text(banner.title, textX, titleY, 26, "0xFFFFFF@1.0", bold = true)
        if (subtitleText != null) {
            g.text(subtitleText, textX, topY + 56, 17, "0x94A3B8@1.0")
        }
        drawBannerBadgeIfPresent(g, banner.badge, topY, textX, imageWidth, accent)
    }

    private fun drawBannerBackground(
        g: DrawGraph,
        position: String,
        topY: Int,
        imageWidth: Int,
        barHeight: Int,
        accent: String
    ) {
        g.fill(0, topY, imageWidth, barHeight, "0x0B0F19@0.92")
        val stripeY = if (position == "bottom") topY else topY + barHeight - 4
        g.fill(0, stripeY, imageWidth, 4, accent)
    }

    private fun drawBannerTagIfPresent(g: DrawGraph, tag: String?, topY: Int): Int {
        val cleanTag = tag?.takeIf { it.isNotBlank() } ?: return 28
        val tagW = (cleanTag.length * 10 + 24).coerceAtLeast(84)
        g.fill(28, topY + 20, tagW, 32, "0x1E293B@1.0")
        g.outline(28, topY + 20, tagW, 32, "0x38BDF8@1.0", 2)
        g.text(cleanTag, 40, topY + 28, 15, "0x38BDF8@1.0", bold = true)
        return 28 + tagW + 18
    }

    private fun drawBannerBadgeIfPresent(
        g: DrawGraph,
        badge: String?,
        topY: Int,
        textX: Int,
        imageWidth: Int,
        accent: String
    ) {
        val cleanBadge = badge?.takeIf { it.isNotBlank() } ?: return
        val badgeW = (cleanBadge.length * 10 + 28).coerceAtLeast(100)
        val badgeX = (imageWidth - badgeW - 28).coerceAtLeast(textX + 120)
        g.fill(badgeX, topY + 20, badgeW, 36, accent)
        g.outline(badgeX, topY + 20, badgeW, 36, "0x38BDF8@1.0", 1)
        g.text(cleanBadge, badgeX + 14, topY + 29, 15, "0xFFFFFF@1.0", bold = true)
    }

    private fun drawHighlight(
        g: DrawGraph,
        hl: CaptureHighlight,
        imageWidth: Int,
        imageHeight: Int
    ) {
        val coords = hl.box ?: return
        if (coords.size != 4) return
        val x1 = coords[0].coerceIn(0, imageWidth)
        val y1 = coords[1].coerceIn(0, imageHeight)
        val x2 = coords[2].coerceIn(x1 + 1, imageWidth)
        val y2 = coords[3].coerceIn(y1 + 1, imageHeight)

        val color = FfmpegColor.parseToFfmpegColor(hl.color, "#38BDF8")
        val fillColor = FfmpegColor.parseToFfmpegColor(
            hl.color.removePrefix("#").take(6).let { "#${it}26" },
            "#38BDF826"
        )
        g.fill(x1, y1, x2 - x1, y2 - y1, fillColor)
        g.outline((x1 - 2).coerceAtLeast(0), (y1 - 2).coerceAtLeast(0), x2 - x1 + 4, y2 - y1 + 4, color, 4)

        if (hl.label.isEmpty()) return
        drawHighlightChip(g, hl.label, hl.chipPos, x1, y1, y2, imageWidth, imageHeight, color)
    }

    private fun drawHighlightChip(
        g: DrawGraph,
        label: String,
        chipPos: String,
        x1: Int,
        y1: Int,
        y2: Int,
        imageWidth: Int,
        imageHeight: Int,
        color: String
    ) {
        val chipW = (label.length * 10 + 28).coerceAtMost(imageWidth - 16)
        val chipH = 34
        val chipX = (x1 + 4).coerceIn(8, (imageWidth - chipW - 8).coerceAtLeast(8))
        val chipY = if (chipPos == "bottom") {
            (y2 + 8).coerceAtMost((imageHeight - chipH - 8).coerceAtLeast(8))
        } else {
            (y1 - chipH - 6).coerceAtLeast(8)
        }
        g.fill(chipX, chipY, chipW, chipH, "0x0F172A@0.94")
        g.outline(chipX, chipY, chipW, chipH, color, 2)
        g.text(label, chipX + 12, chipY + 8, 16, color, bold = true)
    }

    private fun drawCalloutStack(
        g: DrawGraph,
        callouts: List<CaptureCallout>,
        banner: CaptureBanner?,
        imageWidth: Int,
        imageHeight: Int
    ) {
        if (callouts.isEmpty()) return
        val margin = 24
        val cardWidth = (imageWidth - margin * 2).coerceIn(280, 680)
        val cardX = (imageWidth - cardWidth - margin).coerceAtLeast(margin)
        val cardHeight = 136
        val bottomReserved = if (banner?.position == "bottom") 124 else 28
        var currentBottom = imageHeight - bottomReserved

        for (callout in callouts.asReversed()) {
            val topY = currentBottom - cardHeight
            if (topY < 24) break
            drawSingleCallout(g, callout, cardX, topY, cardWidth, cardHeight)
            currentBottom = topY - 16
        }
    }

    private fun drawSingleCallout(
        g: DrawGraph,
        callout: CaptureCallout,
        cardX: Int,
        topY: Int,
        cardWidth: Int,
        cardHeight: Int
    ) {
        g.fill(cardX, topY, cardWidth, cardHeight, "0x0F172A@0.92")
        g.outline(cardX, topY, cardWidth, cardHeight, "0x334155@1.0", 2)
        g.text(callout.title, cardX + 20, topY + 16, 19, "0xF1F5F9@1.0", bold = true)

        val badgeW = (callout.badge.length * 9 + 22).coerceAtLeast(64)
        val badgeX = cardX + cardWidth - badgeW - 18
        val badgeColor = FfmpegColor.parseToFfmpegColor(callout.badgeColor, "#003ADC")
        g.fill(badgeX, topY + 14, badgeW, 26, badgeColor)
        g.text(callout.badge, badgeX + 11, topY + 19, 13, "0xFFFFFF@1.0", bold = true)

        val wrapCols = ((cardWidth - 40) / 9).coerceIn(32, 64)
        var lineY = topY + 52
        for (line in TextWrap.wrap(callout.desc, width = wrapCols, maxLines = 3)) {
            g.text(line, cardX + 20, lineY, 15, "0xCBD5E1@1.0")
            lineY += 24
        }
    }

    private fun probeDimensions(imagePath: String): Pair<Int, Int> {
        val ffprobe = ToolLocator.ffprobe() ?: return DEFAULT_WIDTH to DEFAULT_HEIGHT
        val res = ArgvProcess.run(
            listOf(
                ffprobe, "-v", "error", "-select_streams", "v:0",
                "-show_entries", "stream=width,height",
                "-of", "default=noprint_wrappers=1", imagePath
            )
        )
        if (!res.ok) return DEFAULT_WIDTH to DEFAULT_HEIGHT
        val kv = res.output.lines()
            .mapNotNull { line -> line.split("=", limit = 2).takeIf { it.size == 2 } }
            .associate { it[0].trim() to it[1].trim() }
        val w = kv["width"]?.toIntOrNull()?.takeIf { it > 0 } ?: DEFAULT_WIDTH
        val h = kv["height"]?.toIntOrNull()?.takeIf { it > 0 } ?: DEFAULT_HEIGHT
        return w to h
    }

    private fun replaceImageFile(tempPath: String, targetPath: String): Boolean {
        if (!CompareFiles.fileExists(tempPath)) return false
        platform.posix.remove(targetPath)
        return platform.posix.rename(tempPath, targetPath) == 0
    }
}
