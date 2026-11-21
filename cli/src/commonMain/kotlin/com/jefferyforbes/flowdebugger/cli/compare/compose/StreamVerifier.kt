package com.jefferyforbes.flowdebugger.cli.compare.compose

import com.jefferyforbes.flowdebugger.cli.compare.evidence.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator

/** ffprobe verification of duration, resolution and frame count. */
object StreamVerifier {
    fun verify(mp4: String, expectedDuration: Double): Boolean {
        val ffprobe = ToolLocator.ffprobe() ?: return fail("ffprobe not found")
        val res = ArgvProcess.run(
            listOf(
                ffprobe, "-v", "error", "-count_frames", "-select_streams", "v:0",
                "-show_entries", "stream=width,height,nb_read_frames:format=duration",
                "-of", "default=noprint_wrappers=1", mp4,
            ),
        )
        println(res.output.trim())
        if (!res.ok) return fail("ffprobe failed")
        val kv = res.output.lines().mapNotNull { l -> l.split("=", limit = 2).takeIf { it.size == 2 } }.associate { it[0] to it[1] }
        val duration = kv["duration"]?.toDoubleOrNull() ?: return fail("missing duration")
        val frames = kv["nb_read_frames"]?.toIntOrNull() ?: return fail("missing nb_frames")
        val dimsOk = kv["width"] == "1920" && kv["height"] == "1080"
        val durOk = kotlin.math.abs(duration - expectedDuration) <= 0.5
        val framesOk = frames >= (expectedDuration * 25).toInt()
        println("verify: duration=$duration (expected $expectedDuration) resolution=${kv["width"]}x${kv["height"]} nb_frames=$frames")
        return (dimsOk && durOk && framesOk) || fail("verification mismatch (dims=$dimsOk duration=$durOk frames=$framesOk)")
    }

    private fun fail(msg: String): Boolean {
        println("[-] $msg")
        return false
    }
}
