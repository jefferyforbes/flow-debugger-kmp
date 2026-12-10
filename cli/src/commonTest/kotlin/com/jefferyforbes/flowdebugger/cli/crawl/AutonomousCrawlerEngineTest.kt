package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.platform.CliArtifactPaths
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.transport.DevServerAdbRunner
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import com.orion.nativeio.fs.PlatformFileSystem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutonomousCrawlerEngineTest {

    private var testArtifactDir: String? = null

    @BeforeTest
    fun setUpArtifactDir() {
        val dir = PlatformFileSystem.createTempDir("crawl_engine_artifacts_")
        testArtifactDir = dir
        CliArtifactPaths.baseDirOverrideForTesting = dir
    }

    @AfterTest
    fun tearDownArtifactDir() {
        CliArtifactPaths.baseDirOverrideForTesting = null
        testArtifactDir?.let { PlatformFileSystem.deleteRecursively(it) }
        testArtifactDir = null
    }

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

    @Test
    fun `CLI-12 crawl retries multiple consecutive null snapshots at root without KEYCODE_BACK and aborts cleanly at max attempts`() {
        // Case 1: 2 consecutive outer null snapshots (6 failed cat calls = attempts 0 and 1) then recovers on attempt 7
        val homeJson = auditJsonWithElements(
            activity = "HomeActivity",
            elements = listOf("""{"id":"btn_cta","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
        )
        var catAttempts = 0
        val recoverAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/com.example.testapp.HomeActivity}")
                cmd.contains("cat files/layout_audit.json") -> {
                    catAttempts++
                    if (catAttempts <= 6) AdbResult(1, "not ready") else AdbResult(0, homeJson)
                }
                else -> AdbResult(0, "")
            }
        }
        val recoverResult = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = CrawlCommandConfig(maxDepth = 2, maxStates = 1, delayMs = 0L),
            adb = recoverAdb
        )
        assertTrue(recoverResult.isSuccess)
        assertEquals(1, recoverResult.graph.totalStates())
        assertEquals(0, recoverAdb.calls.count { it == listOf("shell", "input", "keyevent", "4") })
        assertEquals(1, recoverAdb.calls.count { it.joinToString(" ").contains("input tap") })

        // Case 2: persistent null snapshot at root exhausts MAX_RECOVERY_ATTEMPTS without KEYCODE_BACK
        var persistentCats = 0
        val abortAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/com.example.testapp.HomeActivity}")
                cmd.contains("cat files/layout_audit.json") -> {
                    persistentCats++
                    AdbResult(1, "not ready")
                }
                else -> AdbResult(0, "")
            }
        }
        val abortResult = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = CrawlCommandConfig(maxDepth = 2, maxStates = 2, delayMs = 0L),
            adb = abortAdb
        )
        assertTrue(abortResult.isSuccess)
        assertEquals(0, abortResult.graph.totalStates())
        assertEquals(0, abortResult.totalStepsExecuted)
        assertEquals(0, abortAdb.calls.count { it == listOf("shell", "input", "keyevent", "4") })
        assertEquals((AutonomousCrawlerEngine.MAX_RECOVERY_ATTEMPTS + 1) * 3, persistentCats)

        // Case 3: non-empty historyStack still sends KEYCODE_BACK on null snapshot
        val homeForDetailJson = auditJsonWithElements(
            activity = "HomeActivity",
            elements = listOf("""{"id":"btn_next","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
        )
        val detailJson = auditJsonWithElements(
            activity = "DetailActivity",
            elements = listOf("""{"id":"btn_sub","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":20,"top":20,"width":120,"height":48}}""")
        )
        var stepStage = 0 // 0=Home, 1=Detail (after btn_next), 2=after btn_sub (cat fails until keyevent 4)
        var failDetailCat = false
        val nonRootAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/com.example.testapp.HomeActivity}")
                cmd.contains("input tap") -> {
                    stepStage++
                    if (stepStage == 2) failDetailCat = true
                    AdbResult(0, "")
                }
                cmd.contains("input keyevent 4") -> {
                    failDetailCat = false
                    stepStage = 0
                    AdbResult(0, "")
                }
                cmd.contains("cat files/layout_audit.json") -> {
                    when {
                        failDetailCat -> AdbResult(1, "loading")
                        stepStage == 0 -> AdbResult(0, homeForDetailJson)
                        else -> AdbResult(0, detailJson)
                    }
                }
                else -> AdbResult(0, "")
            }
        }
        val nonRootResult = AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = CrawlCommandConfig(maxDepth = 3, maxStates = 3, delayMs = 0L),
            adb = nonRootAdb
        )
        assertTrue(nonRootResult.isSuccess)
        assertEquals(1, nonRootAdb.calls.count { it == listOf("shell", "input", "keyevent", "4") })
    }

    @Test
    fun `crawler matches view bounds pool across priority tiers and falls back to 48dp default bounds`() {
        val auditJson = """
            {
              "activity": "PoolActivity",
              "density": 1.0,
              "screen_width_dp": 400,
              "screen_height_dp": 800,
              "touch_target_violations_count": 0,
              "views": [
                {"id": "dup_btn", "class": "TextView", "bounds_dp": {"left": 10, "top": 10, "width": 50, "height": 50}},
                {"id": "dup_btn", "class": "Button", "bounds_dp": {"left": 100, "top": 200, "width": 80, "height": 40}},
                {"id": "dup_btn", "class": "Button", "bounds_dp": {"left": 300, "top": 400, "width": 60, "height": 60}}
              ],
              "interactive_elements": [
                {"id": "dup_btn", "class": "Button", "width_dp": 80, "height_dp": 40, "passes_48dp": true},
                {"id": "dup_btn", "class": "TextView", "width_dp": 60, "height_dp": 60, "passes_48dp": true},
                {"id": "dup_btn", "class": "TextView", "passes_48dp": true},
                {"id": "missing_pool_btn", "class": "Button", "passes_48dp": true}
              ]
            }
        """.trimIndent()

        val snapshot = AutonomousCrawlerEngine.parseAuditSnapshotFromJson(auditJson)
        assertNotNull(snapshot)
        assertEquals(4, snapshot.elements.size)
        // Tier 1 (id + class + size): left=100, top=200 -> center (140, 220)
        assertEquals(100, snapshot.elements[0].leftDp)
        assertEquals(200, snapshot.elements[0].topDp)
        // Tier 2 (id + size, class mismatch): left=300, top=400
        assertEquals(300, snapshot.elements[1].leftDp)
        assertEquals(400, snapshot.elements[1].topDp)
        // Tier 3 (id + class): left=10, top=10, width=50, height=50
        assertEquals(10, snapshot.elements[2].leftDp)
        assertEquals(50, snapshot.elements[2].widthDp)
        // Pool exhausted -> fallback (0, 0, 48, 48)
        assertEquals(0, snapshot.elements[3].leftDp)
        assertEquals(48, snapshot.elements[3].widthDp)
        assertEquals(48, snapshot.elements[3].heightDp)
    }

    @Test
    fun `matrix crawl validates environment values resets baseline between rows and handles tap input scroll failures`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_crawl_matrix_")
        try {
            val matrixPath = "$tmpDir/matrix.json"
            CompareFiles.write(
                matrixPath,
                """
                {
                  "parameters": [
                    {"name": "font_scale", "values": ["0.5", "2.01"]},
                    {"name": "ui_mode", "values": ["dark"]},
                    {"name": "scenario", "values": ["promo"]},
                    {"name": "vip", "values": ["true"]}
                  ]
                }
                """.trimIndent()
            )
            val scrollAndInputAudit = """
                {
                  "activity": "ScrollInputActivity",
                  "density": 1.0,
                  "screen_width_dp": 400,
                  "screen_height_dp": 100,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id": "input_name", "class": "EditText", "is_editable": true, "width_dp": 100, "height_dp": 48, "passes_48dp": true, "bounds_dp": {"left": 10, "top": 10, "width": 100, "height": 48}},
                    {"id": "scroll_list", "class": "RecyclerView", "width_dp": 400, "height_dp": 1, "passes_48dp": true, "actions": ["ScrollBy"], "bounds_dp": {"left": 0, "top": -20, "width": 400, "height": 200}},
                    {"id": "btn_fail", "class": "Button", "width_dp": 80, "height_dp": 48, "passes_48dp": true, "bounds_dp": {"left": 20, "top": 60, "width": 80, "height": 48}}
                  ]
                }
            """.trimIndent()

            var swipeAttempt = 0
            val fakeAdb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/com.example.testapp.MainActivity}")
                    cmd.contains("cat files/layout_audit.json") -> AdbResult(0, scrollAndInputAudit)
                    cmd.contains("settings get system font_scale") -> AdbResult(0, "1.0")
                    cmd.contains("cmd uimode night") && !cmd.contains("yes") && !cmd.contains("no") -> AdbResult(0, "Night mode: no")
                    cmd.contains("input tap 60 84") -> AdbResult(1, "tap failed")
                    cmd.contains("input swipe") -> {
                        swipeAttempt++
                        if (swipeAttempt == 1) AdbResult(1, "swipe failed") else AdbResult(0, "")
                    }
                    cmd.contains("KEYCODE_MOVE_END") -> AdbResult(1, "clear failed")
                    else -> AdbResult(0, "")
                }
            }

            val result = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 0, maxStates = 4, strength = 2, matrixPath = matrixPath, delayMs = 0L),
                adb = fakeAdb
            )
            assertTrue(result.isSuccess)
            assertEquals(2, result.graph.totalStates())
            // font_scale 0.5 applied; 2.01 rejected
            assertTrue(fakeAdb.calls.any { it == listOf("shell", "settings", "put", "system", "font_scale", "0.5") })
            assertFalse(fakeAdb.calls.any { it.contains("2.01") })
            // ui_mode dark -> yes
            assertTrue(fakeAdb.calls.any { it == listOf("shell", "cmd", "uimode", "night", "yes") })
            // scenario + state_toggle broadcasts routed through Adb.buildBroadcastArgs
            assertTrue(fakeAdb.calls.any { it.contains("com.jefferyforbes.flowdebugger.SCENARIO") && it.contains("promo") })
            assertTrue(fakeAdb.calls.any { it.contains("vip=true") })
            // Matrix row > 0 launches monkey reset and restores baseline in finally
            assertTrue(fakeAdb.calls.any { it.contains("monkey") && it.contains("com.example.testapp") })
            assertTrue(fakeAdb.calls.any { it.contains("clear_toggles") })

            // Non-zero depth crawl with retries disabled records ACTION_INPUT_SKIPPED, ACTION_SCROLL_FAILED, ACTION_TAP_FAILED
            val stepResult = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 4, delayMs = 0L, transitionRetries = 0),
                adb = fakeAdb
            )
            val actionTypes = stepResult.graph.transitions.map { it.actionType }
            assertTrue(actionTypes.contains(AutonomousCrawlerEngine.ACTION_INPUT_SKIPPED))
            assertTrue(actionTypes.contains(AutonomousCrawlerEngine.ACTION_SCROLL_FAILED))
            assertTrue(actionTypes.contains(AutonomousCrawlerEngine.ACTION_TAP_FAILED))
            val swipeCall = fakeAdb.calls.first { it.contains("swipe") }
            val startY = swipeCall[4].toInt()
            val endY = swipeCall[6].toInt()
            assertTrue(startY in 0..100 && endY in 0..100 && startY > endY)
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `crawler covers font scale bounds active_scenario input success 1px scroll fallback and external recovery monkey`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_crawl_edges_")
        try {
            val matrixPath = "$tmpDir/matrix2.json"
            CompareFiles.write(
                matrixPath,
                """
                {
                  "parameters": [
                    {"name": "font_scale", "values": ["0.49", "2.0"]},
                    {"name": "dark_mode", "values": ["light"]},
                    {"name": "active_scenario", "values": ["vip"]}
                  ]
                }
                """.trimIndent()
            )
            val edgeAudit = """
                {
                  "activity": "EdgeActivity",
                  "density": 1.0,
                  "screen_width_dp": 0,
                  "screen_height_dp": 0,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id": "input_ok", "class": "EditText", "is_editable": true, "width_dp": 100, "height_dp": 48, "passes_48dp": true, "bounds_dp": {"left": 10, "top": 10, "width": 100, "height": 48}},
                    {"id": "tiny_scroll", "class": "ScrollView", "width_dp": 200, "height_dp": 1, "passes_48dp": true, "actions": ["ScrollBy"], "bounds_dp": {"left": 0, "top": 50, "width": 200, "height": 1}}
                  ]
                }
            """.trimIndent()

            val adbCalls = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/com.example.testapp.EdgeActivity}")
                    cmd.contains("cat files/layout_audit.json") -> AdbResult(0, edgeAudit)
                    else -> AdbResult(0, "")
                }
            }
            val sleepCalls = mutableListOf<Long>()
            val r1 = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, strength = 2, matrixPath = matrixPath, delayMs = 1L),
                adb = adbCalls,
                sleepFn = { sleepCalls += it }
            )
            assertTrue(r1.isSuccess)
            assertEquals(2, r1.graph.totalStates())
            assertTrue(adbCalls.calls.any { it == listOf("shell", "settings", "put", "system", "font_scale", "2.0") })
            assertFalse(adbCalls.calls.any { it.contains("0.49") })
            assertTrue(adbCalls.calls.any { it == listOf("shell", "cmd", "uimode", "night", "no") })
            assertTrue(adbCalls.calls.any { it.contains("com.jefferyforbes.flowdebugger.SCENARIO") && it.contains("vip") })
            assertTrue(r1.graph.transitions.any { it.actionType == AutonomousCrawlerEngine.ACTION_INPUT && it.inputValue != null })
            assertTrue(sleepCalls.contains(50L))
            // 1px tall container triggers startY == endY fallback -> startY=51, endY=50
            val swipe = adbCalls.calls.first { it.contains("swipe") }
            assertEquals("51", swipe[4])
            assertEquals("50", swipe[6])

            // maxStates = 0 still captures 1 snapshot with 0 steps
            val rZero = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 0, delayMs = 0L),
                adb = adbCalls
            )
            assertEquals(1, rZero.graph.totalStates())
            assertEquals(0, rZero.totalStepsExecuted)

            // External recovery returns to pkg on final attempt without monkey when postBackPkg == ctx.pkg
            var backCount = 0
            val returnAfterBackAdb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("input keyevent 4") -> {
                        backCount++
                        AdbResult(1, "back err")
                    }
                    cmd.contains("dumpsys window") -> {
                        val pkgName = if (backCount >= AutonomousCrawlerEngine.MAX_RECOVERY_ATTEMPTS) "com.example.testapp" else "com.other.ext"
                        AdbResult(0, "mCurrentFocus=Window{1 u0 $pkgName/$pkgName.Act}")
                    }
                    cmd.contains("cat files/layout_audit.json") -> AdbResult(0, edgeAudit)
                    else -> AdbResult(0, "")
                }
            }
            AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 1, maxStates = 1, delayMs = 0L),
                adb = returnAfterBackAdb
            )
            assertEquals(0, returnAfterBackAdb.calls.count { it.contains("monkey") })

            // External recovery still external on attempt == MAX_RECOVERY_ATTEMPTS - 1 invokes monkey (and warns on failure)
            val stuckExtAdb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=Window{1 u0 com.other.ext/com.other.ext.Act}")
                    cmd.contains("monkey") -> AdbResult(1, "monkey err")
                    else -> AdbResult(0, "")
                }
            }
            AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 1, maxStates = 1, delayMs = 0L),
                adb = stuckExtAdb
            )
            assertEquals(1, stuckExtAdb.calls.count { it.contains("monkey") })
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `parseAuditSnapshotFromJson resolves multi-tier viewPool matches and clampVerticalBounds caps to viewport`() {
        val pooledJson = """
            {
              "activity": "PoolActivity",
              "density": 2.0,
              "screen_width_dp": 400,
              "screen_height_dp": 500,
              "touch_target_violations_count": 0,
              "interactive_elements": [
                {"id": "dup", "class": "BtnB", "width_dp": 90, "height_dp": 40, "passes_48dp": false},
                {"id": "dup", "class": "MismatchClass", "width_dp": 80, "height_dp": 40, "passes_48dp": false},
                {"id": "dup", "class": "BtnC", "passes_48dp": true},
                {"id": "dup", "class": "FallbackOnly", "passes_48dp": true},
                {"id": "direct_dup", "class": "Button", "width_dp": 50, "height_dp": 50, "passes_48dp": true, "bounds_dp": {"left": 100, "top": 200, "width": 50, "height": 50}},
                {"id": "direct_dup", "class": "Button", "width_dp": 50, "height_dp": 50, "passes_48dp": true},
                {"id": "tall_scroll", "class": "ScrollView", "width_dp": 300, "height_dp": 900, "passes_48dp": true, "actions": ["ScrollBy"], "bounds_dp": {"left": 10, "top": -50, "width": 300, "height": 900}}
              ],
              "views": [
                {"id": "dup", "class": "BtnA", "bounds_dp": {"left": 10, "top": 10, "width": 80, "height": 40}},
                {"id": "dup", "class": "BtnB", "bounds_dp": {"left": 20, "top": 20, "width": 90, "height": 40}},
                {"id": "dup", "class": "BtnC", "bounds_dp": {"left": 30, "top": 30, "width": 70, "height": 48}},
                {"id": "dup", "class": "BtnD", "bounds_dp": {"left": 40, "top": 40, "width": 60, "height": 48}},
                {"id": "direct_dup", "class": "Button", "bounds_dp": {"left": 100, "top": 200, "width": 50, "height": 50}},
                {"id": "direct_dup", "class": "Button", "bounds_dp": {"left": 220, "top": 260, "width": 50, "height": 50}}
              ]
            }
        """.trimIndent()
        val snap = AutonomousCrawlerEngine.parseAuditSnapshotFromJson(pooledJson)!!
        assertEquals(20, snap.elements[0].leftDp)
        assertEquals(10, snap.elements[1].leftDp)
        assertEquals(30, snap.elements[2].leftDp)
        assertEquals(40, snap.elements[3].leftDp)
        assertEquals(220, snap.elements[5].leftDp)

        val scrollOnlyJson = """
            {
              "activity": "ScrollClampAct",
              "density": 2.0,
              "screen_width_dp": 400,
              "screen_height_dp": 500,
              "touch_target_violations_count": 0,
              "interactive_elements": [
                {"id": "tall_scroll", "class": "ScrollView", "width_dp": 300, "height_dp": 900, "passes_48dp": true, "actions": ["ScrollBy"], "bounds_dp": {"left": 10, "top": -50, "width": 300, "height": 900}}
              ],
              "views": []
            }
        """.trimIndent()
        val adb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/com.example.testapp.ScrollClampAct}")
                cmd.contains("cat files/layout_audit.json") -> AdbResult(0, scrollOnlyJson)
                else -> AdbResult(0, "")
            }
        }
        AutonomousCrawlerEngine.crawl(
            pkg = "com.example.testapp",
            config = CrawlCommandConfig(maxDepth = 2, maxStates = 2, delayMs = 0L),
            adb = adb
        )
        val swipe = adb.calls.first { it.contains("swipe") }
        assertEquals("800", swipe[4])
        assertEquals("200", swipe[6])
    }

    @Test
    fun `crawl detects Android crash ANR and process death emits reproducer bundle and halts immediately`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_crash_anr_")
        val prevFfmpeg = ToolLocator.ffmpegOverride
        ToolLocator.ffmpegOverride = ""
        try {
            val homeJson = auditJsonWithElements(
                activity = "HomeActivity",
                elements = listOf("""{"id":"btn_boom","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"text":"Boom","bounds_dp":{"left":10,"top":10,"width":120,"height":48}}""")
            )

            // 1. FATAL EXCEPTION after tap -> Crash bundle with flow.json containing tap step + logs.txt
            var tapped = false
            val crashAdb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/com.example.testapp.HomeActivity}")
                    cmd.contains("input tap") -> {
                        tapped = true
                        AdbResult(0, "")
                    }
                    cmd.contains("cat files/layout_audit.json") ->
                        if (!tapped) AdbResult(0, homeJson) else AdbResult(1, "dead")
                    cmd.contains("logcat") && tapped ->
                        AdbResult(0, "FATAL EXCEPTION: main\nProcess: com.example.testapp, PID: 42\njava.lang.RuntimeException: boom")
                    else -> AdbResult(0, "")
                }
            }
            val crashRes = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 4, maxStates = 5, delayMs = 0L, bundleDir = "$tmpDir/crash"),
                adb = crashAdb
            )
            assertFalse(crashRes.isSuccess)
            assertNotNull(crashRes.errorMessage)
            assertEquals(1, crashRes.reproducerBundles.size)
            val crashBundle = crashRes.reproducerBundles.single()
            assertEquals(ReproducerReason.Crash, crashBundle.reason)
            assertEquals(1, crashBundle.stepCount)
            assertTrue(CompareFiles.read(crashBundle.logsPath!!)!!.contains("RuntimeException: boom"))
            val crashFlow = SafeJson.parseObjectOrNull(CompareFiles.read(crashBundle.flowPath)!!)!!
            val crashSteps = crashFlow["flows"]!!.jsonArray[0].jsonObject["steps"]!!.jsonArray
            assertEquals(1, crashSteps.size)
            assertEquals("tap", SafeJson.strOrNull(crashSteps[0].jsonObject["type"]))
            assertEquals("Boom", SafeJson.strOrNull(crashSteps[0].jsonObject["selector"]!!.jsonObject["text"]))
            assertEquals(0, crashAdb.count("keyevent 4"))

            // 2. ANR dialog in dumpsys window -> Anr bundle
            var anrTapped = false
            val anrAdb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") -> {
                        if (!anrTapped) AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/com.example.testapp.HomeActivity}")
                        else AdbResult(0, "Window{2 u0 Application Not Responding: com.example.testapp}")
                    }
                    cmd.contains("input tap") -> {
                        anrTapped = true
                        AdbResult(0, "")
                    }
                    cmd.contains("cat files/layout_audit.json") ->
                        if (!anrTapped) AdbResult(0, homeJson) else AdbResult(1, "frozen")
                    else -> AdbResult(0, "")
                }
            }
            val anrRes = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 4, maxStates = 5, delayMs = 0L, bundleDir = "$tmpDir/anr"),
                adb = anrAdb
            )
            assertFalse(anrRes.isSuccess)
            assertEquals(ReproducerReason.Anr, anrRes.reproducerBundles.single().reason)

            // 3. Process death via pidof exit=1 during final pending transition (maxStates=1)
            var pidTapped = false
            val pidAdb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/com.example.testapp.HomeActivity}")
                    cmd.contains("input tap") -> {
                        pidTapped = true
                        AdbResult(0, "")
                    }
                    cmd.contains("cat files/layout_audit.json") ->
                        if (!pidTapped) AdbResult(0, homeJson) else AdbResult(1, "no process")
                    cmd.contains("pidof") && pidTapped -> AdbResult(1, "")
                    else -> AdbResult(0, "")
                }
            }
            val pidRes = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 1, delayMs = 0L, bundleDir = "$tmpDir/pidof"),
                adb = pidAdb
            )
            assertFalse(pidRes.isSuccess)
            assertEquals(ReproducerReason.Crash, pidRes.reproducerBundles.single().reason)
            assertEquals(1, pidRes.reproducerBundles.single().stepCount)
        } finally {
            ToolLocator.ffmpegOverride = prevFfmpeg
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `assert-touch emits one bundle per violating state continues crawl and matrix crawl propagates failures`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_touch_matrix_")
        val prevFfmpeg = ToolLocator.ffmpegOverride
        ToolLocator.ffmpegOverride = ""
        try {
            val state0Json = """
                {
                  "activity": "RootAct",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 1,
                  "interactive_elements": [
                    {"id":"small_root","class":"Button","width_dp":20,"height_dp":20,"passes_48dp":false,"bounds_dp":{"left":10,"top":10,"width":20,"height":20}},
                    {"id":"go_next","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":80,"width":120,"height":48}}
                  ],
                  "views": []
                }
            """.trimIndent()
            val state1Json = """
                {
                  "activity": "DetailAct",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 1,
                  "interactive_elements": [
                    {"id":"small_detail","class":"Button","width_dp":16,"height_dp":16,"passes_48dp":false,"bounds_dp":{"left":30,"top":30,"width":16,"height":16}}
                  ],
                  "views": []
                }
            """.trimIndent()

            var onDetail = false
            val touchAdb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/com.example.testapp.RootAct}")
                    cmd.contains("input tap") -> {
                        if (args.getOrNull(4) == "208") onDetail = true
                        AdbResult(0, "")
                    }
                    cmd.contains("input keyevent 4") -> {
                        onDetail = false
                        AdbResult(0, "")
                    }
                    cmd.contains("cat files/layout_audit.json") -> AdbResult(0, if (onDetail) state1Json else state0Json)
                    else -> AdbResult(0, "")
                }
            }

            val touchRes = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, assertTouch = true, bundleDir = "$tmpDir/touch"),
                adb = touchAdb
            )
            assertTrue(touchRes.isSuccess)
            assertEquals(2, touchRes.totalStatesDiscovered)
            assertEquals(2, touchRes.totalViolationsCount)
            assertEquals(2, touchRes.reproducerBundles.size)
            assertEquals(0, touchRes.reproducerBundles[0].stepCount)
            assertEquals(1, touchRes.reproducerBundles[1].stepCount)

            // Matrix crawl failure propagation + backward-compatible CrawlResult deserialization
            val matrixPath = "$tmpDir/matrix.json"
            CompareFiles.write(matrixPath, """{"parameters":[{"name":"night_mode","values":["no","yes"]}]}""")
            val matrixCrashAdb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") -> AdbResult(0, "Window{1 u0 Application Error: com.example.testapp}")
                    else -> AdbResult(0, "")
                }
            }
            val matrixRes = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 0, maxStates = 2, delayMs = 0L, matrixPath = matrixPath, bundleDir = "$tmpDir/matrix"),
                adb = matrixCrashAdb
            )
            assertFalse(matrixRes.isSuccess)
            assertNotNull(matrixRes.errorMessage)
            assertEquals(1, matrixRes.reproducerBundles.size)

            val legacyCrawlJson = """
                {
                  "graph": {
                    "nodes": {},
                    "transitions": [
                      {"from_hash":"a","to_hash":"b","action_type":"tap","target_element_id":"btn"}
                    ]
                  },
                  "total_steps_executed": 1,
                  "total_states_discovered": 0,
                  "total_violations_count": 0,
                  "is_success": true
                }
            """.trimIndent()
            val decodedLegacy = Json { ignoreUnknownKeys = true }.decodeFromString<CrawlResult>(legacyCrawlJson)
            assertTrue(decodedLegacy.reproducerBundles.isEmpty())
            assertNull(decodedLegacy.graph.transitions.single().targetElementKey)
        } finally {
            ToolLocator.ffmpegOverride = prevFfmpeg
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `matrix crawl failure in second row preserves full shortest path from row root in flow json`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_matrix_row2_path_")
        val prevFfmpeg = ToolLocator.ffmpegOverride
        ToolLocator.ffmpegOverride = ""
        try {
            val matrixPath = "$tmpDir/matrix.json"
            CompareFiles.write(matrixPath, """{"parameters":[{"name":"night_mode","values":["light","dark"]}]}""")

            val homeJson = """
                {
                  "activity": "HomeActivity",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id":"btn_open_detail","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"text":"Open Detail","bounds_dp":{"left":10,"top":10,"width":120,"height":48}}
                  ],
                  "views": []
                }
            """.trimIndent()
            val detailJson = """
                {
                  "activity": "DetailActivity",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id":"btn_crash_dark","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"text":"Crash Dark","bounds_dp":{"left":10,"top":100,"width":120,"height":48}}
                  ],
                  "views": []
                }
            """.trimIndent()

            var isDarkRow = false
            var screen = "home"
            var crashed = false
            val adb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("cmd uimode night yes") -> {
                        isDarkRow = true
                        AdbResult(0, "")
                    }
                    cmd.contains("cmd uimode night no") -> {
                        isDarkRow = false
                        AdbResult(0, "")
                    }
                    cmd.contains("monkey -p com.example.testapp") -> {
                        screen = "home"
                        AdbResult(0, "")
                    }
                    cmd.contains("dumpsys window") ->
                        AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/com.example.testapp.${if (screen == "home") "HomeActivity" else "DetailActivity"}}")
                    cmd.contains("input tap") -> {
                        val y = args.getOrNull(4)?.toIntOrNull() ?: 0
                        if (screen == "home" && y < 150) {
                            screen = "detail"
                        } else if (screen == "detail" && isDarkRow) {
                            crashed = true
                        }
                        AdbResult(0, "")
                    }
                    cmd.contains("input keyevent 4") -> {
                        screen = "home"
                        AdbResult(0, "")
                    }
                    cmd.contains("cat files/layout_audit.json") -> {
                        if (crashed) AdbResult(1, "process dead")
                        else AdbResult(0, if (screen == "home") homeJson else detailJson)
                    }
                    cmd.contains("logcat") && crashed ->
                        AdbResult(0, "FATAL EXCEPTION: main\nProcess: com.example.testapp, PID: 77\njava.lang.IllegalStateException: Dark crash")
                    else -> AdbResult(0, "")
                }
            }

            val result = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(
                    maxDepth = 4,
                    maxStates = 10,
                    delayMs = 0L,
                    matrixPath = matrixPath,
                    bundleDir = "$tmpDir/bundles"
                ),
                adb = adb
            )
            assertFalse(result.isSuccess)
            assertEquals(1, result.reproducerBundles.size)
            val bundle = result.reproducerBundles.single()
            assertEquals(ReproducerReason.Crash, bundle.reason)
            assertEquals(2, bundle.stepCount)
            val flowObj = SafeJson.parseObjectOrNull(CompareFiles.read(bundle.flowPath)!!)!!
            val steps = flowObj["flows"]!!.jsonArray[0].jsonObject["steps"]!!.jsonArray
            assertEquals(2, steps.size)
            assertEquals("Open Detail", SafeJson.strOrNull(steps[0].jsonObject["selector"]!!.jsonObject["text"]))
            assertEquals("Crash Dark", SafeJson.strOrNull(steps[1].jsonObject["selector"]!!.jsonObject["text"]))
        } finally {
            ToolLocator.ffmpegOverride = prevFfmpeg
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `input triggered devserver crash and adb input skipped crash preserve input step in reproducer flow json`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_input_crash_")
        val prevFfmpeg = ToolLocator.ffmpegOverride
        ToolLocator.ffmpegOverride = ""
        try {
            val formJson = auditJsonWithElements(
                activity = "SearchScreen",
                elements = listOf(
                    """{"id":"txt_query","test_tag":"txt_query","class":"ComposeSemanticsNode(TextField)","is_editable":true,"width_dp":240,"height_dp":56,"passes_48dp":true,"bounds_dp":{"left":16,"top":100,"width":240,"height":56}}"""
                )
            )

            // 1. SemanticCrawlActionRunner (DevServer) input crash returning HTTP 422
            var capturedInput: String? = null
            var crashedDev = false
            val devRunner = object : SemanticCrawlActionRunner, AdbRunner {
                override fun run(args: List<String>): AdbResult = AdbResult(0, "")
                override fun fetchAuditJson(minTouchTargetDp: Int): String? = if (crashedDev) null else formJson
                override fun executeCrawlAction(element: CrawlElement, inputValue: String?): AdbResult {
                    capturedInput = inputValue
                    crashedDev = true
                    return AdbResult(1, "HTTP 422: IllegalArgumentException: Crash on input!")
                }
                override fun executeCrawlBacktrack(): AdbResult = AdbResult(0, "")
                override fun lastHttpReply(): LoopbackHttpReply? =
                    if (crashedDev) LoopbackHttpReply(422, """{"error":"IllegalArgumentException: Crash on input!"}""")
                    else LoopbackHttpReply(200, formJson)
                override fun fetchStatusJson(): String? =
                    if (crashedDev) """{"last_error":"java.lang.IllegalArgumentException: Crash on input!"}"""
                    else """{"last_error":null}"""
            }

            val devRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.app",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, bundleDir = "$tmpDir/dev"),
                adb = devRunner
            )
            assertFalse(devRes.isSuccess)
            assertNotNull(capturedInput)
            val devBundle = devRes.reproducerBundles.single()
            assertEquals(ReproducerReason.Crash, devBundle.reason)
            val devFlow = SafeJson.parseObjectOrNull(CompareFiles.read(devBundle.flowPath)!!)!!
            val devSteps = devFlow["flows"]!!.jsonArray[0].jsonObject["steps"]!!.jsonArray
            assertEquals(1, devSteps.size)
            assertEquals("input", SafeJson.strOrNull(devSteps[0].jsonObject["type"]))
            assertEquals(capturedInput, SafeJson.strOrNull(devSteps[0].jsonObject["input_text"]))

            // 2. ADB sendInputText fails (ACTION_INPUT_SKIPPED) followed by fatal crash on next audit
            var adbTapped = false
            val adbCrashRunner = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") ->
                        AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/com.example.testapp.SearchActivity}")
                    cmd.contains("input tap") -> {
                        adbTapped = true
                        AdbResult(0, "")
                    }
                    cmd.contains("input keyevent") || cmd.contains("input text") ->
                        AdbResult(1, "input failed")
                    cmd.contains("cat files/layout_audit.json") ->
                        if (!adbTapped) AdbResult(0, formJson) else AdbResult(1, "process dead")
                    cmd.contains("logcat") && adbTapped ->
                        AdbResult(0, "FATAL EXCEPTION: main\nProcess: com.example.testapp, PID: 88\njava.lang.IllegalStateException: input crash")
                    else -> AdbResult(0, "")
                }
            }
            val adbRes = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, bundleDir = "$tmpDir/adb"),
                adb = adbCrashRunner
            )
            assertFalse(adbRes.isSuccess)
            val adbBundle = adbRes.reproducerBundles.single()
            assertEquals(ReproducerReason.Crash, adbBundle.reason)
            val adbFlow = SafeJson.parseObjectOrNull(CompareFiles.read(adbBundle.flowPath)!!)!!
            val adbSteps = adbFlow["flows"]!!.jsonArray[0].jsonObject["steps"]!!.jsonArray
            assertEquals(1, adbSteps.size)
            assertEquals("input", SafeJson.strOrNull(adbSteps[0].jsonObject["type"]))
            assertNotNull(SafeJson.strOrNull(adbSteps[0].jsonObject["input_text"]))
        } finally {
            ToolLocator.ffmpegOverride = prevFfmpeg
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `re-audit first recovers settled transition without double-tap and backfills flake record`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_crawl_reaudit_")
        try {
            val homeAudit = """
                {
                  "activity": "HomeActivity",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id":"btn_open","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}
                  ],
                  "views": []
                }
            """.trimIndent()
            val detailAudit = """
                {
                  "activity": "DetailActivity",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [],
                  "views": []
                }
            """.trimIndent()

            var tapCount = 0
            var transitioned = false
            val adb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") ->
                        AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/.${if (transitioned) "DetailActivity" else "HomeActivity"}}")
                    cmd.contains("cat files/layout_audit.json") ->
                        AdbResult(0, if (transitioned) detailAudit else homeAudit)
                    cmd.contains("input tap") -> {
                        tapCount++
                        transitioned = true
                        AdbResult(1, "adb timeout after tap")
                    }
                    else -> AdbResult(0, "")
                }
            }

            val result = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/bundles"),
                adb = adb
            )
            assertTrue(result.isSuccess)
            assertEquals(1, tapCount, "Re-audit-first must NOT double-tap when screen already transitioned")
            assertEquals(1, result.retriedTransitionsCount)
            assertEquals(1, result.quarantinedFlakes.size)
            val flake = result.quarantinedFlakes.single()
            assertEquals(AutonomousCrawlerEngine.ACTION_TAP, flake.actionType)
            assertEquals(AutonomousCrawlerEngine.ACTION_TAP_FAILED, flake.failureReason)
            assertEquals(1, flake.attemptCount)
            assertTrue(flake.recovered)
            assertTrue(flake.toHash.isNotEmpty())
            assertEquals(0, result.reproducerBundles.size)
            assertEquals(1, result.graph.transitions.count { it.actionType == AutonomousCrawlerEngine.ACTION_TAP })
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `scroll and input retries reuse exact sampleInput do not inflate scroll count and recover backtrack`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_crawl_retry_guards_")
        try {
            val formAudit = """
                {
                  "activity": "FormActivity",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id":"input_note","class":"EditText","is_editable":true,"width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}},
                    {"id":"scroll_list","class":"RecyclerView","width_dp":400,"height_dp":200,"passes_48dp":true,"actions":["ScrollBy"],"bounds_dp":{"left":0,"top":80,"width":400,"height":200}},
                    {"id":"btn_next","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":300,"width":120,"height":48}}
                  ],
                  "views": []
                }
            """.trimIndent()
            val nextAudit = """
                {
                  "activity": "NextActivity",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [],
                  "views": []
                }
            """.trimIndent()

            var clearCalls = 0
            var swipeCalls = 0
            var backCalls = 0
            var screen = "form"
            val typedTexts = mutableListOf<String>()
            val adb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") ->
                        AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/.${if (screen == "form") "FormActivity" else "NextActivity"}}")
                    cmd.contains("cat files/layout_audit.json") ->
                        AdbResult(0, if (screen == "form") formAudit else nextAudit)
                    cmd.contains("KEYCODE_MOVE_END") -> {
                        clearCalls++
                        if (clearCalls == 1) AdbResult(1, "transient clear failure") else AdbResult(0, "")
                    }
                    cmd.contains("input text ") -> {
                        typedTexts += cmd.substringAfter("input text ")
                        AdbResult(0, "")
                    }
                    cmd.contains("input tap") -> {
                        val y = args.getOrNull(4)?.toIntOrNull() ?: 0
                        if (screen == "form" && y > 500) screen = "next"
                        AdbResult(0, "")
                    }
                    cmd.contains("input swipe") -> {
                        swipeCalls++
                        if (swipeCalls == 1) AdbResult(1, "transient swipe failure") else AdbResult(0, "")
                    }
                    cmd.contains("input keyevent 4") -> {
                        backCalls++
                        if (backCalls == 1) {
                            AdbResult(1, "transient back failure")
                        } else {
                            screen = "form"
                            AdbResult(0, "")
                        }
                    }
                    else -> AdbResult(0, "")
                }
            }

            val result = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 4, maxStates = 6, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/bundles"),
                adb = adb
            )
            assertTrue(result.isSuccess)
            assertEquals(listOf("FlowDebuggerTest"), typedTexts, "Input retry must keep Standard partition without advancing inputAttemptIndex")
            assertEquals(3, result.quarantinedFlakes.size)
            assertEquals(3, result.retriedTransitionsCount)
            assertTrue(result.quarantinedFlakes.any { it.failureReason == AutonomousCrawlerEngine.ACTION_INPUT_SKIPPED && it.actionType == AutonomousCrawlerEngine.ACTION_INPUT }, "flakes=${result.quarantinedFlakes}")
            assertTrue(result.quarantinedFlakes.any { it.failureReason == AutonomousCrawlerEngine.ACTION_SCROLL_FAILED && it.actionType == AutonomousCrawlerEngine.ACTION_SCROLL }, "flakes=${result.quarantinedFlakes}")
            val backFlake = result.quarantinedFlakes.first { it.failureReason == AutonomousCrawlerEngine.ACTION_BACKTRACK_FAILED }
            assertEquals(AutonomousCrawlerEngine.ACTION_BACKTRACK, backFlake.actionType)
            assertTrue(backFlake.toHash.isNotEmpty())
            assertEquals(0, result.reproducerBundles.size)
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `transient null snapshot recovers on retry without emitting R1 reproducer bundle`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_crawl_null_snap_")
        try {
            val homeAudit = """
                {
                  "activity": "HomeActivity",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id":"btn_go","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}
                  ],
                  "views": []
                }
            """.trimIndent()
            val detailAudit = """
                {
                  "activity": "DetailActivity",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [],
                  "views": []
                }
            """.trimIndent()

            var onDetail = false
            var nullAuditAttempts = 0
            val adb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") ->
                        AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/.${if (onDetail) "DetailActivity" else "HomeActivity"}}")
                    cmd.contains("input tap") -> {
                        onDetail = true
                        AdbResult(0, "")
                    }
                    cmd.contains("cat files/layout_audit.json") -> {
                        if (onDetail && nullAuditAttempts < 3) {
                            nullAuditAttempts++
                            AdbResult(1, "transient file lock")
                        } else {
                            AdbResult(0, if (onDetail) detailAudit else homeAudit)
                        }
                    }
                    else -> AdbResult(0, "")
                }
            }

            val result = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/bundles"),
                adb = adb
            )
            assertTrue(result.isSuccess)
            assertEquals(2, result.totalStatesDiscovered)
            assertEquals(0, result.reproducerBundles.size)
            assertEquals(1, result.quarantinedFlakes.size)
            assertEquals(AutonomousCrawlerEngine.FAILURE_TRANSIENT_NULL_SNAPSHOT, result.quarantinedFlakes.single().failureReason)
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `devserver unsettled reply recovers via re-audit only while leaf settled button and fatal crash never retry`() {
        val prevOverride = DevServerClient.requestOverride
        val prevExec = CliRuntime.processExecutorOverride
        val tmpDir = PlatformFileSystem.createTempDir("fd_crawl_devserver_retry_")
        try {
            CliRuntime.processExecutorOverride = FakeProcessExecutor()
            val homeAudit = """
                {
                  "activity": "HomeScreen",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id":"btn_nav","class":"Button","test_tag":"btn_nav","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}},
                    {"id":"btn_leaf","class":"Button","test_tag":"btn_leaf","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":70,"width":120,"height":48}}
                  ],
                  "views": []
                }
            """.trimIndent()
            val detailAudit = """
                {
                  "activity": "DetailScreen",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [],
                  "views": []
                }
            """.trimIndent()

            var auditCallForNav = 0
            var onDetail = false
            var actCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        if (onDetail) {
                            auditCallForNav++
                            // First audit after unsettled reply still sees Home; second audit sees Detail
                            LoopbackHttpReply(200, if (auditCallForNav == 1) homeAudit else detailAudit)
                        } else {
                            LoopbackHttpReply(200, homeAudit)
                        }
                    }
                    method == "POST" && path == "/v1/act" -> {
                        actCalls++
                        val bodyObj = body?.let { SafeJson.parseObjectOrNull(it) }
                        val stepObj = bodyObj?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        val target = stepObj?.let { SafeJson.strOrNull(it["target"]) }.orEmpty()
                        when (target) {
                            "__back__" -> {
                                onDetail = false
                                LoopbackHttpReply(501, """{"error":"Unsupported"}""")
                            }
                            "btn_nav" -> {
                                onDetail = true
                                LoopbackHttpReply(200, """{"ok":true,"settled":false}""")
                            }
                            else -> LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }

            val ep = DevServerClient.EndpointConfig(45501, "tok-unsettled", "desktop")
            val unsettledRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.app",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b1"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(unsettledRes.isSuccess)
            assertEquals(2, unsettledRes.totalStatesDiscovered)
            assertEquals(1, unsettledRes.quarantinedFlakes.size)
            assertEquals(AutonomousCrawlerEngine.FAILURE_TRANSIENT_UNSETTLED, unsettledRes.quarantinedFlakes.single().failureReason)
            // 1 act for btn_nav (no double-tap), 1 act for __back__ (501, no retry), 1 act for btn_leaf (settled leaf, no retry) -> 3? Wait: once btn_nav hits dead backtrack, crawl finishes at Detail!
            assertTrue(actCalls <= 3)

            // Fatal 422 unhandled exception MUST NEVER retry
            var fatalActCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when {
                    method == "GET" && path.startsWith("/v1/status") -> {
                        val lastErr = if (fatalActCalls > 0) """"IllegalStateException: Fatal click"""" else "null"
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","lastError":$lastErr}""")
                    }
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, homeAudit)
                    method == "POST" && path == "/v1/act" -> {
                        fatalActCalls++
                        LoopbackHttpReply(422, """{"error":"IllegalStateException: Fatal click"}""")
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val fatalRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.app",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b2"),
                adb = DevServerAdbRunner(ep)
            )
            assertFalse(fatalRes.isSuccess)
            assertEquals(1, fatalActCalls, "Fatal unhandled exception must NEVER retry")
            assertEquals(0, fatalRes.retriedTransitionsCount)
            assertEquals(0, fatalRes.quarantinedFlakes.size)
            assertEquals(1, fatalRes.reproducerBundles.size)
        } finally {
            DevServerClient.requestOverride = prevOverride
            CliRuntime.processExecutorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `matrix crawl aggregates quarantinedFlakes and retriedTransitionsCount across rows`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_crawl_matrix_flakes_")
        try {
            val matrixPath = "$tmpDir/matrix.json"
            CompareFiles.write(
                matrixPath,
                """
                {
                  "parameters": [
                    {"name": "scenario", "values": ["row_1", "row_2"]}
                  ]
                }
                """.trimIndent()
            )
            fun auditFor(row: String, detail: Boolean): String = """
                {
                  "activity": "${if (detail) "${row}_Detail" else "${row}_Home"}",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 0,
                  "interactive_elements": ${if (detail) "[]" else """[{"id":"btn_next","class":"Button","width_dp":100,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":100,"height":48}}]"""},
                  "views": []
                }
            """.trimIndent()

            var currentRow = "row_1"
            var onDetail = false
            val tapFailuresByRow = mutableMapOf<String, Int>()
            val adb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("com.jefferyforbes.flowdebugger.SCENARIO") -> {
                        currentRow = if (cmd.contains("row_2")) "row_2" else "row_1"
                        onDetail = false
                        AdbResult(0, "")
                    }
                    cmd.contains("monkey") -> {
                        onDetail = false
                        AdbResult(0, "")
                    }
                    cmd.contains("dumpsys window") ->
                        AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/.MainActivity}")
                    cmd.contains("cat files/layout_audit.json") ->
                        AdbResult(0, auditFor(currentRow, onDetail))
                    cmd.contains("input tap") -> {
                        val n = (tapFailuresByRow[currentRow] ?: 0) + 1
                        tapFailuresByRow[currentRow] = n
                        if (n == 1) {
                            AdbResult(1, "transient row flake")
                        } else {
                            onDetail = true
                            AdbResult(0, "")
                        }
                    }
                    else -> AdbResult(0, "")
                }
            }

            val result = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 10, delayMs = 0L, matrixPath = matrixPath, transitionRetries = 1),
                adb = adb
            )
            assertTrue(result.isSuccess)
            assertEquals(4, result.totalStatesDiscovered)
            assertEquals(2, result.quarantinedFlakes.size)
            assertEquals(2, result.retriedTransitionsCount)
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `android ANR dialog in dumpsys window halts immediately without retrying even when audit layout still responds`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_crawl_anr_no_retry_")
        val prevFfmpeg = ToolLocator.ffmpegOverride
        ToolLocator.ffmpegOverride = ""
        try {
            val homeAudit = auditJsonWithElements(
                activity = "HomeActivity",
                elements = listOf(
                    """{"id":"btn_anr","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"text":"Freeze","bounds_dp":{"left":10,"top":10,"width":120,"height":48}}"""
                )
            )
            var tapCalls = 0
            var anrDialogActive = false
            val adb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") -> {
                        if (anrDialogActive) AdbResult(0, "mCurrentFocus=Window{1234 Application Not Responding: com.example.testapp}")
                        else AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/.HomeActivity}")
                    }
                    cmd.contains("cat files/layout_audit.json") -> AdbResult(0, homeAudit)
                    cmd.contains("input tap") -> {
                        tapCalls++
                        anrDialogActive = true
                        AdbResult(1, "input tap failed on ANR")
                    }
                    else -> AdbResult(0, "")
                }
            }

            val result = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b1"),
                adb = adb
            )
            assertFalse(result.isSuccess)
            assertEquals(1, tapCalls, "ANR dialog in dumpsys window must halt with zero tap retries")
            assertEquals(0, result.retriedTransitionsCount)
            assertEquals(0, result.quarantinedFlakes.size)
            assertEquals(1, result.reproducerBundles.size)
            assertEquals(ReproducerReason.Anr, result.reproducerBundles.single().reason)
            assertEquals(1, result.reproducerBundles.single().stepCount)

            // Delayed ANR dialog appearing during retry settle sleep also aborts before re-dispatch
            var delayedTapCalls = 0
            var delayedWindowQueries = 0
            val delayedAdb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") -> {
                        delayedWindowQueries++
                        if (delayedTapCalls > 0 && delayedWindowQueries >= 3) {
                            AdbResult(0, "mCurrentFocus=Window{5678 Application Not Responding: com.example.testapp}")
                        } else {
                            AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.testapp/.HomeActivity}")
                        }
                    }
                    cmd.contains("cat files/layout_audit.json") -> AdbResult(0, homeAudit)
                    cmd.contains("input tap") -> {
                        delayedTapCalls++
                        AdbResult(1, "tap failed before ANR surfaced")
                    }
                    else -> AdbResult(0, "")
                }
            }
            val delayedResult = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.testapp",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b2"),
                adb = delayedAdb
            )
            assertFalse(delayedResult.isSuccess)
            assertEquals(1, delayedTapCalls)
            assertEquals(0, delayedResult.retriedTransitionsCount)
            assertEquals(1, delayedResult.reproducerBundles.size)
            assertEquals(ReproducerReason.Anr, delayedResult.reproducerBundles.single().reason)
        } finally {
            ToolLocator.ffmpegOverride = prevFfmpeg
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `devserver editable input 422 preserves input identity and avoids double input when state hash is unchanged`() {
        val prevOverride = DevServerClient.requestOverride
        val prevExec = CliRuntime.processExecutorOverride
        val tmpDir = PlatformFileSystem.createTempDir("fd_crawl_devserver_input_422_")
        try {
            CliRuntime.processExecutorOverride = FakeProcessExecutor()
            fun inputAudit(text: String): String = """
                {
                  "activity": "InputScreen",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id":"txt_name","class":"EditText","is_editable":true,"text":"$text","width_dp":200,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":200,"height":48}}
                  ],
                  "views": []
                }
            """.trimIndent()

            // Case 2D: text changes "initial" -> "FlowDebuggerTest" while POST /v1/act returns 422
            var currentText = "initial"
            val actInputs2D = mutableListOf<String?>()
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"InputScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, inputAudit(currentText))
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        val inputText = stepObj?.let { SafeJson.strOrNull(it["input_text"]) }
                        actInputs2D += inputText
                        if (inputText != null) currentText = inputText
                        LoopbackHttpReply(422, """{"error":"transient settlement 422"}""")
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val ep = DevServerClient.EndpointConfig(45502, "tok-input-422", "desktop")
            val res2D = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.input",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 2, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b1"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(res2D.isSuccess)
            assertEquals(listOf<String?>("FlowDebuggerTest"), actInputs2D, "Re-audit recovery must send only 1 POST /v1/act")
            val trans2D = res2D.graph.transitions.single()
            assertEquals(AutonomousCrawlerEngine.ACTION_INPUT, trans2D.actionType)
            assertEquals("FlowDebuggerTest", trans2D.inputValue)
            assertEquals(1, res2D.quarantinedFlakes.size)
            assertEquals(AutonomousCrawlerEngine.ACTION_INPUT, res2D.quarantinedFlakes.single().actionType)

            // Case 2D-bis: starting text already matches "FlowDebuggerTest" and POST /v1/act returns 422 -> must retry instead of false recovery
            val actInputs2DBis = mutableListOf<String?>()
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"InputScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, inputAudit("FlowDebuggerTest"))
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        actInputs2DBis += stepObj?.let { SafeJson.strOrNull(it["input_text"]) }
                        LoopbackHttpReply(422, """{"error":"transient settlement 422"}""")
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val res2DBis = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.input",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 1, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b2"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(res2DBis.isSuccess)
            assertEquals(listOf<String?>("FlowDebuggerTest", "FlowDebuggerTest"), actInputs2DBis, "Unchanged pre-existing text with 422 must retry rather than false-recover")
            val trans2DBis = res2DBis.graph.transitions.single()
            assertEquals(AutonomousCrawlerEngine.ACTION_TAP_FAILED, trans2DBis.actionType)
            assertEquals("FlowDebuggerTest", trans2DBis.inputValue)
            assertEquals(0, res2DBis.quarantinedFlakes.size)
        } finally {
            DevServerClient.requestOverride = prevOverride
            CliRuntime.processExecutorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `combined 422 and unsettled 200 respects single transition retry budget and final unsettled audit recovers`() {
        val prevOverride = DevServerClient.requestOverride
        val prevExec = CliRuntime.processExecutorOverride
        val tmpDir = PlatformFileSystem.createTempDir("fd_crawl_budget_and_final_")
        try {
            CliRuntime.processExecutorOverride = FakeProcessExecutor()
            val homeAudit = """
                {
                  "activity": "HomeScreen",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id":"btn_go","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}
                  ],
                  "views": []
                }
            """.trimIndent()
            val detailAudit = """
                {
                  "activity": "DetailScreen",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [],
                  "views": []
                }
            """.trimIndent()

            var actCalls = 0
            var onDetail = false
            var detailAudits = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        if (!onDetail) {
                            LoopbackHttpReply(200, homeAudit)
                        } else {
                            detailAudits++
                            LoopbackHttpReply(200, if (detailAudits == 1) homeAudit else detailAudit)
                        }
                    }
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        val target = stepObj?.let { SafeJson.strOrNull(it["target"]) }.orEmpty()
                        if (target == "__back__") {
                            LoopbackHttpReply(501, """{"error":"Unsupported"}""")
                        } else {
                            actCalls++
                            if (actCalls == 1) {
                                LoopbackHttpReply(422, """{"error":"transient 422"}""")
                            } else {
                                onDetail = true
                                LoopbackHttpReply(200, """{"ok":true,"settled":false}""")
                            }
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val ep = DevServerClient.EndpointConfig(45503, "tok-budget", "desktop")
            val budgetRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.budget",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b1"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(budgetRes.isSuccess)
            assertEquals(2, actCalls)
            assertEquals(1, budgetRes.retriedTransitionsCount, "Phase A + Phase B must share --transition-retries 1 budget")
            assertEquals(1, budgetRes.quarantinedFlakes.size, "At most 1 flake record per logical transition")
            assertEquals(AutonomousCrawlerEngine.ACTION_TAP_FAILED, budgetRes.quarantinedFlakes.single().failureReason)

            // Unsettled reply on the final step hitting explorationLimit (maxStates=2 -> limit=8) still re-audits
            val eightButtons = (1..8).joinToString(",") { idx ->
                """{"id":"b$idx","class":"Button","width_dp":100,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":${idx * 55},"width":100,"height":48}}"""
            }
            val limitHomeAudit = """
                {
                  "activity": "LimitHome",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [$eightButtons],
                  "views": []
                }
            """.trimIndent()
            var finalTriggered = false
            var finalAuditCount = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"LimitHome","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        if (!finalTriggered) {
                            LoopbackHttpReply(200, limitHomeAudit)
                        } else {
                            finalAuditCount++
                            LoopbackHttpReply(200, if (finalAuditCount == 1) limitHomeAudit else detailAudit)
                        }
                    }
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        val target = stepObj?.let { SafeJson.strOrNull(it["target"]) }.orEmpty()
                        if (target == "b8") {
                            finalTriggered = true
                            LoopbackHttpReply(200, """{"ok":true,"settled":false}""")
                        } else {
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val limitRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.limit",
                config = CrawlCommandConfig(maxDepth = 1, maxStates = 2, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b2"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(limitRes.isSuccess)
            assertEquals(2, limitRes.totalStatesDiscovered)
            assertEquals(1, limitRes.quarantinedFlakes.size)
            assertEquals(AutonomousCrawlerEngine.FAILURE_TRANSIENT_UNSETTLED, limitRes.quarantinedFlakes.single().failureReason)
        } finally {
            DevServerClient.requestOverride = prevOverride
            CliRuntime.processExecutorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `devserver transient five hundred on audit and action retries once while persistent failures and new status errors emit crash bundle`() {
        val prevOverride = DevServerClient.requestOverride
        val prevExec = CliRuntime.processExecutorOverride
        val tmpDir = PlatformFileSystem.createTempDir("fd_crawl_devserver_500_retry_")
        try {
            CliRuntime.processExecutorOverride = FakeProcessExecutor()
            val homeAudit = """
                {
                  "activity": "HomeScreen",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id":"btn_nav","class":"Button","test_tag":"btn_nav","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}
                  ],
                  "views": []
                }
            """.trimIndent()
            val detailAudit = """
                {
                  "activity": "DetailScreen",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [],
                  "views": []
                }
            """.trimIndent()
            val ep = DevServerClient.EndpointConfig(45504, "tok-500", "desktop")

            // 1. Transient /v1/audit 1x HTTP 500 on non-root transition -> recovers on 1x retry
            var onDetail = false
            var detailAuditCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        if (!onDetail) {
                            LoopbackHttpReply(200, homeAudit)
                        } else {
                            detailAuditCalls++
                            if (detailAuditCalls == 1) {
                                LoopbackHttpReply(500, """{"error":"transient audit 500"}""")
                            } else {
                                LoopbackHttpReply(200, detailAudit)
                            }
                        }
                    }
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        val target = stepObj?.let { SafeJson.strOrNull(it["target"]) }.orEmpty()
                        if (target == "__back__") {
                            onDetail = false
                            LoopbackHttpReply(501, """{"error":"Unsupported"}""")
                        } else {
                            onDetail = true
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val transientAuditRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.audit500.transient",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b1"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(transientAuditRes.isSuccess)
            assertEquals(1, transientAuditRes.retriedTransitionsCount)
            assertEquals(1, transientAuditRes.quarantinedFlakes.size)
            assertEquals(AutonomousCrawlerEngine.FAILURE_TRANSIENT_NULL_SNAPSHOT, transientAuditRes.quarantinedFlakes.single().failureReason)

            // 2. Persistent /v1/audit 2x HTTP 500 -> exhausts 1x retry and emits crash bundle
            onDetail = false
            detailAuditCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        if (!onDetail) {
                            LoopbackHttpReply(200, homeAudit)
                        } else {
                            detailAuditCalls++
                            LoopbackHttpReply(500, """{"error":"persistent audit 500"}""")
                        }
                    }
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        val target = stepObj?.let { SafeJson.strOrNull(it["target"]) }.orEmpty()
                        if (target == "__back__") {
                            LoopbackHttpReply(501, """{"error":"Unsupported"}""")
                        } else {
                            onDetail = true
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val persistentAuditRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.audit500.persistent",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b2"),
                adb = DevServerAdbRunner(ep)
            )
            assertFalse(persistentAuditRes.isSuccess)
            assertEquals(2, detailAuditCalls)
            assertEquals(1, persistentAuditRes.retriedTransitionsCount)
            assertEquals(0, persistentAuditRes.quarantinedFlakes.size)
            assertEquals(1, persistentAuditRes.reproducerBundles.size)

            // 3. Transient /v1/act 1x HTTP 500 (no lastError) -> recovers on 1x retry
            onDetail = false
            var actCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, if (onDetail) detailAudit else homeAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        val target = stepObj?.let { SafeJson.strOrNull(it["target"]) }.orEmpty()
                        if (target == "__back__") {
                            LoopbackHttpReply(501, """{"error":"Unsupported"}""")
                        } else {
                            actCalls++
                            if (actCalls == 1) {
                                LoopbackHttpReply(500, """{"error":"transient act 500"}""")
                            } else {
                                onDetail = true
                                LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                            }
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val transientActRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.act500.transient",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b3"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(transientActRes.isSuccess)
            assertEquals(2, actCalls)
            assertEquals(1, transientActRes.retriedTransitionsCount)
            assertEquals(1, transientActRes.quarantinedFlakes.size)
            assertEquals(AutonomousCrawlerEngine.ACTION_TAP_FAILED, transientActRes.quarantinedFlakes.single().failureReason)

            // 4. Persistent /v1/act 2x HTTP 500 (no lastError) -> 2 attempts, 1 retry, emits crash bundle
            actCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, homeAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        val target = stepObj?.let { SafeJson.strOrNull(it["target"]) }.orEmpty()
                        if (target == "__back__") {
                            LoopbackHttpReply(501, """{"error":"Unsupported"}""")
                        } else {
                            actCalls++
                            LoopbackHttpReply(500, """{"error":"persistent act 500"}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val persistentActRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.act500.persistent",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b4"),
                adb = DevServerAdbRunner(ep)
            )
            assertFalse(persistentActRes.isSuccess)
            assertEquals(2, actCalls)
            assertEquals(1, persistentActRes.retriedTransitionsCount)
            assertEquals(0, persistentActRes.quarantinedFlakes.size)
            assertEquals(1, persistentActRes.reproducerBundles.size)

            // 5. /v1/act HTTP 500 + lastError = "FATAL EXCEPTION: main - NullPointerException" -> immediate abort
            actCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when {
                    method == "GET" && path.startsWith("/v1/status") -> {
                        val lastErr = if (actCalls > 0) """"FATAL EXCEPTION: main - NullPointerException"""" else "null"
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","lastError":$lastErr}""")
                    }
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, homeAudit)
                    method == "POST" && path == "/v1/act" -> {
                        actCalls++
                        LoopbackHttpReply(500, """{"error":"FATAL EXCEPTION: main - NullPointerException"}""")
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val fatalActRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.act500.fatal",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b5"),
                adb = DevServerAdbRunner(ep)
            )
            assertFalse(fatalActRes.isSuccess)
            assertEquals(1, actCalls)
            assertEquals(0, fatalActRes.retriedTransitionsCount)
            assertEquals(0, fatalActRes.quarantinedFlakes.size)
            assertEquals(1, fatalActRes.reproducerBundles.size)
        } finally {
            DevServerClient.requestOverride = prevOverride
            CliRuntime.processExecutorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `failed empty or unchanged text input is retried instead of falsely recovering on reaudit`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_empty_input_retry_")
        val prevOverride = DevServerClient.requestOverride
        val prevExec = CliRuntime.processExecutorOverride
        try {
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { _, _ -> 0 to "" })
            val ep = DevServerClient.EndpointConfig(45510, "tok-input", "desktop")

            // Case 1: InputPartition.Empty ("") on second empty TextField (tf_2) returns 422 -> must retry
            val twoFieldAudit = """
                {
                  "activity": "FormScreen",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id":"tf_1","class":"TextField","test_tag":"tf_1","is_editable":true,"text":"","width_dp":200,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":200,"height":48}},
                    {"id":"tf_2","class":"TextField","test_tag":"tf_2","is_editable":true,"text":"","width_dp":200,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":80,"width":200,"height":48}}
                  ],
                  "views": []
                }
            """.trimIndent()
            val actCalls = mutableListOf<Pair<String, String?>>()
            var tf2Attempts = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"FormScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, twoFieldAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        val target = stepObj?.let { SafeJson.strOrNull(it["target"]) }.orEmpty()
                        val inputText = stepObj?.let { SafeJson.strOrNull(it["text"]) }
                        actCalls += target to inputText
                        if (target == "tf_2") {
                            tf2Attempts++
                            if (tf2Attempts == 1) {
                                LoopbackHttpReply(422, """{"ok":false,"error":"Element temporarily disabled"}""")
                            } else {
                                LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                            }
                        } else {
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val emptyRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.empty.input",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b1"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(emptyRes.isSuccess)
            assertEquals(2, tf2Attempts, "Expected tf_2 empty input to be retried after 422, calls=$actCalls")
            assertEquals(1, emptyRes.retriedTransitionsCount)
            assertEquals(1, emptyRes.quarantinedFlakes.size)
            assertEquals(2, emptyRes.quarantinedFlakes.single().attemptCount)

            // Case 2: Non-empty sampleInput ("FlowDebuggerTest") when field already equals "FlowDebuggerTest" -> must retry on 422
            val prefilledAudit = """
                {
                  "activity": "PrefilledScreen",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id":"tf_pre","class":"TextField","test_tag":"tf_pre","is_editable":true,"text":"FlowDebuggerTest","width_dp":200,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":200,"height":48}}
                  ],
                  "views": []
                }
            """.trimIndent()
            var preAttempts = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"PrefilledScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, prefilledAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        val target = stepObj?.let { SafeJson.strOrNull(it["target"]) }.orEmpty()
                        if (target == "tf_pre") {
                            preAttempts++
                            if (preAttempts == 1) LoopbackHttpReply(422, """{"ok":false,"error":"busy"}""")
                            else LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        } else {
                            LoopbackHttpReply(200, """{"ok":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val preRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.prefilled.input",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b2"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(preRes.isSuccess)
            assertEquals(2, preAttempts)
            assertEquals(1, preRes.retriedTransitionsCount)
            assertEquals(2, preRes.quarantinedFlakes.single().attemptCount)
        } finally {
            DevServerClient.requestOverride = prevOverride
            CliRuntime.processExecutorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `transitionRetries 2 recovers after two consecutive transient HTTP 500 act failures and two null audit snapshots`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_multi_retry_")
        val prevOverride = DevServerClient.requestOverride
        val prevExec = CliRuntime.processExecutorOverride
        try {
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { _, _ -> 0 to "" })
            val ep = DevServerClient.EndpointConfig(45511, "tok-multi", "desktop")
            val homeAudit = """
                {
                  "activity": "HomeScreen",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id":"btn_go","class":"Button","test_tag":"btn_go","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}
                  ],
                  "views": []
                }
            """.trimIndent()
            val detailAudit = """
                {
                  "activity": "DetailScreen",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [],
                  "views": []
                }
            """.trimIndent()

            // 1. Two consecutive HTTP 500 on POST /v1/act, succeeding on 3rd attempt
            var actAttempts = 0
            var onDetail = false
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, if (onDetail) detailAudit else homeAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        if (stepObj?.let { SafeJson.strOrNull(it["target"]) } == "__back__") {
                            LoopbackHttpReply(501, """{"error":"Unsupported"}""")
                        } else {
                            actAttempts++
                            if (actAttempts <= 2) {
                                LoopbackHttpReply(500, """{"error":"Transient glitch #$actAttempts"}""")
                            } else {
                                onDetail = true
                                LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                            }
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val actMultiRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.multi.act500",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 2, bundleDir = "$tmpDir/b1"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(actMultiRes.isSuccess)
            assertEquals(3, actAttempts)
            assertEquals(2, actMultiRes.retriedTransitionsCount)
            assertEquals(1, actMultiRes.quarantinedFlakes.size)
            assertEquals(3, actMultiRes.quarantinedFlakes.single().attemptCount)

            // 2. Two consecutive HTTP 500 on GET /v1/audit after tap, succeeding on 3rd audit poll
            onDetail = false
            var detailAuditAttempts = 0
            var detailAudit500s = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        if (!onDetail) {
                            LoopbackHttpReply(200, homeAudit)
                        } else {
                            detailAuditAttempts++
                            if (detailAuditAttempts <= 2) {
                                detailAudit500s++
                                LoopbackHttpReply(500, """{"error":"transient audit #$detailAuditAttempts"}""")
                            } else {
                                LoopbackHttpReply(200, detailAudit)
                            }
                        }
                    }
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        if (stepObj?.let { SafeJson.strOrNull(it["target"]) } == "__back__") {
                            LoopbackHttpReply(501, """{"error":"Unsupported"}""")
                        } else {
                            onDetail = true
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val auditMultiRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.multi.audit500",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 2, bundleDir = "$tmpDir/b2"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(auditMultiRes.isSuccess)
            assertEquals(2, detailAudit500s)
            assertTrue(detailAuditAttempts >= 3)
            assertEquals(2, auditMultiRes.retriedTransitionsCount)
            assertEquals(1, auditMultiRes.quarantinedFlakes.size)
            assertEquals(2, auditMultiRes.quarantinedFlakes.single().attemptCount)
            assertEquals(AutonomousCrawlerEngine.FAILURE_TRANSIENT_NULL_SNAPSHOT, auditMultiRes.quarantinedFlakes.single().failureReason)
        } finally {
            DevServerClient.requestOverride = prevOverride
            CliRuntime.processExecutorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `executeSemanticScroll handles success scroll_failed and 1x retry recovery on DevServer`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_semantic_scroll_")
        val prevOverride = DevServerClient.requestOverride
        val prevExec = CliRuntime.processExecutorOverride
        try {
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { _, _ -> 0 to "" })
            val ep = DevServerClient.EndpointConfig(45512, "tok-scroll", "desktop")
            val listAudit = """
                {
                  "activity": "FeedScreen",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id":"feed_list","class":"LazyColumn","test_tag":"feed_list","actions":["ScrollBy"],"width_dp":460,"height_dp":600,"passes_48dp":true,"bounds_dp":{"left":10,"top":100,"width":460,"height":600}}
                  ],
                  "views": []
                }
            """.trimIndent()
            val scrolledAudit = """
                {
                  "activity": "FeedScreenScrolled",
                  "density": 1.0,
                  "screen_width_dp": 480,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [],
                  "views": []
                }
            """.trimIndent()

            // 1. Direct semantic scroll success
            var scrolled = false
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"FeedScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, if (scrolled) scrolledAudit else listAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        if (stepObj?.let { SafeJson.strOrNull(it["target"]) } == "__back__") {
                            LoopbackHttpReply(501, """{"error":"Unsupported"}""")
                        } else {
                            scrolled = true
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val okScrollRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.scroll.ok",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 0, bundleDir = "$tmpDir/b1"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(okScrollRes.isSuccess)
            assertTrue(okScrollRes.graph.transitions.any { it.actionType == "scroll" && it.targetElementId == "feed_list" })

            // 2. Semantic scroll failure with transitionRetries = 0 -> scroll_failed
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"FeedScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, listAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        if (stepObj?.let { SafeJson.strOrNull(it["target"]) } == "__back__") {
                            LoopbackHttpReply(501, """{"error":"Unsupported"}""")
                        } else {
                            LoopbackHttpReply(422, """{"ok":false,"error":"cannot scroll"}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val failScrollRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.scroll.fail",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 0, bundleDir = "$tmpDir/b2"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(failScrollRes.isSuccess)
            assertTrue(failScrollRes.graph.transitions.any { it.actionType == "scroll_failed" && it.targetElementId == "feed_list" })

            // 3. Semantic scroll 1x HTTP 500 retry recovery
            scrolled = false
            var scrollActCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"FeedScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, if (scrolled) scrolledAudit else listAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        if (stepObj?.let { SafeJson.strOrNull(it["target"]) } == "__back__") {
                            LoopbackHttpReply(501, """{"error":"Unsupported"}""")
                        } else {
                            scrollActCalls++
                            if (scrollActCalls == 1) {
                                LoopbackHttpReply(500, """{"error":"transient scroll 500"}""")
                            } else {
                                scrolled = true
                                LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                            }
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val retryScrollRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.scroll.retry",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 4, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b3"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(retryScrollRes.isSuccess)
            assertEquals(2, scrollActCalls)
            assertEquals(1, retryScrollRes.retriedTransitionsCount)
            assertEquals(1, retryScrollRes.quarantinedFlakes.size)
            assertEquals(AutonomousCrawlerEngine.ACTION_SCROLL_FAILED, retryScrollRes.quarantinedFlakes.single().failureReason)
            assertTrue(retryScrollRes.graph.transitions.any { it.actionType == "scroll" && it.targetElementId == "feed_list" })
        } finally {
            DevServerClient.requestOverride = prevOverride
            CliRuntime.processExecutorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `captureFinalAuditWithRetry retries transient HTTP 500 twice after hitting explorationLimit and recovers`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_final_audit_retry_")
        val prevOverride = DevServerClient.requestOverride
        val prevExec = CliRuntime.processExecutorOverride
        try {
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { _, _ -> 0 to "" })
            val ep = DevServerClient.EndpointConfig(45513, "tok-final", "desktop")
            val buttonsJson = (0 until 8).map { i ->
                """{"id":"btn_$i","test_tag":"btn_$i","class":"ComposeSemanticsNode(Button)","width_dp":120,"height_dp":48,"passes_48dp":true,"text":"Btn $i","bounds_dp":{"left":16,"top":${20 + i * 60},"width":120,"height":48}}"""
            }
            val homeAudit = auditJsonWithElements("HomeScreen", buttonsJson)
            val detailAudit = auditJsonWithElements("DetailScreen", emptyList())

            var actCount = 0
            var finalAuditFails = 0
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        if (actCount >= 8 && finalAuditFails < 2) {
                            finalAuditFails++
                            LoopbackHttpReply(500, """{"error":"Transient audit glitch"}""")
                        } else if (actCount >= 8) {
                            LoopbackHttpReply(200, detailAudit)
                        } else {
                            LoopbackHttpReply(200, homeAudit)
                        }
                    }
                    method == "POST" && path == "/v1/act" -> {
                        actCount++
                        LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }

            val result = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.final.retry",
                config = CrawlCommandConfig(maxDepth = 4, maxStates = 2, delayMs = 0L, transitionRetries = 2, bundleDir = "$tmpDir/b1"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(result.isSuccess)
            assertEquals(8, actCount)
            assertEquals(2, finalAuditFails)
            assertEquals(2, result.retriedTransitionsCount)
            assertEquals(2, result.totalStatesDiscovered)
            assertTrue(result.reproducerBundles.isEmpty())
            assertEquals(1, result.quarantinedFlakes.size)
            assertEquals(2, result.quarantinedFlakes.single().attemptCount)
            assertEquals(AutonomousCrawlerEngine.FAILURE_TRANSIENT_NULL_SNAPSHOT, result.quarantinedFlakes.single().failureReason)
        } finally {
            DevServerClient.requestOverride = prevOverride
            CliRuntime.processExecutorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `executeBacktrackWithRetry covers reaudit recovery multi-retry HTTP 500 501 bypass zero budget and fatal failure`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_backtrack_retry_")
        val prevOverride = DevServerClient.requestOverride
        val prevExec = CliRuntime.processExecutorOverride
        val prevFfmpeg = ToolLocator.ffmpegOverride
        ToolLocator.ffmpegOverride = ""
        try {
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { _, _ -> 0 to "" })
            val ep = DevServerClient.EndpointConfig(45514, "tok-backtrack", "desktop")
            val homeAudit = auditJsonWithElements(
                "HomeScreen",
                listOf("""{"id":"btn_open_detail","test_tag":"btn_open_detail","class":"ComposeSemanticsNode(Button)","width_dp":120,"height_dp":48,"passes_48dp":true,"text":"Open","bounds_dp":{"left":16,"top":20,"width":120,"height":48}}""")
            )
            val detailAudit = auditJsonWithElements("DetailScreen", emptyList())

            // 1. Backtrack re-audit recovery: first backtrack fails, re-audit sees HomeScreen settled -> recovers without 2nd backtrack
            var onDetail = false
            var backtrackCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"Screen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, if (onDetail) detailAudit else homeAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        if (stepObj?.let { SafeJson.strOrNull(it["target"]) } == "__back__") {
                            backtrackCalls++
                            onDetail = false
                            LoopbackHttpReply(500, """{"error":"transient back lag"}""")
                        } else {
                            onDetail = true
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val reauditRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.backtrack.reaudit",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b1"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(reauditRes.isSuccess)
            assertEquals(1, backtrackCalls)
            assertEquals(1, reauditRes.retriedTransitionsCount)
            assertEquals(1, reauditRes.quarantinedFlakes.size)
            val reauditFlake = reauditRes.quarantinedFlakes.single()
            assertEquals(AutonomousCrawlerEngine.ACTION_BACKTRACK, reauditFlake.actionType)
            assertEquals(AutonomousCrawlerEngine.ACTION_BACKTRACK_FAILED, reauditFlake.failureReason)
            assertEquals(1, reauditFlake.attemptCount)
            assertTrue(reauditFlake.recovered)
            assertTrue(reauditRes.graph.transitions.any { it.actionType == AutonomousCrawlerEngine.ACTION_BACKTRACK })

            // 2. Backtrack retry-dispatch recovery with --transition-retries 2 and 2 transient HTTP 500s
            onDetail = false
            backtrackCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"Screen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, if (onDetail) detailAudit else homeAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        if (stepObj?.let { SafeJson.strOrNull(it["target"]) } == "__back__") {
                            backtrackCalls++
                            if (backtrackCalls <= 2) {
                                LoopbackHttpReply(500, """{"error":"transient back 500"}""")
                            } else {
                                onDetail = false
                                LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                            }
                        } else {
                            onDetail = true
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val multiBackRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.backtrack.multi",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, transitionRetries = 2, bundleDir = "$tmpDir/b2"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(multiBackRes.isSuccess)
            assertEquals(3, backtrackCalls)
            assertEquals(4, multiBackRes.totalStepsExecuted)
            assertEquals(2, multiBackRes.retriedTransitionsCount)
            assertEquals(1, multiBackRes.quarantinedFlakes.size)
            assertEquals(3, multiBackRes.quarantinedFlakes.single().attemptCount)
            assertEquals(AutonomousCrawlerEngine.ACTION_BACKTRACK_FAILED, multiBackRes.quarantinedFlakes.single().failureReason)

            // 3. HTTP 501 bypasses retries; transitionRetries = 0 on non-fatal 422 returns backtrack attempt without retry
            for ((status, retries, expectedAction) in listOf(
                Triple(501, 2, AutonomousCrawlerEngine.ACTION_BACKTRACK),
                Triple(422, 0, AutonomousCrawlerEngine.ACTION_BACKTRACK)
            )) {
                onDetail = false
                backtrackCalls = 0
                DevServerClient.requestOverride = { _, method, path, _, body ->
                    when {
                        method == "GET" && path.startsWith("/v1/status") ->
                            LoopbackHttpReply(200, """{"activeScreen":"Screen","playbackState":"stopped"}""")
                        method == "GET" && path.startsWith("/v1/audit") ->
                            LoopbackHttpReply(200, if (onDetail) detailAudit else homeAudit)
                        method == "POST" && path == "/v1/act" -> {
                            val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                            if (stepObj?.let { SafeJson.strOrNull(it["target"]) } == "__back__") {
                                backtrackCalls++
                                LoopbackHttpReply(status, """{"error":"back status $status"}""")
                            } else {
                                onDetail = true
                                LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                            }
                        }
                        else -> LoopbackHttpReply(200, """{"ok":true}""")
                    }
                }
                val noRetryRes = AutonomousCrawlerEngine.crawl(
                    pkg = "devserver.backtrack.noretry",
                    config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, transitionRetries = retries, bundleDir = "$tmpDir/b3_$status"),
                    adb = DevServerAdbRunner(ep)
                )
                assertTrue(noRetryRes.isSuccess)
                assertEquals(2, backtrackCalls)
                assertEquals(0, noRetryRes.retriedTransitionsCount)
                assertTrue(noRetryRes.graph.transitions.any { it.actionType == expectedAction })
            }

            // 4. Exhausted transient HTTP 500 during backtrack retry emits Crash bundle; null reaudit breaks loop cleanly
            onDetail = false
            backtrackCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"Screen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, if (onDetail) detailAudit else homeAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        if (stepObj?.let { SafeJson.strOrNull(it["target"]) } == "__back__") {
                            backtrackCalls++
                            LoopbackHttpReply(500, """{"error":"persistent back 500"}""")
                        } else {
                            onDetail = true
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val exhaustRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.backtrack.exhaust",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b4"),
                adb = DevServerAdbRunner(ep)
            )
            assertFalse(exhaustRes.isSuccess)
            assertEquals(2, backtrackCalls)
            assertEquals(1, exhaustRes.retriedTransitionsCount)
            assertEquals(1, exhaustRes.reproducerBundles.size)
            assertEquals(ReproducerReason.Crash, exhaustRes.reproducerBundles.single().reason)

            // 5. Fatal crash on backtrack re-audit aborts immediately
            onDetail = false
            var crashedOnReaudit = false
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        if (crashedOnReaudit) LoopbackHttpReply(200, """{"last_error":"IllegalStateException: Backtrack reaudit crash"}""")
                        else LoopbackHttpReply(200, """{"activeScreen":"Screen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        if (crashedOnReaudit) LoopbackHttpReply(500, """{"error":"dead"}""")
                        else LoopbackHttpReply(200, if (onDetail) detailAudit else homeAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        if (stepObj?.let { SafeJson.strOrNull(it["target"]) } == "__back__") {
                            crashedOnReaudit = true
                            LoopbackHttpReply(500, """{"error":"transient before crash"}""")
                        } else {
                            onDetail = true
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val reauditCrashRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.backtrack.reauditcrash",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b5"),
                adb = DevServerAdbRunner(ep)
            )
            assertFalse(reauditCrashRes.isSuccess)
            assertEquals(1, reauditCrashRes.reproducerBundles.size)
            assertEquals(ReproducerReason.Crash, reauditCrashRes.reproducerBundles.single().reason)

            // 6. Non-fatal 422 exhausting retry loop returns attempt cleanly at loop exit
            onDetail = false
            backtrackCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"Screen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, if (onDetail) detailAudit else homeAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        if (stepObj?.let { SafeJson.strOrNull(it["target"]) } == "__back__") {
                            backtrackCalls++
                            LoopbackHttpReply(422, """{"error":"non-fatal back 422"}""")
                        } else {
                            onDetail = true
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val nonFatalExhaustRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.backtrack.nonfatal",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b6"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(nonFatalExhaustRes.isSuccess)
            assertEquals(4, backtrackCalls)
            assertEquals(2, nonFatalExhaustRes.retriedTransitionsCount)
            assertTrue(nonFatalExhaustRes.reproducerBundles.isEmpty())
            assertTrue(nonFatalExhaustRes.graph.transitions.any { it.actionType == AutonomousCrawlerEngine.ACTION_BACKTRACK })
        } finally {
            ToolLocator.ffmpegOverride = prevFfmpeg
            DevServerClient.requestOverride = prevOverride
            CliRuntime.processExecutorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `transient HTTP 500 during captureReauditSnapshot and maybeReauditUnsettledDevServer retries and handles exhaustion`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_reaudit_500_")
        val prevFfmpeg = ToolLocator.ffmpegOverride
        val prevOverride = DevServerClient.requestOverride
        val prevExec = CliRuntime.processExecutorOverride
        ToolLocator.ffmpegOverride = ""
        try {
            val ep = DevServerClient.EndpointConfig(45902, "tok-r500", "desktop")
            val homeAudit = auditJsonWithElements(
                activity = "HomeScreen",
                elements = listOf(
                    """{"id":"btn_next","test_tag":"btn_next","class":"Button","width_dp":120,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":120,"height":48}}"""
                )
            )
            val detailAudit = auditJsonWithElements(
                activity = "DetailScreen",
                elements = emptyList()
            )

            // 1. Forward POST /v1/act #1 -> 500, reaudit GET /v1/audit #2 -> 500, reaudit #3 -> 200, act #2 -> 200
            var onDetail = false
            var actCalls = 0
            var forwardActCalls = 0
            var auditCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","last_error":null}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        auditCalls++
                        if (auditCalls == 2) LoopbackHttpReply(500, """{"error":"Transient reaudit glitch"}""")
                        else LoopbackHttpReply(200, if (onDetail) detailAudit else homeAudit)
                    }
                    method == "POST" && path == "/v1/act" -> {
                        actCalls++
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        val target = stepObj?.let { SafeJson.strOrNull(it["target"]) }
                        if (target == "__back__") {
                            onDetail = false
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        } else {
                            forwardActCalls++
                            if (forwardActCalls == 1) {
                                LoopbackHttpReply(500, """{"error":"Transient act glitch"}""")
                            } else {
                                onDetail = true
                                LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                            }
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val fwdRecover = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.reaudit500.fwd",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, transitionRetries = 2, bundleDir = "$tmpDir/b1"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(fwdRecover.isSuccess)
            assertEquals(2, forwardActCalls)
            assertEquals(3, actCalls)
            assertEquals(2, fwdRecover.retriedTransitionsCount)
            assertEquals(2, fwdRecover.totalStatesDiscovered)
            assertTrue(fwdRecover.reproducerBundles.isEmpty())
            assertEquals(1, fwdRecover.quarantinedFlakes.size)
            assertTrue(fwdRecover.quarantinedFlakes.single().recovered)

            // 2. Forward POST /v1/act #1 -> 500, reaudit #2 -> 500, reaudit #3 -> 500 (budget=2 exhausted -> Crash)
            onDetail = false
            actCalls = 0
            auditCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","last_error":null}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        auditCalls++
                        if (auditCalls >= 2) LoopbackHttpReply(500, """{"error":"Persistent reaudit 500"}""")
                        else LoopbackHttpReply(200, homeAudit)
                    }
                    method == "POST" && path == "/v1/act" -> {
                        actCalls++
                        LoopbackHttpReply(500, """{"error":"Persistent act 500"}""")
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val fwdExhaust = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.reaudit500.fwd_exhaust",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, transitionRetries = 2, bundleDir = "$tmpDir/b2"),
                adb = DevServerAdbRunner(ep)
            )
            assertFalse(fwdExhaust.isSuccess)
            assertEquals(2, fwdExhaust.retriedTransitionsCount)
            assertEquals(1, fwdExhaust.reproducerBundles.size)
            assertEquals(ReproducerReason.Crash, fwdExhaust.reproducerBundles.single().reason)

            // 3. Backtrack POST /v1/act (__back__) -> 500, reaudit GET /v1/audit -> 500, then retry #2 -> 200
            onDetail = false
            var backtrackCalls = 0
            var backtrackReaudit500Left = 1
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"Screen","last_error":null}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        if (backtrackCalls == 1 && backtrackReaudit500Left > 0) {
                            backtrackReaudit500Left--
                            LoopbackHttpReply(500, """{"error":"Backtrack reaudit 500"}""")
                        } else {
                            LoopbackHttpReply(200, if (onDetail) detailAudit else homeAudit)
                        }
                    }
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        if (stepObj?.let { SafeJson.strOrNull(it["target"]) } == "__back__") {
                            backtrackCalls++
                            if (backtrackCalls == 1) {
                                LoopbackHttpReply(500, """{"error":"Transient back 500"}""")
                            } else {
                                onDetail = false
                                LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                            }
                        } else {
                            onDetail = true
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val backRecover = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.reaudit500.back",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, transitionRetries = 2, bundleDir = "$tmpDir/b3"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(backRecover.isSuccess)
            assertEquals(2, backtrackCalls)
            assertEquals(2, backRecover.retriedTransitionsCount)
            assertTrue(backRecover.reproducerBundles.isEmpty())
            assertTrue(backRecover.quarantinedFlakes.any { it.actionType == AutonomousCrawlerEngine.ACTION_BACKTRACK && it.recovered })

            // 4. Backtrack 500 + reaudit 500 with budget=1 exhausts cleanly with retriedTransitionsCount=1
            onDetail = false
            backtrackCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"Screen","last_error":null}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        if (backtrackCalls >= 1) LoopbackHttpReply(500, """{"error":"Backtrack reaudit 500"}""")
                        else LoopbackHttpReply(200, if (onDetail) detailAudit else homeAudit)
                    }
                    method == "POST" && path == "/v1/act" -> {
                        val stepObj = body?.let { SafeJson.parseObjectOrNull(it) }?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        if (stepObj?.let { SafeJson.strOrNull(it["target"]) } == "__back__") {
                            backtrackCalls++
                            LoopbackHttpReply(500, """{"error":"Back 500"}""")
                        } else {
                            onDetail = true
                            LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val backExhaust = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.reaudit500.back_exhaust",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b4"),
                adb = DevServerAdbRunner(ep)
            )
            assertFalse(backExhaust.isSuccess)
            assertEquals(1, backExhaust.retriedTransitionsCount)
            assertEquals(1, backExhaust.reproducerBundles.size)
            assertEquals(ReproducerReason.Crash, backExhaust.reproducerBundles.single().reason)

            // 5. Unsettled DevServer transition (settled=false) with 500 on first reaudit recovers on second reaudit (budget=2)
            var unsetStepDone = false
            auditCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","last_error":null}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        auditCalls++
                        when {
                            !unsetStepDone -> LoopbackHttpReply(200, homeAudit)
                            auditCalls == 2 -> LoopbackHttpReply(200, homeAudit) // still unsettled
                            auditCalls == 3 -> LoopbackHttpReply(500, """{"error":"Transient unsettled reaudit 500"}""")
                            else -> LoopbackHttpReply(200, detailAudit)
                        }
                    }
                    method == "POST" && path == "/v1/act" -> {
                        unsetStepDone = true
                        LoopbackHttpReply(200, """{"ok":true,"settled":false}""")
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val unsettledRecover = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.unsettled500.recover",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, transitionRetries = 2, bundleDir = "$tmpDir/b5"),
                adb = DevServerAdbRunner(ep)
            )
            assertTrue(unsettledRecover.isSuccess)
            assertEquals(2, unsettledRecover.retriedTransitionsCount)
            assertEquals(2, unsettledRecover.totalStatesDiscovered)
            assertTrue(unsettledRecover.reproducerBundles.isEmpty())
            assertTrue(unsettledRecover.quarantinedFlakes.any { it.failureReason == AutonomousCrawlerEngine.FAILURE_TRANSIENT_UNSETTLED })

            // 6. Unsettled DevServer transition exhausting budget=2 on consecutive 500s aborts with Crash
            unsetStepDone = false
            auditCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","last_error":null}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        auditCalls++
                        when {
                            !unsetStepDone -> LoopbackHttpReply(200, homeAudit)
                            auditCalls == 2 -> LoopbackHttpReply(200, homeAudit)
                            else -> LoopbackHttpReply(500, """{"error":"Persistent unsettled 500"}""")
                        }
                    }
                    method == "POST" && path == "/v1/act" -> {
                        unsetStepDone = true
                        LoopbackHttpReply(200, """{"ok":true,"settled":false}""")
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val unsettledExhaust = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.unsettled500.exhaust",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, transitionRetries = 2, bundleDir = "$tmpDir/b6"),
                adb = DevServerAdbRunner(ep)
            )
            assertFalse(unsettledExhaust.isSuccess)
            assertEquals(2, unsettledExhaust.retriedTransitionsCount)
            assertEquals(1, unsettledExhaust.reproducerBundles.size)
            assertEquals(ReproducerReason.Crash, unsettledExhaust.reproducerBundles.single().reason)
        } finally {
            ToolLocator.ffmpegOverride = prevFfmpeg
            DevServerClient.requestOverride = prevOverride
            CliRuntime.processExecutorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }
}
