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
        topDp: Int = 0,
        testTag: String? = null
    ): CrawlElement = CrawlElement(
        id = id,
        className = cls,
        leftDp = leftDp,
        topDp = topDp,
        widthDp = widthDp,
        heightDp = heightDp,
        passes48dp = passes48dp,
        text = text,
        testTag = testTag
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

    @Test
    fun `compare distinguishes duplicate targetElementId transitions by targetElementKey`() {
        val cta1 = elem("item_cta", leftDp = 10, topDp = 100, widthDp = 100, heightDp = 48)
        val cta2 = elem("item_cta", leftDp = 10, topDp = 200, widthDp = 100, heightDp = 48)
        val home = node("state_0", "HomeActivity", listOf(cta1, cta2))
        val screenA = node("state_1", "ScreenAActivity", listOf(elem("btn_next_b", leftDp = 10, topDp = 100)))
        val screenB = node("state_2", "ScreenBActivity", listOf(elem("btn_done", leftDp = 10, topDp = 100)))

        val key1 = cta1.uniqueKey()
        val key2 = cta2.uniqueKey()
        val base = resultOf(
            nodes = listOf(home, screenA, screenB),
            transitions = listOf(
                CrawlTransition(home.hash, screenA.hash, "tap", "item_cta", targetElementKey = key1),
                CrawlTransition(home.hash, screenB.hash, "tap", "item_cta", targetElementKey = key2),
                CrawlTransition(screenA.hash, screenB.hash, "tap", "btn_next_b", targetElementKey = "btn_next_b@10,100,64x48")
            )
        )

        // (a) Second sibling becomes a no-op while first still navigates and ScreenB remains reachable via ScreenA
        val noopCurr = resultOf(
            nodes = listOf(home, screenA, screenB),
            transitions = listOf(
                CrawlTransition(home.hash, screenA.hash, "tap", "item_cta", targetElementKey = key1),
                CrawlTransition(home.hash, home.hash, "tap", "item_cta", targetElementKey = key2),
                CrawlTransition(screenA.hash, screenB.hash, "tap", "btn_next_b", targetElementKey = "btn_next_b@10,100,64x48")
            )
        )
        val noopDiff = CrawlBaselineDiff.compare(base, noopCurr)
        assertTrue(noopDiff.hasRegressions)
        assertTrue(noopDiff.unreachableScreens.isEmpty())
        assertEquals(1, noopDiff.deadEndTransitions.size)
        assertEquals("transition_became_noop", noopDiff.deadEndTransitions[0].reason)
        assertEquals(key2, noopDiff.deadEndTransitions[0].targetElementKey)

        // (b) Second sibling turns into tap_failed even when first sibling was already tap_failed in baseline
        val baseWithFirstFailed = resultOf(
            nodes = listOf(home, screenA, screenB),
            transitions = listOf(
                CrawlTransition(home.hash, home.hash, "tap_failed", "item_cta", targetElementKey = key1),
                CrawlTransition(home.hash, screenB.hash, "tap", "item_cta", targetElementKey = key2)
            )
        )
        val currSecondFailed = resultOf(
            nodes = listOf(home, screenA, screenB),
            transitions = listOf(
                CrawlTransition(home.hash, home.hash, "tap_failed", "item_cta", targetElementKey = key1),
                CrawlTransition(home.hash, home.hash, "tap_failed", "item_cta", targetElementKey = key2)
            )
        )
        val failedDiff = CrawlBaselineDiff.compare(baseWithFirstFailed, currSecondFailed)
        assertTrue(failedDiff.hasRegressions)
        assertEquals(1, failedDiff.deadEndTransitions.size)
        assertEquals("failed_transition", failedDiff.deadEndTransitions[0].reason)
        assertEquals(key2, failedDiff.deadEndTransitions[0].targetElementKey)

        // (c) Second sibling transition is deleted completely
        val missingCurr = resultOf(
            nodes = listOf(home, screenA, screenB),
            transitions = listOf(
                CrawlTransition(home.hash, screenA.hash, "tap", "item_cta", targetElementKey = key1),
                CrawlTransition(screenA.hash, screenB.hash, "tap", "btn_next_b", targetElementKey = "btn_next_b@10,100,64x48")
            )
        )
        val missingDiff = CrawlBaselineDiff.compare(base, missingCurr)
        assertTrue(missingDiff.hasRegressions)
        assertEquals(1, missingDiff.deadEndTransitions.size)
        assertEquals("missing_transition", missingDiff.deadEndTransitions[0].reason)
        assertEquals(key2, missingDiff.deadEndTransitions[0].targetElementKey)

        // (d) Both siblings become tap_failed simultaneously -> both must be reported without dedup collision
        val bothFailedCurr = resultOf(
            nodes = listOf(home, screenA, screenB),
            transitions = listOf(
                CrawlTransition(home.hash, home.hash, "tap_failed", "item_cta", targetElementKey = key1),
                CrawlTransition(home.hash, home.hash, "tap_failed", "item_cta", targetElementKey = key2),
                CrawlTransition(screenA.hash, screenB.hash, "tap", "btn_next_b", targetElementKey = "btn_next_b@10,100,64x48")
            )
        )
        val bothFailedDiff = CrawlBaselineDiff.compare(base, bothFailedCurr)
        assertEquals(2, bothFailedDiff.deadEndTransitions.size)
        assertEquals(setOf(key1, key2), bothFailedDiff.deadEndTransitions.mapNotNull { it.targetElementKey }.toSet())

        // (e) Single button resized 46x46 -> 48x48 still matches via 4dp-quantized key with zero false missing_transition
        val smallBtn = elem("btn_resize", passes48dp = false, leftDp = 10, topDp = 100, widthDp = 46, heightDp = 46)
        val fixedBtn = elem("btn_resize", passes48dp = true, leftDp = 10, topDp = 100, widthDp = 48, heightDp = 48)
        val resizeBaseHome = node("state_0", "ResizeHome", listOf(smallBtn))
        val resizeCurrHome = node("state_0", "ResizeHome", listOf(fixedBtn))
        val resizeDiff = CrawlBaselineDiff.compare(
            resultOf(listOf(resizeBaseHome, screenA), listOf(CrawlTransition(resizeBaseHome.hash, screenA.hash, "tap", "btn_resize", targetElementKey = smallBtn.uniqueKey()))),
            resultOf(listOf(resizeCurrHome, screenA), listOf(CrawlTransition(resizeCurrHome.hash, screenA.hash, "tap", "btn_resize", targetElementKey = fixedBtn.uniqueKey())))
        )
        assertFalse(resizeDiff.hasRegressions)
        assertTrue(resizeDiff.deadEndTransitions.isEmpty())
    }

    @Test
    fun `compare pairs same id touch violations across all elements without seq shift false positives`() {
        fun assertCleanFix(baseElems: List<CrawlElement>, currElems: List<CrawlElement>) {
            val baseNode = node("state_0", "HomeActivity", baseElems)
            val currNode = node("state_0", "HomeActivity", currElems)
            val diff = CrawlBaselineDiff.compare(resultOf(listOf(baseNode)), resultOf(listOf(currNode)))
            assertFalse(diff.hasRegressions)
            assertTrue(diff.newViolations.isEmpty())
            assertEquals(1, diff.fixedViolations.size)
            assertEquals("icon_btn", diff.fixedViolations[0].elementId)
            assertEquals(46, diff.fixedViolations[0].widthDp)
        }

        // Case 1: With testTag
        assertCleanFix(
            listOf(
                elem("icon_btn", passes48dp = false, widthDp = 46, heightDp = 46, testTag = "a"),
                elem("icon_btn", passes48dp = false, widthDp = 30, heightDp = 30, testTag = "b")
            ),
            listOf(
                elem("icon_btn", passes48dp = true, widthDp = 48, heightDp = 48, testTag = "a"),
                elem("icon_btn", passes48dp = false, widthDp = 30, heightDp = 30, testTag = "b")
            )
        )

        // Case 2: Without testTag, distinct coordinates
        assertCleanFix(
            listOf(
                elem("icon_btn", passes48dp = false, leftDp = 10, topDp = 100, widthDp = 46, heightDp = 46),
                elem("icon_btn", passes48dp = false, leftDp = 10, topDp = 200, widthDp = 30, heightDp = 30)
            ),
            listOf(
                elem("icon_btn", passes48dp = true, leftDp = 10, topDp = 100, widthDp = 48, heightDp = 48),
                elem("icon_btn", passes48dp = false, leftDp = 10, topDp = 200, widthDp = 30, heightDp = 30)
            )
        )

        // Case 3: Without testTag, distinct coordinates, swapped order
        assertCleanFix(
            listOf(
                elem("icon_btn", passes48dp = false, leftDp = 10, topDp = 100, widthDp = 46, heightDp = 46),
                elem("icon_btn", passes48dp = false, leftDp = 10, topDp = 200, widthDp = 30, heightDp = 30)
            ),
            listOf(
                elem("icon_btn", passes48dp = false, leftDp = 10, topDp = 200, widthDp = 30, heightDp = 30),
                elem("icon_btn", passes48dp = true, leftDp = 10, topDp = 100, widthDp = 48, heightDp = 48)
            )
        )

        // Case 4: Without testTag, identical (0, 0) coordinates
        assertCleanFix(
            listOf(
                elem("icon_btn", passes48dp = false, leftDp = 0, topDp = 0, widthDp = 46, heightDp = 46),
                elem("icon_btn", passes48dp = false, leftDp = 0, topDp = 0, widthDp = 30, heightDp = 30)
            ),
            listOf(
                elem("icon_btn", passes48dp = true, leftDp = 0, topDp = 0, widthDp = 48, heightDp = 48),
                elem("icon_btn", passes48dp = false, leftDp = 0, topDp = 0, widthDp = 30, heightDp = 30)
            )
        )
    }

    @Test
    fun `compare detects baseline self loop turning into tap_failed with null current targetElementKey`() {
        val refreshBtn = elem("btn_refresh", leftDp = 10, topDp = 10, widthDp = 80, heightDp = 48)
        val home = node("state_0", "HomeActivity", listOf(refreshBtn))
        val base = resultOf(
            nodes = listOf(home),
            transitions = listOf(
                CrawlTransition(home.hash, home.hash, "tap", "btn_refresh", targetElementKey = refreshBtn.uniqueKey())
            )
        )
        val curr = resultOf(
            nodes = listOf(home),
            transitions = listOf(
                CrawlTransition(home.hash, home.hash, "tap_failed", "btn_refresh", targetElementKey = null)
            )
        )

        val diff = CrawlBaselineDiff.compare(base, curr)
        assertTrue(diff.hasRegressions)
        assertEquals(1, diff.deadEndTransitions.size)
        val entry = diff.deadEndTransitions[0]
        assertEquals("failed_transition", entry.reason)
        assertEquals("btn_refresh", entry.targetElementId)
        assertEquals(refreshBtn.uniqueKey(), entry.targetElementKey)
    }

    @Test
    fun `compare pairs screen when touch target fix crosses four dp quantum and reports zero regressions`() {
        val smallBtn = elem("btn_primary", passes48dp = false, widthDp = 32, heightDp = 32)
        val fixedBtn = elem("btn_primary", passes48dp = true, widthDp = 56, heightDp = 56)
        val baseScreen = node("state_0", "MainActivity", listOf(smallBtn, elem("btn_secondary")))
        val currScreen = node("state_0", "MainActivity", listOf(fixedBtn, elem("btn_secondary")))

        val diff = CrawlBaselineDiff.compare(resultOf(listOf(baseScreen)), resultOf(listOf(currScreen)))

        assertFalse(diff.hasRegressions)
        assertTrue(diff.unreachableScreens.isEmpty())
        assertTrue(diff.newScreens.isEmpty())
        assertTrue(diff.newViolations.isEmpty())
        assertEquals(1, diff.structurallyMatchedScreensCount)
        assertEquals(1, diff.fixedViolations.size)
        assertEquals("btn_primary", diff.fixedViolations[0].elementId)
    }

    @Test
    fun `compare pairs screen when touch target shrinks across four dp quantum and reports violation and dead end transition`() {
        val largeBtn = elem("to_checkout", passes48dp = true, widthDp = 56, heightDp = 56)
        val smallBtn = elem("to_checkout", passes48dp = false, widthDp = 28, heightDp = 28)
        val baseCatalog = node("state_0", "CatalogActivity", listOf(largeBtn, elem("btn_filter")))
        val baseCheckout = node("state_1", "CheckoutActivity", listOf(elem("btn_pay")))
        val currCatalog = node("state_0", "CatalogActivity", listOf(smallBtn, elem("btn_filter")))

        val baseResult = resultOf(
            nodes = listOf(baseCatalog, baseCheckout),
            transitions = listOf(
                CrawlTransition(
                    fromHash = baseCatalog.hash,
                    toHash = baseCheckout.hash,
                    actionType = "tap",
                    targetElementId = "to_checkout",
                    targetElementKey = largeBtn.uniqueKey()
                )
            )
        )
        val currResult = resultOf(nodes = listOf(currCatalog), transitions = emptyList())

        val diff = CrawlBaselineDiff.compare(baseResult, currResult)

        assertTrue(diff.hasRegressions)
        assertEquals(1, diff.structurallyMatchedScreensCount)
        assertEquals(1, diff.newViolations.size)
        assertEquals("to_checkout", diff.newViolations[0].elementId)
        assertEquals(1, diff.deadEndTransitions.size)
        assertEquals("to_checkout", diff.deadEndTransitions[0].targetElementId)
        assertEquals(1, diff.unreachableScreens.size)
        assertEquals("CheckoutActivity", diff.unreachableScreens[0].activity)
    }

    @Test
    fun `compare does not pair distinct screens on same activity when element overlap is zero or below half`() {
        val home = node("state_0", "MainActivity", listOf(elem("nav_home"), elem("nav_settings")))

        val baseZeroOverlap = node(
            "state_1",
            "MainActivity",
            listOf(elem("checkout_pay"), elem("checkout_total"))
        )
        val currZeroOverlap = node(
            "state_1",
            "MainActivity",
            listOf(elem("promo_claim"), elem("promo_dismiss"))
        )
        val zeroDiff = CrawlBaselineDiff.compare(
            resultOf(
                nodes = listOf(home, baseZeroOverlap),
                transitions = listOf(CrawlTransition(home.hash, baseZeroOverlap.hash, "tap", "nav_settings"))
            ),
            resultOf(
                nodes = listOf(home, currZeroOverlap),
                transitions = listOf(CrawlTransition(home.hash, currZeroOverlap.hash, "tap", "nav_settings"))
            )
        )
        assertTrue(zeroDiff.unreachableScreens.any { it.hash == baseZeroOverlap.hash && it.reason == "missing_from_current" })
        assertTrue(zeroDiff.newScreens.any { it.hash == currZeroOverlap.hash })

        // 1 shared element + 2 distinct in base + 2 distinct in curr => intersection = 1, union = 5 (1/5 = 0.2 < 0.5)
        val baseLowOverlap = node(
            "state_1",
            "MainActivity",
            listOf(elem("header_back"), elem("profile_edit"), elem("profile_logout"))
        )
        val currLowOverlap = node(
            "state_1",
            "MainActivity",
            listOf(elem("header_back"), elem("billing_card"), elem("billing_invoice"))
        )
        val lowDiff = CrawlBaselineDiff.compare(
            resultOf(
                nodes = listOf(home, baseLowOverlap),
                transitions = listOf(CrawlTransition(home.hash, baseLowOverlap.hash, "tap", "nav_settings"))
            ),
            resultOf(
                nodes = listOf(home, currLowOverlap),
                transitions = listOf(CrawlTransition(home.hash, currLowOverlap.hash, "tap", "nav_settings"))
            )
        )
        assertTrue(lowDiff.unreachableScreens.any { it.hash == baseLowOverlap.hash && it.reason == "missing_from_current" })
        assertTrue(lowDiff.newScreens.any { it.hash == currLowOverlap.hash })
    }

    @Test
    fun `parseBaseline tolerates null optional list fields in legacy or external baseline json`() {
        val nullListsJson = """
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
                    "interactive_elements": null,
                    "touch_target_violations_count": 0
                  }
                },
                "transitions": null
              },
              "total_steps_executed": 0,
              "total_states_discovered": 1,
              "total_violations_count": 0,
              "is_success": true,
              "reproducer_bundles": null,
              "quarantined_flakes": null
            }
        """.trimIndent()
        val (parsed, err) = CrawlBaselineDiff.parseBaseline(nullListsJson)
        assertNull(err, "Expected null list fields to coerce to emptyList, got: $err")
        assertNotNull(parsed)
        assertTrue(parsed.reproducerBundles.isEmpty())
        assertTrue(parsed.graph.transitions.isEmpty())
        assertTrue(parsed.graph.nodes["h0"]!!.interactiveElements.isEmpty())

        val envelopeJson = """{"crawl": $nullListsJson, "baseline_diff": {"has_regressions": false}}"""
        val (envParsed, envErr) = CrawlBaselineDiff.parseBaseline(envelopeJson)
        assertNull(envErr, "Expected envelope with null list fields to parse, got: $envErr")
        assertNotNull(envParsed)
        assertTrue(envParsed.reproducerBundles.isEmpty())
    }

    @Test
    fun `Phase 3 candidate tie breakers prefer higher Jaccard similarity then matching viewport then hash order`() {
        fun screenWithViewport(
            id: String,
            width: Int,
            height: Int,
            elements: List<CrawlElement>
        ): CrawlStateNode {
            val fp = StateFingerprintEngine.fingerprint("TieAct", width, height, elements)
            return CrawlStateNode(
                id = id,
                hash = fp.combinedHash,
                activityName = "TieAct",
                screenWidthDp = width,
                screenHeightDp = height,
                density = 2.0f,
                interactiveElements = elements,
                touchTargetViolationsCount = elements.count { !it.passes48dp },
                structuralHash = fp.structuralHash,
                contentHash = fp.contentHash
            )
        }

        val root = node("state_0", "RootAct", listOf(elem("nav_root")))

        // 1. Similarity tie-breaker: base (a,b,c @64dp) should pair with currHigh (a,b,c @80dp -> 3/3) over currLow (a,b @80dp -> 2/3)
        val base1 = screenWithViewport("b1", 412, 892, listOf(elem("a", widthDp = 64), elem("b", widthDp = 64), elem("c", widthDp = 64)))
        val currHigh = screenWithViewport("c_hi", 412, 892, listOf(elem("a", widthDp = 80), elem("b", widthDp = 80), elem("c", widthDp = 80)))
        val currLow = screenWithViewport("c_lo", 412, 892, listOf(elem("a", widthDp = 80), elem("b", widthDp = 80)))
        val simDiff = CrawlBaselineDiff.compare(
            resultOf(
                listOf(root, base1),
                listOf(CrawlTransition(root.hash, base1.hash, "tap", "nav_root"))
            ),
            resultOf(
                listOf(root, currLow, currHigh),
                listOf(
                    CrawlTransition(root.hash, currLow.hash, "tap", "nav_1"),
                    CrawlTransition(root.hash, currHigh.hash, "tap", "nav_2")
                )
            )
        )
        assertEquals(1, simDiff.structurallyMatchedScreensCount)
        assertEquals(listOf(currLow.hash), simDiff.newScreens.map { it.hash })

        // 2. Viewport tie-breaker: equal Jaccard (2/3), currSameVp (412x892) beats currDiffVp (800x1200)
        val baseVp = screenWithViewport("b_vp", 412, 892, listOf(elem("x", widthDp = 64), elem("y", widthDp = 64)))
        val currDiffVp = screenWithViewport("c_diff", 800, 1200, listOf(elem("x", widthDp = 80), elem("y", widthDp = 80), elem("z1", widthDp = 80)))
        val currSameVp = screenWithViewport("c_same", 412, 892, listOf(elem("x", widthDp = 80), elem("y", widthDp = 80), elem("z2", widthDp = 80)))
        val vpDiff = CrawlBaselineDiff.compare(
            resultOf(
                listOf(root, baseVp),
                listOf(CrawlTransition(root.hash, baseVp.hash, "tap", "nav_root"))
            ),
            resultOf(
                listOf(root, currDiffVp, currSameVp),
                listOf(
                    CrawlTransition(root.hash, currDiffVp.hash, "tap", "nav_1"),
                    CrawlTransition(root.hash, currSameVp.hash, "tap", "nav_2")
                )
            )
        )
        assertEquals(1, vpDiff.structurallyMatchedScreensCount)
        assertEquals(listOf(currDiffVp.hash), vpDiff.newScreens.map { it.hash })

        // 3. Deterministic hash tie-breaker when similarity and viewport are equal
        val currCand1 = screenWithViewport("c_1", 412, 892, listOf(elem("x", widthDp = 80), elem("y", widthDp = 80), elem("opt_a", widthDp = 80)))
        val currCand2 = screenWithViewport("c_2", 412, 892, listOf(elem("x", widthDp = 80), elem("y", widthDp = 80), elem("opt_b", widthDp = 80)))
        val expectedWinner = minOf(currCand1.hash, currCand2.hash)
        val expectedLoser = maxOf(currCand1.hash, currCand2.hash)
        val hashDiff = CrawlBaselineDiff.compare(
            resultOf(
                listOf(root, baseVp),
                listOf(CrawlTransition(root.hash, baseVp.hash, "tap", "nav_root"))
            ),
            resultOf(
                listOf(root, currCand2, currCand1),
                listOf(
                    CrawlTransition(root.hash, currCand2.hash, "tap", "nav_1"),
                    CrawlTransition(root.hash, currCand1.hash, "tap", "nav_2")
                )
            )
        )
        assertEquals(1, hashDiff.structurallyMatchedScreensCount)
        assertEquals(listOf(expectedLoser), hashDiff.newScreens.map { it.hash })
        assertFalse(hashDiff.newScreens.any { it.hash == expectedWinner })
    }

    @Test
    fun `failed transition matching handles new screens quantized keys unkeyed fallback and malformed element keys`() {
        val home = node("state_0", "HomeAct", listOf(elem("btn_go", leftDp = 10, topDp = 10, widthDp = 50, heightDp = 50)))
        val newScreen = node("state_1", "NewAct", listOf(elem("btn_new")))

        // 1. baseFrom == null (failed transition on newly added screen) -> reported as deadEndTransition
        // 2. Quantized match: baseline btn_go@10,10,50x50 vs current btn_go@11,11,51x51 (same 4dp quantum) -> suppressed
        // 3. Unkeyed baseline fallback: baseline has null targetElementKey for btn_unkeyed -> suppresses keyed current btn_unkeyed@200,200,64x48
        // 4. Keyed baseline matched by unkeyed current (byId)
        val baseNodes = listOf(home)
        val baseTransitions = listOf(
            CrawlTransition(home.hash, home.hash, "tap_failed", "btn_go", targetElementKey = "btn_go@10,10,50x50"),
            CrawlTransition(home.hash, home.hash, "tap_failed", "btn_unkeyed", targetElementKey = null),
            CrawlTransition(home.hash, home.hash, "scroll_failed", "list_1", targetElementKey = "list_1@0,0,100x200"),
            CrawlTransition(home.hash, home.hash, "tap_failed", "btn_malformed", targetElementKey = "no_at_sign")
        )
        val currNodes = listOf(home, newScreen)
        val currTransitions = listOf(
            CrawlTransition(home.hash, newScreen.hash, "tap", "btn_go"),
            CrawlTransition(newScreen.hash, newScreen.hash, "tap_failed", "btn_new", targetElementKey = "btn_new@0,0,64x48"),
            CrawlTransition(home.hash, home.hash, "tap_failed", "btn_go", targetElementKey = "btn_go@11,11,51x51"),
            CrawlTransition(home.hash, home.hash, "tap_failed", "btn_unkeyed", targetElementKey = "btn_unkeyed@200,200,64x48"),
            CrawlTransition(home.hash, home.hash, "scroll_failed", "list_1", targetElementKey = null),
            // Malformed keys exercise quantizeElementKey rejection branches without crashing
            CrawlTransition(home.hash, home.hash, "tap_failed", "btn_malformed", targetElementKey = "@10,10,50x50"),
            CrawlTransition(home.hash, home.hash, "tap_failed", "btn_malformed", targetElementKey = "btn@"),
            CrawlTransition(home.hash, home.hash, "tap_failed", "btn_malformed", targetElementKey = "btn@10,10"),
            CrawlTransition(home.hash, home.hash, "tap_failed", "btn_malformed", targetElementKey = "btn@x,10,50x50"),
            CrawlTransition(home.hash, home.hash, "tap_failed", "btn_malformed", targetElementKey = "btn@10,y,50x50"),
            CrawlTransition(home.hash, home.hash, "tap_failed", "btn_malformed", targetElementKey = "btn@10,10,50"),
            CrawlTransition(home.hash, home.hash, "tap_failed", "btn_malformed", targetElementKey = "btn@10,10,ax50"),
            CrawlTransition(home.hash, home.hash, "tap_failed", "btn_malformed", targetElementKey = "btn@10,10,50xb")
        )

        val diff = CrawlBaselineDiff.compare(
            resultOf(baseNodes, baseTransitions),
            resultOf(currNodes, currTransitions)
        )
        assertTrue(diff.deadEndTransitions.any { it.targetElementId == "btn_new" && it.reason == "failed_transition" })
        assertFalse(diff.deadEndTransitions.any { it.targetElementId == "btn_go" })
        assertFalse(diff.deadEndTransitions.any { it.targetElementId == "btn_unkeyed" })
        assertFalse(diff.deadEndTransitions.any { it.targetElementId == "list_1" })
        assertEquals(8, diff.deadEndTransitions.count { it.targetElementId == "btn_malformed" })
    }

    @Test
    fun `pairBucketElements handles removed buckets single incompatible tags and multi element tag origin disambiguation`() {
        val root = node("state_0", "RootAct", listOf(elem("btn_open")))

        // 1. Removed violating bucket (currList.isEmpty) + 1-to-1 incompatible testTags + 1-to-1 compatible blank tag
        val baseElements1 = listOf(
            elem("removed_viol", passes48dp = false, widthDp = 24, heightDp = 24),
            elem("single_tag", passes48dp = false, widthDp = 24, heightDp = 24, testTag = "tag_old"),
            elem("single_blank", passes48dp = false, widthDp = 24, heightDp = 24, testTag = " ")
        )
        val currElements1 = listOf(
            elem("single_tag", passes48dp = false, widthDp = 36, heightDp = 36, testTag = "tag_new"),
            elem("single_blank", passes48dp = false, widthDp = 36, heightDp = 36, testTag = "tag_added")
        )
        val baseScreen1 = node("s1", "DetailAct", baseElements1).copy(structuralHash = "struct_s1")
        val currScreen1 = node("s1", "DetailAct", currElements1).copy(structuralHash = "struct_s1")
        val diff1 = CrawlBaselineDiff.compare(
            resultOf(listOf(root, baseScreen1), listOf(CrawlTransition(root.hash, baseScreen1.hash, "tap", "btn_open"))),
            resultOf(listOf(root, currScreen1), listOf(CrawlTransition(root.hash, currScreen1.hash, "tap", "btn_open")))
        )
        assertTrue(diff1.fixedViolations.any { it.elementId == "removed_viol" })
        assertTrue(diff1.fixedViolations.any { it.elementId == "single_tag" })
        assertTrue(diff1.newViolations.any { it.elementId == "single_tag" })
        assertFalse(diff1.newViolations.any { it.elementId == "single_blank" })
        assertFalse(diff1.fixedViolations.any { it.elementId == "single_blank" })

        // 2. Multi-element bucket exercising all 4 passes of pairBucketElements + tagsCompatible rejection
        val baseMulti = listOf(
            // Pass 1: same testTag + same quantized origin (b1->c1 fixed, b2->c2 new)
            elem("dup_p1", passes48dp = false, widthDp = 24, heightDp = 24, leftDp = 10, topDp = 10, testTag = "tag_a"),
            elem("dup_p1", passes48dp = true, widthDp = 64, heightDp = 48, leftDp = 200, topDp = 200, testTag = "tag_a"),
            // Pass 2: same testTag across moved origin (bMoved->cMoved worsened, bBlank->cBlank unchanged)
            elem("dup_p2", passes48dp = false, widthDp = 24, heightDp = 24, leftDp = 10, topDp = 300, testTag = "tag_moved"),
            elem("dup_p2", passes48dp = true, widthDp = 64, heightDp = 48, leftDp = 10, topDp = 420, testTag = null),
            // Pass 3: compatible null/blank tag + same quantized origin (bNullOrig->cNullOrig fixed, bOtherOrig->cOtherOrig new)
            elem("dup_p3", passes48dp = false, widthDp = 24, heightDp = 24, leftDp = 10, topDp = 500, testTag = null),
            elem("dup_p3", passes48dp = true, widthDp = 64, heightDp = 48, leftDp = 10, topDp = 600, testTag = ""),
            // Pass 4: compatible null tags across moved origin (worsened) + incompatible non-blank tags (unpaired)
            elem("dup_p4", passes48dp = false, widthDp = 32, heightDp = 32, leftDp = 10, topDp = 700, testTag = null),
            elem("dup_p4", passes48dp = false, widthDp = 24, heightDp = 24, leftDp = 10, topDp = 800, testTag = "tag_only_base")
        )
        val currMulti = listOf(
            // Reversed order so wrong pass priority would cross-pair
            elem("dup_p1", passes48dp = false, widthDp = 36, heightDp = 36, leftDp = 200, topDp = 200, testTag = "tag_a"),
            elem("dup_p1", passes48dp = true, widthDp = 64, heightDp = 48, leftDp = 12, topDp = 12, testTag = "tag_a"),
            elem("dup_p2", passes48dp = false, widthDp = 20, heightDp = 20, leftDp = 10, topDp = 420, testTag = "tag_moved"),
            elem("dup_p2", passes48dp = true, widthDp = 64, heightDp = 48, leftDp = 10, topDp = 300, testTag = null),
            elem("dup_p3", passes48dp = false, widthDp = 36, heightDp = 36, leftDp = 10, topDp = 600, testTag = "tag_x"),
            elem("dup_p3", passes48dp = true, widthDp = 64, heightDp = 48, leftDp = 12, topDp = 502, testTag = "tag_x"),
            elem("dup_p4", passes48dp = false, widthDp = 20, heightDp = 20, leftDp = 10, topDp = 750, testTag = null),
            elem("dup_p4", passes48dp = false, widthDp = 36, heightDp = 36, leftDp = 10, topDp = 850, testTag = "tag_only_curr")
        )
        val baseScreen2 = node("s2", "MultiAct", baseMulti).copy(structuralHash = "struct_s2")
        val currScreen2 = node("s2", "MultiAct", currMulti).copy(structuralHash = "struct_s2")
        val diff2 = CrawlBaselineDiff.compare(
            resultOf(listOf(root, baseScreen2), listOf(CrawlTransition(root.hash, baseScreen2.hash, "tap", "btn_open"))),
            resultOf(listOf(root, currScreen2), listOf(CrawlTransition(root.hash, currScreen2.hash, "tap", "btn_open")))
        )
        assertEquals(1, diff2.fixedViolations.count { it.elementId == "dup_p1" })
        assertEquals(1, diff2.newViolations.count { it.elementId == "dup_p1" && it.kind == "touch_target" })
        assertEquals(1, diff2.newViolations.count { it.elementId == "dup_p2" && it.kind == "touch_target_worsened" })
        assertEquals(0, diff2.fixedViolations.count { it.elementId == "dup_p2" })
        assertEquals(1, diff2.fixedViolations.count { it.elementId == "dup_p3" })
        assertEquals(1, diff2.newViolations.count { it.elementId == "dup_p3" && it.kind == "touch_target" })
        assertEquals(1, diff2.newViolations.count { it.elementId == "dup_p4" && it.kind == "touch_target_worsened" })
        assertEquals(1, diff2.newViolations.count { it.elementId == "dup_p4" && it.kind == "touch_target" })
        assertEquals(1, diff2.fixedViolations.count { it.elementId == "dup_p4" })
    }
}
