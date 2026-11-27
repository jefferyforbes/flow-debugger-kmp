package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.CliRuntime

/** Polls screencap until two consecutive frames are byte-identical (bounded). */
internal object StableCapture {
    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47,
        0x0D, 0x0A, 0x1A, 0x0A
    )

    internal fun isValidPng(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.size < PNG_MAGIC.size) return false
        for (i in PNG_MAGIC.indices) {
            if (bytes[i] != PNG_MAGIC[i]) return false
        }
        return true
    }

    private fun hash(b: ByteArray): Long {
        var h = -3750763034362895579L
        for (x in b) { h = h xor (x.toLong() and 0xff); h *= 1099511628211L }
        return h xor b.size.toLong()
    }

    fun capture(adb: Adb, outPng: String, intervalMs: Long = 300, maxAttempts: Int = 20): Boolean {
        if (outPng.isBlank() || maxAttempts <= 0) return false
        val tmpPng = "$outPng.tmp"
        var prev: Long? = null
        var lastValid = false
        try {
            repeat(maxAttempts) { attempt ->
                CliRuntime.removeFile(tmpPng)
                val exitCode = adb.runTo(tmpPng, "exec-out", "screencap", "-p")
                val bytes = if (exitCode == 0) CliRuntime.readFileBytes(tmpPng) else null
                if (exitCode == 0 && isValidPng(bytes)) {
                    lastValid = true
                    val h = hash(bytes!!)
                    if (h == prev) {
                        return CliRuntime.renameFile(tmpPng, outPng)
                    }
                    prev = h
                } else {
                    lastValid = false
                    prev = null
                }
                if (attempt < maxAttempts - 1) {
                    CliRuntime.sleepMs(intervalMs)
                }
            }
            return if (lastValid) CliRuntime.renameFile(tmpPng, outPng) else false
        } finally {
            CliRuntime.removeFile(tmpPng)
        }
    }
}
