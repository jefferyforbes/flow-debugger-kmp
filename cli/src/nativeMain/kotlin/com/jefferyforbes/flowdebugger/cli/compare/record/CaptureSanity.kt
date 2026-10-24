package com.jefferyforbes.flowdebugger.cli.compare.record

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.fflush
import platform.posix.fputs
import platform.posix.stderr

/** Non-fatal warning for suspiciously small (near-uniform) captures. */
@OptIn(ExperimentalForeignApi::class)
internal object CaptureSanity {
    const val MIN_BYTES = 25_000

    fun isSuspicious(sizeBytes: Int): Boolean = sizeBytes < MIN_BYTES

    fun check(png: String) {
        val size = Proc.readBytes(png)?.size ?: 0
        if (isSuspicious(size)) {
            fputs("[!] Warning: $png is only $size bytes; likely a black frame (FLAG_SECURE app or locked/screen-off device).\n", stderr)
            fflush(stderr)
        }
    }
}
