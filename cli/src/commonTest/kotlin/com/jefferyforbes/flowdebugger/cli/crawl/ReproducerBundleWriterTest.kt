package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.platform.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import com.orion.nativeio.fs.PlatformFileSystem
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReproducerBundleWriterTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val minimalPng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
        0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(), 0x89.toByte()
    )

    @Test
    fun `emit writes self-contained bundle keeps unannotated PNG when ffmpeg missing and supports model roundtrip`() {
        val tmpDir = PlatformFileSystem.createTempDir("repro_writer_no_ffmpeg_")
        val prevFfmpeg = ToolLocator.ffmpegOverride
        ToolLocator.ffmpegOverride = ""
        try {
            val badBtn = CrawlElement(
                id = "tiny_cta",
                className = "Button",
                leftDp = 12,
                topDp = 24,
                widthDp = 20,
                heightDp = 20,
                passes48dp = false,
                testTag = "tiny_cta"
            )
            val rootNode = CrawlStateNode(
                id = "state_0",
                hash = "h_root",
                activityName = "MainActivity",
                screenWidthDp = 412,
                screenHeightDp = 892,
                density = 2.0f,
                interactiveElements = listOf(badBtn),
                touchTargetViolationsCount = 1
            )
            val graph = CrawlStateGraph(nodes = linkedMapOf("h_root" to rootNode))

            val devRunner = object : SemanticCrawlActionRunner, AdbRunner {
                override fun run(args: List<String>) = AdbResult(0, "")
                override fun fetchAuditJson(minTouchTargetDp: Int) = null
                override fun executeCrawlAction(element: CrawlElement, inputValue: String?) = AdbResult(0, "")
                override fun executeCrawlBacktrack() = AdbResult(0, "")
                override fun lastHttpReply(): LoopbackHttpReply? = null
                override fun fetchStatusJson(): String? = null
                override fun capturePngBytes(): ByteArray = minimalPng
            }

            val nestedRoot = "$tmpDir/nested/reproducers"
            val info = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = nestedRoot,
                    bundleId = "touch_h_root_1",
                    reason = ReproducerReason.TouchViolation,
                    targetPackage = "com.example.shop",
                    graph = graph,
                    failingStateHash = "h_root",
                    failingElementId = "tiny_cta",
                    rawAuditJson = """{"activity":"MainActivity","touch_target_violations_count":1}""",
                    logsExcerpt = "Reason: touch_violation",
                    errorSummary = "1 violation",
                    adb = devRunner,
                    driverMode = "devserver"
                )
            )

            assertEquals(ReproducerReason.TouchViolation, info.reason)
            assertEquals("touch_h_root_1", info.id)
            assertEquals("MainActivity", info.failingActivity)
            assertNotNull(info.capturePath)
            assertTrue(CliRuntime.fileExists(info.flowPath))
            assertTrue(CliRuntime.fileExists(info.semanticsPath))
            assertTrue(CliRuntime.fileExists(info.capturePath!!))
            assertTrue(CliRuntime.fileExists(info.logsPath!!))
            assertTrue(CliRuntime.fileExists(info.manifestPath))
            assertTrue(CliRuntime.readFileBytes(info.capturePath!!)!!.contentEquals(minimalPng))

            val manifestRaw = CompareFiles.read(info.manifestPath)!!
            val manifest = json.decodeFromString<ReproducerBundleManifest>(manifestRaw)
            assertFalse(manifest.captureAnnotated)
            assertEquals("capture.png", manifest.files.capture)
            assertTrue(manifest.replayCommand.contains("--driver devserver"))
            assertTrue(manifest.replayCommand.contains("push ${info.flowPath}"))
            assertEquals(ReproducerReason.TouchViolation, manifest.reason)
            assertEquals("touch_violation", ReproducerReason.TouchViolation.wireName())
            assertEquals("crash", ReproducerReason.Crash.wireName())
            assertEquals("anr", ReproducerReason.Anr.wireName())
            assertEquals(manifest, manifest.copy())
            assertNotEquals(manifest, manifest.copy(stepCount = 99))
            assertEquals(ReproducerBundleFiles(), json.decodeFromString(json.encodeToString(ReproducerBundleFiles())))
            assertFailsWith<IllegalArgumentException> {
                ReproducerBundleWriter.emit(
                    ReproducerBundleWriter.EmitRequest(
                        bundleRootDir = "   ",
                        bundleId = "bad",
                        reason = ReproducerReason.Crash,
                        targetPackage = "com.example.shop",
                        graph = graph,
                        failingStateHash = "h_root"
                    )
                )
            }
        } finally {
            ToolLocator.ffmpegOverride = prevFfmpeg
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `emit annotates ADB screencap PNG when ffmpeg succeeds and falls back gracefully on missing or failed pull`() {
        val tmpDir = PlatformFileSystem.createTempDir("repro_writer_adb_")
        val prevFfmpeg = ToolLocator.ffmpegOverride
        val prevFfprobe = ToolLocator.ffprobeOverride
        val prevDrawtext = ToolLocator.drawtextOverride
        val prevExec = ArgvProcess.executorOverride
        try {
            val crashBtn = CrawlElement(
                id = "btn_crash",
                className = "Button",
                leftDp = 10,
                topDp = 20,
                widthDp = 100,
                heightDp = 48,
                passes48dp = true
            )
            val rootNode = CrawlStateNode(
                id = "state_0",
                hash = "h0",
                activityName = "HomeActivity",
                screenWidthDp = 412,
                screenHeightDp = 892,
                density = 2.0f,
                interactiveElements = listOf(crashBtn),
                touchTargetViolationsCount = 0
            )
            val graph = CrawlStateGraph(nodes = linkedMapOf("h0" to rootNode))

            // Case 1: ADB screencap + pull + ffmpeg annotation succeeds
            ToolLocator.ffmpegOverride = "/usr/bin/ffmpeg"
            ToolLocator.ffprobeOverride = "/usr/bin/ffprobe"
            ToolLocator.drawtextOverride = false
            val ffmpegFilters = mutableListOf<String>()
            ArgvProcess.executorOverride = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    if (argv.firstOrNull() == "/usr/bin/ffprobe") {
                        0 to "400x800"
                    } else {
                        val vfIdx = argv.indexOf("-vf")
                        if (vfIdx >= 0 && vfIdx + 1 < argv.size) {
                            ffmpegFilters += argv[vfIdx + 1]
                        }
                        val outIdx = argv.indexOfLast { it.endsWith(".annotated.png") }
                        if (outIdx >= 0) {
                            CliRuntime.writeFileBytes(argv[outIdx], minimalPng + byteArrayOf(7, 8, 9))
                        }
                        0 to ""
                    }
                }
            )

            val adbWithPull = FakeAdbRunner(
                handler = { args ->
                    when {
                        args.getOrNull(0) == "pull" -> {
                            CliRuntime.writeFileBytes(args.last(), minimalPng)
                            AdbResult(0, "")
                        }
                        else -> AdbResult(0, "")
                    }
                }
            )
            val annotatedInfo = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = tmpDir,
                    bundleId = "crash_h0_1",
                    reason = ReproducerReason.Crash,
                    targetPackage = "com.example.app",
                    graph = graph,
                    failingStateHash = "h0",
                    triggeringTransition = CrawlTransition("h0", "h0", "tap", "btn_crash"),
                    rawAuditJson = """{"activity":"HomeActivity","views":[]}""",
                    logsExcerpt = "FATAL EXCEPTION",
                    errorSummary = "Crash on tap",
                    adb = adbWithPull,
                    driverMode = "adb"
                )
            )
            assertTrue(adbWithPull.calls.any { it.contains("screencap") })
            assertTrue(adbWithPull.calls.any { it.contains("rm") && it.contains("-f") })
            val annotatedManifest = json.decodeFromString<ReproducerBundleManifest>(CompareFiles.read(annotatedInfo.manifestPath)!!)
            assertTrue(annotatedManifest.captureAnnotated)
            assertFalse(annotatedManifest.replayCommand.contains("--driver"))
            assertEquals(1, annotatedManifest.stepCount)
            assertEquals("com.example.app", annotatedManifest.targetPackage)
            assertEquals("Crash on tap", annotatedManifest.errorMessage)
            // Highlight box for (10,20,100,48) at density=2.0 -> x=20,y=40,w=200,h=96
            assertTrue(ffmpegFilters.single().contains("x=20:y=40:w=200:h=96"), "Expected highlight drawbox in ${ffmpegFilters.single()}")

            // Also verify TouchViolation highlights with ffmpeg enabled
            val badElem = CrawlElement("small_btn", "Button", leftDp = 5, topDp = 6, widthDp = 20, heightDp = 22, passes48dp = false)
            val touchGraph = CrawlStateGraph(
                nodes = linkedMapOf(
                    "h_v" to CrawlStateNode("state_0", "h_v", "ViolAct", 412, 892, 2.0f, listOf(badElem), 1)
                )
            )
            ffmpegFilters.clear()
            val touchInfo = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = tmpDir,
                    bundleId = "touch_hv_1",
                    reason = ReproducerReason.TouchViolation,
                    targetPackage = "com.example.app",
                    graph = touchGraph,
                    failingStateHash = "h_v",
                    failingElementId = "small_btn",
                    rawAuditJson = """{"activity":"ViolAct","views":[]}""",
                    fallbackScreenshotPng = minimalPng,
                    logsExcerpt = "touch logs",
                    errorSummary = "1 violation",
                    adb = null
                )
            )
            assertTrue(touchInfo.bundleDir.endsWith("/touch_hv_1"))
            // Highlight box for (5,6,20,22) at density=2.0 -> x=10,y=12,w=40,h=44
            assertTrue(ffmpegFilters.single().contains("x=10:y=12:w=40:h=44"), "Expected touch highlight drawbox in ${ffmpegFilters.single()}")

            // Verify TouchViolation highlight cap (max 5), zero-width box ignored, and null failingNode fallback
            val sixViolations = (1..6).map { i ->
                CrawlElement("v_$i", "Button", leftDp = i * 10, topDp = 10, widthDp = if (i == 1) 0 else 20, heightDp = 20, passes48dp = false)
            }
            val sixGraph = CrawlStateGraph(
                nodes = linkedMapOf(
                    "h_six" to CrawlStateNode("state_0", "h_six", "", 412, 892, 0.0f, sixViolations, 6)
                )
            )
            ffmpegFilters.clear()
            ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = "$tmpDir/",
                    bundleId = "touch_six_1",
                    reason = ReproducerReason.TouchViolation,
                    targetPackage = "com.example.cap",
                    graph = sixGraph,
                    failingStateHash = "h_six",
                    fallbackScreenshotPng = minimalPng,
                    errorSummary = "6 violations",
                    adb = null
                )
            )
            val drawboxCount = ffmpegFilters.single().split("drawbox=").size - 1
            // Banner/callout add background boxes; 6th element (leftDp=60) must be excluded by MAX_VIOLATION_HIGHLIGHTS=5
            assertTrue(drawboxCount >= 4)
            assertFalse(ffmpegFilters.single().contains("x=60:y=10"))
            // 1st element had widthDp=0 so its box x=10:y=10 must not be emitted
            assertFalse(ffmpegFilters.single().contains("x=10:y=10:w=0"))

            // TouchViolation with no !passes48dp elements falls back to failingElementId lookup against views
            ffmpegFilters.clear()
            val passingGraph = CrawlStateGraph(
                nodes = linkedMapOf(
                    "h_pass" to CrawlStateNode("state_0", "h_pass", "PassAct", 412, 892, 1.0f, emptyList(), 1)
                )
            )
            ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = tmpDir,
                    bundleId = "touch_fallback_1",
                    reason = ReproducerReason.TouchViolation,
                    targetPackage = "com.example.cap",
                    graph = passingGraph,
                    failingStateHash = "h_pass",
                    failingElementId = "view_elem",
                    rawAuditJson = """{"density":1.0,"views":[{"id":"view_elem","class":"Button","bounds_dp":{"left":15,"top":25,"right":55,"bottom":65}}]}""",
                    fallbackScreenshotPng = minimalPng
                )
            )
            assertTrue(ffmpegFilters.single().contains("x=15:y=25:w=40:h=40"))

            // Empty PNG bytes from DevServer results in capturePath == null
            val emptyPngRunner = object : SemanticCrawlActionRunner, AdbRunner {
                override fun run(args: List<String>) = AdbResult(0, "")
                override fun fetchAuditJson(minTouchTargetDp: Int) = null
                override fun executeCrawlAction(element: CrawlElement, inputValue: String?) = AdbResult(0, "")
                override fun executeCrawlBacktrack() = AdbResult(0, "")
                override fun capturePngBytes(): ByteArray = ByteArray(0)
            }
            val emptyPngInfo = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = tmpDir,
                    bundleId = "crash_empty_png_1",
                    reason = ReproducerReason.Crash,
                    targetPackage = "com.example.cap",
                    graph = graph,
                    failingStateHash = "h0",
                    adb = emptyPngRunner
                )
            )
            assertNull(emptyPngInfo.capturePath)

            // Null failingNode uses targetPackage as subtitle and resolves target from views if available
            ffmpegFilters.clear()
            val nullNodeInfo = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = tmpDir,
                    bundleId = "crash_null_node_1",
                    reason = ReproducerReason.Crash,
                    targetPackage = "com.example.fallback",
                    graph = CrawlStateGraph(),
                    failingStateHash = "unknown_hash",
                    failingElementId = "missing_id",
                    fallbackScreenshotPng = minimalPng
                )
            )
            assertEquals("", nullNodeInfo.failingActivity)
            assertTrue(ffmpegFilters.single().contains("drawbox="))

            // Case 2: ADB pull fails + no fallback PNG -> capturePath is null, logs/semantics still written
            ToolLocator.ffmpegOverride = ""
            val failedPullAdb = FakeAdbRunner(
                handler = { args ->
                    if (args.getOrNull(0) == "pull") AdbResult(1, "pull failed") else AdbResult(0, "")
                }
            )
            val noCapInfo = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = tmpDir,
                    bundleId = "anr_h0_2",
                    reason = ReproducerReason.Anr,
                    targetPackage = "com.example.app",
                    graph = graph,
                    failingStateHash = "h0",
                    adb = failedPullAdb
                )
            )
            assertNull(noCapInfo.capturePath)
            assertEquals("No diagnostic logs captured.", CompareFiles.read(noCapInfo.logsPath!!))
            assertEquals("{}", CompareFiles.read(noCapInfo.semanticsPath))

            // Case 3: DevServer dead (live capture null) falls back to pre-crash cached PNG bytes
            val deadDevRunner = object : SemanticCrawlActionRunner, AdbRunner {
                override fun run(args: List<String>) = AdbResult(1, "dead")
                override fun fetchAuditJson(minTouchTargetDp: Int) = null
                override fun executeCrawlAction(element: CrawlElement, inputValue: String?) = AdbResult(1, "dead")
                override fun executeCrawlBacktrack() = AdbResult(1, "dead")
                override fun capturePngBytes(): ByteArray? = null
            }
            val fallbackInfo = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = tmpDir,
                    bundleId = "crash_h0_3",
                    reason = ReproducerReason.Crash,
                    targetPackage = "com.example.app",
                    graph = graph,
                    failingStateHash = "h0",
                    fallbackScreenshotPng = minimalPng,
                    adb = deadDevRunner,
                    driverMode = "simctl"
                )
            )
            assertNotNull(fallbackInfo.capturePath)
            assertTrue(CliRuntime.readFileBytes(fallbackInfo.capturePath!!)!!.contentEquals(minimalPng))
            val simctlManifest = SafeJson.parseObjectOrNull(CompareFiles.read(fallbackInfo.manifestPath)!!)!!
            assertTrue(SafeJson.strOrNull(simctlManifest["replay_command"])!!.contains("--driver simctl"))

            // Case 4: ADB screencap non-zero exit skips pull, cleans up temp file, and uses fallback PNG
            val screencapFailAdb = FakeAdbRunner(
                handler = { args ->
                    if (args.contains("screencap")) AdbResult(1, "screencap failed") else AdbResult(0, "")
                }
            )
            val screencapFailInfo = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = tmpDir,
                    bundleId = "crash_screencap_fail",
                    reason = ReproducerReason.Crash,
                    targetPackage = "com.example.app",
                    graph = graph,
                    failingStateHash = "h0",
                    fallbackScreenshotPng = minimalPng,
                    adb = screencapFailAdb
                )
            )
            assertNotNull(screencapFailInfo.capturePath)
            assertTrue(CliRuntime.readFileBytes(screencapFailInfo.capturePath!!)!!.contentEquals(minimalPng))
            assertEquals(0, screencapFailAdb.count("pull"))
            assertEquals(1, screencapFailAdb.count("rm -f"))

            // Case 5: Bundle path and targetPackage containing spaces & apostrophe are shell-quoted in replay_command
            val quotedRoot = "$tmpDir/dir with spaces/sub's"
            val quotedInfo = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = quotedRoot,
                    bundleId = "crash_quoted_1",
                    reason = ReproducerReason.Crash,
                    targetPackage = "My App's Target",
                    graph = graph,
                    failingStateHash = "h0"
                )
            )
            val quotedManifest = json.decodeFromString<ReproducerBundleManifest>(CompareFiles.read(quotedInfo.manifestPath)!!)
            val expectedQuotedPkg = "'My App'\\''s Target'"
            val expectedQuoted = "'${quotedInfo.flowPath.replace("'", "'\\''")}'"
            assertTrue(quotedManifest.replayCommand.contains("-p $expectedQuotedPkg push $expectedQuoted && "))
            assertTrue(quotedManifest.replayCommand.endsWith("-p $expectedQuotedPkg play"))

            // Case 6: Reject unsafe bundleId values containing traversal or path separators
            for (badId in listOf("", "   ", "../escape", "sub/dir", "sub\\dir", ".hidden", "trailing.")) {
                assertFailsWith<IllegalArgumentException> {
                    ReproducerBundleWriter.emit(
                        ReproducerBundleWriter.EmitRequest(
                            bundleRootDir = tmpDir,
                            bundleId = badId,
                            reason = ReproducerReason.Crash,
                            targetPackage = "com.example.app",
                            graph = graph,
                            failingStateHash = "h0"
                        )
                    )
                }
            }

            // Case 7: Distinct cached pre-step PNG vs live capture PNG priority (TouchViolation prefers cached, Crash prefers live)
            val cachedPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 1, 1)
            val livePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 9, 9, 9)
            val livePngRunner = object : SemanticCrawlActionRunner, AdbRunner {
                override fun run(args: List<String>) = AdbResult(0, "")
                override fun fetchAuditJson(minTouchTargetDp: Int) = null
                override fun executeCrawlAction(element: CrawlElement, inputValue: String?) = AdbResult(0, "")
                override fun executeCrawlBacktrack() = AdbResult(0, "")
                override fun capturePngBytes(): ByteArray = livePng
            }
            val touchCachedInfo = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = tmpDir,
                    bundleId = "touch_prefers_cached",
                    reason = ReproducerReason.TouchViolation,
                    targetPackage = "com.example.app",
                    graph = graph,
                    failingStateHash = "h0",
                    fallbackScreenshotPng = cachedPng,
                    adb = livePngRunner
                )
            )
            assertTrue(CliRuntime.readFileBytes(touchCachedInfo.capturePath!!)!!.contentEquals(cachedPng))

            val crashLiveInfo = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = tmpDir,
                    bundleId = "crash_prefers_live",
                    reason = ReproducerReason.Crash,
                    targetPackage = "com.example.app",
                    graph = graph,
                    failingStateHash = "h0",
                    fallbackScreenshotPng = cachedPng,
                    adb = livePngRunner
                )
            )
            assertTrue(CliRuntime.readFileBytes(crashLiveInfo.capturePath!!)!!.contentEquals(livePng))

            // Case 8: Control-char bundleId boundaries (0x1F & 0x7F rejected, 0x20 & 0x7E accepted) and blank bundleRootDir
            assertFailsWith<IllegalArgumentException> {
                ReproducerBundleWriter.emit(
                    ReproducerBundleWriter.EmitRequest("  ", "ok_id", ReproducerReason.Crash, "com.example.app", graph, "h0")
                )
            }
            for (badCtrl in listOf("bad\u001Fid", "bad\u007Fid")) {
                assertFailsWith<IllegalArgumentException> {
                    ReproducerBundleWriter.emit(
                        ReproducerBundleWriter.EmitRequest(tmpDir, badCtrl, ReproducerReason.Crash, "com.example.app", graph, "h0")
                    )
                }
            }
            val spaceBundle = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(tmpDir, "ok 0x20~", ReproducerReason.Crash, "com.example.app", graph, "h0")
            )
            assertEquals("ok 0x20~", spaceBundle.id)
            assertEquals("''", ReproducerBundleWriter.shellQuoteIfNeeded(""))
            assertEquals("safe_arg-1.json", ReproducerBundleWriter.shellQuoteIfNeeded("safe_arg-1.json"))

            // Case 9: ADB screencap failure returns null capturePath without calling pull
            val adbCapFail = FakeAdbRunner { args ->
                if (args.contains("screencap")) AdbResult(1, "screencap error") else AdbResult(0, "")
            }
            val noCapFailInfo = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = tmpDir,
                    bundleId = "adb_cap_fail",
                    reason = ReproducerReason.Anr,
                    targetPackage = "com.example.app",
                    graph = graph,
                    failingStateHash = "h0",
                    adb = adbCapFail
                )
            )
            assertNull(noCapFailInfo.capturePath)

            // Case 10: CaptureAnnotationRenderer draw args capture highlights (>12 touch violations capped, key disambiguation, density fallback)
            val manyViolations = (1..15).map { idx ->
                CrawlElement("tiny_$idx", "Button", leftDp = idx * 10, topDp = 10, widthDp = 20, heightDp = 20, passes48dp = false)
            }
            val dup1 = CrawlElement("dup_btn", "Button", leftDp = 10, topDp = 100, widthDp = 60, heightDp = 60, passes48dp = true)
            val dup2 = CrawlElement("dup_btn", "Button", leftDp = 90, topDp = 100, widthDp = 60, heightDp = 60, passes48dp = true)
            val zeroSize = CrawlElement("zero_btn", "Button", leftDp = 10, topDp = 10, widthDp = 0, heightDp = 20, passes48dp = false)
            val denseGraph = CrawlStateGraph(
                nodes = linkedMapOf(
                    "h_dense" to CrawlStateNode(
                        id = "state_0",
                        hash = "h_dense",
                        activityName = "",
                        screenWidthDp = 400,
                        screenHeightDp = 800,
                        density = 2.0f,
                        interactiveElements = manyViolations + listOf(dup1, dup2, zeroSize),
                        touchTargetViolationsCount = 15
                    ),
                    "h_zero_density" to CrawlStateNode(
                        id = "state_1",
                        hash = "h_zero_density",
                        activityName = "ZeroDensity",
                        screenWidthDp = 400,
                        screenHeightDp = 800,
                        density = 0f,
                        interactiveElements = listOf(dup1, dup2),
                        touchTargetViolationsCount = 0
                    )
                )
            )
            val capturedFfmpegCmds = mutableListOf<List<String>>()
            ToolLocator.ffmpegOverride = "/usr/bin/ffmpeg"
            ToolLocator.ffprobeOverride = "/usr/bin/ffprobe"
            ToolLocator.drawtextOverride = true
            ArgvProcess.executorOverride = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    if (argv.firstOrNull()?.contains("ffprobe") == true) {
                        0 to "800x1600"
                    } else {
                        capturedFfmpegCmds += argv
                        val outArg = argv.firstOrNull { it.endsWith(".annotated.png") }
                        if (outArg != null) {
                            CliRuntime.writeFileBytes(outArg, minimalPng)
                        }
                        0 to ""
                    }
                }
            )
            val touchManyInfo = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = tmpDir,
                    bundleId = "touch_many_highlights",
                    reason = ReproducerReason.TouchViolation,
                    targetPackage = "com.example.app",
                    graph = denseGraph,
                    failingStateHash = "h_dense",
                    fallbackScreenshotPng = minimalPng,
                    errorSummary = null
                )
            )
            assertNotNull(touchManyInfo.capturePath)
            val touchCmd = capturedFfmpegCmds.last().joinToString(" ")
            assertTrue(touchCmd.contains("x=20:y=20:w=40:h=40")) // density=2.0 scaled tiny_1
            assertFalse(touchCmd.contains("x=260:y=20:w=40:h=40")) // tiny_13 capped at 12

            val dupKeyInfo = ReproducerBundleWriter.emit(
                ReproducerBundleWriter.EmitRequest(
                    bundleRootDir = tmpDir,
                    bundleId = "dup_key_highlight",
                    reason = ReproducerReason.Crash,
                    targetPackage = "com.example.app",
                    graph = denseGraph,
                    failingStateHash = "h_zero_density",
                    triggeringTransition = CrawlTransition("h_zero_density", "h_zero_density", "tap", "dup_btn", targetElementKey = dup2.uniqueKey()),
                    fallbackScreenshotPng = minimalPng
                )
            )
            assertNotNull(dupKeyInfo.capturePath)
            val dupCmd = capturedFfmpegCmds.last().joinToString(" ")
            assertTrue(dupCmd.contains("x=90:y=100:w=60:h=60")) // dup2 with fallback density 1.0
        } finally {
            ToolLocator.ffmpegOverride = prevFfmpeg
            ToolLocator.ffprobeOverride = prevFfprobe
            ToolLocator.drawtextOverride = prevDrawtext
            ArgvProcess.executorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }
}
