package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

class LayoutDefectDetectorTest {

    @Test
    fun `LayoutDefectDetector gates CLIPPED on capability and skips scrollable off-screen items`() {
        val nodes = listOf(
            nodeRecord("clipped_label", 0, 0, 120, 40, parentKey = 1, isClipped = true, isInteractive = false),
            nodeRecord("offscreen_fixed", 420, 10, 480, 60, parentKey = 1, isInteractive = true, text = "Next"),
            nodeRecord("offscreen_scroll", 420, 80, 480, 130, parentKey = 2, isInteractive = true, insideScrollable = true, text = "Item"),
            nodeRecord("compose_node_99", 10, 100, 60, 150, parentKey = 1, isInteractive = true),
            nodeRecord("adjacent_btn", 64, 100, 120, 150, parentKey = 1, isInteractive = true, text = "Go")
        )

        val noClipDefects = LayoutDefectDetector.detect(nodes, screenWidthDp = 400, screenHeightDp = 800, capabilities = emptySet())
        assertThat(noClipDefects.map { it.type }).doesNotContain(LayoutDefectType.CLIPPED)

        val fullDefects = LayoutDefectDetector.detect(
            nodes,
            screenWidthDp = 400,
            screenHeightDp = 800,
            capabilities = setOf(HierarchyCapability.CLIP_BOUNDS)
        )
        assertThat(fullDefects.map { it.type }).containsExactlyInAnyOrder(
            LayoutDefectType.CLIPPED,
            LayoutDefectType.OFF_SCREEN,
            LayoutDefectType.MISSING_CONTENT_DESCRIPTION,
            LayoutDefectType.SIBLING_CROWDING
        )
        assertThat(fullDefects.filter { it.type == LayoutDefectType.OFF_SCREEN }.map { it.elementId })
            .containsExactly("offscreen_fixed")
    }

    @Test
    fun `LayoutDefectDetector flags named interactive controls without accessible labels and ignores decorative overlaps`() {
        val nodes = listOf(
            nodeRecord("btn_close", 10, 10, 58, 58, parentKey = 1, isInteractive = true),
            nodeRecord("bg_scrim", 0, 100, 200, 200, parentKey = 2, isInteractive = false, text = "Bg"),
            nodeRecord("bg_badge", 10, 110, 80, 140, parentKey = 2, isInteractive = false, text = "Label")
        )
        val defects = LayoutDefectDetector.detect(nodes, screenWidthDp = 400, screenHeightDp = 800, capabilities = emptySet())
        assertThat(defects.map { it.type }).containsExactly(LayoutDefectType.MISSING_CONTENT_DESCRIPTION)
        assertThat(defects.single().elementId).isEqualTo("btn_close")
    }

