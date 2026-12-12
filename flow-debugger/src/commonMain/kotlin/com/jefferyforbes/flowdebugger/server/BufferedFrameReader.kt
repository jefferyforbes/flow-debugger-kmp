package com.jefferyforbes.flowdebugger.server

import kotlin.math.min

/**
 * Per-connection byte stream buffer preserving coalesced or pipelined trailing bytes
 * across sequential HTTP/1.1 keep-alive frames on the same TCP socket.
 */
internal class BufferedFrameReader(
    private val readUnderlying: (ByteArray) -> Int
) {
    private var stash: ByteArray = ByteArray(0)
    private var stashOffset: Int = 0
    private var stashLimit: Int = 0

    var sawBytesInCurrentFrame: Boolean = false
        private set

    fun beginFrame() {
        sawBytesInCurrentFrame = false
    }

    fun hasBufferedBytes(): Boolean = stashOffset < stashLimit

    fun read(dest: ByteArray): Int {
        if (dest.isEmpty()) return 0
        if (stashOffset < stashLimit) {
            val count = min(dest.size, stashLimit - stashOffset)
            stash.copyInto(dest, destinationOffset = 0, startIndex = stashOffset, endIndex = stashOffset + count)
            stashOffset += count
            if (stashOffset >= stashLimit) {
                stashOffset = 0
                stashLimit = 0
            }
            sawBytesInCurrentFrame = true
            return count
        }
        val readCount = readUnderlying(dest)
        if (readCount > 0) {
            sawBytesInCurrentFrame = true
        }
        return readCount
    }

    fun unread(extra: ByteArray, startIndex: Int = 0, endIndex: Int = extra.size) {
        val extraLen = endIndex - startIndex
        if (extraLen <= 0) return
        val remaining = stashLimit - stashOffset
        val combined = ByteArray(extraLen + remaining)
        extra.copyInto(combined, destinationOffset = 0, startIndex = startIndex, endIndex = endIndex)
        if (remaining > 0) {
            stash.copyInto(combined, destinationOffset = extraLen, startIndex = stashOffset, endIndex = stashLimit)
        }
        stash = combined
        stashOffset = 0
        stashLimit = combined.size
    }
}
