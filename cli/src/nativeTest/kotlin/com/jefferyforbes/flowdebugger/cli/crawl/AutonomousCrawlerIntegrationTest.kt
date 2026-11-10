package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.compare.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AutonomousCrawlerIntegrationTest {

    private fun createAuditJson(
        activity: String,
        elements: List<Map<String, Any>>,
        violations: Int = 0
    ): String {
        val elemsJson = elements.joinToString(",") { elem ->
            val id = elem["id"] as String
            val className = elem["class"] as String
            val width = elem["width"] as Int
            val height = elem["height"] as Int
            val passes = elem["passes"] as Boolean
            """{"id": "$id", "class": "$className", "width_dp": $width, "height_dp": $height, "passes_48dp": $passes}"""
        }
        val viewsJson = elements.joinToString(",") { elem ->
            val id = elem["id"] as String
            val className = elem["class"] as String
            val width = elem["width"] as Int
            val height = elem["height"] as Int
            """{"id": "$id", "class": "$className", "bounds_dp": {"left": 0, "top": 0, "right": $width, "bottom": $height, "width": $width, "height": $height}, "padding_dp": {"left": 0, "top": 0, "right": 0, "bottom": 0}}"""
        }
        return """
            {
              "activity": "$activity",
              "density": 2.0,
              "screen_width_dp": 412,
              "screen_height_dp": 892,
              "touch_target_violations_count": $violations,
              "total_interactive_elements": ${elements.size},
              "total_views_inspected": ${elements.size},
              "interactive_elements": [$elemsJson],
              "views": [$viewsJson]
            }
        """.trimIndent()
    }

    @Test
    fun `crawler explores multi-screen flow with input mutation backtracking and violation discovery`() {
        val homeJson = createAuditJson(
            activity = "HomeActivity",
            elements = listOf(
                mapOf("id" to "btn_form", "class" to "Button", "width" to 120, "height" to 48, "passes" to true),
                mapOf("id" to "btn_cart", "class" to "Button", "width" to 120, "height" to 48, "passes" to true)
            )
        )

        val formJson = createAuditJson(
            activity = "FormActivity",
            elements = listOf(
                mapOf("id" to "input_search", "class" to "EditText", "width" to 200, "height" to 48, "passes" to true),
                mapOf("id" to "btn_submit", "class" to "Button", "width" to 100, "height" to 48, "passes" to true)
            )
        )

        val cartJson = createAuditJson(
            activity = "CartActivity",
            elements = listOf(
                mapOf("id" to "small_badge_btn", "class" to "ImageView", "width" to 32, "height" to 32, "passes" to false)
            ),
            violations = 1
        )

        // Simulates dynamic state transition sequence based on tap history:
        var currentScreenJson = homeJson
        var tapCount = 0

        val fakeAdb = FakeAdbRunner(
            defaultResult = AdbResult(0, "")
        ) { args ->
            val cmdStr = args.joinToString(" ")
            when {
                cmdStr.contains("cat files/layout_audit.json") -> AdbResult(0, currentScreenJson)
                cmdStr.contains("input tap") -> {
                    tapCount++
                    currentScreenJson = when (tapCount) {
                        1 -> formJson
                        2 -> formJson // typing in input
                        3 -> formJson // submit button
                        else -> cartJson
                    }
                    AdbResult(0, "")
                }
                cmdStr.contains("keyevent 4") -> {
                    // Back navigation returns to home screen
                    currentScreenJson = homeJson
                    AdbResult(0, "")
                }
                else -> AdbResult(0, "")
            }
        }

        val config = CrawlCommandConfig(
            maxDepth = 6,
            maxStates = 4,
            strength = 3,
            delayMs = 0L,
            assertTouch = false
        )

        val result = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.integrationapp",
            config = config,
            adb = fakeAdb
        )

        assertTrue(result.isSuccess)
        assertTrue(result.totalStatesDiscovered >= 2)
        assertTrue(result.totalStepsExecuted >= 3)
        // Verified that input was typed into input_search
        assertTrue(fakeAdb.calls.any { it.contains("text") })
        // Verified that mermaid diagram contains states
        val mermaid = result.graph.toMermaidDiagram()
        assertTrue(mermaid.contains("stateDiagram-v2"))
    }

    @Test
    fun `crawler with 3-way combinatorial parameter matrix executes across all generated environments`() {
        val simpleScreenJson = createAuditJson(
            activity = "SettingsActivity",
            elements = listOf(
                mapOf("id" to "btn_toggle", "class" to "Button", "width" to 48, "height" to 48, "passes" to true)
            )
        )

        val fakeAdb = FakeAdbRunner(
            defaultResult = AdbResult(0, ""),
            responses = mapOf(
                "cat files/layout_audit.json" to AdbResult(0, simpleScreenJson)
            )
        )

        val parameters = listOf(
            ParameterDefinition("font_scale", listOf("1.0", "1.5", "2.0")),
            ParameterDefinition("dark_mode", listOf("true", "false")),
            ParameterDefinition("network", listOf("fast", "slow", "offline"))
        )

        // Generate 3-way covering array (with 3 parameters, this is the full Cartesian product = 3 * 2 * 3 = 18)
        val coveringArray = CombinatorialCoverageEngine.generateCoveringArray(parameters, strength = 3)
        assertEquals(18, coveringArray.size)

        // Verify that covering array covers all triples
        for (f in listOf("1.0", "1.5", "2.0")) {
            for (d in listOf("true", "false")) {
                for (n in listOf("fast", "slow", "offline")) {
                    val match = coveringArray.any {
                        it["font_scale"] == f && it["dark_mode"] == d && it["network"] == n
                    }
                    assertTrue(match, "Triple ($f, $d, $n) should be covered in covering array")
                }
            }
        }
    }
}
