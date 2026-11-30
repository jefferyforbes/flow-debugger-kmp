package com.jefferyforbes.flowdebugger.inspector

/**
 * Structure-of-Arrays (SoA) primitive geometry buffer supporting zero-allocation spatial sweeps
 * and Euler-tour ancestor checks across UI views and Compose semantics nodes.
 */
internal class PrimitiveBoundsTable(initialCapacity: Int = 64) {

    var left = FloatArray(initialCapacity)
        private set
    var top = FloatArray(initialCapacity)
        private set
    var right = FloatArray(initialCapacity)
        private set
    var bottom = FloatArray(initialCapacity)
        private set
    var parentKey = IntArray(initialCapacity)
        private set
    var windowId = IntArray(initialCapacity)
        private set
    var entryOrder = IntArray(initialCapacity)
        private set
    var exitOrder = IntArray(initialCapacity)
        private set
    var flags = IntArray(initialCapacity)
        private set
    var sortOrder = IntArray(initialCapacity)
        private set
    var size: Int = 0
        private set

    fun clear() {
        size = 0
    }

    fun addRect(
        leftPx: Float,
        topPx: Float,
        rightPx: Float,
        bottomPx: Float
    ): Int {
        ensureCapacity(size + 1)
        val idx = size++
        left[idx] = leftPx
        top[idx] = topPx
        right[idx] = rightPx
        bottom[idx] = bottomPx
        parentKey[idx] = -1
        windowId[idx] = 0
        entryOrder[idx] = -1
        exitOrder[idx] = -1
        flags[idx] = 0
        sortOrder[idx] = idx
        return idx
    }

    fun attachMetadata(
        index: Int,
        parentKeyValue: Int,
        windowIdValue: Int,
        entryOrderValue: Int = -1,
        exitOrderValue: Int = -1,
        nodeFlags: Int = 0
    ) {
        parentKey[index] = parentKeyValue
        windowId[index] = windowIdValue
        entryOrder[index] = entryOrderValue
        exitOrder[index] = exitOrderValue
        flags[index] = nodeFlags
    }

    fun resetSortOrder(): Int {
        for (i in 0 until size) {
            sortOrder[i] = i
        }
        return size
    }

    private fun ensureCapacity(required: Int) {
        if (required <= left.size) return
        val newCap = maxOf(left.size * 2, required)
        left = left.copyOf(newCap)
        top = top.copyOf(newCap)
        right = right.copyOf(newCap)
        bottom = bottom.copyOf(newCap)
        parentKey = parentKey.copyOf(newCap)
        windowId = windowId.copyOf(newCap)
        entryOrder = entryOrder.copyOf(newCap)
        exitOrder = exitOrder.copyOf(newCap)
        flags = flags.copyOf(newCap)
        sortOrder = sortOrder.copyOf(newCap)
    }

    companion object {
        const val FLAG_INTERACTIVE = 1 shl 0
        const val FLAG_OVERLAP_CANDIDATE = 1 shl 1
    }
}
