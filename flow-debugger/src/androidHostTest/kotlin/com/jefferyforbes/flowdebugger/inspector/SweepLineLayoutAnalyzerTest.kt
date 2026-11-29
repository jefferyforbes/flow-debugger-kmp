package com.jefferyforbes.flowdebugger.inspector

import kotlin.random.Random
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

class SweepLineLayoutAnalyzerTest {

    @Test
    fun `findNonAncestorOverlaps matches O(N^2) oracle across randomized layouts and multi-window trees`() {
        val rng = Random(4242)
        for (trial in 0 until 60) {
            val table = PrimitiveBoundsTable(32)
            val count = rng.nextInt(5, 65)
            for (i in 0 until count) {
                val left = rng.nextInt(0, 400).toFloat()
                val top = rng.nextInt(0, 600).toFloat()
                val width = rng.nextInt(5, 180).toFloat()
                val height = rng.nextInt(5, 180).toFloat()
                val windowId = rng.nextInt(0, 2)
                val parentKey = rng.nextInt(0, 6)
                val isParentShell = i < 4
                val entryOrder = if (isParentShell) i * 2 else 20 + i * 2
                val exitOrder = if (isParentShell) 500 - i else entryOrder + 1
                val idx = table.addRect(
                    leftPx = left,
                    topPx = top,
                    rightPx = left + width,
                    bottomPx = top + height
                )
                table.attachMetadata(
                    index = idx,
                    parentKeyValue = parentKey,
                    windowIdValue = windowId,
                    entryOrderValue = entryOrder,
                    exitOrderValue = exitOrder,
                    nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE
                )
            }

            val actualPairs = SweepLineLayoutAnalyzer.findNonAncestorOverlaps(table, minOverlapSpan = 2f)
            val actual = actualPairs.map { it.indexA to it.indexB }.toSet()
            for (pair in actualPairs) {
                val a = pair.indexA
                val b = pair.indexB
                assertThat(pair.intersectionLeft).isEqualTo(maxOf(table.left[a], table.left[b]))
                assertThat(pair.intersectionTop).isEqualTo(maxOf(table.top[a], table.top[b]))
                assertThat(pair.intersectionRight).isEqualTo(minOf(table.right[a], table.right[b]))
                assertThat(pair.intersectionBottom).isEqualTo(minOf(table.bottom[a], table.bottom[b]))
            }

            val expected = mutableSetOf<Pair<Int, Int>>()
            for (a in 0 until table.size) {
                for (b in a + 1 until table.size) {
                    if (table.windowId[a] != table.windowId[b]) continue
                    if (SweepLineLayoutAnalyzer.areAncestors(table, a, b)) continue
                    val iW = minOf(table.right[a], table.right[b]) - maxOf(table.left[a], table.left[b])
                    val iH = minOf(table.bottom[a], table.bottom[b]) - maxOf(table.top[a], table.top[b])
                    if (iW >= 2f && iH >= 2f) {
                        expected.add(a to b)
                    }
                }
            }

            assertThat(actual).`as`("trial=%d", trial).isEqualTo(expected)
        }
    }

