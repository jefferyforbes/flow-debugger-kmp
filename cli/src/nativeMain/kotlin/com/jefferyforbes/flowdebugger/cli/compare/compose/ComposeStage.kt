package com.jefferyforbes.flowdebugger.cli.compare.compose

import com.jefferyforbes.flowdebugger.cli.compare.CompareSpec
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Compose stage: ffmpeg side-by-side synthesis, ffprobe verification, diagnostic frames. */
internal object ComposeStage {
    fun run(spec: CompareSpec) {
        val dir = spec.outputDir
        val ffmpeg = ToolLocator.ffmpeg() ?: error("ffmpeg not found on PATH or /opt/homebrew/bin")
        val before = spec.raw["before_mp4"]?.jsonPrimitive?.contentOrNull ?: "$dir/journey_baseline.mp4"
        val after = spec.raw["after_mp4"]?.jsonPrimitive?.contentOrNull ?: "$dir/journey_refreshed.mp4"
        val out = spec.raw["output_mp4"]?.jsonPrimitive?.contentOrNull ?: "$dir/ui_comparison.mp4"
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
