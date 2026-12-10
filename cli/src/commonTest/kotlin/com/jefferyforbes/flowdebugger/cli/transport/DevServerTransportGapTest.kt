package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationRenderer
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationSpec
import com.jefferyforbes.flowdebugger.cli.capture.CaptureBanner
import com.jefferyforbes.flowdebugger.cli.capture.CaptureCommandOptions
import com.jefferyforbes.flowdebugger.cli.capture.CaptureHighlight
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlElement
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DevServerTransportGapTest {

    @AfterTest
    fun tearDown() {
        DevServerClient.requestOverride = null
        DevServerClient.adbCommandRunner = { args -> CliRuntime.captureProcess(args, mergeStderr = true) }
        CliRuntime.processExecutorOverride = null
        CliRuntime.stdoutWriterOverride = null
        ToolLocator.ffmpegOverride = null
        FlowDebuggerCli.driverModeOverride = AdbAuditClient.DRIVER_AUTO
    }

    @Test
    fun `DevServerClient builds query params handles act variants and exercises forward cache errors`() {
        val calls = mutableListOf<Triple<String, String, String?>>()
        DevServerClient.requestOverride = { _, method, path, _, body ->
            calls += Triple(method, path, body)
            LoopbackHttpReply(200, """{"ok":true}""")
        }
        val ep = DevServerClient.EndpointConfig(45100, "tok-gap", "desktop")

        // capturePng edge cases: bounds=null, touch=null, minTouch=0, boundary scale/format/quality
        DevServerClient.capturePng(
            ep,
            DevServerClient.CaptureOptions(
                bounds = null,
                touch = null,
                keepOverlays = true,
                minTouchTargetDp = 0,
                keepPullTab = true,
                scale = 0.25f,
                format = "JPEG",
                quality = 10
            )
        )
        val capPath1 = calls.last().second
        assertFalse(capPath1.contains("bounds="))
        assertFalse(capPath1.contains("touch="))
        assertFalse(capPath1.contains("min_touch="))
        assertTrue(capPath1.contains("keep_overlays=true"))
        assertTrue(capPath1.contains("keep_pull_tab=true"))
        assertTrue(capPath1.contains("scale=0.25"))
        assertTrue(capPath1.contains("format=jpeg"))
        assertTrue(capPath1.contains("quality=10"))

        DevServerClient.capturePng(
            ep,
            DevServerClient.CaptureOptions(
                bounds = false,
                touch = false,
                keepOverlays = false,
                minTouchTargetDp = 48,
                keepPullTab = false,
                scale = 2.0f,
                format = "bmp",
                quality = 101
            )
        )
        val capPath2 = calls.last().second
        assertFalse(capPath2.contains("scale="))
        assertFalse(capPath2.contains("format="))
        assertFalse(capPath2.contains("quality="))

        // dispatchActJson: wrapped step, element_id, flat step, invalid json, and boundary flags
        DevServerClient.dispatchActJson(
            ep,
            """{"step":{"name":"S","type":"tap"},"timeout_ms":50,"min_quiet_frames":1}""",
            DevServerClient.ActOptions(
                minTouchTargetDp = 44,
                diffOnly = true,
                includeScreenshot = true,
                scale = 1.0f,
                format = "png",
                quality = 100
            )
        )
        val act1 = SafeJson.parseObjectOrNull(calls.last().third!!)!!
        assertEquals(44, SafeJson.intOrNull(act1["min_touch"]))
        assertEquals(true, SafeJson.boolOrNull(act1["diff_only"]))
        assertEquals(true, SafeJson.boolOrNull(act1["include_screenshot"]))

        DevServerClient.dispatchActJson(ep, """{"element_id":"btn_1"}""", DevServerClient.ActOptions(minTouchTargetDp = 0))
        val act2 = SafeJson.parseObjectOrNull(calls.last().third!!)!!
        assertEquals("btn_1", SafeJson.strOrNull(act2["element_id"]))
        assertNull(act2["min_touch"])

        DevServerClient.dispatchActJson(ep, "not-json")
        assertEquals("not-json", calls.last().third)

        // dispatchActBatchJson: non-array fallback + valid array
        DevServerClient.dispatchActBatchJson(ep, "not-array")
        assertEquals("not-array", calls.last().third)
        DevServerClient.dispatchActBatchJson(
            ep,
            """[{"name":"A","type":"tap"}]""",
            DevServerClient.ActBatchOptions(
                act = DevServerClient.ActOptions(
                    minTouchTargetDp = 36,
                    diffOnly = true,
                    includeScreenshot = true,
                    scale = 0.5f,
                    format = "jpg",
                    quality = 50
                )
            )
        )
        assertTrue(calls.last().third!!.contains("\"min_touch\":36"))

        // dispatchSimplePlayback, dispatchScenario, dispatchStateToggle, fetchScreenJson
        assertEquals(400, DevServerClient.dispatchSimplePlayback(ep, "bogus").statusCode)
        assertEquals(200, DevServerClient.dispatchSimplePlayback(ep, "clear_toggles").statusCode)
        assertEquals("/v1/clear-toggles", calls.last().second)
        DevServerClient.dispatchScenario(ep, "   ", reset = true)
        assertFalse(calls.last().third!!.contains("scenario"))
        DevServerClient.dispatchStateToggle(ep, "   ", null, reset = true)
        assertFalse(calls.last().third!!.contains("\"key\""))
        assertFalse(calls.last().third!!.contains("\"value\""))
        DevServerClient.fetchScreenJson(ep, minTouchTargetDp = 0, options = DevServerClient.ScreenOptions(interactiveOnly = false))
        assertEquals("/v1/screen?min_touch=1", calls.last().second)
        DevServerClient.fetchScreenJson(ep, minTouchTargetDp = 44, options = DevServerClient.ScreenOptions(interactiveOnly = true))
        assertEquals("/v1/screen?min_touch=44&interactive_only=true", calls.last().second)

        // resolveFromAdbForward error paths with isolated cache dir
        val cacheDir = PlatformFileSystem.createTempDir("devclient_fwd_gap_")
        val prevOverride = DevServerClient.androidForwardCacheDirOverride
        DevServerClient.androidForwardCacheDirOverride = cacheDir
        try {
            DevServerClient.clearAndroidForwardCache()
            DevServerClient.adbCommandRunner = { args ->
                when {
                    args.contains("run-as") -> 0 to """{"port":0,"token":"t"}"""
                    else -> 1 to ""
                }
            }
            assertNull(DevServerClient.resolveFromAdbForward("emu-1", "com.example.bad"))

            DevServerClient.adbCommandRunner = { args ->
                when {
                    args.contains("run-as") -> 0 to """{"port":4444,"token":"t"}"""
                    args.contains("forward") && args.contains("tcp:0") -> 0 to "not_a_port"
                    else -> 0 to ""
                }
            }
            assertNull(DevServerClient.resolveFromAdbForward("emu-1", "com.example.bad2"))

            // Valid forward but unhealthy endpoint -> removes forward and returns null
            val removedFwds = mutableListOf<String>()
            DevServerClient.adbCommandRunner = { args ->
                when {
                    args.contains("run-as") -> 0 to """{"port":4444,"token":"t"}"""
                    args.contains("forward") && args.contains("tcp:0") -> 0 to "52345"
                    args.contains("forward") && args.contains("--remove") -> {
                        removedFwds += args.last()
                        0 to ""
                    }
                    else -> 0 to ""
                }
            }
            DevServerClient.requestOverride = { _, _, _, _, _ -> LoopbackHttpReply(500, "") }
            assertNull(DevServerClient.resolveFromAdbForward("emu-1", "com.example.unhealthy"))
            assertTrue(removedFwds.contains("tcp:52345"))
        } finally {
            DevServerClient.clearAndroidForwardCache()
            DevServerClient.androidForwardCacheDirOverride = prevOverride
            PlatformFileSystem.deleteRecursively(cacheDir)
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun `CliDevServerBridge and DevServerAdbRunner cover error paths stdout output and command dispatch`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_bridge_gap_")
        val stdoutLines = mutableListOf<String>()
        CliRuntime.stdoutWriterOverride = { stdoutLines += it }
        try {
            val ep = DevServerClient.EndpointConfig(45101, "tok-bridge", "desktop")

            assertEquals(0, CliDevServerBridge.checkReply("ok", LoopbackHttpReply(200, "fine")))
            assertEquals(1, CliDevServerBridge.checkReply("err", LoopbackHttpReply(500, "", "socket err")))
            assertEquals(1, CliDevServerBridge.checkReply("err2", LoopbackHttpReply(400, "  bad body  ", "")))
            assertEquals(1, CliDevServerBridge.checkReply("err3", LoopbackHttpReply(502, "   ", null)))

            assertEquals(1, CliDevServerBridge.pushManifest(null, null, null))
            assertEquals(1, CliDevServerBridge.pushManifest(null, null, "$tmpDir/missing.json"))

            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when {
                    method == "POST" && path == "/v1/manifest" -> LoopbackHttpReply(200, "{}")
                    method == "GET" && path == "/v1/status" -> LoopbackHttpReply(200, """{"isOpen":true,"playbackState":"idle","activeScreen":"Home"}""")
                    method == "POST" && path == "/v1/state-toggle" -> LoopbackHttpReply(200, "{}")
                    method == "POST" && path == "/v1/scenario" -> LoopbackHttpReply(200, "{}")
                    method == "POST" && path == "/v1/step" -> LoopbackHttpReply(200, "{}")
                    method == "GET" && path.startsWith("/v1/screen") -> LoopbackHttpReply(200, """{"screen":"Home"}""")
                    method == "POST" && path == "/v1/act" -> LoopbackHttpReply(200, """{"dispatched":true}""")
                    method == "GET" && path.startsWith("/v1/capture") -> LoopbackHttpReply(200, """{"data":""}""")
                    else -> LoopbackHttpReply(500, "", "fail")
                }
            }

            assertEquals(0, CliDevServerBridge.dispatchStateToggle(ep, listOf("--key", "vip", "--value", "true")))
            assertEquals(0, CliDevServerBridge.dispatchStateToggle(ep, listOf("--reset")))
            assertEquals(1, CliDevServerBridge.dispatchStateToggle(ep, emptyList()))
            assertEquals(0, CliDevServerBridge.dispatchScenario(ep, listOf("vip")))
            assertEquals(1, CliDevServerBridge.dispatchScenario(ep, emptyList()))
            assertEquals(0, CliDevServerBridge.dispatchStep(ep, listOf("--step", """{"name":"S","type":"tap"}""")))
            assertEquals(1, CliDevServerBridge.dispatchStep(ep, emptyList()))
            assertEquals(0, CliDevServerBridge.printScreen(ep, 48))
            assertTrue(stdoutLines.any { it.contains("""{"screen":"Home"}""") })
            assertEquals(0, CliDevServerBridge.actAndSettle(ep, """{"name":"S","type":"tap"}"""))
            assertTrue(stdoutLines.any { it.contains("""{"dispatched":true}""") })

            // Capture error branches: missing base64, invalid base64, unwritable path, annotation render failure
            val capOpts = CaptureCommandOptions(outputPath = "$tmpDir/out.png")
            assertEquals(1, CliDevServerBridge.captureScreenshot(ep, capOpts))

            DevServerClient.requestOverride = { _, _, path, _, _ ->
                if (path.startsWith("/v1/capture")) LoopbackHttpReply(200, """{"data":"!!!not_base64!!!"}""")
                else LoopbackHttpReply(200, "{}")
            }
            assertEquals(1, CliDevServerBridge.captureScreenshot(ep, capOpts))

            val pngB64 = Base64.encode(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2))
            DevServerClient.requestOverride = { _, _, path, _, _ ->
                if (path.startsWith("/v1/capture")) LoopbackHttpReply(200, """{"data":"$pngB64"}""")
                else LoopbackHttpReply(200, """{"views":[]}""")
            }
            ToolLocator.ffmpegOverride = ""
            val annotatedOpts = CaptureCommandOptions(
                outputPath = "$tmpDir/ann.png",
                annotationSpec = CaptureAnnotationSpec(
                    banner = CaptureBanner("T"),
                    highlights = listOf(CaptureHighlight(target = "btn_x"))
                )
            )
            assertEquals(1, CliDevServerBridge.captureScreenshot(ep, annotatedOpts))

            // DevServerAdbRunner coverage
            val runner = DevServerAdbRunner(ep, simctlDevice = null, useSimctlScreenshots = false)
            assertEquals(1, runner.run(emptyList()).exitCode)
            assertEquals(0, runner.run(listOf("pull", "/a", "/b")).exitCode)
            assertEquals(0, runner.run(listOf("shell")).exitCode)
            assertEquals(0, runner.run(listOf("shell", "input", "tap", "10", "10")).exitCode)
            assertEquals(0, runner.run(listOf("shell", "input", "keyevent", "4")).exitCode)
            assertEquals(0, runner.run(listOf("shell", "input", "unknown")).exitCode)
            assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "ACTION")).exitCode)
            assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "ACTION", "--es", "preset", "p1", "--es", "action", "play")).exitCode)
            val toggleBodies = mutableListOf<String?>()
            val prevToggleOverride = DevServerClient.requestOverride
            DevServerClient.requestOverride = { _, method, path, _, body ->
                if (method == "POST" && path == "/v1/state-toggle") {
                    toggleBodies += body
                }
                LoopbackHttpReply(200, "{}")
            }
            assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "ACTION", "--es", "action", "state_toggle", "--es", "scenario", "user_role=admin")).exitCode)
            assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "ACTION", "--es", "action", "state_toggle", "--es", "scenario", "flag_only", "--ez", "reset", "true")).exitCode)
            assertEquals(2, toggleBodies.size)
            val toggleObj = SafeJson.parseObjectOrNull(toggleBodies[0]!!)!!
            assertEquals("user_role", SafeJson.strOrNull(toggleObj["key"]))
            assertEquals("admin", SafeJson.strOrNull(toggleObj["value"]))
            assertEquals(false, SafeJson.boolOrNull(toggleObj["reset"]))
            val flagObj = SafeJson.parseObjectOrNull(toggleBodies[1]!!)!!
            assertEquals("flag_only", SafeJson.strOrNull(flagObj["key"]))
            assertNull(SafeJson.strOrNull(flagObj["value"]))
            assertEquals(true, SafeJson.boolOrNull(flagObj["reset"]))
            DevServerClient.requestOverride = prevToggleOverride
            assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "SET_DELAY", "--ei", "delay", "2")).exitCode)
            assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "UNKNOWN_ACT")).exitCode)

            val scrollElem = CrawlElement("sc", "ScrollView", 0, 0, 100, 100, true, actions = listOf("ScrollBy"))
            assertEquals(0, runner.executeCrawlAction(scrollElem).exitCode)
            val inputElem = CrawlElement("in", "EditText", 0, 0, 100, 48, true, isEditable = true, contentDesc = "Email")
            assertEquals(0, runner.executeCrawlAction(inputElem, "a@b.com").exitCode)
            val textElem = CrawlElement("tx", "Button", 0, 0, 100, 48, true, text = "Save")
            assertEquals(0, runner.executeCrawlAction(textElem).exitCode)
            assertEquals(0, runner.executeCrawlBacktrack().exitCode)
            assertNotNull(runner.lastHttpReply())
            assertNotNull(runner.fetchStatusJson())
            assertNotNull(runner.capturePngBytes())

            // Non-2xx capture / status -> null
            DevServerClient.requestOverride = { _, _, _, _, _ -> LoopbackHttpReply(500, "", "err") }
            assertNull(runner.fetchStatusJson())
            assertNull(runner.capturePngBytes())
            assertNull(runner.fetchAuditJson(48))

            // Unknown driver mode -> null
            assertNull(CliDevServerBridge.createCrawlRunnerIfRemoteDriver("adb", null, "com.example.app"))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `HTTP keep-alive policy disables pooling for HTTP 1_0 without Connection keep-alive`() {
        assertFalse(isHttpKeepAliveResponse("HTTP/1.0 200 OK", listOf("Content-Length: 2"), hasContentLength = true))
        assertTrue(isHttpKeepAliveResponse("HTTP/1.0 200 OK", listOf("Connection: keep-alive"), hasContentLength = true))
        assertFalse(isHttpKeepAliveResponse("HTTP/1.0 200 OK", listOf("Connection: keep-alive, close"), hasContentLength = true))
        assertTrue(isHttpKeepAliveResponse("HTTP/1.1 200 OK", listOf("Content-Length: 2"), hasContentLength = true))
        assertFalse(isHttpKeepAliveResponse("HTTP/1.1 200 OK", listOf("Connection: close"), hasContentLength = true))
        assertFalse(isHttpKeepAliveResponse("HTTP/1.1 200 OK", emptyList(), hasContentLength = false))
    }

    @Test
    fun `waitForIdle and object-form act batch compute sufficient socket timeouts`() {
        assertEquals(8_000, DevServerClient.computeWaitForIdleSocketTimeoutMs(5_000L))
        assertEquals(18_000, DevServerClient.computeWaitForIdleSocketTimeoutMs(15_000L))
        assertEquals(33_000, DevServerClient.computeWaitForIdleSocketTimeoutMs(30_000L))
        assertEquals(10_000, DevServerClient.computeBatchSocketTimeoutMs("""{"steps":[{},{},{},{},{}]}""", 2_000L))
        assertEquals(6_000, DevServerClient.computeBatchSocketTimeoutMs("""[{},{},{}]""", 2_000L))
    }
}
