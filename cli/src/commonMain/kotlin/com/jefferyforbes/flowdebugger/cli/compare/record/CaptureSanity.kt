package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.CliRuntime

/** Non-fatal warning for suspiciously small (near-uniform) captures. */
internal object CaptureSanity {
    const val MIN_BYTES = 25_000

    fun isSuspicious(sizeBytes: Int): Boolean = sizeBytes < MIN_BYTES

    fun check(png: String) {
        val size = CliRuntime.readFileBytes(png)?.size ?: 0
        if (isSuspicious(size)) {
            CliRuntime.printStderr("[!] Warning: $png is only $size bytes; likely a black frame (FLAG_SECURE app or locked/screen-off device).")
        }
    }
}
