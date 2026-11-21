package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.compare.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

    @Test
    fun `parseAuditSnapshotFromJson prioritizes explicit is_editable over class name heuristic`() {
        val composeJson = """
            {
              "activity": "LoginActivity",
              "density": 2.0,
              "screen_width_dp": 412,
              "screen_height_dp": 892,
              "touch_target_violations_count": 0,
              "interactive_elements": [
                {
                  "id": "compose_email",
                  "class": "ComposeNode",
                  "width_dp": 240,
                  "height_dp": 56,
                  "passes_48dp": true,
                  "is_editable": true,
                  "bounds_dp": { "left": 24, "top": 120, "right": 264, "bottom": 176, "width": 240, "height": 56 }
                },
                {
                  "id": "btn_edit_profile",
                  "class": "EditButton",
                  "width_dp": 120,
                  "height_dp": 48,
                  "passes_48dp": true,
                  "is_editable": false,
                  "bounds_dp": { "left": 24, "top": 200, "right": 144, "bottom": 248, "width": 120, "height": 48 }
                },
                {
                  "id": "legacy_edit_box",
                  "class": "AppCompatEditText",
                  "width_dp": 200,
                  "height_dp": 48,
                  "passes_48dp": true
                },
                {
                  "id": "input_promo",
                  "class": "CustomContainer",
                  "width_dp": 180,
                  "height_dp": 48,
                  "passes_48dp": true
                },
                {
                  "id": "btn_search_icon",
                  "class": "SearchButton",
                  "width_dp": 48,
                  "height_dp": 48,
                  "passes_48dp": true
                }
              ],
              "views": []
            }
        """.trimIndent()

        val snapshot = AutonomousCrawlerEngine.parseAuditSnapshotFromJson(composeJson)
        assertNotNull(snapshot)
        assertEquals(5, snapshot.elements.size)

        val composeEmail = snapshot.elements.first { it.id == "compose_email" }
        assertTrue(composeEmail.isEditable)
        assertTrue(composeEmail.isInputField)

        val editButton = snapshot.elements.first { it.id == "btn_edit_profile" }
        assertFalse(editButton.isEditable)
        assertFalse(editButton.isInputField)

        val legacyEdit = snapshot.elements.first { it.id == "legacy_edit_box" }
        assertTrue(legacyEdit.isEditable)
        assertTrue(legacyEdit.isInputField)

        val inputPromo = snapshot.elements.first { it.id == "input_promo" }
        assertTrue(inputPromo.isEditable)
        assertTrue(inputPromo.isInputField)

        val searchBtn = snapshot.elements.first { it.id == "btn_search_icon" }
        assertFalse(searchBtn.isEditable)
        assertFalse(searchBtn.isInputField)
    }

    @Test
    fun `parseAuditSnapshotFromJson reads direct bounds_dp consumes duplicate no-id views pool and skips zero-area`() {
        val json = """
            {
              "activity": "CatalogActivity",
              "density": 0.0,
              "screen_width_dp": 412,
              "screen_height_dp": 892,
              "touch_target_violations_count": 0,
              "interactive_elements": [
                {
                  "id": "direct_rect",
                  "class": "ComposeNode",
                  "passes_48dp": true,
                  "bounds_dp": { "left": 20, "top": 40, "right": 140, "bottom": 88 }
                },
                {
                  "id": "no-id",
                  "class": "Button",
                  "width_dp": 120,
                  "height_dp": 48,
                  "passes_48dp": true
                },
                {
                  "id": "no-id",
                  "class": "Button",
                  "width_dp": 80,
                  "height_dp": 48,
                  "passes_48dp": true
                },
                {
                  "id": "zero_width",
                  "class": "View",
                  "width_dp": 0,
                  "height_dp": 48,
                  "passes_48dp": false
                },
                {
                  "id": "zero_bounds_rect",
                  "class": "ComposeNode",
                  "passes_48dp": false,
                  "bounds_dp": { "left": 50, "top": 50, "right": 50, "bottom": 98 }
                },
                {
                  "id": "negative_height",
                  "class": "View",
                  "width_dp": 48,
                  "height_dp": -4,
                  "passes_48dp": false
                }
              ],
              "views": [
                {
                  "id": "direct_rect",
                  "bounds_dp": { "left": 999, "top": 999, "width": 10, "height": 10 }
                },
                {
                  "id": "no-id",
                  "bounds_dp": { "left": 16, "top": 100, "width": 120, "height": 48 }
                },
                {
                  "id": "no-id",
                  "bounds_dp": { "left": 16, "top": 200, "width": 80, "height": 48 }
                }
              ]
            }
        """.trimIndent()

        val snapshot = AutonomousCrawlerEngine.parseAuditSnapshotFromJson(json)
        assertNotNull(snapshot)
        assertEquals(1.0f, snapshot.density)
        assertEquals(3, snapshot.elements.size)

        val direct = snapshot.elements[0]
        assertEquals("direct_rect", direct.id)
        assertEquals(20, direct.leftDp)
        assertEquals(40, direct.topDp)
        assertEquals(120, direct.widthDp)
        assertEquals(48, direct.heightDp)

        val firstNoId = snapshot.elements[1]
        val secondNoId = snapshot.elements[2]
        assertEquals(16, firstNoId.leftDp)
        assertEquals(100, firstNoId.topDp)
        assertEquals(120, firstNoId.widthDp)
        assertEquals(16, secondNoId.leftDp)
        assertEquals(200, secondNoId.topDp)
        assertEquals(80, secondNoId.widthDp)
        assertTrue(firstNoId.uniqueKey() != secondNoId.uniqueKey())
    }

    @Test
    fun `crawl explores duplicate no-id siblings at distinct rects and clamps tap coordinates`() {
        val siblingJson = """
            {
              "activity": "ListActivity",
              "density": 2.0,
              "screen_width_dp": 412,
              "screen_height_dp": 892,
              "touch_target_violations_count": 0,
              "interactive_elements": [
                {
                  "id": "no-id",
                  "class": "Button",
                  "width_dp": 100,
                  "height_dp": 48,
                  "passes_48dp": true
                },
                {
                  "id": "no-id",
                  "class": "Button",
                  "width_dp": 100,
                  "height_dp": 48,
                  "passes_48dp": true,
                  "bounds_dp": { "left": 450, "top": 950, "width": 100, "height": 48 }
                }
              ],
              "views": [
                {
                  "id": "no-id",
                  "bounds_dp": { "left": 16, "top": 100, "width": 100, "height": 48 }
                }
              ]
            }
        """.trimIndent()

        val fakeAdb = FakeAdbRunner(
            responses = mapOf("cat files/layout_audit.json" to AdbResult(0, siblingJson))
        )
        val config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L)
        val result = AutonomousCrawlerEngine.crawl("com.example.testapp", config, fakeAdb)

        val tapCalls = fakeAdb.calls.filter { it.contains("input") && it.contains("tap") }
        assertEquals(2, tapCalls.size)
        // First sibling: (16 + 50) * 2 = 132, (100 + 24) * 2 = 248
        assertEquals(listOf("shell", "input", "tap", "132", "248"), tapCalls[0])
        // Second sibling offscreen: clamped to [0, 823] x [0, 1783]
        assertEquals(listOf("shell", "input", "tap", "823", "1783"), tapCalls[1])
        assertEquals(2, result.totalStepsExecuted)
    }

    @Test
    fun `crawl enforces maxDepth zero maxStates zero and maxDepth one boundaries`() {
        val homeJson = auditJsonWithElements(
            activity = "HomeActivity",
            elements = listOf("""{"id":"btn_detail","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
        )
        val detailJson = auditJsonWithElements(
            activity = "DetailActivity",
            elements = listOf("""{"id":"btn_sub","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
        )
        val subDetailJson = auditJsonWithElements(
            activity = "SubDetailActivity",
            elements = listOf("""{"id":"btn_leaf","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
        )

        // maxDepth = 0 captures root only without dispatching any actions
        val zeroDepthAdb = FakeAdbRunner(responses = mapOf("cat files/layout_audit.json" to AdbResult(0, homeJson)))
        val zeroDepthResult = AutonomousCrawlerEngine.crawl(
            "com.example.testapp",
            CrawlCommandConfig(maxDepth = 0, maxStates = 5, delayMs = 0L),
            zeroDepthAdb
        )
        assertEquals(1, zeroDepthResult.totalStatesDiscovered)
        assertEquals(0, zeroDepthResult.totalStepsExecuted)
        assertEquals(0, zeroDepthAdb.count("input tap"))
        assertEquals(0, zeroDepthAdb.count("keyevent 4"))

        // maxStates = 0 captures root only without dispatching any actions
        val zeroStatesAdb = FakeAdbRunner(responses = mapOf("cat files/layout_audit.json" to AdbResult(0, homeJson)))
        val zeroStatesResult = AutonomousCrawlerEngine.crawl(
            "com.example.testapp",
            CrawlCommandConfig(maxDepth = 5, maxStates = 0, delayMs = 0L),
            zeroStatesAdb
        )
        assertEquals(1, zeroStatesResult.totalStatesDiscovered)
        assertEquals(0, zeroStatesResult.totalStepsExecuted)
        assertEquals(0, zeroStatesAdb.count("input tap"))

        // maxDepth = 1 explores depth 1 (Detail) and backtracks, never tapping into depth 2 (SubDetail)
        var screen = "home"
        val depthOneAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("cat files/layout_audit.json") -> AdbResult(
                    0,
                    when (screen) {
                        "home" -> homeJson
                        "detail" -> detailJson
                        else -> subDetailJson
                    }
                )
                cmd.contains("input tap") -> {
                    screen = if (screen == "home") "detail" else "subdetail"
                    AdbResult(0, "")
                }
                cmd.contains("keyevent 4") -> {
                    screen = if (screen == "detail") "home" else "detail"
                    AdbResult(0, "")
                }
                else -> AdbResult(0, "")
            }
        }
        val depthOneResult = AutonomousCrawlerEngine.crawl(
            "com.example.testapp",
            CrawlCommandConfig(maxDepth = 1, maxStates = 10, delayMs = 0L),
            depthOneAdb
        )
        val activities = depthOneResult.graph.nodes.values.map { it.activityName }.toSet()
        assertEquals(setOf("HomeActivity", "DetailActivity"), activities)
        assertFalse(activities.contains("SubDetailActivity"))
        assertEquals(1, depthOneAdb.count("input tap"))
        assertEquals(1, depthOneAdb.count("keyevent 4"))
    }

    @Test
    fun `crawl blacklists deadBacktrackStates after two swallowed KEYCODE_BACK attempts`() {
        val homeJson = auditJsonWithElements(
            activity = "HomeActivity",
            elements = listOf("""{"id":"btn_modal","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
        )
        val modalJson = auditJsonWithElements(
            activity = "LockedModalActivity",
            elements = listOf("""{"id":"btn_stay","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":100,"width":120,"height":48}}""")
        )

        var onModal = false
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("cat files/layout_audit.json") -> AdbResult(0, if (onModal) modalJson else homeJson)
                cmd.contains("input tap") -> {
                    onModal = true
                    AdbResult(0, "")
                }
                // Modal swallows KEYCODE_BACK without dismissing
                cmd.contains("keyevent 4") -> AdbResult(0, "")
                else -> AdbResult(0, "")
            }
        }

        val result = AutonomousCrawlerEngine.crawl(
            "com.example.testapp",
            CrawlCommandConfig(maxDepth = 5, maxStates = 10, delayMs = 0L),
            fakeAdb
        )

        assertEquals(2, result.totalStatesDiscovered)
        assertEquals(4, result.totalStepsExecuted) // tap modal, tap btn_stay, back#1, back#2 -> Terminate
        assertEquals(2, fakeAdb.count("keyevent 4"))
        val backtrackTransitions = result.graph.transitions.filter { it.actionType == "backtrack" }
        assertEquals(2, backtrackTransitions.size)
        assertTrue(backtrackTransitions.all { it.fromHash == it.toHash })
    }

    @Test
    fun `crawl drops unconfirmed exit transition without self-loop and runs post-loop final audit`() {
        val homeJson = auditJsonWithElements(
            activity = "HomeActivity",
            elements = listOf("""{"id":"btn_exit","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
        )

        var exited = false
        val exitAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("cat files/layout_audit.json") ->
                    if (exited) AdbResult(1, "") else AdbResult(0, homeJson)
                cmd.contains("input tap") -> {
                    exited = true
                    AdbResult(0, "")
                }
                else -> AdbResult(0, "")
            }
        }

        // maxStates = 1 exits the loop right after tapping btn_exit, then post-loop final audit observes null
        val exitResult = AutonomousCrawlerEngine.crawl(
            "com.example.testapp",
            CrawlCommandConfig(maxDepth = 5, maxStates = 1, delayMs = 0L),
            exitAdb
        )
        assertEquals(1, exitResult.totalStatesDiscovered)
        assertEquals(1, exitResult.totalStepsExecuted)
        assertTrue(exitResult.graph.transitions.isEmpty())

        // maxStates = 1 staying on HomeActivity confirms transition via single post-loop observation
        val stayAdb = FakeAdbRunner(responses = mapOf("cat files/layout_audit.json" to AdbResult(0, homeJson)))
        val stayResult = AutonomousCrawlerEngine.crawl(
            "com.example.testapp",
            CrawlCommandConfig(maxDepth = 5, maxStates = 1, delayMs = 0L),
            stayAdb
        )
        assertEquals(1, stayResult.totalStatesDiscovered)
        assertEquals(1, stayResult.graph.transitions.size)
        assertEquals("btn_exit", stayResult.graph.transitions.first().targetElementId)
    }

    @Test
    fun `crawl unwinds historyStack when forward action cycles back to an ancestor state`() {
        val homeJson = auditJsonWithElements(
            activity = "HomeActivity",
            elements = listOf("""{"id":"btn_next","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
        )
        val confirmJson = auditJsonWithElements(
            activity = "ConfirmActivity",
            elements = listOf("""{"id":"btn_done_home","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":50,"width":120,"height":48}}""")
        )

        var current = "home"
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("cat files/layout_audit.json") ->
                    AdbResult(0, if (current == "home") homeJson else confirmJson)
                cmd.contains("input tap") -> {
                    current = if (current == "home") "confirm" else "home"
                    AdbResult(0, "")
                }
                else -> AdbResult(0, "")
            }
        }

        val result = AutonomousCrawlerEngine.crawl(
            "com.example.testapp",
            CrawlCommandConfig(maxDepth = 5, maxStates = 5, delayMs = 0L),
            fakeAdb
        )

        assertEquals(2, result.totalStatesDiscovered)
        // Only 2 taps (home -> confirm, confirm -> home); stack unwound so 0 KEYCODE_BACK calls needed
        assertEquals(2, result.totalStepsExecuted)
        assertEquals(0, fakeAdb.count("keyevent 4"))
    }

    @Test
    fun `selectInputPartition cycles deterministically across all 7 partitions starting with Standard`() {
        val expected = listOf(
            InputPartition.Standard,
            InputPartition.Empty,
            InputPartition.MaxBoundary,
            InputPartition.RtlArabic,
            InputPartition.EmojiUnicode,
            InputPartition.Whitespace,
            InputPartition.SpecialChars,
            InputPartition.Standard
        )
        expected.forEachIndexed { idx, partition ->
            assertEquals(partition, AutonomousCrawlerEngine.selectInputPartition(idx))
        }
        assertEquals(InputPartition.SpecialChars, AutonomousCrawlerEngine.selectInputPartition(-1))
    }

    private fun auditJsonWithElements(activity: String, elements: List<String>): String {
        return """
            {
              "activity": "$activity",
              "density": 2.0,
              "screen_width_dp": 412,
              "screen_height_dp": 892,
              "touch_target_violations_count": 0,
              "interactive_elements": [${elements.joinToString(",")}],
              "views": []
            }
        """.trimIndent()
    }

    @Test
    fun `crawl handles backtrack unrelated landing oscillation TextField heuristic and fail closed tap`() {
        // Unrelated landing preserves historyStack & terminates 2-state backtrack A<->B oscillation
        val home = auditJsonWithElements(
            "HomeActivity",
            listOf("""{"id":"btn_go","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
        )
        val screenA = auditJsonWithElements(
            "ScreenA",
            listOf("""{"id":"btn_b","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
        )
        val screenB = auditJsonWithElements("ScreenB", emptyList())

        var state = "home"
        val oscillationAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("cat files/layout_audit.json") -> AdbResult(
                    0,
                    when (state) {
                        "home" -> home
                        "a" -> screenA
                        else -> screenB
                    }
                )
                cmd.contains("input tap") -> {
                    state = if (state == "home") "a" else "b"
                    AdbResult(0, "")
                }
                cmd.contains("keyevent 4") -> {
                    state = if (state == "b") "a" else "b"
                    AdbResult(0, "")
                }
                else -> AdbResult(0, "")
            }
        }
        val oscResult = AutonomousCrawlerEngine.crawl("com.example.testapp", CrawlCommandConfig(maxDepth = 5, maxStates = 10, delayMs = 0L), oscillationAdb)
        assertEquals(3, oscResult.totalStatesDiscovered)
        assertTrue(oscResult.totalStepsExecuted < 10)

        // Legacy TextField + failed tap skips text injection
        val textFieldJson = auditJsonWithElements(
            "ComposeTextActivity",
            listOf("""{"id":"email_box","class":"BasicTextField","width_dp":200,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":200,"height":48}}""")
        )
        val parsedTf = AutonomousCrawlerEngine.parseAuditSnapshotFromJson(textFieldJson)
        assertNotNull(parsedTf)
        assertTrue(parsedTf.elements.single().isEditable)

        val failedTapAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("cat files/layout_audit.json") -> AdbResult(0, textFieldJson)
                cmd.contains("input tap") -> AdbResult(1, "failed tap")
                else -> AdbResult(0, "")
            }
        }
        val failedTapRes = AutonomousCrawlerEngine.crawl("com.example.testapp", CrawlCommandConfig(maxDepth = 2, maxStates = 2, delayMs = 0L), failedTapAdb)
        assertEquals(0, failedTapAdb.count("input text"))
        assertTrue(failedTapRes.graph.transitions.any { it.actionType == "tap_failed" })
    }

    @Test
    fun `parseAuditSnapshotFromJson parses actions array and identifies ScrollBy semantics`() {
        val auditJson = """
            {
              "activity": "ScrollableListActivity",
              "density": 2.0,
              "screen_width_dp": 400,
              "screen_height_dp": 800,
              "touch_target_violations_count": 0,
              "interactive_elements": [
                {
                  "id": "item_list",
                  "class": "LazyColumn",
                  "width_dp": 400,
                  "height_dp": 700,
                  "passes_48dp": true,
                  "actions": ["ScrollBy"],
                  "bounds_dp": { "left": 0, "top": 50, "right": 400, "bottom": 750, "width": 400, "height": 700 }
                },
                {
                  "id": "btn_add",
                  "class": "Button",
                  "width_dp": 100,
                  "height_dp": 48,
                  "passes_48dp": true,
                  "actions": ["OnClick"],
                  "bounds_dp": { "left": 16, "top": 760, "right": 116, "bottom": 808, "width": 100, "height": 48 }
                }
              ]
            }
        """.trimIndent()

        val snapshot = AutonomousCrawlerEngine.parseAuditSnapshotFromJson(auditJson)
        assertNotNull(snapshot)
        val listElem = snapshot.elements.first { it.id == "item_list" }
        assertTrue(listElem.hasScrollBy)
        assertEquals(listOf("ScrollBy"), listElem.actions)

        val btnElem = snapshot.elements.first { it.id == "btn_add" }
        assertFalse(btnElem.hasScrollBy)
        assertEquals(listOf("OnClick"), btnElem.actions)
    }

    @Test
    fun `crawl dispatches input swipe gesture for ScrollBy elements and bounds coordinate calculations`() {
        val scrollAuditJson = """
            {
              "activity": "ScrollableListActivity",
              "density": 2.0,
              "screen_width_dp": 400,
              "screen_height_dp": 800,
              "touch_target_violations_count": 0,
              "interactive_elements": [
                {
                  "id": "scrollable_container",
                  "class": "LazyColumn",
                  "width_dp": 400,
                  "height_dp": 600,
                  "passes_48dp": true,
                  "actions": ["ScrollBy"],
                  "bounds_dp": { "left": 0, "top": 100, "right": 400, "bottom": 700, "width": 400, "height": 600 }
                }
              ]
            }
        """.trimIndent()

        val fakeAdb = FakeAdbRunner(
            defaultResult = AdbResult(0, ""),
            responses = mapOf(
                "cat files/layout_audit.json" to AdbResult(0, scrollAuditJson)
            )
        )

        val config = CrawlCommandConfig(
            maxDepth = 2,
            maxStates = 2,
            delayMs = 0L
        )

        val result = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = config,
            adb = fakeAdb
        )

        assertTrue(result.isSuccess)
        val swipeCall = fakeAdb.calls.firstOrNull { it.contains("swipe") }
        assertNotNull(swipeCall)

        // Density is 2.0. Container bounds: left=0, top=100dp (200px), width=400dp (800px), height=600dp (1200px), bottom=1400px, screenHeight=1600px
        // cx = 400 (center of 0..800px)
        // startY = 200 + (1200 * 0.8) = 1160
        // endY = 200 + (1200 * 0.2) = 440
        assertEquals(listOf("shell", "input", "swipe", "400", "1160", "400", "440", "300"), swipeCall)
        assertTrue(result.graph.transitions.any { it.actionType == AutonomousCrawlerEngine.ACTION_SCROLL && it.targetElementId == "scrollable_container" })
    }

    @Test
    fun `crawl prioritizes actionable non-scroll elements before executing scroll gestures`() {
        val auditJson = """
            {
              "activity": "FeedActivity",
              "density": 1.0,
              "screen_width_dp": 400,
              "screen_height_dp": 800,
              "touch_target_violations_count": 0,
              "interactive_elements": [
                {
                  "id": "scroll_feed",
                  "class": "LazyColumn",
                  "width_dp": 400,
                  "height_dp": 700,
                  "passes_48dp": true,
                  "actions": ["ScrollBy"],
                  "bounds_dp": { "left": 0, "top": 50, "right": 400, "bottom": 750, "width": 400, "height": 700 }
                },
                {
                  "id": "btn_filter",
                  "class": "Button",
                  "width_dp": 80,
                  "height_dp": 48,
                  "passes_48dp": true,
                  "actions": ["OnClick"],
                  "bounds_dp": { "left": 16, "top": 0, "right": 96, "bottom": 48, "width": 80, "height": 48 }
                }
              ]
            }
        """.trimIndent()

        val fakeAdb = FakeAdbRunner(
            defaultResult = AdbResult(0, ""),
            responses = mapOf(
                "cat files/layout_audit.json" to AdbResult(0, auditJson)
            )
        )

        val result = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = CrawlCommandConfig(maxDepth = 3, maxStates = 2, delayMs = 0L),
            adb = fakeAdb
        )

        assertTrue(result.isSuccess)
        val actionCalls = fakeAdb.calls.filter { it.contains("tap") || it.contains("swipe") }
        assertTrue(actionCalls.size >= 2)
        // First action must be tap on btn_filter
        assertTrue(actionCalls[0].contains("tap"))
        // Subsequent action is scroll swipe
        assertTrue(actionCalls[1].contains("swipe"))
    }

    @Test
    fun `crawl bounds scroll execution per state hash up to MAX_SCROLLS_PER_STATE and terminates loops`() {
        val staticScrollJson = """
            {
              "activity": "StaticListActivity",
              "density": 1.0,
              "screen_width_dp": 400,
              "screen_height_dp": 800,
              "touch_target_violations_count": 0,
              "interactive_elements": [
                {
                  "id": "fixed_list",
                  "class": "LazyColumn",
                  "width_dp": 400,
                  "height_dp": 800,
                  "passes_48dp": true,
                  "actions": ["ScrollBy"],
                  "bounds_dp": { "left": 0, "top": 0, "right": 400, "bottom": 800, "width": 400, "height": 800 }
                }
              ]
            }
        """.trimIndent()

        val fakeAdb = FakeAdbRunner(
            defaultResult = AdbResult(0, ""),
            responses = mapOf(
                "cat files/layout_audit.json" to AdbResult(0, staticScrollJson)
            )
        )

        val result = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = CrawlCommandConfig(maxDepth = 10, maxStates = 10, delayMs = 0L),
            adb = fakeAdb
        )

        assertTrue(result.isSuccess)
        val swipeCount = fakeAdb.calls.count { it.contains("swipe") }
        assertTrue(swipeCount <= AutonomousCrawlerEngine.MAX_SCROLLS_PER_STATE)
    }

    @Test
    fun `crawl discovers below-the-fold elements and audits them after scroll gesture`() {
        val screenTopJson = """
            {
              "activity": "ProductDetailActivity",
              "density": 1.0,
              "screen_width_dp": 400,
              "screen_height_dp": 800,
              "touch_target_violations_count": 0,
              "interactive_elements": [
                {
                  "id": "scroll_view",
                  "class": "LazyColumn",
                  "width_dp": 400,
                  "height_dp": 800,
                  "passes_48dp": true,
                  "actions": ["ScrollBy"],
                  "bounds_dp": { "left": 0, "top": 0, "right": 400, "bottom": 800, "width": 400, "height": 800 }
                },
                {
                  "id": "header_cart_btn",
                  "class": "Button",
                  "width_dp": 48,
                  "height_dp": 48,
                  "passes_48dp": true,
                  "actions": ["OnClick"],
                  "bounds_dp": { "left": 340, "top": 10, "right": 388, "bottom": 58, "width": 48, "height": 48 }
                }
              ]
            }
        """.trimIndent()

        val screenScrolledJson = """
            {
              "activity": "ProductDetailActivity",
              "density": 1.0,
              "screen_width_dp": 400,
              "screen_height_dp": 800,
              "touch_target_violations_count": 1,
              "interactive_elements": [
                {
                  "id": "scroll_view",
                  "class": "LazyColumn",
                  "width_dp": 400,
                  "height_dp": 800,
                  "passes_48dp": true,
                  "actions": ["ScrollBy"],
                  "bounds_dp": { "left": 0, "top": 0, "right": 400, "bottom": 800, "width": 400, "height": 800 }
                },
                {
                  "id": "below_fold_review_btn",
                  "class": "Button",
                  "width_dp": 32,
                  "height_dp": 32,
                  "passes_48dp": false,
                  "actions": ["OnClick"],
                  "bounds_dp": { "left": 20, "top": 500, "right": 52, "bottom": 532, "width": 32, "height": 32 }
                }
              ]
            }
        """.trimIndent()

        var currentLayout = screenTopJson
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("cat files/layout_audit.json") -> AdbResult(0, currentLayout)
                cmd.contains("input swipe") -> {
                    currentLayout = screenScrolledJson
                    AdbResult(0, "")
                }
                else -> AdbResult(0, "")
            }
        }

        val result = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = CrawlCommandConfig(maxDepth = 5, maxStates = 5, delayMs = 0L),
            adb = fakeAdb
        )

        assertTrue(result.isSuccess)
        assertEquals(2, result.totalStatesDiscovered)
        assertTrue(result.graph.transitions.any { it.actionType == AutonomousCrawlerEngine.ACTION_SCROLL && it.targetElementId == "scroll_view" })
        val allElements = result.graph.nodes.values.flatMap { it.interactiveElements }
        val belowFold = allElements.firstOrNull { it.id == "below_fold_review_btn" }
        assertNotNull(belowFold)
        assertFalse(belowFold.passes48dp)
        assertTrue(result.totalViolationsCount >= 1)
    }

    @Test
    fun `crawl halts further ScrollBy attempts once scrollAttemptsPerState reaches MAX_SCROLLS_PER_STATE across distinct containers`() {
        val stateAJson = """
            {
              "activity": "MultiScrollActivity",
              "density": 1.0,
              "screen_width_dp": 400,
              "screen_height_dp": 800,
              "touch_target_violations_count": 0,
              "interactive_elements": [
                {
                  "id": "scroll_a",
                  "class": "LazyColumn",
                  "width_dp": 400,
                  "height_dp": 200,
                  "passes_48dp": true,
                  "actions": ["ScrollBy"],
                  "bounds_dp": { "left": 0, "top": 0, "right": 400, "bottom": 200, "width": 400, "height": 200 }
                },
                {
                  "id": "scroll_b",
                  "class": "LazyColumn",
                  "width_dp": 400,
                  "height_dp": 200,
                  "passes_48dp": true,
                  "actions": ["ScrollBy"],
                  "bounds_dp": { "left": 0, "top": 220, "right": 400, "bottom": 420, "width": 400, "height": 200 }
                },
                {
                  "id": "scroll_c",
                  "class": "LazyColumn",
                  "width_dp": 400,
                  "height_dp": 200,
                  "passes_48dp": true,
                  "actions": ["ScrollBy"],
                  "bounds_dp": { "left": 0, "top": 440, "right": 400, "bottom": 640, "width": 400, "height": 200 }
                }
              ]
            }
        """.trimIndent()
        val stateBJson = auditJsonWithElements(
            activity = "AfterScrollActivity",
            elements = emptyList()
        )

        var onStateB = false
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("cat files/layout_audit.json") -> AdbResult(0, if (onStateB) stateBJson else stateAJson)
                cmd.contains("input swipe") -> {
                    onStateB = true
                    AdbResult(0, "")
                }
                cmd.contains("keyevent 4") -> {
                    onStateB = false
                    AdbResult(0, "")
                }
                else -> AdbResult(0, "")
            }
        }

        val result = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = CrawlCommandConfig(maxDepth = 5, maxStates = 10, delayMs = 0L),
            adb = fakeAdb
        )

        assertTrue(result.isSuccess)
        assertEquals(AutonomousCrawlerEngine.MAX_SCROLLS_PER_STATE, fakeAdb.calls.count { it.contains("swipe") })
        val scrolledIds = result.graph.transitions
            .filter { it.actionType == AutonomousCrawlerEngine.ACTION_SCROLL }
            .mapNotNull { it.targetElementId }
        assertEquals(listOf("scroll_a", "scroll_b"), scrolledIds)
    }

    @Test
    fun `parseAuditSnapshotFromJson rejects error json and returns null`() {
        val errorJson = """{"error": "No active activity"}"""
        val finishingJson = """{"error": "Activity is finishing or destroyed"}"""
        val validJson = auditJsonWithElements("MainActivity", emptyList())

        assertNull(AutonomousCrawlerEngine.parseAuditSnapshotFromJson(errorJson))
        assertNull(AutonomousCrawlerEngine.parseAuditSnapshotFromJson(finishingJson))
        assertNotNull(AutonomousCrawlerEngine.parseAuditSnapshotFromJson(validJson))
    }

    @Test
    fun `crawl triggers recovery backtrack on external navigation without creating corrupted nodes`() {
        val homeJson = auditJsonWithElements(
            activity = "HomeActivity",
            elements = listOf("""{"id":"btn_external","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
        )
        val homeTerminalJson = auditJsonWithElements(
            activity = "HomeActivity",
            elements = emptyList()
        )

        var state = "home"
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("dumpsys window") -> {
                    if (state == "external") {
                        AdbResult(0, "mCurrentFocus=Window{123 u0 com.example.externalapp/com.example.externalapp.BrowserActivity}")
                    } else {
                        AdbResult(0, "mCurrentFocus=Window{123 u0 com.example.testapp/com.example.testapp.HomeActivity}")
                    }
                }
                cmd.contains("cat files/layout_audit.json") -> {
                    when (state) {
                        "home" -> AdbResult(0, homeJson)
                        "external" -> AdbResult(0, """{"error": "No active activity"}""")
                        "returned" -> AdbResult(0, homeTerminalJson)
                        else -> AdbResult(1, "file not found")
                    }
                }
                cmd.contains("input tap") -> {
                    state = "external"
                    AdbResult(0, "")
                }
                cmd.contains("keyevent 4") -> {
                    state = "returned"
                    AdbResult(0, "")
                }
                else -> AdbResult(0, "")
            }
        }

        val result = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L),
            adb = fakeAdb
        )

        assertTrue(result.isSuccess)
        // Recovery backtrack (back button) was injected
        assertTrue(fakeAdb.calls.any { it == listOf("shell", "input", "keyevent", "4") })
        // No corrupted UnknownActivity states entered the graph
        val activities = result.graph.nodes.values.map { it.activityName }
        assertFalse(activities.contains("UnknownActivity"))
        assertFalse(activities.any { it.contains("BrowserActivity") })
        assertEquals(listOf("HomeActivity"), activities.distinct())
    }

    @Test
    fun `crawl terminates cleanly after consecutive recovery attempts reach MAX_RECOVERY_ATTEMPTS`() {
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("dumpsys window") -> {
                    AdbResult(0, "mCurrentFocus=Window{123 u0 com.example.externalapp/com.example.externalapp.BrowserActivity}")
                }
                cmd.contains("keyevent 4") -> AdbResult(0, "")
                else -> AdbResult(0, "")
            }
        }

        val result = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = CrawlCommandConfig(maxDepth = 5, maxStates = 5, delayMs = 0L),
            adb = fakeAdb
        )

        assertTrue(result.isSuccess)
        val backCalls = fakeAdb.calls.filter { it == listOf("shell", "input", "keyevent", "4") }
        assertEquals(AutonomousCrawlerEngine.MAX_RECOVERY_ATTEMPTS, backCalls.size)
        assertEquals(0, result.graph.totalStates())
        assertEquals(AutonomousCrawlerEngine.MAX_RECOVERY_ATTEMPTS, result.totalStepsExecuted)
    }

    @Test
    fun `crawl retries transient null snapshot at root without KEYCODE_BACK and still dispatches action when maxStates is 1`() {
        val homeJson = auditJsonWithElements(
            activity = "HomeActivity",
            elements = listOf("""{"id":"btn_cta","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
        )
        var catAttempts = 0
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("dumpsys window") -> {
                    AdbResult(0, "mCurrentFocus=Window{123 u0 com.example.testapp/com.example.testapp.HomeActivity}")
                }
                cmd.contains("cat files/layout_audit.json") -> {
                    catAttempts++
                    if (catAttempts <= 3) AdbResult(1, "not ready") else AdbResult(0, homeJson)
                }
                else -> AdbResult(0, "")
            }
        }

        val result = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = CrawlCommandConfig(maxDepth = 2, maxStates = 1, delayMs = 0L),
            adb = fakeAdb
        )

        assertTrue(result.isSuccess)
        assertEquals(1, result.graph.totalStates())
        // Must not fire KEYCODE_BACK on transient root null snapshot
        assertEquals(0, fakeAdb.calls.count { it == listOf("shell", "input", "keyevent", "4") })
        // Must still dispatch 1 tap action even though 1 recovery iteration occurred before state 0
        assertEquals(1, fakeAdb.calls.count { it.joinToString(" ").contains("input tap") })
    }

    @Test
    fun `crawl skips final pending transition capture when last step navigated to external package`() {
        val homeJson = auditJsonWithElements(
            activity = "HomeActivity",
            elements = listOf("""{"id":"btn_ext","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
        )
        var tapped = false
        var auditBroadcastsAfterTap = 0
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("dumpsys window") -> {
                    if (tapped) {
                        AdbResult(0, "mCurrentFocus=Window{123 u0 com.example.externalapp/com.example.externalapp.BrowserActivity}")
                    } else {
                        AdbResult(0, "mCurrentFocus=Window{123 u0 com.example.testapp/com.example.testapp.HomeActivity}")
                    }
                }
                cmd.contains("AUDIT_LAYOUT") -> {
                    if (tapped) auditBroadcastsAfterTap++
                    AdbResult(0, "")
                }
                cmd.contains("cat files/layout_audit.json") -> AdbResult(0, homeJson)
                cmd.contains("input tap") -> {
                    tapped = true
                    AdbResult(0, "")
                }
                else -> AdbResult(0, "")
            }
        }

        val result = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = CrawlCommandConfig(maxDepth = 2, maxStates = 1, delayMs = 0L),
            adb = fakeAdb
        )

        assertTrue(result.isSuccess)
        assertEquals(0, auditBroadcastsAfterTap)
    }

    @Test
    fun `crawl rejects invalid package name without invoking adb and leaves graph empty`() {
        // Arrange
        val fakeAdb = FakeAdbRunner()

        // Act & Assert
        assertFailsWith<IllegalArgumentException> {
            AutonomousCrawlerEngine.crawl(
                pkg = "invalid; rm -rf /",
                config = CrawlCommandConfig(maxDepth = 1, maxStates = 1, delayMs = 0L),
                adb = fakeAdb
            )
        }
        assertEquals(0, fakeAdb.callCount)
    }

    @Test
    fun `parseParameterMatrixJson and parseAuditSnapshotFromJson safely handle JsonNull wrong types and non-object JSON`() {
        // Arrange
        val nonObjectInputs = listOf("", "null", "[]", "42", "{bad")
        val messyMatrix = """
            {
              "parameters": [
                null,
                "bad",
                {"name": null, "values": ["a"]},
                {"name": "only_nulls", "values": [null, {}, []]},
                {"name": "font_scale", "values": [1.0, true, null, {}, [], "1.5"]}
              ]
            }
        """.trimIndent()
        val messyAudit = """
            {
              "activity": null,
              "density": "NaN",
              "screen_width_dp": "bad",
              "screen_height_dp": {},
              "touch_target_violations_count": [],
              "views": [
                null,
                "bad",
                {"id": 123, "bounds_dp": {"left": 0, "top": 0, "width": 10, "height": 10}},
                {"id": "v1", "bounds_dp": null},
                {"id": "v2", "bounds_dp": {"left": 5, "top": 6, "width": 50, "height": 48}}
              ],
              "interactive_elements": [
                null,
                "bad",
                {
                  "id": "v2",
                  "class": {},
                  "passes_48dp": "not_bool",
                  "is_editable": 1,
                  "actions": [null, 123, "click"]
                }
              ]
            }
        """.trimIndent()

        // Act & Assert
        for (raw in nonObjectInputs) {
            assertTrue(AutonomousCrawlerEngine.parseParameterMatrixJson(raw).isEmpty())
            assertNull(AutonomousCrawlerEngine.parseAuditSnapshotFromJson(raw))
        }

        val matrix = AutonomousCrawlerEngine.parseParameterMatrixJson(messyMatrix)
        assertEquals(1, matrix.size)
        assertEquals("font_scale", matrix[0].name)
        assertEquals(listOf("1.0", "true", "1.5"), matrix[0].values)

        val snapshot = AutonomousCrawlerEngine.parseAuditSnapshotFromJson(messyAudit)
        assertNotNull(snapshot)
        assertEquals("UnknownActivity", snapshot.activity)
        assertEquals(1.0f, snapshot.density)
        assertEquals(412, snapshot.screenWidthDp)
        assertEquals(892, snapshot.screenHeightDp)
        assertEquals(0, snapshot.violationsCount)
        assertEquals(1, snapshot.elements.size)
        assertEquals("v2", snapshot.elements[0].id)
        assertEquals("View", snapshot.elements[0].className)
        assertTrue(snapshot.elements[0].passes48dp)
        assertFalse(snapshot.elements[0].isEditable)
        assertEquals(listOf("click"), snapshot.elements[0].actions)
    }
}
