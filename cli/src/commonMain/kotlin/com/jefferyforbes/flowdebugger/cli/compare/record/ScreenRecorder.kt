package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.compare.model.CompareSpec
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles

/** Chunked screenrecord archive (<=170s per chunk; Android caps at 180s). */
internal object ScreenRecorder {
    private const val MAX_CHUNK = 170

    fun record(
        adb: Adb,
        spec: CompareSpec,
        mode: String,
        onStart: () -> Unit
    ): List<String> {
        val totalSeconds = (spec.stepsCount * spec.stepDuration).toInt()
        val outDir = spec.outputDir
        val chunkFiles = mutableListOf<String>()
        var remaining = totalSeconds.coerceAtLeast(1)
        var n = 0
        var started = false
        while (remaining > 0) {
            val chunk = minOf(remaining, MAX_CHUNK)
            val remote = "/sdcard/${mode}_raw_$n.mp4"
            val escapedRemote = CliPlatformUtils.escapeAdbShellArg(remote)
            adb.run("shell", "rm", "-f", escapedRemote)
            val pid = adb.spawn("shell", "screenrecord", "--time-limit", chunk.toString(), "--bit-rate", "8000000", escapedRemote)
            if (pid <= 0) {
                println("[-] Warning: Failed to spawn screenrecord chunk $n on device")
                break
            }
            var completedNormally = false
            try {
                if (!started) {
                    CliRuntime.sleepMs(2000)
                    onStart()
                    started = true
                }
                completedNormally = true
            } finally {
                if (completedNormally) {
                    adb.await(pid)
                } else {
                    adb.killAndAwait(pid)
                    adb.run("shell", "pkill", "-INT", "screenrecord")
                }
            }
            val local = "$outDir/${mode}_raw_$n.mp4"
            val pullOk = adb.run("pull", remote, local) == 0 && CompareFiles.fileExists(local)
            adb.run("shell", "rm", "-f", escapedRemote)
            if (pullOk) {
                println("Saved raw recording chunk $local")
                chunkFiles += local
            } else {
                println("[-] Warning: Failed to pull recording chunk $remote to $local")
            }
            remaining -= chunk
            n++
        }
        return chunkFiles
    }
}
