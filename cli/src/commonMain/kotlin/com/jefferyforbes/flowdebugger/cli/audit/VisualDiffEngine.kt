package com.jefferyforbes.flowdebugger.cli.audit

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator
import kotlinx.serialization.json.Json

/**
 * Portable KMP (JVM + Kotlin/Native) perceptual visual diff engine computing SSIM and
 * localized changed bounding-box regions via FFmpeg filters and pure-Kotlin grid clustering.
 */
internal object VisualDiffEngine {

    const val DEFAULT_SSIM_THRESHOLD: Double = 0.985
    private const val GRID_SIZE: Int = 64
    private const val BLOCK_SIZE: Int = 8
    private const val PIXEL_DIFF_THRESHOLD: Int = 12
    private val SSIM_ALL_REGEX = Regex("""All:(\d+(?:\.\d+)?)""")
    private val json = Json { encodeDefaults = true }

    fun compareImages(
        baselinePath: String,
        candidatePath: String,
        threshold: Double = DEFAULT_SSIM_THRESHOLD
    ): VisualDiffResult {
        if (!CliRuntime.fileExists(baselinePath)) {
            return errorResult(threshold, "Baseline image not found: '$baselinePath'")
        }
        if (!CliRuntime.fileExists(candidatePath)) {
            return errorResult(threshold, "Candidate image not found: '$candidatePath'")
        }
        val baseBytes = CliRuntime.readFileBytes(baselinePath)
        val candBytes = CliRuntime.readFileBytes(candidatePath)
        if (baseBytes != null && candBytes != null && baseBytes.contentEquals(candBytes)) {
            return VisualDiffResult(
                ssim = 1.0,
                changedPixelRatio = 0.0,
                passed = true,
                threshold = threshold
            )
        }
        val ffmpeg = ToolLocator.ffmpeg()
            ?: return errorResult(threshold, "FFmpeg not found on PATH; cannot compute SSIM visual diff.")

        val ssim = computeSsim(ffmpeg, baselinePath, candidatePath)
            ?: return errorResult(threshold, "Failed to parse SSIM output from FFmpeg.")
        val (changedRatio, regions) = computeDiffRegions(ffmpeg, baselinePath, candidatePath)
        return VisualDiffResult(
            ssim = ssim,
            changedPixelRatio = changedRatio,
            passed = ssim >= threshold,
            threshold = threshold,
            changedRegions = regions
        )
    }

    fun formatJson(result: VisualDiffResult): String =
        json.encodeToString(VisualDiffResult.serializer(), result)

    internal fun parseSsimAll(ffmpegOutput: String): Double? =
        SSIM_ALL_REGEX.find(ffmpegOutput)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.coerceIn(0.0, 1.0)

    internal fun extractChangedRegions(
        grayBytes: ByteArray,
        width: Int = GRID_SIZE,
        height: Int = GRID_SIZE
    ): Pair<Double, List<VisualDiffResult.DiffRegion>> {
        val totalPixels = width * height
        if (grayBytes.size < totalPixels || totalPixels <= 0) return 0.0 to emptyList()
        var changedPixels = 0
        for (i in 0 until totalPixels) {
            if ((grayBytes[i].toInt() and 0xFF) >= PIXEL_DIFF_THRESHOLD) changedPixels++
        }
        val ratio = changedPixels.toDouble() / totalPixels.toDouble()
        val regions = scanChangedBlocks(grayBytes, width, height)
        return ratio to regions
    }

    private fun scanChangedBlocks(
        grayBytes: ByteArray,
        width: Int,
        height: Int
    ): List<VisualDiffResult.DiffRegion> {
        val cols = (width / BLOCK_SIZE).coerceAtLeast(1)
        val rows = (height / BLOCK_SIZE).coerceAtLeast(1)
        val active = Array(rows) { BooleanArray(cols) }
        val blockMeans = Array(rows) { DoubleArray(cols) }
        for (br in 0 until rows) {
            for (bc in 0 until cols) {
                val mean = computeBlockMean(grayBytes, width, bc * BLOCK_SIZE, br * BLOCK_SIZE)
                blockMeans[br][bc] = mean
                active[br][bc] = mean >= PIXEL_DIFF_THRESHOLD.toDouble()
            }
        }
        return clusterActiveBlocks(active, blockMeans, cols, rows)
    }

    private fun computeBlockMean(grayBytes: ByteArray, stride: Int, startX: Int, startY: Int): Double {
        var sum = 0L
        for (dy in 0 until BLOCK_SIZE) {
            val rowOffset = (startY + dy) * stride + startX
            for (dx in 0 until BLOCK_SIZE) {
                sum += (grayBytes[rowOffset + dx].toInt() and 0xFF)
            }
        }
        return sum.toDouble() / (BLOCK_SIZE * BLOCK_SIZE).toDouble()
    }

