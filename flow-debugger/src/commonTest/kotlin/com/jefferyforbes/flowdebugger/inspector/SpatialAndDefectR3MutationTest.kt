package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpatialAndDefectR3MutationTest {

    private fun record(
        id: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        parentKey: Int = 1,
        windowId: Int = 1,
        entryOrder: Int = -1,
        exitOrder: Int = -1,
        interactive: Boolean = true,
        editable: Boolean = false,
        clipped: Boolean = false,
        leafOrInteractive: Boolean = true,
        insideScrollable: Boolean = false,
        text: String? = "Label",
        contentDesc: String? = null,
        nodePath: String? = "root/$id",
        layer: WindowLayerInfo.WindowLayer = WindowLayerInfo.WindowLayer.PRIMARY,
        textOverflow: Boolean = false,
        nestedTrap: Boolean = false,
        missingRole: Boolean = false
    ) = LayoutDefectDetector.AuditedNodeRecord(
        id = id,
        className = "Button",
        boundsDp = ComponentBounds(left, top, right, bottom, right - left, bottom - top),
        parentKey = parentKey,
        windowId = windowId,
        windowLayer = layer,
        entryOrder = entryOrder,
        exitOrder = exitOrder,
        isInteractive = interactive,
        isEditable = editable,
        isClipped = clipped,
        isLeafOrInteractive = leafOrInteractive,
        insideScrollable = insideScrollable,
        text = text,
        contentDesc = contentDesc,
        nodePath = nodePath,
        hasTextOverflow = textOverflow,
        hasNestedClickableTrap = nestedTrap,
        isMissingRoleOrState = missingRole
    )

    @Test
    fun `PrimitiveBoundsTable grows capacity resets sortOrder and clears cleanly`() {
        val table = PrimitiveBoundsTable(initialCapacity = 1)
        for (i in 0 until 6) {
            val idx = table.addRect(i * 10f, 0f, i * 10f + 5f, 10f)
            assertEquals(i, idx)
            table.attachMetadata(idx, parentKeyValue = i + 10, windowIdValue = 2, entryOrderValue = i, exitOrderValue = 20 - i, nodeFlags = 3)
        }
        assertEquals(6, table.size)
        table.sortOrder[0] = 5
        table.sortOrder[5] = 0
        assertEquals(6, table.resetSortOrder())
        for (i in 0 until 6) {
            assertEquals(i, table.sortOrder[i])
            assertEquals(i + 10, table.parentKey[i])
            assertEquals(2, table.windowId[i])
            assertEquals(3, table.flags[i])
        }
        table.clear()
        assertEquals(0, table.size)
    }

    @Test
    fun `SweepLineLayoutAnalyzer handles heap resize exact boundaries ancestor symmetry window isolation and SortedIntWindow queries`() {
        val t = PrimitiveBoundsTable(initialCapacity = 2)
        // 0: zero-width rect (skipped)
        val z0 = t.addRect(10f, 10f, 10f, 50f)
        t.attachMetadata(z0, 1, 1, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
        // 1: zero-height rect (skipped)
        val z1 = t.addRect(10f, 10f, 50f, 10f)
        t.attachMetadata(z1, 1, 1, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
        // 2 & 3: non-overlap touching below minOverlapSpan=2f (exact intersection width = 1.9f)
        val a0 = t.addRect(0f, 0f, 10f, 10f)
        t.attachMetadata(a0, 1, 1, entryOrderValue = 1, exitOrderValue = 2, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
        val a1 = t.addRect(8.1f, 0f, 20f, 10f)
        t.attachMetadata(a1, 1, 1, entryOrderValue = 3, exitOrderValue = 4, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
        // 4: exact minOverlapSpan=2f intersection with a0 (width 2.0f, height 2.0f)
        val a2 = t.addRect(8.0f, 8.0f, 18.0f, 18.0f)
        t.attachMetadata(a2, 1, 1, entryOrderValue = 5, exitOrderValue = 6, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
        // 5: same coordinates as a2, but windowId=2 -> ignored for windowId=1 overlaps!
        val w2 = t.addRect(8.0f, 8.0f, 18.0f, 18.0f)
        t.attachMetadata(w2, 1, 2, entryOrderValue = 7, exitOrderValue = 8, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
        // 6: ancestor of a2 (entry=0, exit=100 contains 5..6) -> excluded in BOTH directions
        val anc = t.addRect(0f, 0f, 30f, 30f)
        t.attachMetadata(anc, 0, 1, entryOrderValue = 0, exitOrderValue = 100, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
        // 7: negative entryOrder -> areAncestors returns false -> overlaps a2 if intersecting
        val negEntry = t.addRect(8.0f, 8.0f, 12.0f, 12.0f)
        t.attachMetadata(negEntry, 1, 1, entryOrderValue = -1, exitOrderValue = -1, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)

        assertTrue(SweepLineLayoutAnalyzer.areAncestors(t, anc, a2))
        assertTrue(SweepLineLayoutAnalyzer.areAncestors(t, a2, anc))
        assertFalse(SweepLineLayoutAnalyzer.areAncestors(t, negEntry, a2))
        assertFalse(SweepLineLayoutAnalyzer.areAncestors(t, a2, negEntry))

        val overlaps = SweepLineLayoutAnalyzer.findNonAncestorOverlaps(t, minOverlapSpan = 2f)
        // Pair (a0, a2), (a2, negEntry), (a1, a2), (a1, negEntry), etc. — assert (a0, a2) exact bounds & NO (a0, a1) & NO (anc, *) & NO (*, w2)
        assertTrue(overlaps.any { it.indexA == a0 && it.indexB == a2 && it.intersectionLeft == 8.0f && it.intersectionTop == 8.0f && it.intersectionRight == 10.0f && it.intersectionBottom == 10.0f })
        assertTrue(overlaps.any { it.indexA == a2 && it.indexB == negEntry })
        assertFalse(overlaps.any { it.indexA == a0 && it.indexB == a1 })
        assertFalse(overlaps.any { (it.indexA == anc || it.indexB == anc) && it.indexA != negEntry && it.indexB != negEntry })
        assertFalse(overlaps.any { it.indexA == w2 || it.indexB == w2 })

        // Single candidate table -> xAxis.uniqueCount == 2 still has < 2 items? Test empty/single-X degenerate case
        val singleT = PrimitiveBoundsTable(2)
        val s0 = singleT.addRect(5f, 5f, 5f, 20f)
        singleT.attachMetadata(s0, 1, 1, nodeFlags = PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)
        assertTrue(SweepLineLayoutAnalyzer.findNonAncestorOverlaps(singleT).isEmpty())
        assertTrue(SweepLineLayoutAnalyzer.findNearestSiblingGaps(singleT).isEmpty())

        // Gap scanning: 8 overlapping-Y siblings across 2 groups + minGap/maxGap boundaries + backward partner pruning
        val g = PrimitiveBoundsTable(initialCapacity = 2)
        // Group (window=1, parent=1): 6 horizontal siblings so IntMinHeap & SortedIntWindow both resize (> 4)!
        // x spans: [0,10], [12,20] (gap 2.0 == minGap), [27.5,35] (gap 7.5 == maxGap), [46,55] (gap 11 > maxGap), [60,70] (gap 5), [71,80] (gap 1 < minGap)
        val h0 = g.addRect(0f, 0f, 10f, 40f); g.attachMetadata(h0, 1, 1)
        val h1 = g.addRect(12f, 0f, 20f, 40f); g.attachMetadata(h1, 1, 1)
        val h2 = g.addRect(27.5f, 0f, 35f, 40f); g.attachMetadata(h2, 1, 1)
        val h3 = g.addRect(46f, 0f, 55f, 40f); g.attachMetadata(h3, 1, 1)
        val h4 = g.addRect(60f, 0f, 70f, 40f); g.attachMetadata(h4, 1, 1)
        val h5 = g.addRect(71f, 0f, 80f, 40f); g.attachMetadata(h5, 1, 1)
        // Vertical sibling below h0 at exact gap 4.0 in same group, plus different parentKey=2 isolated
        val v1 = g.addRect(0f, 44f, 10f, 60f); g.attachMetadata(v1, 1, 1)
        val iso = g.addRect(0f, 41f, 10f, 50f); g.attachMetadata(iso, 2, 1)

        val gaps = SweepLineLayoutAnalyzer.findNearestSiblingGaps(g, minGap = 2f, maxGap = 7.5f)
        assertTrue(gaps.any { it.horizontal && it.firstIndex == h0 && it.secondIndex == h1 && it.gap == 2.0f })
        assertTrue(gaps.any { it.horizontal && it.firstIndex == h1 && it.secondIndex == h2 && it.gap == 7.5f })
        assertFalse(gaps.any { it.horizontal && it.firstIndex == h2 && it.secondIndex == h3 }) // 11 > 7.5
        assertTrue(gaps.any { it.horizontal && it.firstIndex == h3 && it.secondIndex == h4 && it.gap == 5.0f })
        assertFalse(gaps.any { it.horizontal && it.firstIndex == h4 && it.secondIndex == h5 }) // 1 < 2
        assertTrue(gaps.any { !it.horizontal && it.firstIndex == h0 && it.secondIndex == v1 && it.gap == 4.0f })
        assertFalse(gaps.any { it.firstIndex == iso || it.secondIndex == iso })
    }

    @Test
    fun `LayoutDefectDetector detects all defect types respects capability and viewport gates and caps at 200`() {
        assertTrue(LayoutDefectDetector.detect(emptyList(), 400, 800, setOf(HierarchyCapability.CLIP_BOUNDS)).isEmpty())

        val nodes = listOf(
            // Non-interactive overlapping an interactive -> overlap is ERROR with exact intersection & dialog layer
            record("bg", 0, 0, 60, 60, interactive = false, leafOrInteractive = true, text = null, layer = WindowLayerInfo.WindowLayer.DIALOG),
            record("btn", 50, 50, 120, 120, interactive = true, leafOrInteractive = true, text = "Tap", layer = WindowLayerInfo.WindowLayer.DIALOG),
            // Sibling crowding: gap 7.4 -> rounded 7 (< 8) reported; gap 8 -> not reported; non-interactive skipped
            record("s1", 0, 200, 50, 250, parentKey = 9, text = "S1"),
            record("s2", 57, 200, 110, 250, parentKey = 9, text = "S2"), // gap = 7 -> crowding!
            record("s3", 118, 200, 170, 250, parentKey = 9, text = "S3"), // gap = 8 -> NOT crowding!
            // Clipped gated on CLIP_BOUNDS
            record("clip", 0, 300, 50, 350, clipped = true, text = "Clip", layer = WindowLayerInfo.WindowLayer.DIALOG),
            // Off-screen exact boundaries (right<=0, left>=400, bottom<=0, top>=800) vs insideScrollable vs non-PRIMARY
            record("off_left", -20, 10, 0, 50, text = "L"),
            record("off_right", 400, 10, 420, 50, text = "R"),
            record("off_top", 10, -20, 50, 0, text = "T"),
            record("off_bot", 10, 800, 50, 820, text = "B"),
            record("off_scroll", 400, 70, 420, 110, insideScrollable = true, text = "Sc"),
            record("off_dialog", 400, 130, 420, 170, layer = WindowLayerInfo.WindowLayer.DIALOG, text = "Dlg"),
            // Missing accessibility label: blank text + blank contentDesc (editable skipped)
            record("no_label", 200, 300, 260, 350, text = "   ", contentDesc = "  "),
            record("edit_ok", 200, 360, 260, 410, editable = true, text = null, contentDesc = null),
            // Text overflow, nested clickable trap, missing semantic role/state
            record("overflow_tv", 0, 420, 100, 460, interactive = false, text = "Long...", textOverflow = true, layer = WindowLayerInfo.WindowLayer.DIALOG),
            record("nested_btn", 0, 470, 100, 520, text = "Nested", nestedTrap = true, layer = WindowLayerInfo.WindowLayer.DIALOG),
            record("roleless_chk", 0, 530, 100, 580, text = "Switch", missingRole = true, layer = WindowLayerInfo.WindowLayer.DIALOG)
        )

        val withoutClip = LayoutDefectDetector.detect(nodes, 400, 800, emptySet())
        assertFalse(withoutClip.any { it.type == LayoutDefectType.CLIPPED })

        val withClip = LayoutDefectDetector.detect(nodes, 400, 800, setOf(HierarchyCapability.CLIP_BOUNDS))
        val overlap = withClip.first { it.type == LayoutDefectType.OVERLAP && it.elementId == "bg" }
        assertEquals(LayoutDefect.Severity.ERROR, overlap.severity)
        assertEquals(ComponentBounds(50, 50, 60, 60, 10, 10), overlap.boundsDp)
        assertEquals("dialog", overlap.windowLayer)
        assertTrue(overlap.message.contains("10x10dp"))

        val crowd = withClip.filter { it.type == LayoutDefectType.SIBLING_CROWDING }
        assertEquals(1, crowd.size)
        assertEquals("s1", crowd[0].elementId)
        assertEquals("s2", crowd[0].relatedElementId)
        assertEquals("primary", crowd[0].windowLayer)
        assertTrue(crowd[0].message.contains("7dp"))

        assertEquals(1, withClip.count { it.type == LayoutDefectType.CLIPPED && it.windowLayer == "dialog" })
        val offIds = withClip.filter { it.type == LayoutDefectType.OFF_SCREEN }.map { it.elementId }.toSet()
        assertEquals(setOf("off_left", "off_right", "off_top", "off_bot"), offIds)
        assertEquals(listOf("no_label"), withClip.filter { it.type == LayoutDefectType.MISSING_CONTENT_DESCRIPTION }.map { it.elementId })

        val overflowDefect = withClip.first { it.type == LayoutDefectType.TEXT_OVERFLOW }
        assertEquals("overflow_tv", overflowDefect.elementId)
        assertEquals("dialog", overflowDefect.windowLayer)

        val nestedDefect = withClip.first { it.type == LayoutDefectType.NESTED_CLICKABLE_TRAP }
        assertEquals("nested_btn", nestedDefect.elementId)
        assertEquals("dialog", nestedDefect.windowLayer)

        val roleDefect = withClip.first { it.type == LayoutDefectType.MISSING_SEMANTIC_ROLE_OR_STATE }
        assertEquals("roleless_chk", roleDefect.elementId)
        assertEquals("dialog", roleDefect.windowLayer)

        // Cap at MAX_REPORTED_DEFECTS = 200
        val manyNodes = (1..205).map { idx ->
            record("c_$idx", 0, idx * 60, 50, idx * 60 + 48, clipped = true, insideScrollable = true, text = "T$idx")
        }
        assertEquals(200, LayoutDefectDetector.detect(manyNodes, 400, 800, setOf(HierarchyCapability.CLIP_BOUNDS)).size)
    }
}
