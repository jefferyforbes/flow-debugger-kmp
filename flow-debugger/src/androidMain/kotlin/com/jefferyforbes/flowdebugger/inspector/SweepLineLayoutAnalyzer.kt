package com.jefferyforbes.flowdebugger.inspector

import java.util.PriorityQueue
import java.util.TreeSet

/**
 * $O(N \log N)$ sweep-line spatial analyzer for non-ancestor overlap detection and nearest
 * orthogonal sibling spacing computation over [PrimitiveBoundsTable].
 */
internal object SweepLineLayoutAnalyzer {

    data class OverlapPair(
        val indexA: Int,
        val indexB: Int,
        val intersectionLeft: Float,
        val intersectionTop: Float,
        val intersectionRight: Float,
        val intersectionBottom: Float
    )

    data class SiblingGap(
        val firstIndex: Int,
        val secondIndex: Int,
        val gap: Float,
        val horizontal: Boolean
    )

    private class ActiveSegmentTree(private val leafCount: Int) {
        private val treeSize = maxOf(4, leafCount * 4)
        private val cover = Array<MutableList<Int>?>(treeSize) { null }
        private val subtreeCount = IntArray(treeSize)
        private var opL: Int = 0
        private var opR: Int = 0
        private var opItem: Int = 0
        private var opAdd: Boolean = false
        private var opSeenStamp: IntArray? = null
        private var opStamp: Int = 0

        fun update(l: Int, r: Int, itemIndex: Int, add: Boolean) {
            if (leafCount <= 0 || l >= r) return
            opL = l
            opR = r
            opItem = itemIndex
            opAdd = add
            updateNode(1, 0, leafCount)
        }

        private fun updateNode(node: Int, nl: Int, nr: Int) {
            if (opL <= nl && nr <= opR) {
                val list = cover[node] ?: ArrayList<Int>(4).also { cover[node] = it }
                if (opAdd) list.add(opItem) else list.remove(opItem)
                recomputeCount(node, nl, nr)
                return
            }
            val mid = (nl + nr) ushr 1
            if (opL < mid) updateNode(node * 2, nl, mid)
            if (opR > mid) updateNode(node * 2 + 1, mid, nr)
            recomputeCount(node, nl, nr)
        }

        private fun recomputeCount(node: Int, nl: Int, nr: Int) {
            val own = cover[node]?.size ?: 0
            val children = if (nr - nl > 1) subtreeCount[node * 2] + subtreeCount[node * 2 + 1] else 0
            subtreeCount[node] = own + children
        }

        fun query(
            l: Int,
            r: Int,
            seenStamp: IntArray,
            stamp: Int,
            onMatch: (Int) -> Unit
        ) {
            if (leafCount <= 0 || l >= r || subtreeCount[1] == 0) return
            opL = l
            opR = r
            opSeenStamp = seenStamp
            opStamp = stamp
            queryNode(1, 0, leafCount, onMatch)
        }

        private fun queryNode(
            node: Int,
            nl: Int,
            nr: Int,
            onMatch: (Int) -> Unit
        ) {
            if (subtreeCount[node] == 0) return
            val seenStamp = opSeenStamp ?: return
            val stamp = opStamp
            cover[node]?.let { items ->
                for (i in 0 until items.size) {
                    val idx = items[i]
                    if (seenStamp[idx] != stamp) {
                        seenStamp[idx] = stamp
                        onMatch(idx)
                    }
                }
            }
            if (nr - nl <= 1) return
            val mid = (nl + nr) ushr 1
            if (opL < mid) queryNode(node * 2, nl, mid, onMatch)
            if (opR > mid) queryNode(node * 2 + 1, mid, nr, onMatch)
        }
    }

    private data class CompressedXAxis(
        val uniqueCount: Int,
        val leftBin: IntArray,
        val rightBin: IntArray
    )

