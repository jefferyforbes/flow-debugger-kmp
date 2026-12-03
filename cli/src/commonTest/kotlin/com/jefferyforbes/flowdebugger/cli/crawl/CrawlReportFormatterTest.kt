package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CrawlReportFormatterTest {

    private fun sampleResult(
        isSuccess: Boolean = true,
        errorMessage: String? = null,
        includeViolations: Boolean = false,
        layoutDefects: Int = 0
    ): CrawlResult {
        val btn = CrawlElement(
            id = if (includeViolations) "btn_<save&go>" else "btn_ok",
            className = "Button",
            leftDp = 0,
            topDp = 0,
            widthDp = if (includeViolations) 24 else 80,
            heightDp = if (includeViolations) 20 else 48,
            passes48dp = !includeViolations
        )
        val node = CrawlStateNode(
            id = "state_0",
            hash = "abcd1234ef567890",
            activityName = "Main<Screen>",
            screenWidthDp = 412,
            screenHeightDp = 892,
            density = 2.0f,
            interactiveElements = listOf(btn),
            touchTargetViolationsCount = if (includeViolations) 1 else 0,
            layoutDefectsCount = layoutDefects
        )
        val graph = CrawlStateGraph(nodes = mapOf(node.hash to node), transitions = emptyList())
        return CrawlResult(
            graph = graph,
            totalStepsExecuted = 2,
            totalStatesDiscovered = 1,
            totalViolationsCount = graph.totalViolations(),
            isSuccess = isSuccess,
            errorMessage = errorMessage,
            reproducerBundles = if (!isSuccess) {
                listOf(
                    ReproducerBundleInfo(
                        id = "crash_1",
                        reason = ReproducerReason.Crash,
                        bundleDir = ".artifacts/repro/crash_1",
                        failingStateHash = "abcd1234ef567890",
                        stepCount = 2,
                        flowPath = ".artifacts/repro/crash_1/flow.json",
                        semanticsPath = ".artifacts/repro/crash_1/semantics.json",
                        manifestPath = ".artifacts/repro/crash_1/bundle.json"
                    )
                )
            } else {
                emptyList()
            }
        )
    }

    private fun sampleDiff(): CrawlBaselineDiffResult = CrawlBaselineDiffResult(
        unreachableScreens = listOf(
            ScreenDiffEntry(
                hash = "1111222233334444",
                activity = "Old&Broken\"Screen",
                reason = "missing_from_current"
            )
        ),
        deadEndTransitions = listOf(
            TransitionDiffEntry(
                fromHash = "abcd1234ef567890",
                toHash = null,
                fromActivity = "Main<Screen>",
                actionType = "tap",
                targetElementId = "btn_'next'",
                reason = "missing_transition"
            )
        ),
        newViolations = listOf(
            ViolationDiffEntry(
                kind = "touch_target",
                stateHash = "abcd1234ef567890",
                activity = "Main<Screen>",
                elementId = "btn_<save&go>",
                widthDp = 24,
                heightDp = 20,
                detail = "Width < 48dp & height < 48dp"
            ),
            ViolationDiffEntry(
                kind = "layout_defect_count_increase",
                stateHash = "abcd1234ef567890",
                activity = "Main<Screen>",
                baselineCount = 0,
                currentCount = 2,
                detail = "Layout defects increased from 0 to 2"
            )
        ),
        fixedViolations = listOf(
            ViolationDiffEntry(
                kind = "touch_target",
                stateHash = "abcd1234ef567890",
                activity = "Main<Screen>",
                elementId = "old_tiny"
            )
        ),
        newScreens = listOf(
            ScreenDiffEntry(
                hash = "9999888877776666",
                activity = "PromoScreen",
                reason = "new_screen"
            )
        ),
        unchangedScreensCount = 3,
        structurallyMatchedScreensCount = 1,
        hasRegressions = true
    )

    @Test
    fun `format json emits raw CrawlResult without baseline and envelope with baseline`() {
        val res = sampleResult()
        val rawJson = CrawlReportFormatter.format(res, "json", baselineDiff = null)
        val rawObj = SafeJson.parseObjectOrNull(rawJson)
        assertNotNull(rawObj)
        assertTrue("graph" in rawObj)
        assertFalse("crawl" in rawObj)
        assertFalse("baseline_diff" in rawObj)

        val diff = sampleDiff()
        val envJson = CrawlReportFormatter.format(res, "JSON", baselineDiff = diff)
        val envObj = SafeJson.parseObjectOrNull(envJson)
        assertNotNull(envObj)
        assertTrue("crawl" in envObj)
        assertTrue("baseline_diff" in envObj)
        assertEquals(true, SafeJson.boolOrNull(SafeJson.objOrNull(envObj["baseline_diff"])?.get("has_regressions")))
    }

    @Test
    fun `format sarif emits 2_1_0 schema with crawl rules for baseline diff and direct runs`() {
        val diffSarif = CrawlReportFormatter.format(sampleResult(), "SARIF", sampleDiff())
        val diffObj = SafeJson.parseObjectOrNull(diffSarif)
        assertNotNull(diffObj)
        assertEquals("2.1.0", SafeJson.strOrNull(diffObj["version"]))
        assertTrue(diffSarif.contains("FD-CRAWL-UNREACHABLE-SCREEN"))
        assertTrue(diffSarif.contains("FD-CRAWL-DEAD-END-TRANSITION"))
        assertTrue(diffSarif.contains("FD-TOUCH-TARGET"))
        assertTrue(diffSarif.contains("FD-CRAWL-LAYOUT-DEFECT"))

        val directSarif = CrawlReportFormatter.format(
            sampleResult(isSuccess = false, errorMessage = "Crash!", includeViolations = true, layoutDefects = 2),
            "sarif",
            baselineDiff = null
        )
        assertTrue(directSarif.contains("FD-CRAWL-FAILURE"))
        assertTrue(directSarif.contains("FD-TOUCH-TARGET"))
        assertTrue(directSarif.contains("FD-CRAWL-LAYOUT-DEFECT"))

        for (sarifText in listOf(diffSarif, directSarif)) {
            val sarifRoot = SafeJson.parseObjectOrNull(sarifText)!!
            val results = sarifRoot["runs"]!!.jsonArray[0].jsonObject["results"]!!.jsonArray
            assertTrue(results.isNotEmpty())
            for (resEl in results) {
                val loc = resEl.jsonObject["locations"]!!.jsonArray[0].jsonObject
                val phys = loc["physicalLocation"]!!.jsonObject
                val uri = phys["artifactLocation"]!!.jsonObject["uri"]!!.jsonPrimitive.content
                assertTrue(uri.isNotBlank(), "Expected non-blank SARIF physicalLocation.artifactLocation.uri")
                assertFalse(uri.startsWith("/"), "Expected relative SARIF uri, got $uri")
                assertFalse(uri.contains(".."), "Unexpected traversal in SARIF uri: $uri")
                val startLine = phys["region"]!!.jsonObject["startLine"]!!.jsonPrimitive.content.toInt()
                assertTrue(startLine >= 1)
                assertTrue(loc["logicalLocations"]!!.jsonArray.isNotEmpty())
            }
        }
    }

    @Test
    fun `format junit strips illegal xml control characters and format markdown normalizes newlines and backticks`() {
        val evilElement = CrawlElement(
            id = "btn\u001B[31m`bad\u0000\u0007\u007F\uFFFE\n# Heading",
            className = "Button",
            leftDp = 0,
            topDp = 0,
            widthDp = 24,
            heightDp = 24,
            passes48dp = false
        )
        val evilNode = CrawlStateNode(
            id = "state_0",
            hash = "h_evil_1234",
            activityName = "Act\u001B`Name\nLine2",
            screenWidthDp = 412,
            screenHeightDp = 892,
            density = 2.0f,
            interactiveElements = listOf(evilElement),
            touchTargetViolationsCount = 1
        )
        val evilResult = CrawlResult(
            graph = CrawlStateGraph(nodes = linkedMapOf(evilNode.hash to evilNode)),
            totalStepsExecuted = 1,
            totalStatesDiscovered = 1,
            totalViolationsCount = 1,
            isSuccess = false,
            errorMessage = "Err\u0000\u001B[31m & < > \" '\nnext line"
        )
        val evilDiff = CrawlBaselineDiffResult(
            newViolations = listOf(
                ViolationDiffEntry(
                    kind = "touch_target",
                    stateHash = evilNode.hash,
                    activity = evilNode.activityName,
                    elementId = evilElement.id,
                    detail = "Line1\n### Injected\r\nwith `backtick` & \u001B[0m"
                )
            ),
            hasRegressions = true
        )

        val xml = CrawlReportFormatter.format(evilResult, "junit", evilDiff)
        for (forbidden in listOf('\u0000', '\u0007', '\u001B', '\u007F', '\uFFFE', '\uFFFF')) {
            assertFalse(forbidden in xml, "Forbidden XML 1.0 char U+${forbidden.code.toString(16)} leaked into JUnit XML")
        }
        assertTrue(xml.contains("&amp;"))
        assertTrue(xml.contains("&lt;"))
        assertTrue(xml.contains("&gt;"))

        val mdDiff = CrawlReportFormatter.format(evilResult, "markdown", evilDiff)
        val diffListLines = mdDiff.lineSequence().filter { it.startsWith("- ") }.toList()
        assertEquals(1, diffListLines.size)
        assertFalse(mdDiff.contains("\n### Injected"))
        assertFalse(diffListLines[0].contains("`backtick`"))

        val mdDirect = CrawlReportFormatter.format(evilResult, "markdown", null)
        val directListLines = mdDirect.lineSequence().filter { it.startsWith("- ") }.toList()
        assertEquals(1, directListLines.size)
        assertFalse(mdDirect.contains("\n# Heading"))
    }

    @Test
    fun `format junit escapes xml special characters and produces clean passing suite when empty`() {
        val cleanXml = CrawlReportFormatter.format(sampleResult(), "junit", baselineDiff = null)
        assertTrue(cleanXml.contains("""<testsuite name="flow_debugger.crawl" tests="1" failures="0" errors="0">"""))
        assertTrue(cleanXml.contains("""<testcase classname="flow_debugger.crawl" name="crawl_passed"/>"""))

        val regXml = CrawlReportFormatter.format(sampleResult(isSuccess = false, errorMessage = "Bang < & >"), "JUNIT", sampleDiff())
        assertTrue(regXml.contains("""tests="5" failures="5" errors="0""""))
        assertTrue(regXml.contains("&lt;"))
        assertTrue(regXml.contains("&amp;"))
        assertTrue(regXml.contains("&gt;"))
        assertTrue(regXml.contains("&quot;"))
        assertTrue(regXml.contains("&apos;"))

        val directFailXml = CrawlReportFormatter.format(sampleResult(includeViolations = true, layoutDefects = 1), "junit", null)
        assertTrue(directFailXml.contains("""tests="2" failures="2" errors="0""""))
    }

    @Test
    fun `format markdown and text render summary tables bounded lists and baseline deltas`() {
        val manyScreens = (1..25).map { i ->
            ScreenDiffEntry(hash = "h_$i", activity = "Screen_$i", reason = "missing_from_current")
        }
        val boundedDiff = sampleDiff().copy(unreachableScreens = manyScreens)
        val md = CrawlReportFormatter.format(sampleResult(isSuccess = false, errorMessage = "Crash"), "markdown", boundedDiff)
        assertTrue(md.contains("## Flow Debugger Crawl"))
        assertTrue(md.contains("| Unreachable Screens | 25 |"))
        assertTrue(md.contains("### Unreachable Screens (25)"))
        assertTrue(md.contains("Screen_20"))
        assertFalse(md.contains("Screen_21"))
        assertTrue(md.contains("### Dead-End Transitions (1)"))
        assertTrue(md.contains("### New Violations (2)"))
        assertTrue(md.contains("### New Screens (1)"))
        assertTrue(md.contains("### Reproducer Bundles (1)"))

        val directMd = CrawlReportFormatter.format(sampleResult(includeViolations = true), "markdown", null)
        assertTrue(directMd.contains("### Touch Target Violations (1)"))

        val text = CrawlReportFormatter.format(sampleResult(isSuccess = false, errorMessage = "Crash"), "text", sampleDiff())
        assertTrue(text.contains("BASELINE STATE-GRAPH DIFF:"))
        assertTrue(text.contains("Unreachable Screens: 1 | Dead-End Transitions: 1 | New Violations: 2"))
        assertTrue(text.contains("stateDiagram-v2"))
    }

    @Test
    fun `formatters surface quarantined_flakes in json text markdown bounded and sarif note without failing junit`() {
        val flakes = (1..25).map { idx ->
            CrawlFlakeRecord(
                fromHash = "from_$idx",
                toHash = "to_$idx",
                activity = "FlakyScreen_$idx",
                actionType = "tap",
                targetElementId = "btn_$idx",
                failureReason = "tap_failed",
                attemptCount = 2,
                recovered = true
            )
        }
        val res = sampleResult().copy(
            quarantinedFlakes = flakes,
            retriedTransitionsCount = 25
        )

        val jsonOut = CrawlReportFormatter.format(res, "json")
        assertTrue(jsonOut.contains("\"retried_transitions_count\": 25"))
        assertTrue(jsonOut.contains("\"quarantined_flakes\""))
        assertTrue(jsonOut.contains("\"FlakyScreen_1\""))

        val textOut = CrawlReportFormatter.format(res, "text")
        assertTrue(textOut.contains("Retried Transitions:     25"))
        assertTrue(textOut.contains("Quarantined Flakes:      25"))

        val sarifOut = CrawlReportFormatter.format(res, "sarif")
        assertTrue(sarifOut.contains("FD-CRAWL-FLAKE-QUARANTINED"))
        assertTrue(sarifOut.contains("\"level\": \"note\""))

        val mdOut = CrawlReportFormatter.format(res, "markdown")
        assertTrue(mdOut.contains("| Retried Transitions | 25 |"))
        assertTrue(mdOut.contains("| Quarantined Flakes | 25 |"))
        assertTrue(mdOut.contains("### Quarantined Flakes (25)"))
        assertTrue(mdOut.contains("FlakyScreen_20"))
        assertFalse(mdOut.contains("FlakyScreen_21"))

        val junitOut = CrawlReportFormatter.format(res, "junit")
        assertTrue(junitOut.contains("""<testsuite name="flow_debugger.crawl" tests="1" failures="0" errors="0">"""))
    }
}
