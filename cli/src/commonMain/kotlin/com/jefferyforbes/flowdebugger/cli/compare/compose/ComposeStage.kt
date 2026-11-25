package com.jefferyforbes.flowdebugger.cli.compare.compose

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.compare.CompareSpec
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator

/** Compose stage: ffmpeg side-by-side synthesis, ffprobe verification, diagnostic frames. */
internal object ComposeStage {
    internal data class ComposePaths(
        val before: String,
        val after: String,
        val output: String
    )

    internal fun resolvePaths(spec: CompareSpec): ComposePaths {
        val dir = spec.outputDir
        return ComposePaths(
            before = SafeJson.strOrNull(spec.raw["before_mp4"]) ?: "$dir/journey_baseline.mp4",
            after = SafeJson.strOrNull(spec.raw["after_mp4"]) ?: "$dir/journey_refreshed.mp4",
            output = SafeJson.strOrNull(spec.raw["output_mp4"]) ?: "$dir/ui_comparison.mp4"
        )
    }

    fun run(spec: CompareSpec) {
        val dir = spec.outputDir
        val ffmpeg = ToolLocator.ffmpeg() ?: error("ffmpeg not found on PATH or /opt/homebrew/bin")
        val paths = resolvePaths(spec)
        val before = paths.before
        val after = paths.after
        val out = paths.output
        val steps = spec.stepsCount
        val overlays = (0 until steps).map { "$dir/overlay_step$it.png" }
        val inputs = listOf("$dir/base_canvas.png", before, after) + overlays
        inputs.firstOrNull { !CompareFiles.fileExists(it) }?.let { error("Required input not found: $it") }

        val total = steps * spec.stepDuration
        val argv = mutableListOf(ffmpeg, "-y", "-v", "error")
        inputs.forEach { argv += listOf("-i", it) }
        argv += listOf(
            "-filter_complex", ComposeFilter.build(steps, spec.stepDuration),
            "-map", "[outv]", "-c:v", "libx264", "-profile:v", "high", "-preset", "fast",
            "-crf", "18", "-pix_fmt", "yuv420p", "-t", "$total", out,
        )
        println("=== Composing side-by-side UI comparison video with ffmpeg ===")
        val res = ArgvProcess.run(argv)
        check(res.ok) { "ffmpeg compose failed: ${res.output.take(500)}" }
        println("Generated $out")
        check(StreamVerifier.verify(out, total)) { "ffprobe verification failed for $out" }
        FrameExtractor.extractAll(out, dir, steps, spec.stepDuration)
    }
}