    fun findNonAncestorOverlaps(
        table: PrimitiveBoundsTable,
        minOverlapSpan: Float = 1f
    ): List<OverlapPair> {
        val count = collectOverlapCandidateIndices(table)
        if (count < 2) return emptyList()

        val sortedByTop = table.sortOrder.copyOf(count)
        sortIndicesByFloat(sortedByTop, table.top)
        val xAxis = compressXCoordinates(table, sortedByTop)
        if (xAxis.uniqueCount < 2) return emptyList()

        val segTree = ActiveSegmentTree(xAxis.uniqueCount - 1)
        val retireHeap = PriorityQueue<Int>(count) { a, b -> table.bottom[a].compareTo(table.bottom[b]) }
        val seenStamp = IntArray(table.size)
        var queryStamp = 0
        val overlaps = ArrayList<OverlapPair>()

        for (i in 0 until count) {
            val cur = sortedByTop[i]
            val retireThreshold = table.top[cur] + minOverlapSpan - 1e-4f
            retireExpiredItems(table, retireHeap, retireThreshold) { expired ->
                segTree.update(xAxis.leftBin[expired], xAxis.rightBin[expired], expired, add = false)
            }
            queryStamp++
            segTree.query(xAxis.leftBin[cur], xAxis.rightBin[cur], seenStamp, queryStamp) { activeIdx ->
                buildOverlapIfValid(table, cur, activeIdx, minOverlapSpan)?.let(overlaps::add)
            }
            segTree.update(xAxis.leftBin[cur], xAxis.rightBin[cur], cur, add = true)
            retireHeap.add(cur)
        }
        return overlaps
    }

    private fun collectOverlapCandidateIndices(table: PrimitiveBoundsTable): Int {
        var out = 0
        for (i in 0 until table.size) {
            val hasFlag = (table.flags[i] and PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE) != 0
            val validArea = table.right[i] > table.left[i] && table.bottom[i] > table.top[i]
            if (hasFlag && validArea) {
                table.sortOrder[out++] = i
            }
        }
        return out
    }

    private inline fun retireExpiredItems(
        table: PrimitiveBoundsTable,
        heap: PriorityQueue<Int>,
        threshold: Float,
        onExpire: (Int) -> Unit
    ) {
        while (heap.isNotEmpty()) {
            val head = heap.peek() ?: break
            if (table.bottom[head] > threshold) break
            onExpire(heap.poll() ?: break)
        }
    }

    private fun compressXCoordinates(table: PrimitiveBoundsTable, candidates: IntArray): CompressedXAxis {
        val rawX = FloatArray(candidates.size * 2)
        for (i in candidates.indices) {
            val idx = candidates[i]
            rawX[i * 2] = table.left[idx]
            rawX[i * 2 + 1] = table.right[idx]
        }
        rawX.sort()
        val uniqueX = deduplicateSortedFloats(rawX)
        val leftBin = IntArray(table.size)
        val rightBin = IntArray(table.size)
        for (idx in candidates) {
            leftBin[idx] = binarySearchFloat(uniqueX, table.left[idx])
            rightBin[idx] = binarySearchFloat(uniqueX, table.right[idx])
        }
        return CompressedXAxis(uniqueX.size, leftBin, rightBin)
    }

    private fun deduplicateSortedFloats(sorted: FloatArray): FloatArray {
        if (sorted.isEmpty()) return sorted
        var write = 1
        for (read in 1 until sorted.size) {
            if (sorted[read] != sorted[write - 1]) {
                sorted[write++] = sorted[read]
            }
        }
        return sorted.copyOf(write)
    }