    @Test
    fun `findNearestSiblingGaps matches O(N^2) oracle across randomized sibling groups`() {
        val rng = Random(9001)
        for (trial in 0 until 50) {
            val table = PrimitiveBoundsTable(32)
            val count = rng.nextInt(4, 45)
            for (i in 0 until count) {
                val left = rng.nextInt(0, 350).toFloat()
                val top = rng.nextInt(0, 500).toFloat()
                val width = rng.nextInt(12, 80).toFloat()
                val height = rng.nextInt(12, 80).toFloat()
                val idx = table.addRect(
                    leftPx = left,
                    topPx = top,
                    rightPx = left + width,
                    bottomPx = top + height
                )
                table.attachMetadata(
                    index = idx,
                    parentKeyValue = rng.nextInt(0, 4),
                    windowIdValue = rng.nextInt(0, 2)
                )
            }

            val actualGaps = SweepLineLayoutAnalyzer.findNearestSiblingGaps(table, minGap = 2f, maxGap = 160f)
            val actualMinByKey = actualGaps.associate { (it.firstIndex to it.horizontal) to it.gap }
            assertThat(actualMinByKey.size).isEqualTo(actualGaps.size)
            for (g in actualGaps) {
                val i = g.firstIndex
                val j = g.secondIndex
                assertThat(table.windowId[i]).isEqualTo(table.windowId[j])
                assertThat(table.parentKey[i]).isEqualTo(table.parentKey[j])
                val expectedGap = if (g.horizontal) table.left[j] - table.right[i] else table.top[j] - table.bottom[i]
                assertThat(g.gap).isEqualTo(expectedGap)
                assertThat(expectedGap).isBetween(2f, 160f)
            }

            val expectedMinByKey = mutableMapOf<Pair<Int, Boolean>, Float>()
            for (i in 0 until table.size) {
                var minH = Float.MAX_VALUE
                var minV = Float.MAX_VALUE
                for (j in 0 until table.size) {
                    if (i == j || table.windowId[i] != table.windowId[j] || table.parentKey[i] != table.parentKey[j]) continue
                    val hGap = table.left[j] - table.right[i]
                    if (hGap in 2f..160f && minOf(table.bottom[i], table.bottom[j]) > maxOf(table.top[i], table.top[j])) {
                        if (hGap < minH) minH = hGap
                    }
                    val vGap = table.top[j] - table.bottom[i]
                    if (vGap in 2f..160f && minOf(table.right[i], table.right[j]) > maxOf(table.left[i], table.left[j])) {
                        if (vGap < minV) minV = vGap
                    }
                }
                if (minH < Float.MAX_VALUE) expectedMinByKey[i to true] = minH
                if (minV < Float.MAX_VALUE) expectedMinByKey[i to false] = minV
            }

            assertThat(actualMinByKey).`as`("trial=%d", trial).isEqualTo(expectedMinByKey)
        }
    }

