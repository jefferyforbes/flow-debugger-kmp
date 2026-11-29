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

    private fun nodeRecord(
        id: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        parentKey: Int,
        isInteractive: Boolean = false,
        isClipped: Boolean = false,
        insideScrollable: Boolean = false,
        text: String? = null
    ) = LayoutDefectDetector.AuditedNodeRecord(
        id = id,
        className = "ComposeSemanticsNode",
        boundsDp = ComponentBounds(left, top, right, bottom, right - left, bottom - top),
        parentKey = parentKey,
        windowId = 0,
        windowLayer = WindowLayerInfo.WindowLayer.PRIMARY,
        entryOrder = -1,
        exitOrder = -1,
        isInteractive = isInteractive,
        isEditable = false,
        isClipped = isClipped,
        isLeafOrInteractive = true,
        insideScrollable = insideScrollable,
        text = text,
        contentDesc = null,
        nodePath = null
    )
}