    private fun binarySearchFloat(array: FloatArray, target: Float): Int {
        var lo = 0
        var hi = array.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = array[mid]
            if (v < target) lo = mid + 1 else if (v > target) hi = mid - 1 else return mid
        }
        return lo
    }

    private fun buildOverlapIfValid(
        table: PrimitiveBoundsTable,
        a: Int,
        b: Int,
        minOverlapSpan: Float
    ): OverlapPair? {
        if (a == b || table.windowId[a] != table.windowId[b]) return null
        if (areAncestors(table, a, b)) return null
        val iLeft = maxOf(table.left[a], table.left[b])
        val iTop = maxOf(table.top[a], table.top[b])
        val iRight = minOf(table.right[a], table.right[b])
        val iBottom = minOf(table.bottom[a], table.bottom[b])
        if (iRight - iLeft < minOverlapSpan || iBottom - iTop < minOverlapSpan) return null
        val first = minOf(a, b)
        val second = maxOf(a, b)
        return OverlapPair(first, second, iLeft, iTop, iRight, iBottom)
    }

    internal fun areAncestors(table: PrimitiveBoundsTable, a: Int, b: Int): Boolean {
        val eA = table.entryOrder[a]
        val eB = table.entryOrder[b]
        if (eA < 0 || eB < 0) return false
        val aContainsB = eA < eB && table.exitOrder[b] < table.exitOrder[a]
        val bContainsA = eB < eA && table.exitOrder[a] < table.exitOrder[b]
        return aContainsB || bContainsA
    }

    fun findNearestSiblingGaps(
        table: PrimitiveBoundsTable,
        minGap: Float = 2f,
        maxGap: Float = Float.MAX_VALUE
    ): List<SiblingGap> {
        val count = collectValidAreaIndices(table)
        if (count < 2) return emptyList()

        val grouped = sortIndicesByGroup(table, count)
        val bestHPartner = IntArray(table.size) { -1 }
        val bestHGap = FloatArray(table.size) { Float.MAX_VALUE }
        val bestVPartner = IntArray(table.size) { -1 }
        val bestVGap = FloatArray(table.size) { Float.MAX_VALUE }

        val horizontalConfig = GapScanSpec(table.top, table.bottom, table.left, table.right, minGap, maxGap)
        val verticalConfig = GapScanSpec(table.left, table.right, table.top, table.bottom, minGap, maxGap)

        var start = 0
        while (start < grouped.size) {
            val end = findGroupEnd(table, grouped, start)
            if (end - start >= 2) {
                val slice = grouped.copyOfRange(start, end)
                sweepAxisGaps(slice, horizontalConfig, bestHPartner, bestHGap)
                sweepAxisGaps(slice, verticalConfig, bestVPartner, bestVGap)
            }
            start = end
        }
        return collectSiblingGaps(grouped, bestHPartner, bestHGap, bestVPartner, bestVGap)
    }

    private class GapScanSpec(
        val sweepStart: FloatArray,
        val sweepEnd: FloatArray,
        val axisStart: FloatArray,
        val axisEnd: FloatArray,
        val minGap: Float,
        val maxGap: Float
    )

    private fun collectValidAreaIndices(table: PrimitiveBoundsTable): Int {
        var out = 0
        for (i in 0 until table.size) {
            if (table.right[i] > table.left[i] && table.bottom[i] > table.top[i]) {
                table.sortOrder[out++] = i
            }
        }
        return out
    }

    private fun sortIndicesByGroup(table: PrimitiveBoundsTable, count: Int): IntArray {
        val boxed = Array(count) { i -> table.sortOrder[i] }
        boxed.sortWith { a, b ->
            val cmpWin = table.windowId[a].compareTo(table.windowId[b])
            if (cmpWin != 0) cmpWin else table.parentKey[a].compareTo(table.parentKey[b])
        }
        return IntArray(count) { i -> boxed[i] }
    }

    private fun findGroupEnd(table: PrimitiveBoundsTable, grouped: IntArray, start: Int): Int {
        val win = table.windowId[grouped[start]]
        val parent = table.parentKey[grouped[start]]
        var end = start + 1
        while (end < grouped.size &&
            table.windowId[grouped[end]] == win &&
            table.parentKey[grouped[end]] == parent
        ) {
            end++
        }
        return end
    }

    private const val SEARCH_SENTINEL = -1

    private class GapScanState(val spec: GapScanSpec) {
        var searchThreshold: Float = 0f
    }

    private fun sweepAxisGaps(
        group: IntArray,
        spec: GapScanSpec,
        bestPartner: IntArray,
        bestGap: FloatArray
    ) {
        sortIndicesByFloat(group, spec.sweepStart)
        val retireHeap = PriorityQueue<Int>(group.size) { a, b -> spec.sweepEnd[a].compareTo(spec.sweepEnd[b]) }
        val scanState = GapScanState(spec)
        val activeByStart = TreeSet<Int> { a, b ->
            compareWithSentinel(spec.axisStart, scanState.searchThreshold, sentinelFirst = true, a, b)
        }
        val activeByEnd = TreeSet<Int> { a, b ->
            compareWithSentinel(spec.axisEnd, scanState.searchThreshold, sentinelFirst = false, a, b)
        }
        for (cur in group) {
            retireEndedAxisItems(retireHeap, spec.sweepEnd, spec.sweepStart[cur]) { expired ->
                activeByStart.remove(expired)
                activeByEnd.remove(expired)
            }
            updateForwardPartner(cur, scanState, activeByStart, bestPartner, bestGap)
            updateBackwardPartners(cur, scanState, activeByEnd, bestPartner, bestGap)
            activeByStart.add(cur)
            activeByEnd.add(cur)
            retireHeap.add(cur)
        }
    }

    private fun compareWithSentinel(
        values: FloatArray,
        sentinelValue: Float,
        sentinelFirst: Boolean,
        a: Int,
        b: Int
    ): Int {
        val va = if (a == SEARCH_SENTINEL) sentinelValue else values[a]
        val vb = if (b == SEARCH_SENTINEL) sentinelValue else values[b]
        val cmp = va.compareTo(vb)
        return if (cmp != 0) cmp else tieBreakSentinel(a, b, sentinelFirst)
    }

    private fun tieBreakSentinel(a: Int, b: Int, sentinelFirst: Boolean): Int {
        if (a == SEARCH_SENTINEL) return if (sentinelFirst) -1 else 1
        if (b == SEARCH_SENTINEL) return if (sentinelFirst) 1 else -1
        return a.compareTo(b)
    }

    private inline fun retireEndedAxisItems(
        heap: PriorityQueue<Int>,
        endValues: FloatArray,
        threshold: Float,
        onExpire: (Int) -> Unit
    ) {
        while (heap.isNotEmpty()) {
            val head = heap.peek() ?: break
            if (endValues[head] > threshold) break
            onExpire(heap.poll() ?: break)
        }
    }

    private fun updateForwardPartner(
        cur: Int,
        scanState: GapScanState,
        activeByStart: TreeSet<Int>,
        bestPartner: IntArray,
        bestGap: FloatArray
    ) {
        val spec = scanState.spec
        scanState.searchThreshold = spec.axisEnd[cur] + spec.minGap
        val candidate = activeByStart.ceiling(SEARCH_SENTINEL) ?: return
        val gap = spec.axisStart[candidate] - spec.axisEnd[cur]
        if (gap in spec.minGap..spec.maxGap && gap < bestGap[cur]) {
            bestGap[cur] = gap
            bestPartner[cur] = candidate
        }
    }

    private fun updateBackwardPartners(
        cur: Int,
        scanState: GapScanState,
        activeByEnd: TreeSet<Int>,
        bestPartner: IntArray,
        bestGap: FloatArray
    ) {
        val spec = scanState.spec
        val curStart = spec.axisStart[cur]
        scanState.searchThreshold = curStart - spec.minGap
        val slice = activeByEnd.headSet(SEARCH_SENTINEL, true)
        for (other in slice.descendingIterator()) {
            val gap = curStart - spec.axisEnd[other]
            if (gap > spec.maxGap) break
            if (gap >= spec.minGap && gap < bestGap[other]) {
                bestGap[other] = gap
                bestPartner[other] = cur
            }
        }
    }

    private fun collectSiblingGaps(
        indices: IntArray,
        bestHPartner: IntArray,
        bestHGap: FloatArray,
        bestVPartner: IntArray,
        bestVGap: FloatArray
    ): List<SiblingGap> {
        val gaps = ArrayList<SiblingGap>()
        for (idx in indices) {
            if (bestHPartner[idx] >= 0) {
                gaps.add(SiblingGap(idx, bestHPartner[idx], bestHGap[idx], horizontal = true))
            }
            if (bestVPartner[idx] >= 0) {
                gaps.add(SiblingGap(idx, bestVPartner[idx], bestVGap[idx], horizontal = false))
            }
        }
        return gaps
    }

    private fun sortIndicesByFloat(indices: IntArray, values: FloatArray) {
        val boxed = Array(indices.size) { i -> indices[i] }
        boxed.sortWith { a, b ->
            val cmp = values[a].compareTo(values[b])
            if (cmp != 0) cmp else a.compareTo(b)
        }
        for (i in indices.indices) {
            indices[i] = boxed[i]
        }
    }
}
