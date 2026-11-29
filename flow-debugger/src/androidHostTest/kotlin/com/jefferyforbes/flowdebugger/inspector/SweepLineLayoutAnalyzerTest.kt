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

            val actual = SweepLineLayoutAnalyzer.findNonAncestorOverlaps(table, minOverlapSpan = 2f)
                .map { it.indexA to it.indexB }
                .toSet()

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
    fun `sweep-line handles 4000 stacked and row nodes without ancestor false positives`() {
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

        val overlaps = SweepLineLayoutAnalyzer.findNonAncestorOverlaps(table, minOverlapSpan = 1f)
        assertThat(overlaps).isEmpty()

        val gaps = SweepLineLayoutAnalyzer.findNearestSiblingGaps(table, minGap = 2f, maxGap = 80f)
        assertThat(gaps).hasSize(3998)
    }

    @Test
    fun `areAncestors returns false when Euler order is unset instead of comparing parentKey to index`() {
        val table = PrimitiveBoundsTable(4)
        val first = table.addRect(0f, 0f, 50f, 50f)
        table.attachMetadata(first, parentKeyValue = 1, windowIdValue = 0)
        val second = table.addRect(10f, 10f, 40f, 40f)
        table.attachMetadata(second, parentKeyValue = 0, windowIdValue = 0)
        assertThat(SweepLineLayoutAnalyzer.areAncestors(table, first, second)).isFalse()
    }
}
