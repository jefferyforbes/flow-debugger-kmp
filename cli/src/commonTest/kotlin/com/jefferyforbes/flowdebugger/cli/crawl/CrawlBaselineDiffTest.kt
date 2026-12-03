package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrawlBaselineDiffTest {

    private fun elem(
        id: String,
        passes48dp: Boolean = true,
        widthDp: Int = if (passes48dp) 64 else 32,
        heightDp: Int = if (passes48dp) 48 else 32,
        text: String? = id,
        cls: String = "Button",
        leftDp: Int = 0,
        topDp: Int = 0
    ): CrawlElement = CrawlElement(
        id = id,
        className = cls,
        leftDp = leftDp,
        topDp = topDp,
        widthDp = widthDp,
        heightDp = heightDp,
        passes48dp = passes48dp,
        text = text
    )

    private fun node(
        id: String,
        activity: String,
        elements: List<CrawlElement> = listOf(elem("btn_$id")),
        env: Map<String, String> = emptyMap(),
        isTerminal: Boolean = false,
        layoutDefectsCount: Int = 0,
        touchCountOverride: Int? = null,
        blankStructuralHash: Boolean = false
    ): CrawlStateNode {
        val fp = StateFingerprintEngine.fingerprint(activity, 412, 892, elements, env)
        val touchCount = touchCountOverride ?: elements.count { !it.passes48dp }
        return CrawlStateNode(
            id = id,
            hash = fp.combinedHash,
            activityName = activity,
            screenWidthDp = 412,
            screenHeightDp = 892,
            density = 2.0f,
            interactiveElements = elements,
            touchTargetViolationsCount = touchCount,
            isTerminal = isTerminal,
            environment = env,
            structuralHash = if (blankStructuralHash) "" else fp.structuralHash,
            contentHash = fp.contentHash,
            layoutDefectsCount = layoutDefectsCount
        )
    }

    private fun resultOf(
        nodes: List<CrawlStateNode>,
        transitions: List<CrawlTransition> = emptyList(),
        isSuccess: Boolean = true,
        errorMessage: String? = null
    ): CrawlResult {
        val map = linkedMapOf<String, CrawlStateNode>()
        for (n in nodes) map[n.hash] = n
        val graph = CrawlStateGraph(nodes = map, transitions = transitions)
        return CrawlResult(
            graph = graph,
            totalStepsExecuted = transitions.size,
            totalStatesDiscovered = nodes.size,
            totalViolationsCount = graph.totalViolations(),
            isSuccess = isSuccess,
            errorMessage = errorMessage
        )
    }

    @Test
    fun `parseBaseline and loadBaseline accept legacy future and envelope json and reject invalid inputs`() {
        val legacyJson = """
            {
              "graph": {
                "nodes": {
                  "h0": {
                    "id": "state_0",
                    "hash": "h0",
                    "activity": "HomeActivity",
                    "screen_width_dp": 412,
                    "screen_height_dp": 892,
                    "density": 2.0,
                    "interactive_elements": [
                      {"id": "btn_go", "class": "Button", "left_dp": 0, "top_dp": 0, "width_dp": 100, "height_dp": 48, "passes_48dp": true}
                    ],
                    "touch_target_violations_count": 0
                  }
                },
                "transitions": [
                  {"from_hash": "h0", "to_hash": "h0", "action_type": "tap", "target_element_id": "btn_go"}
                ]
              },
              "total_steps_executed": 1,
              "total_states_discovered": 1,
              "total_violations_count": 0,
              "is_success": true
            }
        """.trimIndent()
        val (legacyParsed, legacyErr) = CrawlBaselineDiff.parseBaseline(legacyJson)
        assertNull(legacyErr)
        assertNotNull(legacyParsed)
        assertEquals(1, legacyParsed.totalStatesDiscovered)

        val envelopeWithFutureFields = """
            {
              "crawl": {
                "graph": {"nodes": {}, "transitions": []},
                "total_steps_executed": 0,
                "total_states_discovered": 0,
                "total_violations_count": 0,
                "is_success": true,
                "quarantined_flakes": [{"action": "tap"}],
                "retried_transitions_count": 1
              },
              "baseline_diff": {"has_regressions": false}
            }
        """.trimIndent()
        val (envParsed, envErr) = CrawlBaselineDiff.parseBaseline(envelopeWithFutureFields)
        assertNull(envErr)
        assertNotNull(envParsed)
        assertTrue(envParsed.isSuccess)

        val invalidPayloads = listOf(
            "",
            "   ",
            "[1, 2, 3]",
            "\"hello\"",
            "{}",
            """{"activity": "MainActivity", "touch_target_violations_count": 0}""",
            """{"crawl": "not_an_object"}""",
            """{"crawl": {"total_steps_executed": 0}}""",
            """{"graph": "not_an_object"}""",
            """{"graph": {"nodes": {}, "transitions": []}}"""
        )
        for (bad in invalidPayloads) {
            val (parsed, err) = CrawlBaselineDiff.parseBaseline(bad)
            assertNull(parsed, "Expected rejection for $bad")
            assertNotNull(err, "Expected error for $bad")
        }

        val tmpDir = PlatformFileSystem.createTempDir("crawl_baseline_load_")
        try {
            assertNotNull(CrawlBaselineDiff.loadBaseline("").second)
            assertNotNull(CrawlBaselineDiff.loadBaseline("$tmpDir/missing.json").second)

            val emptyFile = "$tmpDir/empty.json"
            assertTrue(CompareFiles.write(emptyFile, "   "))
            assertNotNull(CrawlBaselineDiff.loadBaseline(emptyFile).second)

            val invalidFile = "$tmpDir/bad.json"
            assertTrue(CompareFiles.write(invalidFile, """{"activity": "OnlyAudit"}"""))
            assertNotNull(CrawlBaselineDiff.loadBaseline(invalidFile).second)

            val validFile = "$tmpDir/valid.json"
            assertTrue(CompareFiles.write(validFile, legacyJson))
            val (loaded, loadErr) = CrawlBaselineDiff.loadBaseline(validFile)
            assertNull(loadErr)
            assertNotNull(loaded)
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `compare returns zero regressions for empty and identical graphs`() {
        val empty = resultOf(emptyList())
        val emptyDiff = CrawlBaselineDiff.compare(empty, empty)
        assertFalse(emptyDiff.hasRegressions)
        assertEquals(0, emptyDiff.unchangedScreensCount)
        assertTrue(emptyDiff.unreachableScreens.isEmpty())

        val home = node("state_0", "HomeActivity")
        val details = node("state_1", "DetailsActivity")
        val t = CrawlTransition(home.hash, details.hash, "tap", "btn_state_0")
        val base = resultOf(listOf(home, details), listOf(t))
        val curr = resultOf(listOf(home, details), listOf(t))

        val diff = CrawlBaselineDiff.compare(base, curr)
        assertFalse(diff.hasRegressions)
        assertEquals(2, diff.unchangedScreensCount)
        assertEquals(0, diff.structurallyMatchedScreensCount)
        assertTrue(diff.unreachableScreens.isEmpty())
        assertTrue(diff.deadEndTransitions.isEmpty())
        assertTrue(diff.newViolations.isEmpty())
        assertTrue(diff.fixedViolations.isEmpty())
        assertTrue(diff.newScreens.isEmpty())
    }

    @Test
    fun `compare matches structural fallback with blank legacy structural_hash and handles 1-to-N variants`() {
        val baseHome = node(
            id = "state_0",
            activity = "HomeActivity",
            elements = listOf(elem("title", text = "Welcome Alice")),
            blankStructuralHash = true
        )
        val currHome = node(
            id = "state_0",
            activity = "HomeActivity",
            elements = listOf(elem("title", text = "Welcome Bob"))
        )
        val extraVariant = node(
            id = "state_1",
            activity = "HomeActivity",
            elements = listOf(elem("title", text = "Welcome Carol"))
        )
        val tVariant = CrawlTransition(currHome.hash, extraVariant.hash, "tap", "title")

        val diff1to2 = CrawlBaselineDiff.compare(
            resultOf(listOf(baseHome)),
            resultOf(listOf(currHome, extraVariant), listOf(tVariant))
        )
        assertFalse(diff1to2.hasRegressions)
        assertEquals(0, diff1to2.unchangedScreensCount)
        assertEquals(1, diff1to2.structurallyMatchedScreensCount)
        assertEquals(1, diff1to2.newScreens.size)
        assertEquals("new_screen", diff1to2.newScreens.first().reason)

        // N:1 dropped variant -> 1 structurally matched, 1 missing_from_current
        val baseVariant = node(
            id = "state_1",
            activity = "HomeActivity",
            elements = listOf(elem("title", text = "Welcome Dave")),
            blankStructuralHash = true
        )
        val diff2to1 = CrawlBaselineDiff.compare(
            resultOf(listOf(baseHome, baseVariant), listOf(CrawlTransition(baseHome.hash, baseVariant.hash, "tap", "title"))),
            resultOf(listOf(currHome))
        )
        assertTrue(diff2to1.hasRegressions)
        assertEquals(1, diff2to1.unreachableScreens.size)
        assertEquals("missing_from_current", diff2to1.unreachableScreens.first().reason)

        // Different environment does not falsely match structurally
        val envDiff = CrawlBaselineDiff.compare(
            resultOf(listOf(node("state_0", "HomeActivity", env = mapOf("lang" to "en")))),
            resultOf(listOf(node("state_0", "HomeActivity", env = mapOf("lang" to "fr"))))
        )
        assertTrue(envDiff.hasRegressions)
        assertEquals(1, envDiff.unreachableScreens.size)
        assertEquals(1, envDiff.newScreens.size)
    }

    @Test
    fun `compare detects missing and unreachable screens via navigable BFS excluding failed and skipped edges`() {
        val home = node("state_0", "HomeActivity")
        val settings = node("state_1", "SettingsActivity")
        val about = node("state_2", "AboutActivity")
        val dropped = node("state_3", "HelpActivity")
        val baseOrphan = node("state_4", "LegacyOrphanActivity")

        val base = resultOf(
            nodes = listOf(home, settings, about, dropped, baseOrphan),
            transitions = listOf(
                CrawlTransition(home.hash, settings.hash, "tap", "btn_settings"),
                CrawlTransition(settings.hash, about.hash, "scroll", "list_settings"),
                CrawlTransition(home.hash, dropped.hash, "tap", "btn_help")
            )
        )

        val newUnreachable = node("state_5", "HiddenModalActivity")
        val newReachable = node("state_6", "PromoActivity")
        val curr = resultOf(
            nodes = listOf(home, settings, about, baseOrphan, newUnreachable, newReachable),
            transitions = listOf(
                CrawlTransition(home.hash, settings.hash, "tap", "btn_settings"),
                CrawlTransition(settings.hash, about.hash, "tap_failed", "list_settings"),
                CrawlTransition(settings.hash, newUnreachable.hash, "input_skipped", "field_secret"),
                CrawlTransition(home.hash, newReachable.hash, "tap", "btn_promo")
            )
        )

        val diff = CrawlBaselineDiff.compare(base, curr)
        assertTrue(diff.hasRegressions)

        val reasonsByActivity = diff.unreachableScreens.associate { it.activity to it.reason }
        assertEquals("missing_from_current", reasonsByActivity["HelpActivity"])
        assertEquals("unreachable_from_root", reasonsByActivity["AboutActivity"])
        assertEquals("unreachable_from_root", reasonsByActivity["HiddenModalActivity"])
        // Baseline-already-unreachable orphan is NOT flagged as regression
        assertFalse("LegacyOrphanActivity" in reasonsByActivity)
        assertEquals(listOf("PromoActivity"), diff.newScreens.map { it.activity })
    }

    @Test
    fun `compare supports multi-root matrix crawls partitioned by environment without false unreachables`() {
        val enEnv = mapOf("lang" to "en", "theme" to "light")
        val esEnv = mapOf("lang" to "es", "theme" to "dark")

        val enHome = node("state_0", "HomeActivity", env = enEnv)
        val enDetail = node("state_1", "DetailActivity", env = enEnv)
        // Row 1 root gets id="state_2" (non-state_0) in matrix crawls
        val esHome = node("state_2", "HomeActivity", env = esEnv)
        val esDetail = node("state_3", "DetailActivity", env = esEnv)
        val esOrphan = node("state_4", "OrphanEsActivity", env = esEnv)

        val base = resultOf(
            nodes = listOf(enHome, enDetail, esHome, esDetail, esOrphan),
            transitions = listOf(
                CrawlTransition(enHome.hash, enDetail.hash, "tap", "btn_detail"),
                CrawlTransition(esHome.hash, esDetail.hash, "tap", "btn_detail"),
                CrawlTransition(esDetail.hash, esOrphan.hash, "tap", "btn_orphan")
            )
        )
        // Current drops esDetail -> esOrphan edge, leaving esOrphan unreachable while esHome -> esDetail stays reachable
        val curr = resultOf(
            nodes = listOf(enHome, enDetail, esHome, esDetail, esOrphan),
            transitions = listOf(
                CrawlTransition(enHome.hash, enDetail.hash, "tap", "btn_detail"),
                CrawlTransition(esHome.hash, esDetail.hash, "tap", "btn_detail")
            )
        )

        val diff = CrawlBaselineDiff.compare(base, curr)
        assertEquals(listOf("OrphanEsActivity"), diff.unreachableScreens.map { it.activity })
        assertEquals(4, diff.unchangedScreensCount)
    }

    @Test
    fun `compare detects missing noop failed and newly terminal dead-end transitions without double counting`() {
        val home = node("state_0", "HomeActivity")
        val checkout = node("state_1", "CheckoutActivity")
        val profile = node("state_2", "ProfileActivity")
        val termSource = node("state_3", "TermsActivity", isTerminal = false)

        val base = resultOf(
            nodes = listOf(home, checkout, profile, termSource),
            transitions = listOf(
                CrawlTransition(home.hash, checkout.hash, "tap", "btn_checkout"),
                CrawlTransition(home.hash, profile.hash, "tap", "btn_profile"),
                CrawlTransition(home.hash, termSource.hash, "scroll", "scroll_terms"),
                CrawlTransition(profile.hash, home.hash, "backtrack", "back"),
                CrawlTransition(checkout.hash, checkout.hash, "tap", "btn_refresh"),
                CrawlTransition(checkout.hash, checkout.hash, "tap_failed", "btn_legacy_flaky")
            )
        )

        val termFlipped = termSource.copy(isTerminal = true)
        val curr = resultOf(
            nodes = listOf(home, checkout, profile, termFlipped),
            transitions = listOf(
                // btn_checkout became tap_failed (Source a handles, Source b must NOT duplicate!)
                CrawlTransition(home.hash, home.hash, "tap_failed", "btn_checkout"),
                // btn_profile became self-loop noop
                CrawlTransition(home.hash, home.hash, "tap", "btn_profile"),
                // scroll_terms completely missing -> missing_transition
                // new failure on profile
                CrawlTransition(profile.hash, profile.hash, "scroll_failed", "list_profile"),
                // legacy tap_failed on checkout remains -> must NOT be reported as new dead end
                CrawlTransition(checkout.hash, checkout.hash, "tap_failed", "btn_legacy_flaky"),
                // legacy self-loop refresh remains
                CrawlTransition(checkout.hash, checkout.hash, "tap", "btn_refresh")
            )
        )

        val diff = CrawlBaselineDiff.compare(base, curr)
        assertTrue(diff.hasRegressions)
        val reasonsByTarget = diff.deadEndTransitions.associate { it.targetElementId to it.reason }
        assertEquals("failed_transition", reasonsByTarget["btn_checkout"])
        assertEquals("transition_became_noop", reasonsByTarget["btn_profile"])
        assertEquals("missing_transition", reasonsByTarget["scroll_terms"])
        assertEquals("failed_transition", reasonsByTarget["list_profile"])
        assertEquals("became_terminal", reasonsByTarget["*"])
        assertFalse("btn_legacy_flaky" in reasonsByTarget)
        assertFalse("back" in reasonsByTarget)
        // Exactly 5 unique entries (no Source a + b or Source a + c double-counts)
        assertEquals(5, diff.deadEndTransitions.size)
    }

    @Test
    fun `compare tracks duplicate seq touch violations worsened deficits count deltas layout defects and dropped screens`() {
        val baseHome = node(
            id = "state_0",
            activity = "HomeActivity",
            elements = listOf(
                elem("dup_btn", passes48dp = true, widthDp = 49, heightDp = 49, leftDp = 0, text = "v1"),
                elem("dup_btn", passes48dp = false, widthDp = 41, heightDp = 41, leftDp = 80, text = "v1"),
                elem("fixed_btn", passes48dp = false, widthDp = 46, heightDp = 46, leftDp = 160),
                elem("shrink_btn", passes48dp = false, widthDp = 41, heightDp = 41, leftDp = 240)
            ),
            layoutDefectsCount = 1,
            touchCountOverride = 3
        )
        val dropped = node(
            id = "state_1",
            activity = "DroppedActivity",
            elements = listOf(elem("dropped_small", passes48dp = false, widthDp = 10, heightDp = 10))
        )

        val currHome = node(
            id = "state_0",
            activity = "HomeActivity",
            elements = listOf(
                elem("dup_btn", passes48dp = false, widthDp = 46, heightDp = 46, leftDp = 0, text = "v2"),
                elem("dup_btn", passes48dp = false, widthDp = 38, heightDp = 41, leftDp = 80, text = "v2"),
                elem("fixed_btn", passes48dp = true, widthDp = 49, heightDp = 49, leftDp = 160),
                elem("shrink_btn", passes48dp = false, widthDp = 38, heightDp = 41, leftDp = 240)
            ),
            layoutDefectsCount = 3,
            // 3 enumerated violations (dup_btn#1, dup_btn#2, shrink_btn#1) vs baseline 3;
            // override to 5 to verify touch_target_count_increase delta catches unenumerated extras without double-counting
            touchCountOverride = 5
        )
        val newScreen = node(
            id = "state_2",
            activity = "NewScreenActivity",
            elements = listOf(elem("new_small", passes48dp = false, widthDp = 20, heightDp = 20)),
            layoutDefectsCount = 2,
            touchCountOverride = 2
        )

        val base = resultOf(listOf(baseHome, dropped), listOf(CrawlTransition(baseHome.hash, dropped.hash, "tap", "dup_btn")))
        val curr = resultOf(listOf(currHome, newScreen), listOf(CrawlTransition(currHome.hash, newScreen.hash, "tap", "dup_btn")))

        val diff = CrawlBaselineDiff.compare(base, curr, minTouchTargetDp = 48)
        assertTrue(diff.hasRegressions)

        val newKinds = diff.newViolations.map { it.kind to it.elementId }
        // dup_btn#2 was newly added (40x40 already existed at #1, #2 is new 30x40)
        assertTrue(("touch_target" to "dup_btn") in newKinds)
        // shrink_btn shrank from 40x40 to 28x40 -> worsened
        assertTrue(("touch_target_worsened" to "shrink_btn") in newKinds)
        // unenumerated touch count increase (delta = 5 - 3 = 2 > 1 enumerated new)
        assertTrue(("touch_target_count_increase" to null) in newKinds)
        // layout defect count increase on HomeActivity + layout_defect on NewScreenActivity
        assertTrue(("layout_defect_count_increase" to null) in newKinds)
        assertTrue(("layout_defect" to null) in newKinds)
        // new_small on NewScreenActivity + count increase on NewScreenActivity (2 > 1)
        assertTrue(("touch_target" to "new_small") in newKinds)

        // fixed_btn was fixed; dropped_small on DroppedActivity MUST NOT be marked fixed!
        assertEquals(listOf("fixed_btn"), diff.fixedViolations.mapNotNull { it.elementId })

        // Layout defect decrease & touch count decrease branch coverage
        val currFixedLayout = currHome.copy(layoutDefectsCount = 0, touchTargetViolationsCount = 0)
        val decDiff = CrawlBaselineDiff.compare(resultOf(listOf(baseHome)), resultOf(listOf(currFixedLayout)))
        assertTrue(decDiff.fixedViolations.any { it.kind == "layout_defect_count_decrease" })
        assertTrue(decDiff.fixedViolations.any { it.kind == "touch_target_count_decrease" })
    }
}
