package com.jefferyforbes.flowdebugger.cli.compare.compose

import com.jefferyforbes.flowdebugger.cli.compare.evidence.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator

/** Extracts midpoint and transition-boundary diagnostic frames from the composite video. */
object FrameExtractor {
    fun extractAll(mp4: String, dir: String, stepCount: Int, stepDuration: Double) {
        for (step in 0 until stepCount) {
            extract(mp4, (step + 0.5) * stepDuration, "$dir/frame_step_${step}_midpoint.png")
        }
        for (step in 1 until stepCount) {
            val boundary = step * stepDuration
            extract(mp4, boundary - 0.2, "$dir/boundary_step_${step}_pre.png")
            extract(mp4, boundary + 0.2, "$dir/boundary_step_${step}_post.png")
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
