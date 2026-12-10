package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.platform.CliArtifactPaths
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator
import com.jefferyforbes.flowdebugger.cli.transport.DevServerAdbRunner
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutonomousCrawlerMutationTest {

    private var testArtifactDir: String? = null

    @BeforeTest
    fun setUp() {
        val dir = PlatformFileSystem.createTempDir("crawl_mut_artifacts_")
        testArtifactDir = dir
        CliArtifactPaths.baseDirOverrideForTesting = dir
    }

    @AfterTest
    fun tearDown() {
        DevServerClient.requestOverride = null
        CliRuntime.processExecutorOverride = null
        CliRuntime.stdoutWriterOverride = null
        ToolLocator.ffmpegOverride = null
        CliArtifactPaths.baseDirOverrideForTesting = null
        testArtifactDir?.let { PlatformFileSystem.deleteRecursively(it) }
        testArtifactDir = null
    }

    @Test
    fun `matrix environment font scale bounds scroll clamping and view pool fallback work accurately`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_mut_engine_")
        ToolLocator.ffmpegOverride = ""
        try {
            val matrixPath = "$tmpDir/matrix.json"
            CompareFiles.write(
                matrixPath,
                """
                {
                  "parameters": [
                    {"name": "font_scale", "values": ["0.5", "2.0", "0.49", "2.01"]},
                    {"name": "night_mode", "values": ["yes", "invalid_mode"]},
                    {"name": "scenario", "values": ["vip_cart"]},
                    {"name": "promo_flag", "values": ["enabled"]}
                  ]
                }
                """.trimIndent()
            )
            // Audit payload exercising:
            // - consumeMatchingViewEntry across (id+class+w+h), (id+w+h), (id+class), (id)
            // - scrollable tiny 1dp container near bottom edge to hit clampVerticalBounds / startY == endY fallback
            val homeAudit = """
                {
                  "activity": "MatrixHome",
                  "density": 2.0,
                  "screen_width_dp": 400,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "views": [
                    {"id": "dup_view", "class": "BtnA", "bounds_dp": {"left": 10, "top": 20, "width": 80, "height": 50}},
                    {"id": "dup_view", "class": "OtherClass", "bounds_dp": {"left": 20, "top": 80, "width": 90, "height": 60}},
                    {"id": "dup_view", "class": "BtnB", "bounds_dp": {"left": 30, "top": 150, "width": 70, "height": 55}},
                    {"id": "dup_view", "class": "FallbackClass", "bounds_dp": {"left": 40, "top": 220, "width": 60, "height": 52}}
                  ],
                  "interactive_elements": [
                    {"id": "dup_view", "class": "BtnA", "width_dp": 80, "height_dp": 50, "passes_48dp": true, "actions": ["tap"]},
                    {"id": "dup_view", "class": "WantOther", "width_dp": 90, "height_dp": 60, "passes_48dp": true, "actions": ["tap"]},
                    {"id": "dup_view", "class": "BtnB", "passes_48dp": true, "actions": ["tap"]},
                    {"id": "dup_view", "class": "Unmatched", "passes_48dp": true, "actions": ["tap"]},
                    {"id": "tiny_scroll", "class": "LazyColumn", "bounds_dp": {"left": 0, "top": 798, "width": 400, "height": 1}, "passes_48dp": true, "actions": ["ScrollBy"]}
                  ]
                }
            """.trimIndent()

            val adbCalls = mutableListOf<String>()
            val fakeAdb = FakeAdbRunner { args ->
                val joined = args.joinToString(" ")
                adbCalls += joined
                when {
                    joined.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.mat/com.example.mat.Main}")
                    joined.contains("cat files/layout_audit.json") -> AdbResult(0, homeAudit)
                    joined.contains("input swipe") -> AdbResult(1, "swipe failed")
                    else -> AdbResult(0, "")
                }
            }

            val res = AutonomousCrawlerEngine.crawl(
                pkg = "com.example.mat",
                config = CrawlCommandConfig(
                    maxDepth = 2,
                    maxStates = 12,
                    strength = 1,
                    delayMs = 0L,
                    matrixPath = matrixPath,
                    transitionRetries = 0,
                    bundleDir = "$tmpDir/bundles"
                ),
                adb = fakeAdb
            )
            assertTrue(res.isSuccess)
            // Valid font_scale 0.5 and 2.0 applied, invalid 0.49 and 2.01 rejected
            assertTrue(adbCalls.any { it.contains("font_scale 0.5") })
            assertTrue(adbCalls.any { it.contains("font_scale 2.0") })
            assertFalse(adbCalls.any { it.contains("0.49") })
            assertFalse(adbCalls.any { it.contains("2.01") })
            // Scenario & state_toggle broadcasts dispatched
            assertTrue(adbCalls.any { it.contains("SCENARIO") && it.contains("vip_cart") })
            assertTrue(adbCalls.any { it.contains("state_toggle") && it.contains("promo_flag=enabled") })
            // Scroll failure recorded as ACTION_SCROLL_FAILED with bounded swipe coordinates
            assertTrue(adbCalls.any { it.contains("input swipe") })
            assertTrue(res.graph.transitions.any { it.actionType == AutonomousCrawlerEngine.ACTION_SCROLL_FAILED })
            // View pool bounds resolved for all 4 dup_view entries
            val node0 = res.graph.nodes.values.first()
            assertEquals(listOf(10, 20, 30, 40), node0.interactiveElements.take(4).map { it.leftDp })
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    @OptIn(ExperimentalEncodingApi::class)
    fun `pre-step PNG cache deduplicates per stateHash and DevServerAdbRunner exercises all config broadcasts and input`() {
        val ep = DevServerClient.EndpointConfig(45980, "tok-adb-runner", "desktop")
        val sentCalls = mutableListOf<Triple<String, String, String?>>()
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
        val pngB64 = Base64.encode(pngBytes)

        DevServerClient.requestOverride = { _, method, path, _, body ->
            sentCalls += Triple(method, path, body)
            when {
                path.startsWith("/v1/capture") -> LoopbackHttpReply(200, """{"data":"$pngB64"}""")
                path.startsWith("/v1/audit") -> LoopbackHttpReply(200, """{"activity":"A"}""")
                path == "/v1/status" -> LoopbackHttpReply(200, """{"isOpen":true}""")
                else -> LoopbackHttpReply(200, """{"ok":true}""")
            }
        }
        val runner = DevServerAdbRunner(ep, simctlDevice = "booted", useSimctlScreenshots = true)

        // Broadcast matrix
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.LAYOUT_BOUNDS_ON")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.LAYOUT_BOUNDS_OFF")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.TOUCH_BOUNDS_ON", "--ei", "min_touch_target", "32")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.TOUCH_BOUNDS_OFF")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.SCENARIO", "--es", "scenario", "vip", "--ez", "reset", "true")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.STATE_TOGGLE", "--es", "flag", "on", "--ez", "reset", "false")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.DISPATCH_STEP", "--es", "step", "{}")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.ACTION", "--es", "action", "state_toggle", "--es", "scenario", "dark=true")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.ACTION", "--es", "action", "state_toggle", "--es", "scenario", "bare_flag")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.ACTION", "--es", "action", "state_toggle", "--ez", "reset", "true")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.ACTION", "--es", "action", "state_toggle")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.ACTION", "--es", "action", "play", "--es", "preset", "p1")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.ACTION", "--es", "action", "load")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.SET_DELAY", "--ei", "delay", "5")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.UNKNOWN")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.PLAY")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.tesco.STATUS")).exitCode)

        // Input swipe up & down
        assertEquals(0, runner.run(listOf("shell", "input", "swipe", "100", "200", "100", "500")).exitCode)
        assertTrue(sentCalls.last().third!!.contains("\"direction\":\"up\""))
        assertEquals(0, runner.run(listOf("shell", "input", "swipe", "100", "500", "100", "200")).exitCode)
        assertTrue(sentCalls.last().third!!.contains("\"direction\":\"down\""))
        assertEquals(0, runner.run(listOf("shell", "input", "other")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "other")).exitCode)

        // Pull via simctl when useSimctlScreenshots = true
        CliRuntime.processExecutorOverride = FakeProcessExecutor(onRun = { _, _, _ -> 0 })
        assertEquals(0, runner.run(listOf("pull", "/sd/a.png", "/tmp/local.png")).exitCode)
        assertEquals(0, runner.run(listOf("unknown_top")).exitCode)

        // capturePngBytes valid & invalid
        assertTrue(runner.capturePngBytes()!!.contentEquals(pngBytes))
        DevServerClient.requestOverride = { _, _, _, _, _ -> LoopbackHttpReply(500, "{}") }
        assertNull(runner.capturePngBytes())
        assertNull(runner.fetchStatusJson())
        assertNull(runner.fetchAuditJson(48))
        DevServerClient.requestOverride = { _, _, _, _, _ -> LoopbackHttpReply(200, """{"data":"!!!"}""") }
        assertNull(runner.capturePngBytes())
    }

    @Test
    fun `AutonomousCrawlerEngine kills scroll endpoint backfillFlake preStepCache and stepCount mutations`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_engine_kills_")
        ToolLocator.ffmpegOverride = ""
        try {
            // 1. Scroll endpoint math with valid density=2.0, screen 400x800, scrollable element top=100, height=200
            //    -> topPx=200, bottomPx=600, height=400, startY=200+320=520, endY=200+80=280
            val scrollAudit = """
                {
                  "activity": "ScrollScreen",
                  "density": 2.0,
                  "screen_width_dp": 400,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id": "scroller", "class": "LazyColumn", "bounds_dp": {"left": 0, "top": 100, "width": 400, "height": 200}, "passes_48dp": true, "actions": ["ScrollBy"]}
                  ]
                }
            """.trimIndent()
            val swipes = mutableListOf<List<String>>()
            val scrollAdb = FakeAdbRunner { args ->
                val j = args.joinToString(" ")
                when {
                    j.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=Window{1 u0 com.app/com.app.Main}")
                    j.contains("cat files/layout_audit.json") -> AdbResult(0, scrollAudit)
                    j.contains("input swipe") -> { swipes += args; AdbResult(0, "") }
                    else -> AdbResult(0, "")
                }
            }
            val scrollRes = AutonomousCrawlerEngine.crawl(
                pkg = "com.app",
                config = CrawlCommandConfig(maxDepth = 2, maxStates = 3, delayMs = 0L, transitionRetries = 0, bundleDir = "$tmpDir/b1"),
                adb = scrollAdb
            )
            assertTrue(scrollRes.isSuccess)
            assertTrue(swipes.isNotEmpty())
            val firstSwipe = swipes.first()
            assertEquals("400", firstSwipe[3]) // cx = 200 * 2.0 = 400
            assertEquals("520", firstSwipe[4]) // startY = 200 + 400*0.8 = 520
            assertEquals("280", firstSwipe[6]) // endY = 200 + 400*0.2 = 280

            // 2. Backfill pendingFlakeIndex toHash when forward retry succeeds and next state settles,
            //    and cachePreStepDesktopFrame retains pre-crash PNG and raw JSON for crash bundle
            val homeAudit = """
                {
                  "activity": "Home",
                  "density": 1.0,
                  "screen_width_dp": 400,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id": "btn_go", "class": "Button", "bounds_dp": {"left": 10, "top": 10, "width": 100, "height": 48}, "passes_48dp": true, "actions": ["tap"]}
                  ]
                }
            """.trimIndent()
            val detailAudit = """
                {
                  "activity": "Detail",
                  "density": 1.0,
                  "screen_width_dp": 400,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id": "btn_boom", "class": "Button", "bounds_dp": {"left": 10, "top": 80, "width": 100, "height": 48}, "passes_48dp": true, "actions": ["tap"]}
                  ]
                }
            """.trimIndent()
            val ep = DevServerClient.EndpointConfig(45981, "tok-k2", "desktop")
            var onDetail = false
            var goAttempts = 0
            var crashed = false
            var pngCaptures = 0
            val homePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
            val detailPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 9, 8, 7)
            val customRunner = object : SemanticCrawlActionRunner, AdbRunner {
                private var lastReply: LoopbackHttpReply? = null
                override fun run(args: List<String>) = AdbResult(0, "")
                override fun fetchAuditJson(minTouchTargetDp: Int): String? {
                    if (crashed) {
                        lastReply = LoopbackHttpReply(500, """{"error":"dead"}""")
                        return null
                    }
                    lastReply = LoopbackHttpReply(200, "{}")
                    return if (onDetail) detailAudit else homeAudit
                }
                override fun executeCrawlAction(element: CrawlElement, inputValue: String?): AdbResult {
                    return if (element.id == "btn_go") {
                        goAttempts++
                        if (goAttempts == 1) {
                            lastReply = LoopbackHttpReply(422, """{"error":"transient"}""")
                            AdbResult(1, "transient")
                        } else {
                            onDetail = true
                            lastReply = LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                            AdbResult(0, "")
                        }
                    } else {
                        crashed = true
                        lastReply = LoopbackHttpReply(500, """{"error":"boom"}""")
                        AdbResult(1, "boom")
                    }
                }
                override fun executeCrawlBacktrack(): AdbResult {
                    lastReply = LoopbackHttpReply(200, """{"ok":true}""")
                    return AdbResult(0, "")
                }
                override fun lastHttpReply(): LoopbackHttpReply? = lastReply
                override fun fetchStatusJson(): String =
                    if (crashed) """{"last_error":"IllegalStateException: Boom on btn_boom"}""" else """{"last_error":null}"""
                override fun capturePngBytes(): ByteArray? {
                    if (crashed) return null // force fallback to pre-step cached PNG!
                    pngCaptures++
                    return if (onDetail) detailPng else homePng
                }
            }

            val res2 = AutonomousCrawlerEngine.crawl(
                pkg = "com.app.dev",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, transitionRetries = 1, bundleDir = "$tmpDir/b2"),
                adb = customRunner
            )
            assertFalse(res2.isSuccess)
            assertEquals(1, res2.quarantinedFlakes.size)
            val flake = res2.quarantinedFlakes.single()
            assertTrue(flake.toHash.isNotEmpty(), "Expected pendingFlakeIndex toHash to be backfilled")
            assertEquals(3, res2.totalStepsExecuted) // go#1 (fail) + go#2 (ok) + boom (crash)
            assertEquals(1, res2.reproducerBundles.size)
            val capPath = res2.reproducerBundles.single().capturePath!!
            assertTrue(CliRuntime.readFileBytes(capPath)!!.contentEquals(detailPng))
            assertEquals(2, pngCaptures) // captured once for Home, once for Detail

            // 3. CrawlCommand header, summary, unwritable primary/sidecar outputs, and run() without device
            val stdout = mutableListOf<String>()
            CliRuntime.stdoutWriterOverride = { stdout += it }
            val devRunner = object : SemanticCrawlActionRunner, AdbRunner {
                override fun run(args: List<String>) = AdbResult(0, "")
                override fun fetchAuditJson(minTouchTargetDp: Int): String = homeAudit
                override fun executeCrawlAction(element: CrawlElement, inputValue: String?) = AdbResult(0, "")
                override fun executeCrawlBacktrack() = AdbResult(0, "")
                override fun lastHttpReply(): LoopbackHttpReply? = LoopbackHttpReply(200, "{}")
                override fun fetchStatusJson(): String = """{"last_error":null}"""
            }
            val matrixFile = "$tmpDir/mat.json"
            CompareFiles.write(matrixFile, """{"parameters":[{"name":"scenario","values":["s1"]}]}""")
            val baseFile = "$tmpDir/base.json"
            CompareFiles.write(baseFile, """{"graph":{"nodes":{},"transitions":[]},"total_steps_executed":0,"total_states_discovered":0,"total_violations_count":0,"is_success":true}""")
            val jsonOut = "$tmpDir/out/crawl.json"
            val sumOut = "$tmpDir/out/sum.md"
            val sarifOut = "$tmpDir/out/rep.sarif"
            val exitOk = CrawlCommand.runWithRunner(
                listOf("--max-states", "2", "--max-depth", "1", "--strength", "1", "--delay", "0", "--transition-retries", "1", "--matrix", matrixFile, "--bundle-dir", "$tmpDir/bun", "--baseline", baseFile, "-o", jsonOut, "--summary-out", sumOut, "--sarif-out", sarifOut),
                null,
                "com.app.cmd",
                devRunner
            )
            assertEquals(0, exitOk)
            assertTrue(stdout.any { it.contains("AUTONOMOUS UI SEMANTICS CRAWLER: com.app.cmd") })
            assertTrue(stdout.any { it.contains("Variation Matrix: $matrixFile") })
            assertTrue(stdout.any { it.contains("Bundle Dir: $tmpDir/bun") })
            assertTrue(stdout.any { it.contains("Baseline: $baseFile") })
            assertTrue(stdout.any { it.contains("Beginning autonomous exploration") })
            assertTrue(stdout.any { it.contains("DISCOVERED STATE DIAGRAM:") })
            assertTrue(CliRuntime.fileExists(jsonOut))
            assertTrue(CliRuntime.fileExists(sumOut))
            assertTrue(CliRuntime.fileExists(sarifOut))

            // Directory path as -o / --summary-out / --sarif-out fails writeOutputFile and returns exit 1
            val existingDir = "$tmpDir/dir_target"
            PlatformFileSystem.mkdirs(existingDir)
            assertEquals(1, CrawlCommand.runWithRunner(listOf("--max-states", "1", "--delay", "0", "-o", existingDir), null, "com.app.cmd", devRunner))
            assertEquals(1, CrawlCommand.runWithRunner(listOf("--max-states", "1", "--delay", "0", "--summary-out", existingDir), null, "com.app.cmd", devRunner))
            assertEquals(1, CrawlCommand.runWithRunner(listOf("--max-states", "1", "--delay", "0", "--sarif-out", existingDir), null, "com.app.cmd", devRunner))

            // Missing baseline / invalid matrix / invalid args return exit 1
            assertEquals(1, CrawlCommand.runWithRunner(listOf("--baseline", "$tmpDir/nope.json"), null, "com.app.cmd", devRunner))
            assertEquals(1, CrawlCommand.runWithRunner(listOf("--matrix", "$tmpDir/nope.json"), null, "com.app.cmd", devRunner))
            assertEquals(1, CrawlCommand.runWithRunner(listOf("--max-states", "1", "--delay", "0"), null, null, devRunner))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `CrawlBaselineDiff covers Phase 3 matching quantized transition keys terminal flips and touch or layout deltas`() {
        fun elem(
            id: String,
            w: Int = 100,
            h: Int = 48,
            left: Int = 0,
            top: Int = 0,
            passes: Boolean = true,
            tag: String? = null
        ) = CrawlElement(
            id = id,
            className = "Button",
            leftDp = left,
            topDp = top,
            widthDp = w,
            heightDp = h,
            passes48dp = passes,
            actions = listOf("tap"),
            testTag = tag
        )

        fun node(
            id: String,
            hash: String,
            activity: String = "Home",
            env: Map<String, String> = mapOf("theme" to "light"),
            struct: String = "",
            elems: List<CrawlElement> = emptyList(),
            touchCount: Int = 0,
            defectCount: Int = 0,
            terminal: Boolean = false
        ) = CrawlStateNode(
            id = id,
            hash = hash,
            activityName = activity,
            screenWidthDp = 400,
            screenHeightDp = 800,
            density = 1.0f,
            interactiveElements = elems,
            touchTargetViolationsCount = touchCount,
            isTerminal = terminal,
            environment = env,
            structuralHash = struct,
            layoutDefectsCount = defectCount
        )

        // Baseline: root "b0" (not named state_0 -> tests findRootHashes fallback) -> b1 -> b2, plus b_term (becomes terminal), plus b_unreach_source
        val b0 = node(
            id = "node_root",
            hash = "b0",
            activity = "Root",
            struct = "s_root",
            elems = listOf(
                elem("dup", w = 40, h = 40, left = 10, top = 10, passes = false, tag = "tagA"),
                elem("dup", w = 36, h = 36, left = 200, top = 10, passes = false, tag = "tagB"),
                elem("fixed_btn", w = 32, h = 32, left = 0, top = 100, passes = false),
                elem("new_bad", w = 60, h = 60, left = 0, top = 200, passes = true)
            ),
            touchCount = 3,
            defectCount = 3
        )
        val b1 = node(
            id = "node_1",
            hash = "b1",
            activity = "Detail",
            struct = "s_detail",
            elems = listOf(elem("go", left = 10, top = 10), elem("noop_btn"), elem("fail_quant"))
        )
        val b2 = node(id = "node_2", hash = "b2", activity = "Checkout", struct = "s_checkout")
        val bTerm = node(id = "node_3", hash = "b_term", activity = "Done", struct = "s_done", terminal = false)
        // Phase 3 candidate node in dark env vs light env (should only match matching canonical env)
        val bPhase3 = node(
            id = "node_p3",
            hash = "b_p3",
            activity = "Feed",
            env = mapOf("theme" to "dark"),
            struct = "s_p3_old",
            elems = listOf(elem("card1"), elem("card2"), elem("card3")),
            touchCount = 1,
            defectCount = 0
        )

        val baseGraph = CrawlStateGraph(
            nodes = linkedMapOf(
                b0.hash to b0,
                b1.hash to b1,
                b2.hash to b2,
                bTerm.hash to bTerm,
                bPhase3.hash to bPhase3
            ),
            transitions = listOf(
                CrawlTransition("b0", "b1", "tap", "open_detail", targetElementKey = "open_detail@0,0,100x48"),
                CrawlTransition("b0", "b_term", "tap", "to_done"),
                CrawlTransition("b0", "b_p3", "tap", "to_feed"),
                CrawlTransition("b1", "b2", "tap", "go", targetElementKey = "go@10,10,100x48"),
                CrawlTransition("b1", "b2", "tap", "noop_btn", targetElementKey = "noop@0,0,100x48"),
                // Already failed in baseline with quantized key
                CrawlTransition("b1", "b1", "scroll_failed", "fail_quant", targetElementKey = "fail_quant@8,8,100x48")
            )
        )

        // Current: b0 matched structurally via c0; b1 matched via c1; b2 missing; b_term flipped terminal=true; c_unreach unreachable from c0; c_new new screen
        val c0 = node(
            id = "node_root",
            hash = "b0",
            activity = "Root",
            struct = "s_root",
            elems = listOf(
                elem("dup", w = 32, h = 32, left = 11, top = 11, passes = false, tag = "tagA"), // worsened!
                elem("dup", w = 36, h = 36, left = 200, top = 10, passes = false, tag = "tagB"),
                elem("fixed_btn", w = 52, h = 52, left = 0, top = 100, passes = true), // fixed!
                elem("new_bad", w = 30, h = 30, left = 0, top = 200, passes = false) // new violation!
            ),
            touchCount = 5, // +2 increase (> 1 enumerated new violation -> touch_target_count_increase!)
            defectCount = 1 // decreased from 3 -> layout_defect_count_decrease!
        )
        val c1 = node(
            id = "node_1",
            hash = "b1",
            activity = "Detail",
            struct = "s_detail",
            elems = listOf(elem("go", left = 10, top = 10), elem("noop_btn"), elem("fail_quant")),
            defectCount = 2 // increased from 0 -> layout_defect_count_increase!
        )
        val cTerm = node(id = "node_3", hash = "b_term", activity = "Done", struct = "s_done", terminal = true)
        // cPhase3 differs structurally from bPhase3 and has different hash, matched in Phase 3 by Jaccard element similarity in same dark env
        val cPhase3 = node(
            id = "node_p3_curr",
            hash = "c_p3",
            activity = "Feed",
            env = mapOf("theme" to "dark"),
            struct = "s_p3_new",
            elems = listOf(elem("card1"), elem("card2"), elem("card4")),
            touchCount = 0,
            defectCount = 0
        )
        // Unreachable current node with violation
        val cUnreach = node(
            id = "node_unreach",
            hash = "c_unreach",
            activity = "Orphan",
            struct = "s_orphan",
            elems = listOf(elem("tiny_orphan", w = 20, h = 20, passes = false)),
            touchCount = 3 // > currViolations.size(1) -> touch_target_count_increase on unmatched node
        )
        val cNew = node(id = "node_new", hash = "c_new", activity = "Promo", struct = "s_new")

        val currGraph = CrawlStateGraph(
            nodes = linkedMapOf(
                c0.hash to c0,
                c1.hash to c1,
                cTerm.hash to cTerm,
                cPhase3.hash to cPhase3,
                cUnreach.hash to cUnreach,
                cNew.hash to cNew
            ),
            transitions = listOf(
                CrawlTransition("b0", "b1", "tap", "open_detail", targetElementKey = "open_detail@0,0,100x48"),
                CrawlTransition("b0", "c_p3", "tap", "to_feed"),
                CrawlTransition("b0", "c_new", "tap", "to_promo"),
                // b1 -> noop_btn became a self-loop noop!
                CrawlTransition("b1", "b1", "tap", "noop_btn", targetElementKey = "noop@0,0,100x48"),
                // fail_quant matches baseline failed transition via quantized coordinates (8,8 vs 9,9)!
                CrawlTransition("b1", "b1", "scroll_failed", "fail_quant", targetElementKey = "fail_quant@9,9,100x48"),
                // brand new failed transition not in baseline
                CrawlTransition("b1", "b1", "tap_failed", "new_broken_btn", targetElementKey = "new_broken_btn@10,10,100x48")
            )
        )

        val baseResult = CrawlResult(baseGraph, 6, baseGraph.totalStates(), 4, true)
        val currResult = CrawlResult(currGraph, 6, currGraph.totalStates(), 8, true)
        val diff = CrawlBaselineDiff.compare(baseResult, currResult, minTouchTargetDp = 48)

        assertTrue(diff.hasRegressions)
        assertEquals(2, diff.unchangedScreensCount)
        assertEquals(1, diff.structurallyMatchedScreensCount)
        assertTrue(diff.newScreens.any { it.hash == "c_new" && it.reason == "new_screen" })
        assertTrue(diff.unreachableScreens.any { it.hash == "b2" && it.reason == "missing_from_current" })
        assertTrue(diff.unreachableScreens.any { it.hash == "b_term" && it.reason == "unreachable_from_root" })
        assertTrue(diff.unreachableScreens.any { it.hash == "c_unreach" && it.reason == "unreachable_from_root" })
        assertTrue(diff.deadEndTransitions.any { it.reason == "missing_transition" && it.targetElementId == "go" })
        assertTrue(diff.deadEndTransitions.any { it.reason == "transition_became_noop" && it.targetElementId == "noop_btn" })
        assertTrue(diff.deadEndTransitions.any { it.reason == "failed_transition" && it.targetElementId == "new_broken_btn" })
        assertFalse(diff.deadEndTransitions.any { it.targetElementId == "fail_quant" })
        assertTrue(diff.deadEndTransitions.any { it.reason == "became_terminal" && it.fromHash == "b_term" })
        assertTrue(diff.newViolations.any { it.kind == "touch_target_worsened" && it.elementId == "dup" })
        assertTrue(diff.newViolations.any { it.kind == "touch_target" && it.elementId == "new_bad" })
        assertTrue(diff.newViolations.any { it.kind == "touch_target_count_increase" && it.stateHash == "b0" })
        assertTrue(diff.newViolations.any { it.kind == "touch_target_count_increase" && it.stateHash == "c_unreach" })
        assertTrue(diff.newViolations.any { it.kind == "layout_defect_count_increase" && it.stateHash == "b1" })
        assertTrue(diff.fixedViolations.any { it.kind == "touch_target" && it.elementId == "fixed_btn" })
        assertTrue(diff.fixedViolations.any { it.kind == "layout_defect_count_decrease" && it.stateHash == "b0" })
        assertTrue(diff.fixedViolations.any { it.kind == "touch_target_count_decrease" && it.stateHash == "c_p3" })
    }
}
