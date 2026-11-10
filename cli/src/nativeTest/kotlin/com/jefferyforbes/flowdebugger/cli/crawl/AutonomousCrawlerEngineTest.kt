package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.compare.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AutonomousCrawlerEngineTest {

    private val sampleAuditJson = """
        {
          "activity": "SampleHomeActivity",
          "density": 2.0,
          "screen_width_dp": 412,
          "screen_height_dp": 892,
          "target_threshold_dp": 48,
          "touch_target_violations_count": 1,
          "total_interactive_elements": 2,
          "total_views_inspected": 10,
          "interactive_elements": [
            {
              "id": "btn_checkout",
              "class": "Button",
              "width_dp": 120,
              "height_dp": 48,
              "passes_48dp": true
            },
            {
              "id": "small_icon_btn",
              "class": "ImageView",
              "width_dp": 32,
              "height_dp": 32,
              "passes_48dp": false
            }
          ],
          "views": [
            {
              "id": "btn_checkout",
              "class": "Button",
              "bounds_dp": { "left": 16, "top": 100, "right": 136, "bottom": 148, "width": 120, "height": 48 },
              "padding_dp": { "left": 0, "top": 0, "right": 0, "bottom": 0 }
            },
            {
              "id": "small_icon_btn",
              "class": "ImageView",
              "bounds_dp": { "left": 16, "top": 160, "right": 48, "bottom": 192, "width": 32, "height": 32 },
              "padding_dp": { "left": 0, "top": 0, "right": 0, "bottom": 0 }
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `parseParameterMatrixJson correctly extracts parameter names and domain values`() {
        val matrixJson = """
            {
              "parameters": [
                { "name": "font_scale", "values": ["1.0", "1.5", "2.0"] },
                { "name": "dark_mode", "values": ["true", "false"] }
              ]
            }
        """.trimIndent()

        val parsed = AutonomousCrawlerEngine.parseParameterMatrixJson(matrixJson)
        assertEquals(2, parsed.size)
        assertEquals("font_scale", parsed[0].name)
        assertEquals(listOf("1.0", "1.5", "2.0"), parsed[0].values)
        assertEquals("dark_mode", parsed[1].name)
        assertEquals(listOf("true", "false"), parsed[1].values)
    }

    @Test
    fun `parseAuditSnapshotFromJson extracts activities dimensions violations and elements`() {
        val snapshot = AutonomousCrawlerEngine.parseAuditSnapshotFromJson(sampleAuditJson)
        assertNotNull(snapshot)
        assertEquals("SampleHomeActivity", snapshot.activity)
        assertEquals(2.0f, snapshot.density)
        assertEquals(412, snapshot.screenWidthDp)
        assertEquals(892, snapshot.screenHeightDp)
        assertEquals(1, snapshot.violationsCount)
        assertEquals(2, snapshot.elements.size)

        val checkoutBtn = snapshot.elements.first { it.id == "btn_checkout" }
        assertEquals(16, checkoutBtn.leftDp)
        assertEquals(100, checkoutBtn.topDp)
        assertEquals(120, checkoutBtn.widthDp)
        assertEquals(48, checkoutBtn.heightDp)
        assertTrue(checkoutBtn.passes48dp)

        val smallBtn = snapshot.elements.first { it.id == "small_icon_btn" }
        assertEquals(32, smallBtn.widthDp)
        assertEquals(false, smallBtn.passes48dp)
    }

    @Test
    fun `crawl executes exploration steps and records discovered state node and transitions`() {
        val fakeAdb = FakeAdbRunner(
            defaultResult = AdbResult(0, ""),
            responses = mapOf(
                "cat files/layout_audit.json" to AdbResult(0, sampleAuditJson)
            )
        )

        val config = CrawlCommandConfig(
            maxDepth = 5,
            maxStates = 2,
            strength = 3,
            delayMs = 0L,
            assertTouch = false
        )

        val result = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = config,
            adb = fakeAdb
        )

        assertTrue(result.isSuccess)
        assertEquals(1, result.totalStatesDiscovered)
        assertTrue(result.totalStepsExecuted >= 2)
        assertEquals(1, result.totalViolationsCount)
        assertTrue(fakeAdb.calls.any { it.contains("tap") })
        assertTrue(result.graph.transitions.isNotEmpty())
        assertTrue(result.graph.transitions.all { it.toHash != "pending" })
    }
}
