package com.jefferyforbes.flowdebugger.cli.capture

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.HostOs
import com.jefferyforbes.flowdebugger.cli.platform.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator
import com.jefferyforbes.flowdebugger.cli.ffmpeg.DrawGraph
import com.jefferyforbes.flowdebugger.cli.ffmpeg.FfmpegColor
import com.jefferyforbes.flowdebugger.cli.ffmpeg.TextWrap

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
        if (isInvalidImagePath(imagePath)) return false
        val ffmpeg = ToolLocator.ffmpeg() ?: return false
        val (imgW, imgH) = probeDimensions(imagePath)
        val (workRoot, fileName) = resolveWorkRootAndFileName(imagePath)
        return executeAnnotationRender(ffmpeg, imagePath, workRoot, fileName, spec, ImageSize(imgW, imgH))
    }

    private fun isInvalidImagePath(imagePath: String): Boolean =
        imagePath.isBlank() || imagePath.endsWith('/') || imagePath.endsWith('\\')

    private fun resolveWorkRootAndFileName(imagePath: String): Pair<String, String> {
        val parentDir = CliPlatformUtils.resolveParentDir(imagePath)
        val fileName = if (CliRuntime.hostOs == HostOs.WINDOWS) {
            imagePath.substringAfterLast('/').substringAfterLast('\\')
        } else {
            imagePath.substringAfterLast('/')
        }
        val workRoot = if (parentDir == "." || parentDir.isEmpty()) "." else parentDir
        return workRoot to fileName
    }

    private fun executeAnnotationRender(
        ffmpeg: String,
        imagePath: String,
        workRoot: String,
        fileName: String,
        spec: CaptureAnnotationSpec,
        size: ImageSize
    ): Boolean {
        var workTempDir: String? = null
        var tempOut: String? = null
        var textDir: String? = null
        var graph: DrawGraph? = null
        try {
            val allocatedWorkDir = CliRuntime.createTempDir(workRoot, ".fd_annotate_")
            workTempDir = allocatedWorkDir
            val sep = if (allocatedWorkDir.endsWith("/") || allocatedWorkDir.endsWith("\\")) "" else "/"
            val allocatedTempOut = "$allocatedWorkDir$sep$fileName.annotated.png"
            tempOut = allocatedTempOut
            val allocatedTextDir = DrawGraph.allocateTempTextDir("flow_debugger_text_")
            textDir = allocatedTextDir
            val createdGraph = DrawGraph(allocatedTextDir, "cap")
            graph = createdGraph
            populateGraph(createdGraph, spec, GraphBuildContext(size.width, size.height, allocatedTextDir))
            val filterStr = createdGraph.build()
            if (filterStr == "null") return true
            val argv = listOf(ffmpeg, "-y", "-v", "error", "-i", imagePath, "-vf", filterStr, "-frames:v", "1", allocatedTempOut)
            if (!ArgvProcess.run(argv).ok) return false
            return replaceImageFile(allocatedTempOut, imagePath)
        } finally {
            graph?.cleanup()
            tempOut?.let { CliRuntime.removeFile(it) }
            workTempDir?.let { CliRuntime.removeDir(it) }
            textDir?.let { CliRuntime.removeDir(it) }
        }
    }

    private data class ImageSize(val width: Int, val height: Int)

    internal data class GraphBuildContext(
        val width: Int,
        val height: Int,
        val textDir: String,
        val prefix: String = "cap"
    )

    private data class BoxRect(val x1: Int, val y1: Int, val x2: Int, val y2: Int) {
        val width: Int get() = x2 - x1
        val height: Int get() = y2 - y1
    }

    internal fun buildGraph(
        spec: CaptureAnnotationSpec,
        context: GraphBuildContext
    ): DrawGraph {
        val g = DrawGraph(context.textDir, context.prefix)
        populateGraph(g, spec, context)
        return g
    }

    private fun populateGraph(
        g: DrawGraph,
        spec: CaptureAnnotationSpec,
        context: GraphBuildContext
    ) {
        val size = ImageSize(context.width, context.height)
        if (size.width <= 0 || size.height <= 0) return
        spec.banner?.let { drawBanner(g, it, size) }
        spec.highlights.forEach { drawHighlight(g, it, size) }
        drawCalloutStack(g, spec, size)
    }

    private fun drawBanner(
        g: DrawGraph,
        banner: CaptureBanner,
        size: ImageSize
    ) {
        val subtitleText = banner.subtitle?.takeIf { it.isNotBlank() }
        val barHeight = if (subtitleText != null) 108 else 78
        val topY = if (banner.position == "bottom") (size.height - barHeight).coerceAtLeast(0) else 0
        val accent = FfmpegColor.parseToFfmpegColor(banner.accentColor, "#003ADC")

        drawBannerBackground(g, banner.position, BoxRect(0, topY, size.width, topY + barHeight), accent)
        val textX = drawBannerTagIfPresent(g, banner.tag, topY)
        val titleY = if (subtitleText != null) topY + 18 else topY + 24
        g.text(banner.title, textX, titleY, 26, "0xFFFFFF@1.0", bold = true)
        if (subtitleText != null) {
            g.text(subtitleText, textX, topY + 56, 17, "0x94A3B8@1.0")
        }
        drawBannerBadgeIfPresent(g, banner.badge, BoxRect(textX, topY, size.width, topY + barHeight), accent)
    }

    private fun drawBannerBackground(
        g: DrawGraph,
        position: String,
        barBounds: BoxRect,
        accent: String
    ) {
        g.fill(0, barBounds.y1, barBounds.width, barBounds.height, "0x0B0F19@0.92")
        val stripeY = if (position == "bottom") barBounds.y1 else barBounds.y2 - 4
        g.fill(0, stripeY, barBounds.width, 4, accent)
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
        textAndBarBounds: BoxRect,
        accent: String
    ) {
        val cleanBadge = badge?.takeIf { it.isNotBlank() } ?: return
        val badgeW = (cleanBadge.length * 10 + 28).coerceAtLeast(100)
        val badgeX = (textAndBarBounds.x2 - badgeW - 28).coerceAtLeast(textAndBarBounds.x1 + 120)
        val topY = textAndBarBounds.y1
        g.fill(badgeX, topY + 20, badgeW, 36, accent)
        g.outline(badgeX, topY + 20, badgeW, 36, "0x38BDF8@1.0", 1)
        g.text(cleanBadge, badgeX + 14, topY + 29, 15, "0xFFFFFF@1.0", bold = true)
    }

    private fun drawHighlight(
        g: DrawGraph,
        hl: CaptureHighlight,
        size: ImageSize
    ) {
        val coords = hl.box ?: return
        if (coords.size != 4) return
        val rawX1 = coords[0]
        val rawY1 = coords[1]
        val rawX2 = coords[2]
        val rawY2 = coords[3]
        if (rawX2 <= rawX1 || rawY2 <= rawY1) return
        if (rawX2 <= 0 || rawX1 >= size.width || rawY2 <= 0 || rawY1 >= size.height) return

        val x1 = rawX1.coerceIn(0, size.width - 1)
        val y1 = rawY1.coerceIn(0, size.height - 1)
        val x2 = rawX2.coerceIn(x1 + 1, size.width)
        val y2 = rawY2.coerceIn(y1 + 1, size.height)
        val box = BoxRect(x1, y1, x2, y2)

        val color = FfmpegColor.parseToFfmpegColor(hl.color, "#38BDF8")
        val fillColor = FfmpegColor.withAlpha(hl.color, 0x26 / 255.0, "#38BDF8")
        g.fill(box.x1, box.y1, box.width, box.height, fillColor)
        g.outline((box.x1 - 2).coerceAtLeast(0), (box.y1 - 2).coerceAtLeast(0), box.width + 4, box.height + 4, color, 4)

        if (hl.label.isEmpty()) return
        drawHighlightChip(g, hl, box, size)
    }

    private fun drawHighlightChip(
        g: DrawGraph,
        hl: CaptureHighlight,
        box: BoxRect,
        size: ImageSize
    ) {
        val color = FfmpegColor.parseToFfmpegColor(hl.color, "#38BDF8")
        val chipW = (hl.label.length * 10 + 28).coerceAtMost(size.width - 16).coerceAtLeast(1)
        val chipH = 34
        val chipX = (box.x1 + 4).coerceIn(8, (size.width - chipW - 8).coerceAtLeast(8))
        val chipY = if (hl.chipPos == "bottom") {
            (box.y2 + 8).coerceAtMost((size.height - chipH - 8).coerceAtLeast(8))
        } else {
            (box.y1 - chipH - 6).coerceAtLeast(8)
        }
        g.fill(chipX, chipY, chipW, chipH, "0x0F172A@0.94")
        g.outline(chipX, chipY, chipW, chipH, color, 2)
        g.text(hl.label, chipX + 12, chipY + 8, 16, color, bold = true)
    }

    private fun drawCalloutStack(
        g: DrawGraph,
        spec: CaptureAnnotationSpec,
        size: ImageSize
    ) {
        if (spec.callouts.isEmpty()) return
        val margin = 24
        val cardWidth = minOf(680, (size.width - margin * 2).coerceAtLeast(1))
        val cardX = (size.width - cardWidth - margin).coerceAtLeast(margin)
        val cardHeight = 136
        val bottomReserved = if (spec.banner?.position == "bottom") 124 else 28
        var currentBottom = size.height - bottomReserved

        for (callout in spec.callouts.asReversed()) {
            val topY = currentBottom - cardHeight
            if (topY < 24) break
            drawSingleCallout(g, callout, BoxRect(cardX, topY, cardX + cardWidth, topY + cardHeight))
            currentBottom = topY - 16
        }
    }

    private fun drawSingleCallout(
        g: DrawGraph,
        callout: CaptureCallout,
        cardBounds: BoxRect
    ) {
        val cardX = cardBounds.x1
        val topY = cardBounds.y1
        val cardWidth = cardBounds.width
        val cardHeight = cardBounds.height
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
        return CliRuntime.renameFile(tempPath, targetPath)
    }
}
