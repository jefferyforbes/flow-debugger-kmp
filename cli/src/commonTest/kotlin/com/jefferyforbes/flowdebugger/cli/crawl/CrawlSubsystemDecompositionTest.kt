package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrawlSubsystemDecompositionTest {

    @Test
    fun `CrawlSnapshotParser extracts view pool bounds and normalizes invalid densities`() {
        val raw = """
            {
              "activity": "CheckoutActivity",
              "density": -1.0,
              "screen_width_dp": 390,
              "screen_height_dp": 844,
              "touch_target_violations_count": 1,
              "layout_issues_count": 2,
              "interactive_elements": [
                {"id": "email_input", "class": "EditText", "width_dp": 200, "height_dp": 48, "passes_48dp": true}
              ],
              "views": [
                {"id": "email_input", "class": "EditText", "bounds_dp": {"left": 16, "top": 120, "width": 200, "height": 48}}
              ]
            }
        """.trimIndent()

        val parsed = CrawlSnapshotParser.parseAuditSnapshotFromJson(raw)
        assertNotNull(parsed)
        assertEquals("CheckoutActivity", parsed.activity)
        assertEquals(1.0f, parsed.density)
        assertEquals(2, parsed.layoutDefectsCount)
        assertEquals(1, parsed.elements.size)
        assertEquals(16, parsed.elements.single().leftDp)
        assertTrue(parsed.elements.single().isEditable)
        assertNull(CrawlSnapshotParser.parseAuditSnapshotFromJson("""{"error":"boom"}"""))
    }

    @Test
    fun `CrawlEnvironmentApplicator parses parameter matrices and normalizes night mode aliases`() {
        val params = CrawlEnvironmentApplicator.parseParameterMatrixJson(
            """{"parameters":[{"name":"theme","values":["dark","light"]},{"name":"empty","values":[]}]}"""
        )
        assertEquals(1, params.size)
        assertEquals("theme", params.single().name)
        assertEquals("yes", CrawlEnvironmentApplicator.normalizeNightModeValue("DARK"))
        assertEquals("no", CrawlEnvironmentApplicator.normalizeNightModeValue("light"))

        val warnings = mutableListOf<String>()
        val adb = FakeAdbRunner { AdbResult(0, "") }
        CrawlEnvironmentApplicator.applyEnvironment(
            pkg = "com.example.app",
            adbClient = AdbAuditClient(adb),
            env = mapOf("font_scale" to "9.9", "night_mode" to "dark"),
            sleepFn = {},
            logWarn = { warnings += it }
        )
        assertTrue(warnings.any { it.contains("font_scale=9.9") })
    }

    @Test
    fun `CrawlActionDispatcher matches elements by key or fallback and dispatches backtrack`() {
        val target = CrawlElement("btn_pay", "Button", 10, 20, 120, 48, true, testTag = "pay_cta")
        val moved = CrawlElement("btn_pay", "Button", 10, 80, 120, 48, true, testTag = "pay_cta")
        assertEquals(moved, CrawlActionDispatcher.findMatchingElement(listOf(moved), target))

        val commands = mutableListOf<List<String>>()
        val adb = FakeAdbRunner { args ->
            commands += args
            AdbResult(0, "")
        }
        val ctx = AutonomousCrawlerEngine.ExplorationContext(
            pkg = "com.example.app",
            config = CrawlCommandConfig(),
            adb = adb,
            adbClient = AdbAuditClient(adb)
        )
        val attempt = CrawlActionDispatcher.executeBacktrackAttempt(ctx, "hash_a", "hash_b") {}
        assertEquals(false, attempt.isFailure)
        assertEquals(AutonomousCrawlerEngine.ACTION_BACKTRACK, attempt.pending.actionType)
        assertTrue(commands.any { it.contains("keyevent") && it.contains("4") })
    }
}
