package com.jefferyforbes.flowdebugger.cli.compare.record

/** Chunked screenrecord archive (<=170s per chunk; Android caps at 180s). */
internal object ScreenRecorder {
    private const val MAX_CHUNK = 170

    fun record(adb: Adb, mode: String, totalSeconds: Int, outDir: String, onStart: () -> Unit) {
        var remaining = totalSeconds.coerceAtLeast(1)
        var n = 0
        var started = false
        while (remaining > 0) {
            val chunk = minOf(remaining, MAX_CHUNK)
            val remote = "/sdcard/${mode}_raw_$n.mp4"
            adb.run("shell", "rm", "-f", remote)
            val pid = adb.spawn("shell", "screenrecord", "--time-limit", chunk.toString(), "--bit-rate", "8000000", remote)
            if (!started) { Proc.sleepMs(2000); onStart(); started = true }
            Proc.await(pid)
            val local = "$outDir/${mode}_raw_$n.mp4"
            adb.run("pull", remote, local)
            adb.run("shell", "rm", "-f", remote)
            println("Saved raw recording chunk $local")
            remaining -= chunk
            n++
        }
    }
}