    @Test
    fun `LayoutDefectDetector verifies severity, crowding 7dp vs 8dp boundary, off-screen edges, and 200-defect cap`() {
        val nodes = listOf(
            nodeRecord("clipped_label", 0, 0, 120, 40, parentKey = 1, isClipped = true, isInteractive = false, nodePath = "Root > Clipped"),
            nodeRecord("off_left", -60, 10, 0, 60, parentKey = 2, isInteractive = true, text = "Left"),
            nodeRecord("off_right", 400, 10, 460, 60, parentKey = 2, isInteractive = true, text = "Right"),
            nodeRecord("off_top", 10, -50, 60, 0, parentKey = 2, isInteractive = true, text = "Top"),
            nodeRecord("off_bottom", 10, 800, 60, 850, parentKey = 2, isInteractive = true, text = "Bottom"),
            nodeRecord("off_dialog", 450, 10, 500, 60, parentKey = 2, isInteractive = true, windowLayer = WindowLayerInfo.WindowLayer.DIALOG, text = "Dlg"),
            nodeRecord("offscreen_scroll", 420, 80, 480, 130, parentKey = 3, isInteractive = true, insideScrollable = true, text = "Item"),
            nodeRecord("0xdeadbeef", 10, 100, 60, 150, parentKey = 1, isInteractive = true),
            nodeRecord("crowd_ok", 68, 100, 120, 150, parentKey = 1, isInteractive = true, text = "EightDp"),
            nodeRecord("crowd_tight", 127, 100, 180, 150, parentKey = 1, isInteractive = true, text = "SevenDp"),
            nodeRecord("editable_nolabel", 10, 200, 200, 250, parentKey = 1, isInteractive = true, isEditable = true),
            nodeRecord("interactive_a", 10, 300, 100, 350, parentKey = 4, isInteractive = true, text = "S1"),
            nodeRecord("static_b", 50, 310, 140, 360, parentKey = 4, isInteractive = false, text = "S2")
        )

        val noClipDefects = LayoutDefectDetector.detect(nodes, screenWidthDp = 400, screenHeightDp = 800, capabilities = emptySet())
        assertThat(noClipDefects.map { it.type }).doesNotContain(LayoutDefectType.CLIPPED)

        val defects = LayoutDefectDetector.detect(nodes, screenWidthDp = 400, screenHeightDp = 800, capabilities = setOf(HierarchyCapability.CLIP_BOUNDS))
        val offScreens = defects.filter { it.type == LayoutDefectType.OFF_SCREEN }
        assertThat(offScreens.map { it.elementId }).containsExactlyInAnyOrder("off_left", "off_right", "off_top", "off_bottom")

        val crowding = defects.filter { it.type == LayoutDefectType.SIBLING_CROWDING }
        assertThat(crowding.map { it.elementId }).containsExactly("crowd_ok")
        assertThat(crowding.first().relatedElementId).isEqualTo("crowd_tight")
        assertThat(crowding.first().message).contains("7dp")

        val missingLabels = defects.filter { it.type == LayoutDefectType.MISSING_CONTENT_DESCRIPTION }
        assertThat(missingLabels.map { it.elementId }).containsExactly("0xdeadbeef")

        val overlap = defects.first { it.type == LayoutDefectType.OVERLAP }
        assertThat(overlap.severity).isEqualTo(com.jefferyforbes.flowdebugger.model.LayoutDefect.Severity.ERROR)
        assertThat(overlap.boundsDp).isEqualTo(ComponentBounds(50, 310, 100, 350, 50, 40))

        val many = (0 until 250).map { i -> nodeRecord("0x${100 + i}", 10, 10, 60, 60, parentKey = i + 10, isInteractive = true) }
        assertThat(LayoutDefectDetector.detect(many, 400, 800, setOf(HierarchyCapability.CLIP_BOUNDS))).hasSize(200)
        assertThat(LayoutDefectDetector.detect(emptyList(), 400, 800, emptySet())).isEmpty()
    }

    private fun nodeRecord(
        id: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        parentKey: Int,
        isInteractive: Boolean = false,
        isEditable: Boolean = false,
        isClipped: Boolean = false,
        insideScrollable: Boolean = false,
        windowLayer: WindowLayerInfo.WindowLayer = WindowLayerInfo.WindowLayer.PRIMARY,
        windowId: Int = if (windowLayer == WindowLayerInfo.WindowLayer.PRIMARY) 0 else 1,
        text: String? = null,
        nodePath: String? = null
    ) = LayoutDefectDetector.AuditedNodeRecord(
        id = id,
        className = "ComposeSemanticsNode",
        boundsDp = ComponentBounds(left, top, right, bottom, right - left, bottom - top),
        parentKey = parentKey,
        windowId = windowId,
        windowLayer = windowLayer,
        entryOrder = -1,
        exitOrder = -1,
        isInteractive = isInteractive,
        isEditable = isEditable,
        isClipped = isClipped,
        isLeafOrInteractive = true,
        insideScrollable = insideScrollable,
        text = text,
        contentDesc = null,
        nodePath = nodePath
    )
}
