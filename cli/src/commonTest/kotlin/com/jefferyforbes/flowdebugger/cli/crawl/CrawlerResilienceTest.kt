package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.SelectorResolver
import com.jefferyforbes.flowdebugger.cli.compare.record.SettlementPoller
import com.jefferyforbes.flowdebugger.cli.compare.record.StableCapture
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CrawlerResilienceTest {

    @AfterTest
    fun tearDown() {
        FlowDebuggerCli.driverModeOverride = AdbAuditClient.DRIVER_AUTO
        FlowDebuggerCli.allowLogcatFallbackOverride = true
        FlowDebuggerCli.auditClientOverride = null
        CliRuntime.processExecutorOverride = null
        CliRuntime.sleeperOverride = null
    }

    @Test
    fun `StateFingerprintEngine collapses 4dp grid jitter and volatile numeric content while separating distinct IDs`() {
        val a = listOf(CrawlElement("cart_badge", "Text", 10, 20, 40, 24, true, text = "3 items at 12:04"))
        val jittered = listOf(CrawlElement("cart_badge", "Text", 11, 19, 41, 25, true, text = "9 items at 14:39"))
        val distinct = listOf(CrawlElement("checkout_btn", "Text", 10, 20, 40, 24, true, text = "3 items at 12:04"))

        val fpA = StateFingerprintEngine.fingerprint("HomeActivity", 400, 800, a)
        val fpJittered = StateFingerprintEngine.fingerprint("HomeActivity", 400, 800, jittered)
        val fpDistinct = StateFingerprintEngine.fingerprint("HomeActivity", 400, 800, distinct)

        assertEquals(fpA.structuralHash, fpJittered.structuralHash)
        assertEquals(fpA.contentHash, fpJittered.contentHash)
        assertEquals(fpA.combinedHash, fpJittered.combinedHash)
        assertTrue(fpA.structuralHash.isNotEmpty())
        assertTrue(fpA.contentHash.isNotEmpty())
        assertTrue(fpA.combinedHash != fpDistinct.combinedHash)

        // Direct quantizeDp boundaries (negative vs positive halves), scrubVolatileTokens, and distinct contentHash
        assertEquals(0, StateFingerprintEngine.quantizeDp(0))
        assertEquals(4, StateFingerprintEngine.quantizeDp(2))
        assertEquals(0, StateFingerprintEngine.quantizeDp(1))
        assertEquals(-4, StateFingerprintEngine.quantizeDp(-2))
        assertEquals(-4, StateFingerprintEngine.quantizeDp(-5))
        assertEquals(0, StateFingerprintEngine.quantizeDp(-1))
        assertEquals("", StateFingerprintEngine.scrubVolatileTokens(null))
        assertEquals("", StateFingerprintEngine.scrubVolatileTokens("   "))
        assertEquals("<TIME> ok <N>", StateFingerprintEngine.scrubVolatileTokens(" 12:34 ok 99 "))
        assertEquals("Step 1 of 4", StateFingerprintEngine.scrubVolatileTokens("Step 1 of 4"))
        assertNotEquals(
            StateFingerprintEngine.computeContentHash(listOf(CrawlElement("step_hdr", "Text", 0, 0, 100, 30, false, text = "Step 1 of 4"))),
            StateFingerprintEngine.computeContentHash(listOf(CrawlElement("step_hdr", "Text", 0, 0, 100, 30, false, text = "Step 2 of 4")))
        )
        assertNotEquals(
            fpA.contentHash,
            StateFingerprintEngine.computeContentHash(listOf(CrawlElement("cart_badge", "Text", 10, 20, 40, 24, true, text = "different text")))
        )
    }

    @Test
    fun `StableCapture checks flag secure text sleep intervals and PNG frame equality`() {
        val sleeps = mutableListOf<Long>()
        CliRuntime.sleeperOverride = { ms -> sleeps += ms }

        assertFalse(StableCapture.isFlagSecureText(null))
        assertFalse(StableCapture.isFlagSecureText(byteArrayOf()))
        assertFalse(StableCapture.isFlagSecureText("NORMAL_TEXT".encodeToByteArray()))
        assertTrue(StableCapture.isFlagSecureText("Error: FLAG_SECURE set".encodeToByteArray()))
        assertTrue(StableCapture.isFlagSecureText("Status: -1".encodeToByteArray()))

        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val tmpDir = PlatformFileSystem.createTempDir("fd_stable_cap_")
        try {
            val outPng = "$tmpDir/out.png"
            val tmpPng = "$outPng.tmp"
            var frame = 0
            val diffExec = FakeProcessExecutor(
                onRun = { argv, stdoutFile, _ ->
                    if (stdoutFile != null && argv.contains("screencap")) {
                        frame++
                        val payload = pngHeader + byteArrayOf(frame.toByte(), 1, 2, 3)
                        PlatformFileSystem.writeBytes(stdoutFile, payload)
                    }
                    0
                }
            )
            val adb = Adb(null, diffExec)
            assertFalse(StableCapture.capture(adb, "   ", intervalMs = 15L, maxAttempts = 2))
            assertFalse(StableCapture.capture(adb, outPng, intervalMs = 15L, maxAttempts = 0))
            assertEquals(emptyList(), sleeps)

            // maxAttempts = 1 with single valid frame -> 0 sleeps and promotes single valid frame
            frame = 0
            assertTrue(StableCapture.capture(adb, outPng, intervalMs = 15L, maxAttempts = 1))
            assertEquals(emptyList(), sleeps)
            CliRuntime.removeFile(outPng)
            CliRuntime.removeFile(tmpPng)

            // maxAttempts = 2 with two distinct valid PNGs -> sleeps once (15L) before promoting 2nd frame
            frame = 0
            assertTrue(StableCapture.capture(adb, outPng, intervalMs = 15L, maxAttempts = 2))
            assertEquals(listOf(15L), sleeps)
            assertEquals(pngHeader.toList() + listOf<Byte>(2, 1, 2, 3), CliRuntime.readFileBytes(outPng)!!.toList())
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `ViewportClipGuard filters negative off-screen elements and prioritizes in-viewport targets`() {
        val offRight = CrawlElement("right", "Button", 410, 10, 100, 50, true)
        val visible = CrawlElement("ok", "Button", 10, 10, 100, 50, true)
        val offTop = CrawlElement("top", "Button", 10, -80, 100, 50, true)
        val zeroW = CrawlElement("zw", "Button", 10, 10, 0, 50, true)
        val zeroH = CrawlElement("zh", "Button", 10, 10, 50, 0, true)
        val touchLeftZero = CrawlElement("lz", "Button", -50, 10, 50, 50, true)
        val touchTopZero = CrawlElement("tz", "Button", 10, -50, 50, 50, true)
        val bareLeftIn = CrawlElement("li", "Button", -49, 10, 50, 20, true)

        assertTrue(ViewportClipGuard.isTapCenterInViewport(visible, 400, 800))
        assertFalse(ViewportClipGuard.isTapCenterInViewport(offRight, 400, 800))
        assertFalse(ViewportClipGuard.isTapCenterInViewport(offTop, 400, 800))
        assertFalse(ViewportClipGuard.isTapCenterInViewport(zeroW, 400, 800))
        assertFalse(ViewportClipGuard.isTapCenterInViewport(zeroH, 400, 800))
        assertTrue(ViewportClipGuard.isTapCenterInViewport(visible, 0, 800))
        assertTrue(ViewportClipGuard.isTapCenterInViewport(visible, 400, 0))
        assertTrue(ViewportClipGuard.isTapCenterInViewport(CrawlElement("z0", "B", 0, 0, 0 + 2, 2, true), 400, 800))
        assertFalse(ViewportClipGuard.isTapCenterInViewport(CrawlElement("negx", "B", -2, 0, 3, 4, true), 400, 800))
        assertTrue(ViewportClipGuard.isTapCenterInViewport(CrawlElement("rx", "B", 394, 10, 4, 4, true), 400, 800))
        assertFalse(ViewportClipGuard.isTapCenterInViewport(CrawlElement("edgex", "B", 398, 10, 4, 4, true), 400, 800))
        assertTrue(ViewportClipGuard.isTapCenterInViewport(CrawlElement("in_edge", "B", 397, 797, 4, 4, true), 400, 800))
        assertFalse(ViewportClipGuard.isTapCenterInViewport(CrawlElement("edgey", "B", 10, 798, 4, 4, true), 400, 800))
        assertTrue(ViewportClipGuard.isTapCenterInViewport(CrawlElement("ry", "B", 10, 794, 4, 4, true), 400, 800))

        val prioritized = ViewportClipGuard.filterEligibleElements(
            listOf(offRight, zeroW, zeroH, touchLeftZero, touchTopZero, bareLeftIn, visible, offTop),
            400,
            800
        )
        assertEquals(listOf(visible, offRight, bareLeftIn), prioritized)
        assertEquals(
            listOf(offRight, bareLeftIn),
            ViewportClipGuard.filterEligibleElements(listOf(offRight, bareLeftIn, zeroW), 0, 800)
        )
        assertEquals(
            listOf(offRight, bareLeftIn),
            ViewportClipGuard.filterEligibleElements(listOf(offRight, bareLeftIn, zeroH), 400, 0)
        )
    }

    @Test
    fun `SettlementPoller verifies hot reload ack step ready and drift tolerance boundaries`() {
        val sleeps = mutableListOf<Long>()
        CliRuntime.sleeperOverride = { ms -> sleeps += ms }

        // awaitHotReloadAck: 1 failure then success -> returns true and sleeps once with 50L
        var statusAttempt = 0
        val ackExec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                if (argv.contains("com.jefferyforbes.flowdebugger.STATUS")) {
                    statusAttempt++
                    if (statusAttempt == 1) 1 to ""
                    else 0 to """Broadcast completed: result=1, data="{"activePreset":{"currentStep":3}}""""
                } else 0 to ""
            }
        )
        val ackClient = AdbAuditClient(Adb(null, ackExec), sleepFn = {}, driverMode = AdbAuditClient.DRIVER_SDK, allowLogcatFallback = false)
        assertTrue(SettlementPoller.awaitHotReloadAck(ackClient, "com.example.app"))
        assertEquals(listOf(50L), sleeps)

        // awaitHotReloadAck exhaustion -> 8 attempts -> 7 sleeps of 50L and false
        sleeps.clear()
        val failClient = AdbAuditClient(Adb(null, FakeProcessExecutor(defaultCapture = 1 to "")), sleepFn = {}, driverMode = AdbAuditClient.DRIVER_SDK, allowLogcatFallback = false)
        assertFalse(SettlementPoller.awaitHotReloadAck(failClient, "com.example.app"))
        assertEquals(List(7) { 50L }, sleeps)

        // awaitStepReady maxAttempts=1 failure (0 sleeps) and maxAttempts=2 matching expectedStep (1 sleep)
        sleeps.clear()
        assertFalse(SettlementPoller.awaitStepReady(failClient, "com.example.app", 3, maxAttempts = 1, intervalMs = 25L))
        assertEquals(emptyList(), sleeps)
        statusAttempt = 0
        assertTrue(SettlementPoller.awaitStepReady(ackClient, "com.example.app", 3, maxAttempts = 2, intervalMs = 25L))
        assertEquals(listOf(25L), sleeps)

        // awaitStableTarget division vs multiplication + drift boundary (2dp settled vs 3dp unsettled)
        sleeps.clear()
        val missClient = AdbAuditClient(Adb(null, FakeProcessExecutor(defaultCapture = 1 to "")), sleepFn = {}, driverMode = AdbAuditClient.DRIVER_SDK, allowLogcatFallback = false)
        assertIs<SelectorResolver.Outcome.NotFound>(
            SettlementPoller.awaitStableTarget(missClient, "com.example.app", SelectorResolver.SelectorQuery(resourceId = "btn"), matchAnyFallbackField = false, timeoutMs = 300L, pollIntervalMs = 100L)
        )
        assertEquals(listOf(100L, 100L), sleeps)

        sleeps.clear()
        assertIs<SelectorResolver.Outcome.NotFound>(
            SettlementPoller.awaitStableTarget(missClient, "com.example.app", SelectorResolver.SelectorQuery(resourceId = "btn"), matchAnyFallbackField = false, timeoutMs = 50L, pollIntervalMs = 100L)
        )
        assertEquals(listOf(100L), sleeps)

        // Exact 2dp drift on all 4 edges settles early on frame 2 (1 sleep); 3dp drift on any edge runs frame 3 -> NotFound (2 sleeps)
        fun frameJson(l: Int, t: Int, r: Int, b: Int) =
            """{"density":1.0,"views":[{"id":"btn","bounds_dp":{"left":$l,"top":$t,"right":$r,"bottom":$b,"width":${r-l},"height":${b-t}},"window_layer":"primary"}]}"""

        fun runThreeFrames(secondBounds: List<Int>): SelectorResolver.Outcome {
            sleeps.clear()
            var idx = 0
            val frames = listOf(
                frameJson(10, 20, 60, 70),
                frameJson(secondBounds[0], secondBounds[1], secondBounds[2], secondBounds[3]),
                """{"density":1.0,"views":[]}"""
            )
            val exec = FakeProcessExecutor(onCapture = { argv, _ ->
                if (argv.contains("com.jefferyforbes.flowdebugger.AUDIT_LAYOUT")) {
                    val f = frames[idx.coerceAtMost(2)]
                    idx++
                    0 to "Broadcast completed: result=1, data=\"$f\""
                } else 0 to ""
            })
            val client = AdbAuditClient(Adb(null, exec), sleepFn = {}, driverMode = AdbAuditClient.DRIVER_SDK, allowLogcatFallback = false)
            return SettlementPoller.awaitStableTarget(client, "com.example.app", SelectorResolver.SelectorQuery(resourceId = "btn"), matchAnyFallbackField = false, timeoutMs = 300L, pollIntervalMs = 100L)
        }
        assertIs<SelectorResolver.Outcome.Found>(runThreeFrames(listOf(12, 22, 62, 72)))
        assertEquals(listOf(100L), sleeps)
        assertIs<SelectorResolver.Outcome.NotFound>(runThreeFrames(listOf(13, 20, 60, 70)))
        assertEquals(listOf(100L, 100L), sleeps)
        assertIs<SelectorResolver.Outcome.NotFound>(runThreeFrames(listOf(10, 23, 60, 70)))
        assertEquals(listOf(100L, 100L), sleeps)
        assertIs<SelectorResolver.Outcome.NotFound>(runThreeFrames(listOf(10, 20, 63, 70)))
        assertEquals(listOf(100L, 100L), sleeps)
        assertIs<SelectorResolver.Outcome.NotFound>(runThreeFrames(listOf(10, 20, 60, 73)))
        assertEquals(listOf(100L, 100L), sleeps)
    }

    @Test
    fun `DeviceRecoveryPolicy escalates deterministically across WAIT_ONLY BACK RELAUNCH and ABORT`() {
        assertEquals(
            DeviceRecoveryPolicy.RecoveryAction.WAIT_ONLY,
            DeviceRecoveryPolicy.decide(isExternalPackage = false, hasHistory = false, consecutiveAttempts = 0, maxAttempts = 3)
        )
        assertEquals(
            DeviceRecoveryPolicy.RecoveryAction.KEYCODE_BACK,
            DeviceRecoveryPolicy.decide(isExternalPackage = true, hasHistory = true, consecutiveAttempts = 0, maxAttempts = 3)
        )
        assertEquals(
            DeviceRecoveryPolicy.RecoveryAction.RELAUNCH_APP,
            DeviceRecoveryPolicy.decide(isExternalPackage = true, hasHistory = true, consecutiveAttempts = 2, maxAttempts = 3)
        )
        assertEquals(
            DeviceRecoveryPolicy.RecoveryAction.ABORT,
            DeviceRecoveryPolicy.decide(isExternalPackage = false, hasHistory = true, consecutiveAttempts = 3, maxAttempts = 3)
        )
    }

    @Test
    fun `FlowDebuggerCli parses driver and logcat flags prints defects and returns 2 on FLAG_SECURE`() {
        val parsed = CliPlatformUtils.parseGlobalCliArgs(listOf("--driver", "uiautomator", "--no-logcat-fallback", "audit", "--json"))
        assertEquals("uiautomator", parsed.driver)
        assertEquals(false, parsed.allowLogcatFallback)
        assertEquals("audit", parsed.command)

        val auditJson = """
            {
              "activity": "PayActivity",
              "density": 2.0,
              "screen_width_dp": 400,
              "screen_height_dp": 800,
              "touch_target_violations_count": 0,
              "total_interactive_elements": 1,
              "total_views_inspected": 2,
              "audit_source": "uiautomator",
              "layout_issues_count": 1,
              "defects": [
                {
                  "type": "overlap",
                  "element_id": "btn_a",
                  "bounds_dp": {"left": 0, "top": 0, "right": 50, "bottom": 50, "width": 50, "height": 50},
                  "message": "Element 'btn_a' overlaps 'btn_b'"
                }
              ]
            }
        """.trimIndent()
        val obj = SafeJson.parseObjectOrNull(auditJson)!!
        val rendered = FlowDebuggerCli.formatHumanAuditLines(obj).joinToString("\n")
        assertTrue(rendered.contains("Source: uiautomator"))
        assertTrue(rendered.contains("[DEFECT:overlap] btn_a"))

        val defectFailCode = FlowDebuggerCli.processAuditJson(
            auditJson,
            FlowDebuggerCli.AuditCommandConfig(asJson = true, outputPath = null, assertTouch = false, assertDefects = true)
        )
        assertEquals(1, defectFailCode)

        val zeroDefectOk = FlowDebuggerCli.processAuditJson(
            auditJson.replace("\"layout_issues_count\": 1", "\"layout_issues_count\": 0"),
            FlowDebuggerCli.AuditCommandConfig(asJson = true, outputPath = null, assertTouch = false, assertDefects = true)
        )
        assertEquals(0, zeroDefectOk)

        val badJsonCode = FlowDebuggerCli.processAuditJson(
            "{not valid json",
            FlowDebuggerCli.AuditCommandConfig(asJson = true, outputPath = null, assertTouch = false, assertDefects = true)
        )
        assertEquals(1, badJsonCode)

        val fakeExec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                if (argv.contains("uiautomator")) 1 to "ERROR: could not get window dump, FLAG_SECURE set" else 0 to ""
            }
        )
        FlowDebuggerCli.auditClientOverride = {
            AdbAuditClient(Adb("emu-1", fakeExec), driverMode = "uiautomator", allowLogcatFallback = false)
        }
        val blockedCode = FlowDebuggerCli.dispatchCommand(
            command = "audit",
            device = "emu-1",
            targetPackage = "com.example.app",
            commandArgs = listOf("--driver", "uiautomator", "--no-logcat-fallback")
        )
        assertEquals(2, blockedCode)

        val emptyFailureExec = FakeProcessExecutor(onCapture = { _, _ -> 1 to "generic failure" })
        FlowDebuggerCli.auditClientOverride = {
            AdbAuditClient(Adb("emu-1", emptyFailureExec), driverMode = "uiautomator", allowLogcatFallback = false)
        }
        assertEquals(
            1,
            FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", emptyList())
        )
        val parsedDefects = AutonomousCrawlerEngine.parseAuditSnapshotFromJson(auditJson)
        assertEquals(1, parsedDefects?.layoutDefectsCount)
        assertEquals(
            1,
            FlowDebuggerCli.dispatchCommand("dispatch_step", "emu-1", "com.example.app", listOf("--es", "note", "--driver", "--driver", "invalid_dup"))
        )
    }
}