    private fun clusterActiveBlocks(
        active: Array<BooleanArray>,
        means: Array<DoubleArray>,
        cols: Int,
        rows: Int
    ): List<VisualDiffResult.DiffRegion> {
        val visited = Array(rows) { BooleanArray(cols) }
        val regions = mutableListOf<VisualDiffResult.DiffRegion>()
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (!active[r][c] || visited[r][c]) continue
                regions += floodFillRegion(active, means, visited, r, c, cols, rows)
            }
        }
        return regions.sortedByDescending { it.meanDelta }
    }

    private fun floodFillRegion(
        active: Array<BooleanArray>,
        means: Array<DoubleArray>,
        visited: Array<BooleanArray>,
        startR: Int,
        startC: Int,
        cols: Int,
        rows: Int
    ): VisualDiffResult.DiffRegion {
        val queue = ArrayDeque<Pair<Int, Int>>()
        queue.addLast(startR to startC)
        visited[startR][startC] = true
        var minR = startR
        var maxR = startR
        var minC = startC
        var maxC = startC
        var deltaSum = 0.0
        var count = 0
        while (queue.isNotEmpty()) {
            val (cr, cc) = queue.removeFirst()
            minR = minOf(minR, cr)
            maxR = maxOf(maxR, cr)
            minC = minOf(minC, cc)
            maxC = maxOf(maxC, cc)
            deltaSum += means[cr][cc]
            count++
            enqueueNeighbors(active, visited, cr, cc, cols, rows, queue)
        }
        return VisualDiffResult.DiffRegion(
            xPct = minC.toDouble() / cols.toDouble(),
            yPct = minR.toDouble() / rows.toDouble(),
            widthPct = (maxC - minC + 1).toDouble() / cols.toDouble(),
            heightPct = (maxR - minR + 1).toDouble() / rows.toDouble(),
            meanDelta = if (count > 0) deltaSum / count else 0.0
        )
    }

    private fun enqueueNeighbors(
        active: Array<BooleanArray>,
        visited: Array<BooleanArray>,
        r: Int,
        c: Int,
        cols: Int,
        rows: Int,
        queue: ArrayDeque<Pair<Int, Int>>
    ) {
        val offsets = arrayOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)
        for ((dr, dc) in offsets) {
            val nr = r + dr
            val nc = c + dc
            if (nr in 0 until rows && nc in 0 until cols && active[nr][nc] && !visited[nr][nc]) {
                visited[nr][nc] = true
                queue.addLast(nr to nc)
            }
        }
    }

    private fun computeSsim(ffmpeg: String, baselinePath: String, candidatePath: String): Double? {
        val (rc, output) = CliRuntime.captureProcess(
            listOf(
                ffmpeg, "-hide_banner", "-nostats",
                "-i", baselinePath, "-i", candidatePath,
                "-lavfi", "[0:v][1:v]scale2ref[a][b];[a][b]ssim",
                "-f", "null", "-"
            ),
            mergeStderr = true
        )
        if (rc != 0) return null
        return parseSsimAll(output)
    }

    private fun computeDiffRegions(
        ffmpeg: String,
        baselinePath: String,
        candidatePath: String
    ): Pair<Double, List<VisualDiffResult.DiffRegion>> {
        val tmpDir = CliRuntime.createTempDir("/tmp", "fd_vdiff_")
        val rawPath = "$tmpDir/diff.gray"
        return try {
            val rc = CliRuntime.runProcess(
                listOf(
                    ffmpeg, "-y", "-hide_banner", "-loglevel", "error",
                    "-i", baselinePath, "-i", candidatePath,
                    "-lavfi", "[0:v]scale=$GRID_SIZE:$GRID_SIZE,format=gray[a];[1:v]scale=$GRID_SIZE:$GRID_SIZE,format=gray[b];[a][b]blend=all_mode=difference,format=gray",
                    "-frames:v", "1", "-f", "rawvideo", "-pix_fmt", "gray", rawPath
                ),
                mergeStderr = true
            )
            if (rc != 0) return 0.0 to emptyList()
            val bytes = CliRuntime.readFileBytes(rawPath) ?: return 0.0 to emptyList()
            extractChangedRegions(bytes, GRID_SIZE, GRID_SIZE)
        } finally {
            CliRuntime.removeDir(tmpDir)
        }
    }

    private fun errorResult(threshold: Double, message: String): VisualDiffResult = VisualDiffResult(
        ssim = 0.0,
        changedPixelRatio = 1.0,
        passed = false,
        threshold = threshold,
        error = message
    )
}
