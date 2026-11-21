package com.jefferyforbes.flowdebugger.cli.compare.compose

import com.jefferyforbes.flowdebugger.cli.compare.evidence.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator

/** Extracts midpoint and transition-boundary diagnostic frames from the composite video. */
object FrameExtractor {
    fun extractAll(mp4: String, dir: String, stepCount: Int, stepDuration: Double) {
        require(stepCount >= 1) { "stepCount must be >= 1 (was $stepCount)" }
        require(stepDuration.isFinite() && stepDuration >= 0.2) {
            "stepDuration must be finite and >= 0.2 (was $stepDuration)"
        }
        val totalDuration = stepCount * stepDuration
        require(totalDuration.isFinite()) { "total duration must be finite (was $totalDuration)" }
        val delta = minOf(0.2, stepDuration * 0.25)
        for (step in 0 until stepCount) {
            val t = ((step + 0.5) * stepDuration).coerceIn(0.0, totalDuration)
            extract(mp4, t, "$dir/frame_step_${step}_midpoint.png")
        }
        for (step in 1 until stepCount) {
            val boundary = step * stepDuration
            val pre = (boundary - delta).coerceIn(0.0, totalDuration)
            val post = (boundary + delta).coerceIn(0.0, totalDuration)
            extract(mp4, pre, "$dir/boundary_step_${step}_pre.png")
            extract(mp4, post, "$dir/boundary_step_${step}_post.png")
        }
    }

    private fun extract(mp4: String, t: Double, out: String) {
        val ffmpeg = ToolLocator.ffmpeg() ?: return
        val res = ArgvProcess.run(
            listOf(ffmpeg, "-y", "-v", "error", "-ss", (kotlin.math.round(t * 100) / 100.0).toString(), "-i", mp4, "-vframes", "1", "-q:v", "2", out),
        )
        println(if (res.ok) "Extracted frame: $out" else "[-] frame extraction failed: $out")
    }
}
