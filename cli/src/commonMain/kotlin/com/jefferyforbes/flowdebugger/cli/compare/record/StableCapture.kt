package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.AdbTransportError
import com.jefferyforbes.flowdebugger.cli.CliRuntime

/** Polls screencap until two consecutive frames are byte-identical (bounded). */
internal object StableCapture {
    internal var lastTransportError: AdbTransportError? = null
        private set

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

    internal fun isFlagSecureText(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.isEmpty() || isValidPng(bytes)) return false
        val preview = bytes.copyOfRange(0, minOf(bytes.size, 256)).decodeToString()
        return preview.contains("FLAG_SECURE", ignoreCase = true) ||
            preview.contains("Status: -1", ignoreCase = true)
    }

    private fun hash(b: ByteArray): Long {
        var h = -3750763034362895579L
        for (x in b) { h = h xor (x.toLong() and 0xff); h *= 1099511628211L }
        return h xor b.size.toLong()
    }

    fun capture(adb: Adb, outPng: String, intervalMs: Long = 300, maxAttempts: Int = 20): Boolean {
        if (outPng.isBlank() || maxAttempts <= 0) return false
        lastTransportError = null
        val tmpPng = "$outPng.tmp"
        var prev: Long? = null
        var lastValid = false
        try {
            repeat(maxAttempts) { attempt ->
                val frameHash = captureValidFrameHash(adb, tmpPng)
                if (lastTransportError is AdbTransportError.FlagSecureBlocked) return false
                if (frameHash != null && frameHash == prev) return CliRuntime.renameFile(tmpPng, outPng)
                lastValid = frameHash != null
                prev = frameHash
                if (attempt < maxAttempts - 1) CliRuntime.sleepMs(intervalMs)
            }
            return if (lastValid) CliRuntime.renameFile(tmpPng, outPng) else false
        } finally {
            CliRuntime.removeFile(tmpPng)
        }
    }

    private fun captureValidFrameHash(adb: Adb, tmpPng: String): Long? {
        CliRuntime.removeFile(tmpPng)
        val exitCode = adb.runTo(tmpPng, "exec-out", "screencap", "-p")
        val bytes = CliRuntime.readFileBytes(tmpPng)
        if (isFlagSecureText(bytes)) {
            lastTransportError = AdbTransportError.FlagSecureBlocked("screencap blocked by FLAG_SECURE")
            return null
        }
        if (exitCode != 0) return null
        return if (bytes != null && isValidPng(bytes)) hash(bytes) else null
    }
}
