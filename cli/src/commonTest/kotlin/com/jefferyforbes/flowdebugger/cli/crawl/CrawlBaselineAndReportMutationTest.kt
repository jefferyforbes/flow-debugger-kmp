package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.platform.CliArtifactPaths
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.orion.nativeio.fs.PlatformFileSystem
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrawlBaselineAndReportMutationTest {

    private var testArtifactDir: String? = null

    @BeforeTest
    fun setUpArtifactDir() {
        val dir = PlatformFileSystem.createTempDir("crawl_baseline_artifacts_")
        testArtifactDir = dir
        CliArtifactPaths.baseDirOverrideForTesting = dir
    }

    @AfterTest
    fun tearDownArtifactDir() {
        CliArtifactPaths.baseDirOverrideForTesting = null
        testArtifactDir?.let { PlatformFileSystem.deleteRecursively(it) }
        testArtifactDir = null
    }

    private fun node(
        id: String,
        hash: String,
        activity: String = "MainActivity",
        elements: List<CrawlElement> = emptyList(),
        violations: Int = elements.count { !it.passes48dp },
        layoutDefects: Int = 0,
        structuralHash: String = "struct_$activity",
        isTerminal: Boolean = false
    ) = CrawlStateNode(
        id = id,
        hash = hash,
        activityName = activity,
        screenWidthDp = 412,
        screenHeightDp = 892,
        density = 2.0f,
        interactiveElements = elements,
        touchTargetViolationsCount = violations,
        structuralHash = structuralHash,
        layoutDefectsCount = layoutDefects,
        isTerminal = isTerminal
    )

    private fun elem(
        id: String,
        left: Int = 10,
        top: Int = 20,
        w: Int = 100,
        h: Int = 48,
        passes: Boolean = w >= 48 && h >= 48
    ) = CrawlElement(
        id = id,
        className = "Button",
        leftDp = left,
        topDp = top,
        widthDp = w,
        heightDp = h,
        passes48dp = passes
    )

    private fun resultOf(
        graph: CrawlStateGraph = CrawlStateGraph(),
        steps: Int = graph.transitions.size,
        states: Int = graph.nodes.size,
        violations: Int = graph.nodes.values.sumOf { it.touchTargetViolationsCount },
        isSuccess: Boolean = true,
        errorMessage: String? = null,
        bundles: List<ReproducerBundleInfo> = emptyList()
    ) = CrawlResult(
        graph = graph,
        totalStepsExecuted = steps,
        totalStatesDiscovered = states,
        totalViolationsCount = violations,
        isSuccess = isSuccess,
        errorMessage = errorMessage,
        reproducerBundles = bundles
    )

    @Test
    fun `CrawlBaselineDiff kills malformed quantizeElementKey matches transition fallbacks and structural edge cases`() {
        // Malformed keys must return null from quantizeElementKey and NOT match each other via "" == ""
        // Pair each malformed key with a different malformed key of the SAME structural failure point
        val malformedKeyPairs = listOf(
            "@10,20,30x40" to "@99,20,30x40",
            "btn@" to "other@",
            "btn@10,20" to "other@10,20",
            "btn@10,20,30x40,50" to "other@10,20,30x40,50",
            "btn@a,20,30x40" to "other@b,20,30x40",
            "btn@10,a,30x40" to "other@10,b,30x40",
            "btn@10,20,30" to "other@10,20,40",
            "btn@10,20,ax40" to "other@10,20,bx40",
            "btn@10,20,30xa" to "other@10,20,30xb"
        )
        for ((badKey, otherBadKey) in malformedKeyPairs) {
            val base = resultOf(
                CrawlStateGraph(
                    nodes = linkedMapOf(
                        "h0" to node("state_0", "h0", "Home"),
                        "h1" to node("state_1", "h1", "Detail")
                    ),
                    transitions = listOf(
                        CrawlTransition("h0", "h1", "tap", "btn_x", targetElementKey = badKey),
                        CrawlTransition("h0", "h1", "tap", "btn_x", targetElementKey = "btn_x@99,99,99x99")
                    )
                )
            )
            val curr = resultOf(
                CrawlStateGraph(
                    nodes = linkedMapOf(
                        "h0" to node("state_0", "h0", "Home"),
                        "h1" to node("state_1", "h1", "Detail")
                    ),
                    transitions = listOf(
                        CrawlTransition("h0", "h1", "tap", "btn_x", targetElementKey = otherBadKey),
                        CrawlTransition("h0", "h1", "tap", "btn_x", targetElementKey = "btn_x@99,99,99x99")
                    )
                )
            )
            val diff = CrawlBaselineDiff.compare(base, curr)
            assertEquals(1, diff.deadEndTransitions.size, "Malformed key '$badKey' should not match '$otherBadKey'")
            assertEquals("missing_transition", diff.deadEndTransitions.single().reason)
        }

        // baseCount == 2 with unkeyed fallback vs baseCount == 1 single-candidate fallback
        val multiBase = resultOf(
            CrawlStateGraph(
                nodes = linkedMapOf(
                    "h0" to node("state_0", "h0", "Home"),
                    "h1" to node("state_1", "h1", "DetailA"),
                    "h2" to node("state_2", "h2", "DetailB")
                ),
                transitions = listOf(
                    CrawlTransition("h0", "h1", "tap", "dup_btn", targetElementKey = "dup_btn@10,10,40x40"),
                    CrawlTransition("h0", "h2", "tap", "dup_btn", targetElementKey = "dup_btn@10,80,40x40")
                )
            )
        )
        val singleOtherKeyCurr = resultOf(
            CrawlStateGraph(
                nodes = linkedMapOf(
                    "h0" to node("state_0", "h0", "Home"),
                    "h1" to node("state_1", "h1", "DetailA"),
                    "h2" to node("state_2", "h2", "DetailB")
                ),
                transitions = listOf(
                    CrawlTransition("h0", "h1", "tap", "dup_btn", targetElementKey = "dup_btn@200,200,40x40"),
                    CrawlTransition("h0", "h2", "tap", "dup_btn", targetElementKey = "dup_btn@10,80,40x40")
                )
            )
        )
        // baseCount==2 and candidate count==1 (for first edge) must NOT fallback-match; reports missing_transition
        val multiDiff = CrawlBaselineDiff.compare(multiBase, singleOtherKeyCurr)
        assertTrue(multiDiff.deadEndTransitions.any { it.reason == "missing_transition" && it.targetElementKey == "dup_btn@10,10,40x40" })

        // Unkeyed candidate in current matches keyed baseline transition
        val unkeyedCurr = resultOf(
            CrawlStateGraph(
                nodes = linkedMapOf(
                    "h0" to node("state_0", "h0", "Home"),
                    "h1" to node("state_1", "h1", "Detail")
                ),
                transitions = listOf(CrawlTransition("h0", "h1", "scroll", "list_1", targetElementKey = null))
            )
        )
        val keyedBaseScroll = resultOf(
            CrawlStateGraph(
                nodes = linkedMapOf(
                    "h0" to node("state_0", "h0", "Home"),
                    "h1" to node("state_1", "h1", "Detail")
                ),
                transitions = listOf(CrawlTransition("h0", "h1", "SCROLL", "list_1", targetElementKey = "list_1@0,0,400x800"))
            )
        )
        val scrollMatched = CrawlBaselineDiff.compare(keyedBaseScroll, unkeyedCurr)
        assertFalse(scrollMatched.hasRegressions)

        // scroll -> scroll_failed on non-self-loop baseline edge deduplicates via handledFailedKeys
        val scrollFailedCurr = resultOf(
            CrawlStateGraph(
                nodes = linkedMapOf(
                    "h0" to node("state_0", "h0", "Home"),
                    "h1" to node("state_1", "h1", "Detail")
                ),
                transitions = listOf(CrawlTransition("h0", "h0", "scroll_failed", "list_1", targetElementKey = "list_1@0,0,400x800"))
            )
        )
        val scrollFailDiff = CrawlBaselineDiff.compare(keyedBaseScroll, scrollFailedCurr)
        assertEquals(1, scrollFailDiff.deadEndTransitions.size)
        assertEquals("failed_transition", scrollFailDiff.deadEndTransitions.single().reason)
        assertEquals(1, scrollFailDiff.unreachableScreens.size)

        // input action matches tap_failed (expectedFail == null)
        val inputBase = resultOf(
            CrawlStateGraph(
                nodes = linkedMapOf(
                    "h0" to node("state_0", "h0", "Form"),
                    "h1" to node("state_1", "h1", "Submitted")
                ),
                transitions = listOf(CrawlTransition("h0", "h1", "input", "txt_email", targetElementKey = "txt@0,0,200x48"))
            )
        )
        val inputFailedCurr = resultOf(
            CrawlStateGraph(
                nodes = linkedMapOf(
                    "h0" to node("state_0", "h0", "Form"),
                    "h1" to node("state_1", "h1", "Submitted")
                ),
                transitions = listOf(CrawlTransition("h0", "h0", "tap_failed", "txt_email", targetElementKey = "txt@0,0,200x48"))
            )
        )
        val inputFailDiff = CrawlBaselineDiff.compare(inputBase, inputFailedCurr)
        assertEquals(1, inputFailDiff.deadEndTransitions.size)
        assertEquals("failed_transition", inputFailDiff.deadEndTransitions.single().reason)

        // Equal touch deficit does NOT count as worsened; strictly larger deficit DOES
        val tinyBase = elem("btn_tiny", left = 10, top = 10, w = 24, h = 24, passes = false)
        val tinySame = elem("btn_tiny", left = 10, top = 10, w = 24, h = 24, passes = false)
        val tinyWorse = elem("btn_tiny", left = 10, top = 10, w = 16, h = 24, passes = false)
        val eqDiff = CrawlBaselineDiff.compare(
            resultOf(CrawlStateGraph(nodes = linkedMapOf("h0" to node("state_0", "h0", "Home", listOf(tinyBase))))),
            resultOf(CrawlStateGraph(nodes = linkedMapOf("h0" to node("state_0", "h0", "Home", listOf(tinySame)))))
        )
        assertEquals(0, eqDiff.newViolations.size)
        val worseDiff = CrawlBaselineDiff.compare(
            resultOf(CrawlStateGraph(nodes = linkedMapOf("h0" to node("state_0", "h0", "Home", listOf(tinyBase))))),
            resultOf(CrawlStateGraph(nodes = linkedMapOf("h0" to node("state_0", "h0", "Home", listOf(tinyWorse)))))
        )
        assertEquals(1, worseDiff.newViolations.size)

        // loadBaseline errors and {"crawl": ...} envelope parsing
        val tmpDir = PlatformFileSystem.createTempDir("crawl_diff_mut_")
        try {
            val (blankRes, blankErr) = CrawlBaselineDiff.loadBaseline("  ")
            assertNull(blankRes)
            assertTrue(blankErr!!.contains("blank"))

            val (missRes, missErr) = CrawlBaselineDiff.loadBaseline("$tmpDir/missing.json")
            assertNull(missRes)
            assertTrue(missErr!!.contains("Unable to read"))

            val emptyFile = "$tmpDir/empty.json"
            CompareFiles.write(emptyFile, "   ")
            val (emptyRes, emptyErr) = CrawlBaselineDiff.loadBaseline(emptyFile)
            assertNull(emptyRes)
            assertTrue(emptyErr!!.contains("empty"))

            val badJson = "$tmpDir/bad.json"
            CompareFiles.write(badJson, "{not valid json")
            val (badRes, badErr) = CrawlBaselineDiff.loadBaseline(badJson)
            assertNull(badRes)
            assertTrue(badErr!!.contains("Invalid baseline crawl JSON"))

            val badType = "$tmpDir/bad_type.json"
            CompareFiles.write(badType, """{"graph":{"nodes":"wrong"}}""")
            val (typeRes, typeErr) = CrawlBaselineDiff.loadBaseline(badType)
            assertNull(typeRes)
            assertNotNull(typeErr)

            val envFile = "$tmpDir/env.json"
            CompareFiles.write(
                envFile,
                """{"crawl":{"graph":{"nodes":{},"transitions":[]},"total_steps_executed":0,"total_states_discovered":1,"total_violations_count":0,"is_success":true}}"""
            )
            val (loaded, loadErr) = CrawlBaselineDiff.loadBaseline(envFile)
            assertNull(loadErr)
            assertEquals(1, loaded!!.totalStatesDiscovered)
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `CrawlReportFormatter exercises all format dispatches truncation escaping and null fallbacks`() {
        val tiny = elem("btn_small", w = 20, h = 24, passes = false)
        val bundle = ReproducerBundleInfo(
            id = "b_1",
            reason = ReproducerReason.Crash,
            bundleDir = "/tmp/b_1",
            failingStateHash = "h_fail",
            failingActivity = "FailAct",
            stepCount = 2,
            flowPath = "/tmp/b_1/flow.json",
            semanticsPath = "/tmp/b_1/semantics.json",
            capturePath = null,
            logsPath = "/tmp/b_1/logs.txt",
            manifestPath = "/tmp/b_1/bundle.json",
            errorSummary = "Crash"
        )
        val failingResult = CrawlResult(
            totalStatesDiscovered = 1,
            totalStepsExecuted = 2,
            totalViolationsCount = 1,
            graph = CrawlStateGraph(
                nodes = linkedMapOf(
                    "h_fail" to node("state_0", "h_fail", "Act`1", listOf(tiny), violations = 1, layoutDefects = 2)
                )
            ),
            isSuccess = false,
            errorMessage = null,
            reproducerBundles = listOf(bundle)
        )

        // Many diff items (> 5 for text, > 20 for markdown) + null optional fields
        val manyUnreachable = (1..22).map { i ->
            ScreenDiffEntry(hash = "hash_unreachable_$i", activity = "s_$i", reason = "lost_reachability")
        }
        val manyDeadEnds = (1..22).map { i ->
            TransitionDiffEntry(
                fromHash = "from_$i",
                toHash = null,
                fromActivity = if (i == 1) "" else "Act_$i",
                actionType = "tap",
                targetElementId = "btn_$i",
                reason = "missing_transition"
            )
        }
        val manyViolations = (1..22).map { i ->
            ViolationDiffEntry(
                kind = "new_touch_violation",
                stateHash = "vhash_$i",
                activity = "VAct_$i",
                elementId = if (i == 1) null else "elem_$i",
                detail = if (i == 1) null else "detail_$i"
            )
        }
        val bigDiff = CrawlBaselineDiffResult(
            unreachableScreens = manyUnreachable,
            deadEndTransitions = manyDeadEnds,
            newViolations = manyViolations,
            fixedViolations = listOf(ViolationDiffEntry("fixed", "fx", activity = "FixAct", elementId = "btn_ok", detail = "ok")),
            newScreens = (1..22).map { i -> ScreenDiffEntry(hash = "nhash_$i", activity = "n_$i", reason = "new_screen") },
            unchangedScreensCount = 3,
            structurallyMatchedScreensCount = 1,
            hasRegressions = true
        )

        // format dispatch case-insensitivity and unknown fallback
        assertTrue(CrawlReportFormatter.format(failingResult, "TEXT", bigDiff).contains("States Discovered:"))
        assertTrue(CrawlReportFormatter.format(failingResult, "unknown_fmt", null).contains("States Discovered:"))
        assertFalse(CrawlReportFormatter.format(failingResult, "text", null).contains("Error:"))
        assertTrue(
            CrawlReportFormatter.format(failingResult.copy(errorMessage = "Boom"), "text", null).contains("Error:                   Boom")
        )

        val textWithDiff = CrawlReportFormatter.format(failingResult, "text", bigDiff)
        assertTrue(textWithDiff.contains("hash_unr")) // truncated hash
        assertFalse(textWithDiff.contains("hash_unreachable_6")) // capped at 5
        assertTrue(textWithDiff.contains("(vhash_1): new_touch_violation"))

        val jsonOnly = CrawlReportFormatter.format(failingResult, "JSON", null)
        assertFalse(jsonOnly.contains("baseline_diff"))
        val jsonDiff = CrawlReportFormatter.format(failingResult, "json", bigDiff)
        assertTrue(jsonDiff.contains("\"baseline_diff\""))

        // SARIF with !isSuccess + null errorMessage + blank/special artifact URIs
        val sarifDirect = SafeJson.parseObjectOrNull(CrawlReportFormatter.format(failingResult, "SARIF", null))!!
        val sarifResults = sarifDirect["runs"]!!.jsonArray[0].jsonObject["results"]!!.jsonArray
        assertTrue(sarifResults.any { SafeJson.strOrNull(it.jsonObject["ruleId"]) == "FD-CRAWL-FAILURE" })
        assertTrue(sarifResults.any {
            SafeJson.strOrNull(it.jsonObject["message"]!!.jsonObject["text"]) == "Crawl execution failed."
        })
        assertTrue(sarifResults.any { SafeJson.strOrNull(it.jsonObject["ruleId"]) == "FD-CRAWL-LAYOUT-DEFECT" })

        val sarifSpecialDiff = CrawlBaselineDiffResult(
            unreachableScreens = listOf(ScreenDiffEntry(hash = "...", activity = "...\\..", reason = "missing_screen")),
            hasRegressions = true
        )
        val sarifSpecial = CrawlReportFormatter.format(resultOf(isSuccess = true), "sarif", sarifSpecialDiff)
        assertTrue(sarifSpecial.contains("flow-debugger/crawl/crawl-report.json"))

        // JUnit XML with blank fromActivity, null elementId/detail, direct layout defects, and passing crawl
        val junitDiff = CrawlReportFormatter.format(failingResult, "JUNIT", bigDiff)
        assertTrue(junitDiff.contains("""name="UnknownScreen::tap::btn_1""""))
        assertTrue(junitDiff.contains("""name="VAct_1::vhash_1""""))
        assertTrue(junitDiff.contains("CrawlExecutionFailure"))
        assertTrue(junitDiff.contains("Crawl execution failed."))

        val junitDirect = CrawlReportFormatter.format(failingResult, "junit", null)
        assertTrue(junitDirect.contains("""classname="flow_debugger.touch""""))
        assertTrue(junitDirect.contains("""classname="flow_debugger.layout""""))

        val junitPass = CrawlReportFormatter.format(resultOf(isSuccess = true), "junit", null)
        assertTrue(junitPass.contains("""tests="1" failures="0" errors="0""""))
        assertTrue(junitPass.contains("""name="crawl_passed""""))

        // Markdown with >20 items capped at 20, FAIL status, bundles, and direct violations
        val mdDiff = CrawlReportFormatter.format(failingResult, "MARKDOWN", bigDiff)
        assertTrue(mdDiff.contains("| Status | FAIL |"))
        assertTrue(mdDiff.contains("### Unreachable Screens (22)"))
        assertFalse(mdDiff.contains("s_21"))
        assertFalse(mdDiff.contains("btn_21"))
        assertFalse(mdDiff.contains("elem_21"))
        assertFalse(mdDiff.contains("n_21"))
        assertTrue(mdDiff.contains("**`from_1`**")) // blank fromActivity falls back to fromHash.take(8)
        assertTrue(mdDiff.contains("### Reproducer Bundles (1)"))

        val mdPassDirect = CrawlReportFormatter.format(
            failingResult.copy(isSuccess = true, reproducerBundles = emptyList()),
            "markdown",
            null
        )
        assertTrue(mdPassDirect.contains("| Status | PASS |"))
        assertTrue(mdPassDirect.contains("### Touch Target Violations (1)"))
        assertTrue(mdPassDirect.contains("`Act'1`")) // backtick escaped to single quote
        assertFalse(mdPassDirect.contains("### Reproducer Bundles"))
    }

    @Test
    fun `CrawlCommand prints header summary baseline delta saves files and prints exact assertion errors`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_cmd_mut_")
        val prevStdout = CliRuntime.stdoutWriterOverride
        val prevDriver = FlowDebuggerCli.driverModeOverride
        val stdout = mutableListOf<String>()
        CliRuntime.stdoutWriterOverride = { stdout += it }
        try {
            val cleanAudit = """{"activity":"HomeAct","density":1.0,"screen_width_dp":400,"screen_height_dp":800,"touch_target_violations_count":0,"interactive_elements":[{"id":"btn_ok","class":"Button","bounds_dp":{"left":10,"top":10,"width":100,"height":48},"passes_48dp":true,"actions":["tap"]}]}"""
            val violAudit = """{"activity":"HomeAct","density":1.0,"screen_width_dp":400,"screen_height_dp":800,"touch_target_violations_count":1,"interactive_elements":[{"id":"btn_tiny","class":"Button","bounds_dp":{"left":10,"top":10,"width":20,"height":20},"passes_48dp":false,"actions":["tap"]}]}"""

            val runnerClean = object : SemanticCrawlActionRunner, AdbRunner {
                override fun run(args: List<String>) = AdbResult(0, "")
                override fun fetchAuditJson(minTouchTargetDp: Int) = cleanAudit
                override fun executeCrawlAction(element: CrawlElement, inputValue: String?) = AdbResult(0, "")
                override fun executeCrawlBacktrack() = AdbResult(0, "")
                override fun capturePngBytes(): ByteArray? = null
            }
            val runnerViol = object : SemanticCrawlActionRunner, AdbRunner {
                override fun run(args: List<String>) = AdbResult(0, "")
                override fun fetchAuditJson(minTouchTargetDp: Int) = violAudit
                override fun executeCrawlAction(element: CrawlElement, inputValue: String?) = AdbResult(0, "")
                override fun executeCrawlBacktrack() = AdbResult(0, "")
                override fun capturePngBytes(): ByteArray? = null
            }

            // 1. Text mode with -o saves file and prints full header + green summary + mermaid
            val outTextJson = "$tmpDir/out_text.json"
            val matrixFile = "$tmpDir/matrix.json"
            CompareFiles.write(matrixFile, """{"parameters":[{"name":"theme","values":["light"]}]}""")
            val codeOk = CrawlCommand.runWithRunner(
                commandArgs = listOf(
                    "--max-states", "1",
                    "--max-depth", "0",
                    "--matrix", matrixFile,
                    "--bundle-dir", "$tmpDir/bundles",
                    "-o", outTextJson
                ),
                device = null,
                targetPackage = "com.example.mut",
                adb = runnerClean
            )
            assertEquals(0, codeOk)
            val allOut1 = stdout.joinToString("\n")
            assertTrue(allOut1.contains("AUTONOMOUS UI SEMANTICS CRAWLER: com.example.mut"))
            assertTrue(allOut1.contains("Max States: 1 | Strength: 3-way | Delay: 250ms"))
            assertTrue(allOut1.contains("Variation Matrix: $matrixFile"))
            assertTrue(allOut1.contains("Bundle Dir: $tmpDir/bundles"))
            assertTrue(allOut1.contains("[+] Exploration completed."))
            assertTrue(allOut1.contains("\u001B[92m0\u001B[0m"))
            assertTrue(allOut1.contains("DISCOVERED STATE DIAGRAM:"))
            assertTrue(allOut1.contains("[+] Crawl state graph saved to: $outTextJson"))
            assertTrue(CompareFiles.fileExists(outTextJson))

            // 2. Non-text format (--format json -o) prints JSON without header and writes file silently
            stdout.clear()
            val outFmtJson = "$tmpDir/out_fmt.json"
            val codeJson = CrawlCommand.runWithRunner(
                commandArgs = listOf("--max-states", "1", "--max-depth", "0", "--format", "json", "-o", outFmtJson),
                device = null,
                targetPackage = "com.example.mut",
                adb = runnerClean
            )
            assertEquals(0, codeJson)
            assertFalse(stdout.joinToString("\n").contains("Crawl state graph saved to:"))
            assertTrue(CompareFiles.fileExists(outFmtJson))

            // 3. Baseline regression failure (--assert-regressions) & new violation failure (--assert-touch) & text baseline delta
            stdout.clear()
            val codeRegFail = CrawlCommand.runWithRunner(
                commandArgs = listOf("--max-states", "1", "--max-depth", "0", "--baseline", outTextJson, "--assert-regressions"),
                device = null,
                targetPackage = "com.example.mut",
                adb = runnerViol
            )
            assertEquals(1, codeRegFail)
            val outReg = stdout.joinToString("\n")
            assertTrue(outReg.contains("Baseline: $outTextJson"))
            assertTrue(outReg.contains("BASELINE STATE-GRAPH DIFF:"))

            stdout.clear()
            val codeTouchBaseFail = CrawlCommand.runWithRunner(
                commandArgs = listOf("--max-states", "1", "--max-depth", "0", "--baseline", outTextJson, "--assert-touch"),
                device = null,
                targetPackage = "com.example.mut",
                adb = runnerViol
            )
            assertEquals(1, codeTouchBaseFail)

            // 4. Direct --assert-touch failure + Reproducer Bundles printed in summary + red violation count
            stdout.clear()
            val codeDirectTouch = CrawlCommand.runWithRunner(
                commandArgs = listOf("--max-states", "1", "--max-depth", "0", "--assert-touch", "--bundle-dir", "$tmpDir/b2"),
                device = null,
                targetPackage = "com.example.mut",
                adb = runnerViol
            )
            assertEquals(1, codeDirectTouch)
            val outViol = stdout.joinToString("\n")
            assertTrue(outViol.contains("\u001B[91m1\u001B[0m"))
            assertTrue(outViol.contains("Reproducer Bundles:      1"))

            // 5. Missing baseline file exits 1
            stdout.clear()
            val codeMissingBase = CrawlCommand.runWithRunner(
                commandArgs = listOf("--baseline", "$tmpDir/nope.json"),
                device = null,
                targetPackage = "com.example.mut",
                adb = runnerClean
            )
            assertEquals(1, codeMissingBase)

            // 6. Arg validation boundaries
            assertNotNull(CrawlCommand.parseCrawlArgs(listOf("--max-depth", "-1")).second)
            assertNotNull(CrawlCommand.parseCrawlArgs(listOf("--max-states", "0")).second)
            assertNotNull(CrawlCommand.parseCrawlArgs(listOf("--t-way", "0")).second)
            assertNotNull(CrawlCommand.parseCrawlArgs(listOf("--t-way", "4")).second)
            assertNotNull(CrawlCommand.parseCrawlArgs(listOf("--min-touch-target", "0")).second)
            assertNotNull(CrawlCommand.parseCrawlArgs(listOf("--delay", "-1")).second)
            assertNotNull(CrawlCommand.parseCrawlArgs(listOf("-P", "solaris")).second)
            assertNotNull(CrawlCommand.parseCrawlArgs(listOf("--format", "yaml")).second)
            assertEquals(0, CrawlCommand.parseCrawlArgs(listOf("--max-depth", "0")).first!!.maxDepth)
            assertEquals(1, CrawlCommand.parseCrawlArgs(listOf("--max-states", "1")).first!!.maxStates)
            assertEquals(3, CrawlCommand.parseCrawlArgs(listOf("--strength", "3")).first!!.strength)
        } finally {
            CliRuntime.stdoutWriterOverride = prevStdout
            FlowDebuggerCli.driverModeOverride = prevDriver
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }
}
