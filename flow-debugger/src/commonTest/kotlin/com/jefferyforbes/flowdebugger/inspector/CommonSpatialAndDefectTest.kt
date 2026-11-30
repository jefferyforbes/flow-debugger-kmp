package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CommonSpatialAndDefectTest {

    @Test
    fun `pure Kotlin SweepLineLayoutAnalyzer detects non-ancestor overlaps and sibling gaps`() {
        val table = PrimitiveBoundsTable(8)
        // Parent shell covering all children (Euler tour [0, 7])
        val parentIdx = table.addRect(0f, 0f, 300f, 200f)
        table.attachMetadata(parentIdx, parentKeyValue = -1, windowIdValue = 0, entryOrderValue = 0, exitOrderValue = 7, nodeFlags = 0)

        // Child A and Child B overlap by 10x20
        val aIdx = table.addRect(10f, 10f, 60f, 50f)
        table.attachMetadata(aIdx, parentKeyValue = 1, windowIdValue = 0, entryOrderValue = 1, exitOrderValue = 2, nodeFlags = PrimitiveBoundsTable.FLAG_INTERACTIVE or PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)

        val bIdx = table.addRect(50f, 20f, 100f, 60f)
        table.attachMetadata(bIdx, parentKeyValue = 1, windowIdValue = 0, entryOrderValue = 3, exitOrderValue = 4, nodeFlags = PrimitiveBoundsTable.FLAG_INTERACTIVE or PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)

        // Child C separated by 4dp horizontally from B
        val cIdx = table.addRect(104f, 20f, 150f, 60f)
        table.attachMetadata(cIdx, parentKeyValue = 1, windowIdValue = 0, entryOrderValue = 5, exitOrderValue = 6, nodeFlags = PrimitiveBoundsTable.FLAG_INTERACTIVE or PrimitiveBoundsTable.FLAG_OVERLAP_CANDIDATE)

        val overlaps = SweepLineLayoutAnalyzer.findNonAncestorOverlaps(table, minOverlapSpan = 2f)
        assertEquals(1, overlaps.size)
        assertEquals(aIdx, overlaps.first().indexA)
        assertEquals(bIdx, overlaps.first().indexB)

        val gaps = SweepLineLayoutAnalyzer.findNearestSiblingGaps(table, minGap = 0f, maxGap = 10f)
        assertTrue(gaps.any { it.firstIndex == bIdx && it.secondIndex == cIdx && it.gap == 4f && it.horizontal })
    }

    @Test
    fun `LayoutDefectDetector reports overlap crowding clipping off-screen and missing labels`() {
        val records = listOf(
            LayoutDefectDetector.AuditedNodeRecord(
                id = "btn_a",
                className = "ComposeSemanticsNode(Button)",
                boundsDp = ComponentBounds(10, 10, 50, 50, 40, 40),
                parentKey = 1,
                windowId = 0,
                windowLayer = WindowLayerInfo.WindowLayer.PRIMARY,
                entryOrder = 1,
                exitOrder = 2,
                isInteractive = true,
                isEditable = false,
                isClipped = false,
                isLeafOrInteractive = true,
                insideScrollable = false,
                text = "A",
                contentDesc = null,
                nodePath = "Root > btn_a"
            ),
            LayoutDefectDetector.AuditedNodeRecord(
                id = "btn_b",
                className = "ComposeSemanticsNode(Button)",
                boundsDp = ComponentBounds(40, 10, 80, 50, 40, 40),
                parentKey = 1,
                windowId = 0,
                windowLayer = WindowLayerInfo.WindowLayer.PRIMARY,
                entryOrder = 3,
                exitOrder = 4,
                isInteractive = true,
                isEditable = false,
                isClipped = true,
                isLeafOrInteractive = true,
                insideScrollable = false,
                text = null,
                contentDesc = null,
                nodePath = "Root > btn_b"
            ),
            LayoutDefectDetector.AuditedNodeRecord(
                id = "btn_c",
                className = "ComposeSemanticsNode(Button)",
                boundsDp = ComponentBounds(84, 10, 130, 50, 46, 40),
                parentKey = 1,
                windowId = 0,
                windowLayer = WindowLayerInfo.WindowLayer.PRIMARY,
                entryOrder = 5,
                exitOrder = 6,
                isInteractive = true,
                isEditable = false,
                isClipped = false,
                isLeafOrInteractive = true,
                insideScrollable = false,
                text = "C",
                contentDesc = null,
                nodePath = "Root > btn_c"
            )
        )
        val defects = LayoutDefectDetector.detect(
            nodes = records,
            screenWidthDp = 400,
            screenHeightDp = 800,
            capabilities = setOf(HierarchyCapability.CLIP_BOUNDS)
        )
        val types = defects.map { it.type }.toSet()
        assertTrue(LayoutDefectType.OVERLAP in types)
        assertTrue(LayoutDefectType.CLIPPED in types)
        assertTrue(LayoutDefectType.SIBLING_CROWDING in types)
        assertTrue(LayoutDefectType.MISSING_CONTENT_DESCRIPTION in types)
    }
}
