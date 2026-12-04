package com.jefferyforbes.flowdebugger.cli.audit

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuditR3MutationTest {

    @AfterTest
    fun tearDown() {
        ToolLocator.ffmpegOverride = null
        ToolLocator.ffprobeOverride = null
        ToolLocator.drawtextOverride = null
    }

    @Test
    fun `AuditBaselineDiff indexes duplicate violations and defects with seq and distinguishes equal vs worsened deficit`() {
        val base = SafeJson.parseObjectOrNull(
            """
            {
              "target_threshold_dp": 48,
              "interactive_elements": [
                {"id": "dup_btn", "class": "Button", "width_dp": 40, "height_dp": 40, "passes_48dp": false},
                {"id": "dup_btn", "class": "Button", "width_dp": 38, "height_dp": 38, "passes_48dp": false}
              ],
              "defects": [
                {"type": "overlap", "element_id": "a", "related_element_id": "b", "node_path": "R > a", "severity": "warning"},
                {"type": "overlap", "element_id": "a", "related_element_id": "b", "node_path": "R > a", "severity": "info"}
              ]
            }
            """.trimIndent()
        )!!
        val curr = SafeJson.parseObjectOrNull(
            """
            {
              "target_threshold_dp": 48,
              "interactive_elements": [
                {"id": "dup_btn", "class": "Button", "width_dp": 40, "height_dp": 40, "passes_48dp": false, "deficit_dp": {"width_deficit": 8, "height_deficit": 8}},
                {"id": "dup_btn", "class": "Button", "width_dp": 30, "height_dp": 48, "passes_48dp": false, "deficit_dp": {"width_deficit": 18, "height_deficit": 0}}
              ],
              "defects": [
                {"type": "overlap", "element_id": "a", "related_element_id": "b", "node_path": "R > a", "severity": "warning"},
                {"type": "overlap", "element_id": "a", "related_element_id": "b", "node_path": "R > a", "severity": "error"}
              ]
            }
            """.trimIndent()
        )!!
        val diff = AuditBaselineDiff.compare(base, curr)
        // First dup_btn has equal deficit 8 -> unchanged; second dup_btn worsened 10 -> 18
        assertEquals(0, diff.newTouchViolations.size)
        assertEquals(1, diff.worsenedTouchViolations.size)
        assertEquals("dup_btn", SafeJson.strOrNull(diff.worsenedTouchViolations.single()["id"]))
        assertEquals(1, diff.unchangedTouchViolationCount)
        assertEquals(0, diff.fixedTouchViolationCount)
        assertEquals(0, diff.newDefects.size)
        assertEquals(1, diff.worsenedDefects.size)
        assertEquals(1, diff.unchangedDefectCount)
        assertEquals(0, diff.fixedDefectCount)
        assertTrue(diff.hasTouchRegressions)
        assertTrue(diff.hasDefectRegressions)
        assertTrue(diff.hasAnyRegressions)
        assertFalse(diff.toJsonObject().toString().isEmpty())
    }

    @Test
    fun `ToolLocator handles overrides and fallback missing tool lookup cleanly`() {
        ToolLocator.ffmpegOverride = "/custom/ffmpeg"
        assertEquals("/custom/ffmpeg", ToolLocator.ffmpeg())
        ToolLocator.ffmpegOverride = ""
        assertNull(ToolLocator.ffmpeg())

        ToolLocator.ffprobeOverride = "/custom/ffprobe"
        assertEquals("/custom/ffprobe", ToolLocator.ffprobe())
        ToolLocator.ffprobeOverride = ""
        assertNull(ToolLocator.ffprobe())

        ToolLocator.drawtextOverride = true
        assertTrue(ToolLocator.hasDrawtext())
        ToolLocator.drawtextOverride = false
        assertFalse(ToolLocator.hasDrawtext())

        assertNull(ToolLocator.find("definitely_missing_binary_r3_xyz"))
        assertEquals("./tools/flow_debugger".takeIf { CliRuntime.isExecutable("./tools/flow_debugger") }, ToolLocator.find("definitely_missing_binary_r3_xyz", "./tools/flow_debugger"))
    }
}
