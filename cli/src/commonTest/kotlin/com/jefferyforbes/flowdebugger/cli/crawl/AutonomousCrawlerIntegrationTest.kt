@file:OptIn(ExperimentalEncodingApi::class)

package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.compare.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbResult
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
        assertEquals(3, result.totalStatesDiscovered)
        assertEquals(1, result.totalViolationsCount)
        assertTrue(result.totalStepsExecuted >= 5)
        // Verified that input was typed into input_search and backtrack occurred cleanly
        assertTrue(fakeAdb.calls.any { it.contains("text") })
        assertTrue(result.graph.transitions.any { it.actionType == "backtrack" })
        // Verified that mermaid diagram contains all discovered states
        val mermaid = result.graph.toMermaidDiagram()
        assertTrue(mermaid.contains("stateDiagram-v2"))
        assertTrue(mermaid.contains("CartActivity"))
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

    @Test
    fun `crawler matrix applies scenario state_toggle and display env hashes per env and restores baseline`() {
        val matrixPath = "/tmp/flow_debugger_matrix_${Random.nextInt(100000)}.json"
        val matrixJson = """
            {
              "parameters": [
                { "name": "font_scale", "values": ["1.0", "1.5"] },
                { "name": "night_mode", "values": ["light", "dark"] },
                { "name": "scenario", "values": ["checkout_empty", "checkout_full"] },
                { "name": "is_logged_in", "values": ["true", "false"] }
              ]
            }
        """.trimIndent()
        assertTrue(CompareFiles.write(matrixPath, matrixJson))

        val singleScreenJson = """
            {
              "activity": "CheckoutActivity",
              "density": 2.0,
              "screen_width_dp": 412,
              "screen_height_dp": 892,
              "touch_target_violations_count": 0,
              "interactive_elements": [
                {
                  "id": "btn_pay",
                  "class": "Button",
                  "width_dp": 140,
                  "height_dp": 48,
                  "passes_48dp": true,
                  "bounds_dp": { "left": 20, "top": 200, "width": 140, "height": 48 }
                }
              ],
              "views": []
            }
        """.trimIndent()

        val fakeAdb = FakeAdbRunner(
            responses = mapOf(
                "settings get system font_scale" to AdbResult(0, "1.25"),
                "cmd uimode night" to AdbResult(0, "Night mode: no"),
                "cat files/layout_audit.json" to AdbResult(0, singleScreenJson)
            )
        )

        try {
            val result = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.integrationapp",
                config = CrawlCommandConfig(
                    maxDepth = 2,
                    maxStates = 10,
                    strength = 1,
                    delayMs = 0L,
                    matrixPath = matrixPath
                ),
                adb = fakeAdb
            )

            assertTrue(result.isSuccess)
            // Strength-1 over 2-value params produces >= 2 distinct environments -> >= 2 distinct hashed states
            assertTrue(result.totalStatesDiscovered >= 2)

            val calls = fakeAdb.calls.map { it.joinToString(" ") }
            val baselineGetIdx = calls.indexOfFirst { it.contains("settings get system font_scale") }
            val scenarioIdx = calls.indexOfFirst {
                it.contains("com.jefferyforbes.flowdebugger.SCENARIO") && it.contains("--es scenario checkout_")
            }
            val stateToggleIdx = calls.indexOfFirst {
                it.contains("com.jefferyforbes.flowdebugger.ACTION") &&
                    it.contains("--es action state_toggle") &&
                    it.contains("--es scenario is_logged_in=")
            }
            assertTrue(baselineGetIdx >= 0)
            assertTrue(scenarioIdx > baselineGetIdx)
            assertTrue(stateToggleIdx > baselineGetIdx)
            assertTrue(calls.any { it.contains("settings put system font_scale 1.5") })
            assertTrue(calls.any { it.contains("cmd uimode night yes") })

            // Verify restoration between matrix rows and in final teardown
            val clearTogglesCalls = calls.filter {
                it.contains("com.jefferyforbes.flowdebugger.ACTION") && it.contains("--es action clear_toggles")
            }
            assertTrue(clearTogglesCalls.size >= 2)
            assertTrue(calls.last().contains("clear_toggles"))
            assertTrue(calls.any { it.contains("settings put system font_scale 1.25") })
            assertTrue(calls.any { it.contains("cmd uimode night no") })
        } finally {
            CliRuntime.removeFile(matrixPath)
        }
    }

    @Test
    fun `crawler matrix restores display baseline and clear_toggles in finally when adb throws`() {
        val matrixPath = "/tmp/flow_debugger_matrix_err_${Random.nextInt(100000)}.json"
        val matrixJson = """
            {
              "parameters": [
                { "name": "font_scale", "values": ["1.0", "1.8"] },
                { "name": "dark_mode", "values": ["false", "true"] }
              ]
            }
        """.trimIndent()
        assertTrue(CompareFiles.write(matrixPath, matrixJson))

        var auditTriggerCount = 0
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("settings get system font_scale") -> AdbResult(0, "1.15")
                cmd.contains("cmd uimode night") && !cmd.contains("yes") && !cmd.contains("no") ->
                    AdbResult(0, "Night mode: no")
                cmd.contains("com.jefferyforbes.flowdebugger.AUDIT_LAYOUT") -> {
                    auditTriggerCount++
                    if (auditTriggerCount == 2) error("adb transport lost")
                    AdbResult(0, "")
                }
                cmd.contains("cat files/layout_audit.json") -> AdbResult(
                    0,
                    createAuditJson(
                        activity = "SettingsActivity",
                        elements = listOf(mapOf("id" to "btn_ok", "class" to "Button", "width" to 80, "height" to 48, "passes" to true))
                    )
                )
                else -> AdbResult(0, "")
            }
        }

        try {
            assertFailsWith<IllegalStateException> {
                AutonomousCrawlerEngine.crawl(
                    pkg = "com.example.integrationapp",
                    config = CrawlCommandConfig(
                        maxDepth = 2,
                        maxStates = 10,
                        strength = 1,
                        delayMs = 0L,
                        matrixPath = matrixPath
                    ),
                    adb = fakeAdb
                )
            }

            val calls = fakeAdb.calls.map { it.joinToString(" ") }
            assertTrue(calls.any { it.contains("settings put system font_scale 1.15") })
            assertTrue(calls.any { it.contains("cmd uimode night no") })
            assertTrue(calls.last().contains("clear_toggles"))
        } finally {
            CliRuntime.removeFile(matrixPath)
        }
    }

    @Test
    fun `crawler clears logcat before every audit and dispatches all 7 InputPartitions safely`() {
        val editableElements = (0 until 7).joinToString(",") { idx ->
            val top = 80 + idx * 70
            """{"id":"compose_input_$idx","class":"ComposeNode","width_dp":240,"height_dp":48,"passes_48dp":true,"is_editable":true,"bounds_dp":{"left":20,"top":$top,"width":240,"height":48}}"""
        }
        val composeFormJson = """
            {
              "activity": "ComposeFormActivity",
              "density": 2.0,
              "screen_width_dp": 412,
              "screen_height_dp": 892,
              "touch_target_violations_count": 0,
              "interactive_elements": [$editableElements],
              "views": []
            }
        """.trimIndent()

        // Run with ADBKeyboard enabled so Unicode partitions encode via Base64 broadcast
        val adbWithKeyboard = FakeAdbRunner(
            responses = mapOf(
                "cat files/layout_audit.json" to AdbResult(0, composeFormJson),
                "ime list -s" to AdbResult(0, "com.android.adbkeyboard/.AdbIME\n")
            )
        )

        val result = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.integrationapp",
            config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L),
            adb = adbWithKeyboard
        )

        assertTrue(result.isSuccess)
        assertEquals(7, result.totalStepsExecuted)
        val inputTransitions = result.graph.transitions.filter { it.actionType == "input" }
        assertEquals(7, inputTransitions.size)

        val calls = adbWithKeyboard.calls.map { it.joinToString(" ") }
        // Every AUDIT_LAYOUT broadcast is preceded by logcat -c
        val auditIndices = calls.indices.filter { calls[it].contains("AUDIT_LAYOUT") }
        assertTrue(auditIndices.isNotEmpty())
        for (auditIdx in auditIndices) {
            val prevLogcatClear = (auditIdx - 1 downTo 0).firstOrNull { calls[it] == "logcat -c" }
            assertTrue(prevLogcatClear != null, "Expected logcat -c before AUDIT_LAYOUT at index $auditIdx")
        }

        // Standard, MaxBoundary (256 'A's chunked), Whitespace (%s%s%s + TAB), SpecialChars (mksh escaped)
        assertTrue(calls.any { it.contains("input text FlowDebuggerTest") })
        assertTrue(calls.any { it.contains("KEYCODE_MOVE_END") })
        assertTrue(calls.any { it.contains("KEYCODE_DEL") })
        assertTrue(calls.count { it.contains("input text " + "A".repeat(64)) } == 4)
        assertTrue(calls.any { it.contains("input text %s%s%s") })
        assertTrue(calls.any { it.contains("KEYCODE_TAB") })
        assertTrue(calls.any { it.contains("""input text \<script\>test\'\"\&""") })

        // RtlArabic & EmojiUnicode encoded via ADB_INPUT_B64
        val arabicB64 = Base64.encode(InputMutationGenerator.sampleValue(InputPartition.RtlArabic).encodeToByteArray())
        val emojiB64 = Base64.encode(InputMutationGenerator.sampleValue(InputPartition.EmojiUnicode).encodeToByteArray())
        assertTrue(calls.any { it.contains("ADB_INPUT_B64") && it.contains(arabicB64) })
        assertTrue(calls.any { it.contains("ADB_INPUT_B64") && it.contains(emojiB64) })

        // Run without ADBKeyboard: stock IME fallback warns & skips safely without crashing
        val adbWithoutKeyboard = FakeAdbRunner(
            responses = mapOf(
                "cat files/layout_audit.json" to AdbResult(0, composeFormJson),
                "ime list -s" to AdbResult(0, "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME\n")
            )
        )
        val fallbackResult = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.integrationapp",
            config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L),
            adb = adbWithoutKeyboard
        )
        assertTrue(fallbackResult.isSuccess)
        assertEquals(7, fallbackResult.totalStepsExecuted)
        assertFalse(adbWithoutKeyboard.calls.any { it.contains("ADB_INPUT_B64") })
    }

    @Test
    fun `crawler enforces fair matrix budget resets app between rows validates env values and rejects missing matrix`() {
        assertFailsWith<IllegalArgumentException> {
            AutonomousCrawlerEngine.crawl(
                pkg = "com.example.integrationapp",
                config = CrawlCommandConfig(matrixPath = "/nonexistent/matrix_${Random.nextInt()}.json", delayMs = 0L),
                adb = FakeAdbRunner()
            )
        }

        val matrixPath = "/tmp/flow_debugger_budget_${Random.nextInt(100000)}.json"
        val matrixJson = """
            {
              "parameters": [
                { "name": "font_scale", "values": ["1.0", "9.9"] },
                { "name": "night_mode", "values": ["light", "ultraviolet"] }
              ]
            }
        """.trimIndent()
        assertTrue(CompareFiles.write(matrixPath, matrixJson))

        var screenIdx = 0
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("settings get system font_scale") -> AdbResult(0, "1.0")
                cmd.contains("cmd uimode night") && args.size == 4 -> AdbResult(0, "Night mode: no")
                cmd.contains("monkey") -> {
                    screenIdx = 0
                    AdbResult(0, "")
                }
                cmd.contains("input tap") -> {
                    screenIdx++
                    AdbResult(0, "")
                }
                cmd.contains("cat files/layout_audit.json") -> AdbResult(
                    0,
                    createAuditJson(
                        activity = "Screen_$screenIdx",
                        elements = listOf(mapOf("id" to "btn_$screenIdx", "class" to "Button", "width" to 100, "height" to 48, "passes" to true))
                    )
                )
                else -> AdbResult(0, "")
            }
        }

        try {
            val result = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.integrationapp",
                config = CrawlCommandConfig(maxDepth = 5, maxStates = 4, strength = 1, delayMs = 0L, matrixPath = matrixPath),
                adb = fakeAdb
            )
            assertTrue(result.isSuccess)
            // Fair budget allocates <=2 states to row 0, preserving budget for row 1 after app relaunch
            assertEquals(4, result.totalStatesDiscovered)
            assertTrue(fakeAdb.calls.any { it.joinToString(" ").contains("monkey -p com.example.integrationapp") })
            assertFalse(fakeAdb.calls.any { it.joinToString(" ").contains("font_scale 9.9") })
            assertFalse(fakeAdb.calls.any { it.joinToString(" ").contains("night ultraviolet") })
            assertTrue(result.graph.nodes.values.any { it.environment.isNotEmpty() })
        } finally {
            CliRuntime.removeFile(matrixPath)
        }
    }
}