    @Test
    fun `sweep-line handles 4000 stacked and row nodes and empty or single-item edge tables cleanly`() {
        assertThat(SweepLineLayoutAnalyzer.findNonAncestorOverlaps(PrimitiveBoundsTable(4))).isEmpty()
        val single = PrimitiveBoundsTable(2).apply {
            val idx = addRect(0f, 0f, 10f, 10f)
            attachMetadata(idx, 0, 0, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
        }
        assertThat(SweepLineLayoutAnalyzer.findNonAncestorOverlaps(single)).isEmpty()
        assertThat(SweepLineLayoutAnalyzer.findNearestSiblingGaps(single)).isEmpty()

        val table = PrimitiveBoundsTable(4096)
        val rootIdx = table.addRect(0f, 0f, 50000f, 50000f)
        table.attachMetadata(rootIdx, parentKeyValue = -1, windowIdValue = 0, entryOrderValue = 0, exitOrderValue = 10000, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
        var order = 1
        for (i in 0 until 2000) {
            val top = i * 50f
            val vIdx = table.addRect(10f, top, 110f, top + 40f)
            table.attachMetadata(vIdx, parentKeyValue = 1, windowIdValue = 0, entryOrderValue = order++, exitOrderValue = order++, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
            val left = i * 50f
            val hIdx = table.addRect(left, 100000f, left + 40f, 100040f)
            table.attachMetadata(hIdx, parentKeyValue = 2, windowIdValue = 0, entryOrderValue = order++, exitOrderValue = order++, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
        }

        assertThat(SweepLineLayoutAnalyzer.findNonAncestorOverlaps(table, minOverlapSpan = 1f)).isEmpty()
        assertThat(SweepLineLayoutAnalyzer.findNearestSiblingGaps(table, minGap = 2f, maxGap = 80f)).hasSize(3998)
    }

    @Test
    fun `areAncestors returns false when Euler order is unset instead of comparing parentKey to index`() {
        val table = PrimitiveBoundsTable(4)
        val first = table.addRect(0f, 0f, 50f, 50f)
        table.attachMetadata(first, parentKeyValue = 1, windowIdValue = 0)
        val second = table.addRect(10f, 10f, 40f, 40f)
        table.attachMetadata(second, parentKeyValue = 0, windowIdValue = 0)
        assertThat(SweepLineLayoutAnalyzer.areAncestors(table, first, second)).isFalse()

        // SweepLine edge cases: single element, identical X, zero area, and non-candidate flag excluded
        val edgeTable = PrimitiveBoundsTable(8)
        val zIdx = edgeTable.addRect(0f, 0f, 0f, 10f)
        edgeTable.attachMetadata(zIdx, 1, 0, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
        val ncIdx = edgeTable.addRect(0f, 0f, 10f, 10f)
        edgeTable.attachMetadata(ncIdx, 1, 0, nodeFlags = 0)
        assertThat(SweepLineLayoutAnalyzer.findNonAncestorOverlaps(edgeTable)).isEmpty()
        assertThat(SweepLineLayoutAnalyzer.findNearestSiblingGaps(edgeTable)).isEmpty()
        val okIdx = edgeTable.addRect(0f, 0f, 10f, 10f)
        edgeTable.attachMetadata(okIdx, 1, 0, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
        assertThat(SweepLineLayoutAnalyzer.findNonAncestorOverlaps(edgeTable)).hasSize(0)
        assertThat(SweepLineLayoutAnalyzer.findNearestSiblingGaps(edgeTable)).isEmpty()

        // Direct boundary checks on areAncestors (Euler tour strict containment vs equal exit edge)
        val eulerTable = PrimitiveBoundsTable(8)
        val e0 = eulerTable.addRect(0f, 0f, 100f, 100f)
        eulerTable.attachMetadata(e0, -1, 0, entryOrderValue = 1, exitOrderValue = 6)
        val e1 = eulerTable.addRect(0f, 0f, 50f, 50f)
        eulerTable.attachMetadata(e1, 0, 0, entryOrderValue = 2, exitOrderValue = 5)
        val e2 = eulerTable.addRect(0f, 0f, 50f, 50f)
        eulerTable.attachMetadata(e2, 0, 0, entryOrderValue = 2, exitOrderValue = 6)
        val e3 = eulerTable.addRect(0f, 0f, 50f, 50f)
        eulerTable.attachMetadata(e3, 0, 0, entryOrderValue = 6, exitOrderValue = 9)
        assertThat(SweepLineLayoutAnalyzer.areAncestors(eulerTable, 0, 1)).isTrue()
        assertThat(SweepLineLayoutAnalyzer.areAncestors(eulerTable, 1, 0)).isTrue()
        assertThat(SweepLineLayoutAnalyzer.areAncestors(eulerTable, 0, 2)).isFalse()
        assertThat(SweepLineLayoutAnalyzer.areAncestors(eulerTable, 2, 0)).isFalse()
        assertThat(SweepLineLayoutAnalyzer.areAncestors(eulerTable, 0, 3)).isFalse()
    }

    @Test
    fun `PrimitiveBoundsTable resizes across exact capacity boundary resets sort order and clears`() {
        val table = PrimitiveBoundsTable(initialCapacity = 2)
        val i0 = table.addRect(0f, 0f, 10f, 10f).also {
            table.attachMetadata(it, 1, 0, entryOrderValue = 1, exitOrderValue = 4, nodeFlags = 3)
        }
        assertThat(i0).isEqualTo(0)
        val i1 = table.addRect(20f, 0f, 30f, 10f).also {
            table.attachMetadata(it, 1, 0, entryOrderValue = 2, exitOrderValue = 3, nodeFlags = 1)
        }
        assertThat(i1).isEqualTo(1)
        val i2 = table.addRect(40f, 0f, 50f, 10f).also {
            table.attachMetadata(it, 2, 1, entryOrderValue = 5, exitOrderValue = 6, nodeFlags = 2)
        }
        assertThat(i2).isEqualTo(2)
        assertThat(table.size).isEqualTo(3)
        assertThat(table.left.size).isEqualTo(4)
        assertThat(table.left[2]).isEqualTo(40f)
        assertThat(table.top[2]).isEqualTo(0f)
        assertThat(table.right[2]).isEqualTo(50f)
        assertThat(table.bottom[2]).isEqualTo(10f)
        assertThat(table.parentKey[2]).isEqualTo(2)
        assertThat(table.windowId[2]).isEqualTo(1)
        assertThat(table.entryOrder[2]).isEqualTo(5)
        assertThat(table.exitOrder[2]).isEqualTo(6)
        assertThat(table.flags[2]).isEqualTo(2)
        table.sortOrder[0] = 99
        assertThat(table.resetSortOrder()).isEqualTo(3)
        assertThat(table.sortOrder[0]).isEqualTo(0)
        assertThat(table.sortOrder[2]).isEqualTo(2)
        table.clear()
        assertThat(table.size).isEqualTo(0)
    }
}
