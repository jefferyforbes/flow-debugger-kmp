package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationSpec
import com.jefferyforbes.flowdebugger.cli.capture.CaptureCommandOptions
import com.jefferyforbes.flowdebugger.cli.capture.CaptureHighlight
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

class DevServerTransportMutationTest {

    private val minimalPng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
        0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(), 0x89.toByte()
    )

    @AfterTest
    fun tearDown() {
        DevServerClient.requestOverride = null
        DevServerClient.adbCommandRunner = { args -> CliRuntime.captureProcess(args, mergeStderr = true) }
        DevServerClient.androidForwardCacheDirOverride = null
        DevServerClient.clearAndroidForwardCache()
        CliRuntime.processExecutorOverride = null
        CliRuntime.stdoutWriterOverride = null
        ToolLocator.ffmpegOverride = null
        FlowDebuggerCli.driverModeOverride = AdbAuditClient.DRIVER_AUTO
    }

    @Test
    fun `dispatchActJson and dispatchActBatchJson enforce all parameter bounds and preservation rules`() {
        val sentPayloads = mutableListOf<Pair<String, String>>()
        DevServerClient.requestOverride = { _, _, path, _, body ->
            sentPayloads += path to body.orEmpty()
            LoopbackHttpReply(200, """{"ok":true}""")
        }
        val ep = DevServerClient.EndpointConfig(45200, "tok-mut", "desktop")

        // 1. Plain step object gets wrapped in {"step": ...} with clamped values and all optional fields
        DevServerClient.dispatchActJson(
            endpoint = ep,
            stepJson = """{"action":"tap","target":"btn_a"}""",
            options = DevServerClient.ActOptions(
                timeoutMs = 10L,
                minQuietFrames = 0,
                minTouchTargetDp = 24,
                diffOnly = true,
                includeScreenshot = true,
                scale = 0.25f,
                format = " WEBP ",
                quality = 10
            )
        )
        val p1 = SafeJson.parseObjectOrNull(sentPayloads.last().second)!!
        assertNotNull(SafeJson.objOrNull(p1["step"]))
        assertEquals(50, SafeJson.intOrNull(p1["timeout_ms"]))
        assertEquals(1, SafeJson.intOrNull(p1["min_quiet_frames"]))
        assertEquals(24, SafeJson.intOrNull(p1["min_touch"]))
        assertEquals(true, SafeJson.boolOrNull(p1["diff_only"]))
        assertEquals(true, SafeJson.boolOrNull(p1["include_screenshot"]))
        assertEquals(0.25, SafeJson.doubleOrNull(p1["scale"])!!, 0.001)
        assertEquals("webp", SafeJson.strOrNull(p1["format"]))
        assertEquals(10, SafeJson.intOrNull(p1["quality"]))

        // 2. Plain step object with upper clamps and out-of-range optionals omitted
        DevServerClient.dispatchActJson(
            endpoint = ep,
            stepJson = """{"action":"tap","target":"btn_b"}""",
            options = DevServerClient.ActOptions(
                timeoutMs = 9999L,
                minQuietFrames = 9,
                minTouchTargetDp = 0,
                diffOnly = false,
                includeScreenshot = false,
                scale = 0.24f,
                format = "gif",
                quality = 9
            )
        )
        val p2 = SafeJson.parseObjectOrNull(sentPayloads.last().second)!!
        assertEquals(3500, SafeJson.intOrNull(p2["timeout_ms"]))
        assertEquals(5, SafeJson.intOrNull(p2["min_quiet_frames"]))
        assertFalse("min_touch" in p2)
        assertFalse("diff_only" in p2)
        assertFalse("include_screenshot" in p2)
        assertFalse("scale" in p2)
        assertFalse("format" in p2)
        assertFalse("quality" in p2)

        // 3. Upper-bound valid optional values (scale=1.0f, quality=100, format=jpg) vs invalid (>1.0f, >100, NaN)
        DevServerClient.dispatchActJson(
            endpoint = ep,
            stepJson = """{"element_id":"btn_c"}""",
            options = DevServerClient.ActOptions(
                timeoutMs = 500L,
                minQuietFrames = 2,
                minTouchTargetDp = 48,
                diffOnly = true,
                includeScreenshot = true,
                scale = 1.0f,
                format = "JPG",
                quality = 100
            )
        )
        val p3 = SafeJson.parseObjectOrNull(sentPayloads.last().second)!!
        assertEquals("btn_c", SafeJson.strOrNull(p3["element_id"]))
        assertEquals(48, SafeJson.intOrNull(p3["min_touch"]))
        assertEquals(1.0, SafeJson.doubleOrNull(p3["scale"])!!, 0.001)
        assertEquals("jpg", SafeJson.strOrNull(p3["format"]))
        assertEquals(100, SafeJson.intOrNull(p3["quality"]))

        // 4. Existing keys inside {"step": ...} are NOT overwritten by defaults
        DevServerClient.dispatchActJson(
            endpoint = ep,
            stepJson = """{"step":{"action":"tap"},"timeout_ms":777,"min_quiet_frames":3,"min_touch":32,"diff_only":false,"include_screenshot":false,"scale":0.5,"format":"png","quality":80}""",
            options = DevServerClient.ActOptions(
                timeoutMs = 1500L,
                minQuietFrames = 1,
                minTouchTargetDp = 48,
                diffOnly = true,
                includeScreenshot = true,
                scale = 0.75f,
                format = "jpeg",
                quality = 50
            )
        )
        val p4 = SafeJson.parseObjectOrNull(sentPayloads.last().second)!!
        assertEquals(777, SafeJson.intOrNull(p4["timeout_ms"]))
        assertEquals(3, SafeJson.intOrNull(p4["min_quiet_frames"]))
        assertEquals(32, SafeJson.intOrNull(p4["min_touch"]))
        assertEquals(false, SafeJson.boolOrNull(p4["diff_only"]))
        assertEquals(false, SafeJson.boolOrNull(p4["include_screenshot"]))
        assertEquals(0.5, SafeJson.doubleOrNull(p4["scale"])!!, 0.001)
        assertEquals("png", SafeJson.strOrNull(p4["format"]))
        assertEquals(80, SafeJson.intOrNull(p4["quality"]))

        // 5. NaN scale and out-of-range >1.0f / >100 omitted
        DevServerClient.dispatchActJson(
            endpoint = ep,
            stepJson = """{"element_id":"btn_d"}""",
            options = DevServerClient.ActOptions(scale = Float.NaN, quality = 101)
        )
        val p5 = SafeJson.parseObjectOrNull(sentPayloads.last().second)!!
        assertFalse("scale" in p5)
        assertFalse("quality" in p5)

        DevServerClient.dispatchActJson(
            endpoint = ep,
            stepJson = """{"element_id":"btn_e"}""",
            options = DevServerClient.ActOptions(scale = 1.05f)
        )
        assertFalse("scale" in SafeJson.parseObjectOrNull(sentPayloads.last().second)!!)

        // 6. dispatchActBatchJson lower/upper bounds + invalid JSON fallback
        DevServerClient.dispatchActBatchJson(
            endpoint = ep,
            stepsJson = """[{"action":"tap","target":"x"}]""",
            options = DevServerClient.ActBatchOptions(
                stopOnFailure = false,
                settleBetweenSteps = false,
                act = DevServerClient.ActOptions(
                    timeoutMs = 10L,
                    minQuietFrames = 0,
                    minTouchTargetDp = 24,
                    diffOnly = true,
                    includeScreenshot = true,
                    scale = 0.25f,
                    format = "PNG",
                    quality = 100
                )
            )
        )
        val b1 = SafeJson.parseObjectOrNull(sentPayloads.last().second)!!
        assertEquals("/v1/act/batch", sentPayloads.last().first)
        assertEquals(false, SafeJson.boolOrNull(b1["stop_on_failure"]))
        assertEquals(false, SafeJson.boolOrNull(b1["settle_between_steps"]))
        assertEquals(50, SafeJson.intOrNull(b1["timeout_ms"]))
        assertEquals(1, SafeJson.intOrNull(b1["min_quiet_frames"]))
        assertEquals(24, SafeJson.intOrNull(b1["min_touch"]))
        assertEquals(true, SafeJson.boolOrNull(b1["diff_only"]))
        assertEquals(true, SafeJson.boolOrNull(b1["include_screenshot"]))
        assertEquals(0.25, SafeJson.doubleOrNull(b1["scale"])!!, 0.001)
        assertEquals("png", SafeJson.strOrNull(b1["format"]))
        assertEquals(100, SafeJson.intOrNull(b1["quality"]))

        DevServerClient.dispatchActBatchJson(
            endpoint = ep,
            stepsJson = """[{"action":"tap","target":"y"}]""",
            options = DevServerClient.ActBatchOptions(
                act = DevServerClient.ActOptions(
                    timeoutMs = 9999L,
                    minQuietFrames = 9,
                    minTouchTargetDp = 0,
                    scale = 1.2f,
                    format = "bmp",
                    quality = 105
                )
            )
        )
        val b2 = SafeJson.parseObjectOrNull(sentPayloads.last().second)!!
        assertEquals(3500, SafeJson.intOrNull(b2["timeout_ms"]))
        assertEquals(5, SafeJson.intOrNull(b2["min_quiet_frames"]))
        assertFalse("min_touch" in b2)
        assertFalse("scale" in b2)
        assertFalse("format" in b2)
        assertFalse("quality" in b2)

        DevServerClient.dispatchActBatchJson(endpoint = ep, stepsJson = "raw-not-array")
        assertEquals("raw-not-array", sentPayloads.last().second)
    }

    @Test
    fun `android forward cache persistence resolution and clear work across disk and memory`() {
        val tmpDir = PlatformFileSystem.createTempDir("devserver_fwd_cache_")
        try {
            val cacheDir = "$tmpDir/fwd-cache/"
            DevServerClient.androidForwardCacheDirOverride = cacheDir
            DevServerClient.clearAndroidForwardCache()

            var healthyPorts = setOf(46101)
            DevServerClient.requestOverride = { port, _, path, _, _ ->
                if (path == "/v1/status" && port in healthyPorts) {
                    LoopbackHttpReply(200, """{"ok":true}""")
                } else {
                    LoopbackHttpReply(-1, "", "refused")
                }
            }
            var adbCalls = 0
            DevServerClient.adbCommandRunner = { args ->
                adbCalls++
                when {
                    args.contains("cat") -> 0 to """{"port":8081,"token":"tok-adb"}"""
                    args.contains("forward") && args.contains("tcp:0") -> 0 to "46101\n"
                    else -> 0 to ""
                }
            }

            // 1. Fresh resolution persists cache file under override dir
            val ep1 = DevServerClient.resolveFromAdbForward("emu-5554", "com.example.app")
            assertNotNull(ep1)
            assertEquals(46101, ep1.port)
            assertEquals("tok-adb", ep1.token)
            assertEquals("android", ep1.platform)
            val cachedFiles = CliRuntime.listRegularFiles(cacheDir.trimEnd('/'))
            assertEquals(1, cachedFiles.size)

            // 2. Subsequent resolveAutoEndpoint with device uses memory cache (no extra adb calls)
            val callsBefore = adbCalls
            val ep2 = DevServerClient.resolveAutoEndpoint("emu-5554", "com.example.app")
            assertEquals(ep1, ep2)
            assertEquals(callsBefore, adbCalls)

            // 3. Clearing in-memory map? Simulate new process by using resolveEndpoint after unhealthy port or clear
            // Mark port 46101 unhealthy -> removes cache file and calls adb forward --remove
            healthyPorts = setOf(46102)
            DevServerClient.adbCommandRunner = { args ->
                when {
                    args.contains("--remove") -> 0 to ""
                    args.contains("cat") -> 0 to """{"port":8082,"token":"tok-2"}"""
                    args.contains("tcp:0") -> 0 to "46102\n"
                    else -> 0 to ""
                }
            }
            val ep3 = DevServerClient.resolveFromAdbForward("emu-5554", "com.example.app")
            assertNotNull(ep3)
            assertEquals(46102, ep3.port)

            // 4. clearAndroidForwardCache removes persisted files on disk
            assertTrue(CliRuntime.listRegularFiles(cacheDir.trimEnd('/')).isNotEmpty())
            DevServerClient.clearAndroidForwardCache()
            assertTrue(CliRuntime.listRegularFiles(cacheDir.trimEnd('/')).isEmpty())

            // 5. parseEndpointFile edge cases
            val badPortFile = "$tmpDir/bad_port.json"
            CompareFiles.write(badPortFile, """{"port":0,"token":"x"}""")
            assertNull(DevServerClient.parseEndpointFile(badPortFile))

            val minValidFile = "$tmpDir/min_valid.json"
            CompareFiles.write(minValidFile, """{"port":12345}""")
            val parsedMin = DevServerClient.parseEndpointFile(minValidFile)
            assertNotNull(parsedMin)
            assertEquals(12345, parsedMin.port)
            assertEquals("", parsedMin.token)
            assertEquals("unknown", parsedMin.platform)

            // 6. resolveAutoEndpoint skips ADB forward when device=null and hasAdbDevice=false
            val autoDesk = DevServerClient.resolveAutoEndpoint(device = null, targetPackage = "com.example.app") { false }
            // Regardless of local desktop instances, it did not hit ADB forward for com.example.app
            assertTrue(autoDesk == null || autoDesk.platform != "android")
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    @OptIn(ExperimentalEncodingApi::class)
    fun `CliDevServerBridge and FlowDebuggerMcpServer handle error formatting annotations and capture modes`() {
        val tmpDir = PlatformFileSystem.createTempDir("bridge_mcp_mut_")
        try {
            val outLines = mutableListOf<String>()
            CliRuntime.stdoutWriterOverride = { outLines += it }

            // checkReply formatting
            assertEquals(0, CliDevServerBridge.checkReply("ok200", LoopbackHttpReply(200, "ok")))
            assertEquals(0, CliDevServerBridge.checkReply("ok299", LoopbackHttpReply(299, "ok")))
            assertEquals(1, CliDevServerBridge.checkReply("err199", LoopbackHttpReply(199, "", null)))
            assertEquals(1, CliDevServerBridge.checkReply("err300", LoopbackHttpReply(300, "redirect", null)))
            assertEquals(1, CliDevServerBridge.checkReply("err500", LoopbackHttpReply(500, "   ", null)))

            // tryResolveForSimctlOrDevServer unknown driver returns null
            assertNull(CliDevServerBridge.tryResolveForSimctlOrDevServer("bogus", null, null))

            // captureScreenshot resolves target highlight via /v1/audit when box == null, skips /v1/audit when box != null
            val ep = DevServerClient.EndpointConfig(45300, "tok-br", "desktop")
            val encodedPng = Base64.encode(minimalPng)
            var auditCalls = 0
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when {
                    path.startsWith("/v1/capture") -> LoopbackHttpReply(200, """{"data":"$encodedPng"}""")
                    path.startsWith("/v1/audit") -> {
                        auditCalls++
                        LoopbackHttpReply(200, """{"views":[{"id":"btn_x","bounds_dp":{"left":10,"top":20,"width":40,"height":40}}],"density":1.0}""")
                    }
                    path.startsWith("/v1/screen") -> LoopbackHttpReply(200, """{"activity":"Home"}""")
                    path == "/v1/act" && method == "POST" -> LoopbackHttpReply(200, """{"acted":true}""")
                    path == "/v1/state-toggle" -> LoopbackHttpReply(200, """{"toggled":true}""")
                    path == "/v1/scenario" -> LoopbackHttpReply(200, """{"scenario":"s1"}""")
                    path == "/v1/step" -> LoopbackHttpReply(200, """{"stepped":true}""")
                    else -> LoopbackHttpReply(404, "not found")
                }
            }

            // Capture with target annotation calls /v1/audit and resolves bounds when box == null
            val capPath = "$tmpDir/cap.png"
            ToolLocator.ffmpegOverride = ""
            val failAnnotate = CliDevServerBridge.captureScreenshot(
                ep,
                CaptureCommandOptions(
                    outputPath = capPath,
                    annotationSpec = CaptureAnnotationSpec(
                        banner = com.jefferyforbes.flowdebugger.cli.capture.CaptureBanner("T"),
                        highlights = listOf(CaptureHighlight(box = null, target = "btn_x", label = "X"))
                    )
                )
            )
            assertEquals(1, failAnnotate)
            assertEquals(1, auditCalls)

            // Pre-resolved box skips /v1/audit call
            val failPreBox = CliDevServerBridge.captureScreenshot(
                ep,
                CaptureCommandOptions(
                    outputPath = capPath,
                    annotationSpec = CaptureAnnotationSpec(
                        banner = com.jefferyforbes.flowdebugger.cli.capture.CaptureBanner("T"),
                        highlights = listOf(CaptureHighlight(box = listOf(10, 20, 50, 60), target = "btn_x", label = "X"))
                    )
                )
            )
            assertEquals(1, failPreBox)
            assertEquals(1, auditCalls)

            // No annotations -> writes PNG cleanly
            val okCapture = CliDevServerBridge.captureScreenshot(ep, CaptureCommandOptions(outputPath = capPath))
            assertEquals(0, okCapture)
            assertTrue(CliRuntime.fileExists(capPath))

            // Additional bridge commands
            assertEquals(0, CliDevServerBridge.printScreen(ep, 48))
            assertEquals(0, CliDevServerBridge.actAndSettle(ep, """{"action":"tap","target":"btn_x"}"""))
            assertEquals(0, CliDevServerBridge.dispatchStateToggle(ep, listOf("dark=true")))
            assertEquals(1, CliDevServerBridge.dispatchStateToggle(ep, emptyList()))
            assertEquals(0, CliDevServerBridge.dispatchScenario(ep, listOf("checkout")))
            assertEquals(1, CliDevServerBridge.dispatchScenario(ep, emptyList()))
            assertEquals(0, CliDevServerBridge.dispatchStep(ep, listOf("--step", """{"type":"tap","target":"a"}""")))
            assertEquals(1, CliDevServerBridge.dispatchStep(ep, emptyList()))

            // MCP executeCaptureTool inline_image=true, scale/format/quality, explicit output_path
            val simDocs = "$tmpDir/Documents"
            PlatformFileSystem.mkdirs(simDocs)
            PlatformFileSystem.writeText(
                "$simDocs/flow_debugger_devserver.json",
                """{"port":45300,"token":"tok-br","platform":"desktop"}"""
            )
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    if (argv.contains("get_app_container")) 0 to tmpDir else 0 to ""
                }
            )
            DevServerClient.requestOverride = { _, _, path, _, _ ->
                when {
                    path.startsWith("/v1/capture") -> LoopbackHttpReply(
                        200,
                        """{"data":"$encodedPng","mime_type":"image/webp","format":"webp"}"""
                    )
                    path == "/v1/status" -> LoopbackHttpReply(200, """{"isOpen":true}""")
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val inlineRes = FlowDebuggerMcpServer.handleJsonRpcRequest(
                SafeJson.parseObjectOrNull(
                    """{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"fd_capture","arguments":{"driver":"devserver","package":"com.example.app","inline_image":"true","scale":"0.5","format":"WEBP","quality":"75"}}}"""
                )!!,
                seq = 1
            )!!
            assertTrue(inlineRes.contains("image/webp"))
            assertTrue(inlineRes.contains(encodedPng))

            val explicitPath = "$tmpDir/mcp_cap.webp"
            val pathRes = FlowDebuggerMcpServer.handleJsonRpcRequest(
                SafeJson.parseObjectOrNull(
                    """{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"fd_capture","arguments":{"driver":"devserver","package":"com.example.app","output_path":"$explicitPath"}}}"""
                )!!,
                seq = 2
            )!!
            assertTrue(pathRes.contains(explicitPath))
            assertTrue(CliRuntime.fileExists(explicitPath))

            // MCP boundWithSpillover exact boundary (3600) vs spillover (3601)
            val exactMax = "a".repeat(3_600)
            assertEquals(exactMax, FlowDebuggerMcpServer.boundWithSpillover("test_tool", 1, exactMax))
            val overMax = "b".repeat(3_601)
            val spilled = FlowDebuggerMcpServer.boundWithSpillover("test_tool", 2, overMax)
            assertTrue(spilled.contains("full payload saved to"))
            CliRuntime.removeFile(".artifacts/flow-debugger/test_tool_2.txt")

            // MCP fd_dispatch_step + fd_status + fd_overlay
            val stepRes = FlowDebuggerMcpServer.handleJsonRpcRequest(
                SafeJson.parseObjectOrNull(
                    """{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"fd_dispatch_step","arguments":{"driver":"devserver","package":"com.example.app","step_json":"{\"type\":\"tap\",\"target\":\"ok\"}"}}}"""
                )!!,
                seq = 3
            )!!
            assertTrue(stepRes.contains("\"isError\":false"))
            assertTrue(stepRes.contains("ok"))

            val statusRes = FlowDebuggerMcpServer.handleJsonRpcRequest(
                SafeJson.parseObjectOrNull(
                    """{"jsonrpc":"2.0","id":13,"method":"tools/call","params":{"name":"fd_status","arguments":{"driver":"devserver","package":"com.example.app"}}}"""
                )!!,
                seq = 4
            )!!
            assertTrue(statusRes.contains("isOpen"))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }
}
