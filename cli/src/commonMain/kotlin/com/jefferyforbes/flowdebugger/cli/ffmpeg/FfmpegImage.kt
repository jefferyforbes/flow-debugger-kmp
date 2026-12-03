package com.jefferyforbes.flowdebugger.cli.ffmpeg

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.platform.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator

/** Renders a single 1920x1080 PNG by applying a drawbox/drawtext graph to a lavfi color source. */
object FfmpegImage {
    const val WIDTH = 1920
    const val HEIGHT = 1080

    /** [background] is an ffmpeg color, e.g. "0x0F172A@1.0" or "black@0.0" for transparent. */
    fun render(graph: DrawGraph, background: String, outPath: String): Boolean {
        val ffmpeg = ToolLocator.ffmpeg() ?: return false
        val safeBackground = FfmpegColor.sanitizeFfmpegColorExpr(background, "0x000000@1.0")
        val argv = listOf(
            ffmpeg, "-y", "-v", "error",
            "-f", "lavfi", "-i", "color=c=$safeBackground:s=${WIDTH}x$HEIGHT:d=1,format=rgba",
            "-vf", graph.build(),
            "-frames:v", "1", outPath,
        )
        val res = ArgvProcess.run(argv)
        if (!res.ok) CliRuntime.printStderr("[-] ffmpeg failed for $outPath: ${res.output.take(300)}")
        return res.ok
    }
}
