package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.CliRuntime

/** Polls screencap until two consecutive frames are byte-identical (bounded). */
internal object StableCapture {
    private fun hash(b: ByteArray): Long {
        var h = -3750763034362895579L
        for (x in b) { h = h xor (x.toLong() and 0xff); h *= 1099511628211L }
        return h xor b.size.toLong()
    }

    fun capture(adb: Adb, outPng: String, intervalMs: Long = 300, maxAttempts: Int = 20): Boolean {
        var prev: Long? = null
        var lastOk = false
        repeat(maxAttempts) {
            lastOk = adb.runTo(outPng, "exec-out", "screencap", "-p") == 0
            val bytes = if (lastOk) CliRuntime.readFileBytes(outPng) else null
            if (bytes != null && bytes.isNotEmpty()) {
                val h = hash(bytes)
                if (h == prev) return true
                prev = h
            }
            CliRuntime.sleepMs(intervalMs)
        }
        return lastOk
    }
}
