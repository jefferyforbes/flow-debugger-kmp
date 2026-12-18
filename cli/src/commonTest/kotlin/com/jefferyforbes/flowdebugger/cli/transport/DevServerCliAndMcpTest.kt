package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.crawl.AutonomousCrawlerEngine
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlCommand
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlCommandConfig
import com.jefferyforbes.flowdebugger.cli.crawl.ReproducerReason
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.ios.IosSimctlClient
import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import com.jefferyforbes.flowdebugger.cli.platform.CliArtifactPaths
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator
import com.orion.nativeio.fs.PlatformFileSystem
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DevServerCliAndMcpTest {

    @AfterTest
    fun tearDown() {
        DevServerClient.requestOverride = null
        DevServerClient.adbCommandRunner = { args -> CliRuntime.captureProcess(args, mergeStderr = true) }
        DevServerClient.androidForwardCacheDirOverride = null
        DevServerClient.desktopInstancesDirOverride = null
        DevServerClient.foregroundPackageResolver = { dev -> FlowDebuggerCli.getActivePackage(dev) }
        DevServerClient.clearAndroidForwardCache()
        CliRuntime.processExecutorOverride = null
        CliRuntime.stdinReaderOverride = null
        CliRuntime.stdinBytesReaderOverride = null
        CliRuntime.stdoutWriterOverride = null
        FlowDebuggerCli.driverModeOverride = AdbAuditClient.DRIVER_AUTO
        FlowDebuggerCli.hasResolvedDeviceSerial = false
        FlowDebuggerCli.resolvedDeviceSerialCache = null
    }

    @Test
    fun `simctl with devserver discovery supports push status scenario toggle step and crawl`() {
        val dir = PlatformFileSystem.createTempDir("fd_devserver_cli_")
        val fakeExec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                if (argv.contains("get_app_container")) 0 to dir else 0 to ""
            }
        )
        CliRuntime.processExecutorOverride = fakeExec
        try {
            val docsDir = "$dir/Documents"
            assertTrue(PlatformFileSystem.mkdirs(docsDir))
            assertTrue(
                PlatformFileSystem.writeText(
                    "$docsDir/flow_debugger_devserver.json",
                    """{"port":45454,"token":"ios-tok","platform":"ios"}"""
                )
            )
            val manifestPath = "$dir/flows.json"
            assertTrue(
                PlatformFileSystem.writeText(
                    manifestPath,
                    """{"version":2,"flows":[{"id":"demo","name":"Demo","steps":[{"name":"Home","type":"route","target":"home"}]}]}"""
                )
            )
            val baselinePath = "$dir/baseline.json"
            val auditPayload = """
                {
                  "activity": "HomeScreen",
                  "density": 2.0,
                  "screen_width_dp": 390,
                  "screen_height_dp": 844,
                  "target_threshold_dp": 44,
                  "touch_target_violations_count": 0,
                  "total_interactive_elements": 1,
                  "total_views_inspected": 2,
                  "layout_issues_count": 0,
                  "interactive_elements": [
                    {
                      "id": "cta_next",
                      "class": "ComposeSemanticsNode(Button)",
                      "width_dp": 120,
                      "height_dp": 48,
                      "passes_48dp": true,
                      "target_threshold_dp": 44,
                      "bounds_dp": {"left": 20, "top": 100, "right": 140, "bottom": 148, "width": 120, "height": 48}
                    }
                  ],
                  "defects": []
                }
            """.trimIndent()
            assertTrue(PlatformFileSystem.writeText(baselinePath, auditPayload))

            val calls = mutableListOf<String>()
            DevServerClient.requestOverride = { port, method, path, token, body ->
                assertEquals(45454, port)
                assertEquals("ios-tok", token)
                calls.add("$method $path :: ${body.orEmpty()}")
                when {
                    path == "/v1/status" -> LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","playbackState":"idle"}""")
                    path.startsWith("/v1/audit") -> LoopbackHttpReply(200, auditPayload)
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }

            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "push", "BOOTED", "com.example.App", listOf("--driver", "simctl", manifestPath)
                )
            )
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "status", "BOOTED", "com.example.App", listOf("--driver", "simctl", "--json")
                )
            )
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "scenario", "BOOTED", "com.example.App", listOf("--driver", "simctl", "vip_mode")
                )
            )
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "state-toggle", "BOOTED", "com.example.App", listOf("--driver", "simctl", "promo", "true")
                )
            )
            val stepJson = """{"name":"TapNext","type":"tap","selector":{"test_tag":"cta_next"}}"""
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "dispatch-step", "BOOTED", "com.example.App", listOf("--driver", "simctl", stepJson)
                )
            )
            val sarifOut = "$dir/audit.sarif"
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "audit",
                    "BOOTED",
                    "com.example.App",
                    listOf("--driver", "simctl", "--baseline", baselinePath, "--format", "sarif", "-o", sarifOut, "--assert-touch", "--assert-defects")
                )
            )
            assertTrue(PlatformFileSystem.exists(sarifOut))
            assertTrue(calls.any { it.startsWith("POST /v1/manifest") })
            assertTrue(calls.any { it.startsWith("POST /v1/scenario") })
            assertTrue(calls.any { it.startsWith("POST /v1/state-toggle") })
            assertTrue(calls.any { it.startsWith("POST /v1/step") })
            assertTrue(calls.any { it.startsWith("GET /v1/audit") })
        } finally {
            PlatformFileSystem.deleteRecursively(dir)
        }
    }

    @Test
    fun `FlowDebuggerMcpServer handles initialize tools list and bounded tool call spillover`() {
        val initReq = SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""")!!
        val initRes = FlowDebuggerMcpServer.handleJsonRpcRequest(initReq)
        assertNotNull(initRes)
        assertTrue(initRes.contains("flow_debugger"))

        val listReq = SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")!!
        val listRes = FlowDebuggerMcpServer.handleJsonRpcRequest(listReq)
        assertNotNull(listRes)
        assertTrue(listRes.contains("fd_audit"))
        assertTrue(listRes.contains("fd_screen"))
        assertTrue(listRes.contains("fd_act"))
        assertTrue(listRes.contains("fd_dispatch_step"))
        assertTrue(listRes.contains("fd_push_manifest"))
        assertTrue(listRes.contains("fd_playback"))
        assertTrue(listRes.contains("fd_scenario"))
        assertTrue(listRes.contains("fd_crawl"))
        assertTrue(listRes.contains("\"baseline\""))
        assertTrue(listRes.contains("\"assert_regressions\""))

        val hugePayload = "X".repeat(5000)
        val bounded = FlowDebuggerMcpServer.boundWithSpillover("fd_audit", 99, hugePayload)
        assertTrue(bounded.length < 4096)
        assertTrue(bounded.contains(".artifacts/flow-debugger/fd_audit_99.txt"))
        PlatformFileSystem.delete(".artifacts/flow-debugger/fd_audit_99.txt")
    }

    @Test
    fun `FlowDebuggerMcpServer quarantines CLI stdout and frames UTF-8 Content-Length payloads`() {
        val dir = PlatformFileSystem.createTempDir("fd_mcp_frame_")
        val fakeExec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                if (argv.contains("get_app_container")) 0 to dir else 0 to ""
            },
            onRun = { argv, _, _ ->
                val outIdx = argv.indexOf("screenshot")
                if (outIdx >= 0 && outIdx + 1 < argv.size) {
                    PlatformFileSystem.writeText(argv[outIdx + 1], "PNG")
                }
                0
            }
        )
        CliRuntime.processExecutorOverride = fakeExec
        try {
            val docsDir = "$dir/Documents"
            assertTrue(PlatformFileSystem.mkdirs(docsDir))
            assertTrue(
                PlatformFileSystem.writeText(
                    "$docsDir/flow_debugger_devserver.json",
                    """{"port":45455,"token":"tok-mcp","platform":"ios"}"""
                )
            )
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when {
                    method == "POST" && path == "/v1/overlay" -> LoopbackHttpReply(200, """{"ok":true}""")
                    else -> LoopbackHttpReply(404, "{}")
                }
            }

            // Simulate UTF-8 Content-Length frame with multi-byte character and no trailing newline
            val overlayJson = """{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"fd_overlay","arguments":{"driver":"simctl","package":"com.example.App","state":"on","type":"bounds"}}}"""
            val stepJson = """{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"fd_dispatch_step","arguments":{"driver":"simctl","package":"com.example.App","step_json":"{\"name\":\"Café\",\"type\":\"tap\"}"}}}"""
            val captureOut = "$dir/mcp_cap.png"
            val captureJson = """{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"fd_capture","arguments":{"driver":"simctl","package":"com.example.App","output_path":"$captureOut"}}}"""
            val overlayBytes = overlayJson.encodeToByteArray()
            val stepBytes = stepJson.encodeToByteArray()
            val captureBytes = captureJson.encodeToByteArray()

            val lines = ArrayDeque(
                listOf(
                    "Content-Length: ${overlayBytes.size}",
                    "",
                    "Content-Length: ${stepBytes.size}",
                    "",
                    "Content-Length: ${captureBytes.size}",
                    ""
                )
            )
            val byteChunks = ArrayDeque(listOf(overlayBytes, stepBytes, captureBytes))
            val emittedFrames = mutableListOf<String>()

            CliRuntime.stdinReaderOverride = { if (lines.isEmpty()) null else lines.removeFirst() }
            CliRuntime.stdinBytesReaderOverride = { count ->
                val chunk = if (byteChunks.isEmpty()) null else byteChunks.removeFirst()
                if (chunk == null) null else chunk.copyOf(count.coerceAtMost(chunk.size))
            }
            CliRuntime.stdoutWriterOverride = { emittedFrames.add(it) }

            assertEquals(0, FlowDebuggerMcpServer.serve())
            assertEquals(3, emittedFrames.size)
            for (frame in emittedFrames) {
                assertTrue(frame.startsWith("Content-Length: "), "Expected Content-Length header, got: $frame")
                val headerEnd = frame.indexOf("\r\n\r\n")
                assertTrue(headerEnd > 0)
                val body = frame.substring(headerEnd + 4)
                val parsed = SafeJson.parseObjectOrNull(body)
                assertNotNull(parsed, "Stdout frame must be valid JSON-RPC without CLI banner pollution: $frame")
            }
        } finally {
            PlatformFileSystem.deleteRecursively(dir)
        }
    }

    @Test
    fun `FlowDebuggerMcpServer does not return stale audit artifact on failed audit`() {
        val stalePath = ".artifacts/flow-debugger/mcp_audit_1.json"
        PlatformFileSystem.mkdirs(".artifacts/flow-debugger")
        assertTrue(PlatformFileSystem.writeText(stalePath, """{"stale":true}"""))
        try {
            val req = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"fd_audit","arguments":{"driver":"devserver","package":"com.missing.App"}}}"""
            )!!
            val resp = FlowDebuggerMcpServer.handleJsonRpcRequest(req, seq = 1)
            assertNotNull(resp)
            assertFalse(resp.contains("\"stale\":true"))
        } finally {
            PlatformFileSystem.delete(stalePath)
        }
    }

    @Test
    fun `IosSimctlClient percentEncode escapes query delimiters`() {
        val encoded = IosSimctlClient.percentEncode("a&b?c#d e")
        assertEquals("a%26b%3Fc%23d%20e", encoded)
    }

    @Test
    fun `DevServerClient validates desktop discovery tokens against authenticated status`() {
        val calls = mutableListOf<String>()
        DevServerClient.requestOverride = { port, method, path, token, _ ->
            calls.add("$port $method $path $token")
            if (token == "good-token") LoopbackHttpReply(200, """{"activeScreen":"Main"}""")
            else LoopbackHttpReply(401, """{"error":"Unauthorized"}""")
        }
        val stalePath = PlatformFileSystem.createTempDir("fd_inst_")
        try {
            assertTrue(PlatformFileSystem.writeText("$stalePath/1.json", """{"port":44001,"token":"stale-token"}"""))
            val parsed = DevServerClient.parseEndpointFile("$stalePath/1.json")
            assertNotNull(parsed)
            val reply = DevServerClient.fetchStatusJson(parsed)
            assertEquals(401, reply.statusCode)
        } finally {
            PlatformFileSystem.deleteRecursively(stalePath)
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun `DevServer CLI supports screen act PNG capture semantic crawl and MCP inline image tools`() {
        val dir = PlatformFileSystem.createTempDir("fd_devserver_full_")
        val fakeExec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                if (argv.contains("get_app_container")) 0 to dir else 0 to ""
            }
        )
        CliRuntime.processExecutorOverride = fakeExec
        try {
            val docsDir = "$dir/Documents"
            assertTrue(PlatformFileSystem.mkdirs(docsDir))
            assertTrue(
                PlatformFileSystem.writeText(
                    "$docsDir/flow_debugger_devserver.json",
                    """{"port":45460,"token":"tok-full","platform":"desktop"}"""
                )
            )
            var currentScreen = "home"
            val actBodies = mutableListOf<String>()
            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)
            val pngBase64 = Base64.encode(pngBytes)

            val homeAudit = """
                {
                  "activity": "HomeScreen",
                  "density": 2.0,
                  "screen_width_dp": 800,
                  "screen_height_dp": 600,
                  "target_threshold_dp": 24,
                  "touch_target_violations_count": 0,
                  "total_interactive_elements": 1,
                  "total_views_inspected": 2,
                  "layout_issues_count": 0,
                  "interactive_elements": [
                    {
                      "id": "go_details",
                      "class": "ComposeSemanticsNode(Button)",
                      "width_dp": 120,
                      "height_dp": 40,
                      "passes_48dp": true,
                      "target_threshold_dp": 24,
                      "test_tag": "go_details",
                      "text": "Details",
                      "bounds_dp": {"left": 10, "top": 10, "right": 130, "bottom": 50, "width": 120, "height": 40}
                    }
                  ],
                  "defects": []
                }
            """.trimIndent()
            val detailAudit = """
                {
                  "activity": "DetailsScreen",
                  "density": 2.0,
                  "screen_width_dp": 800,
                  "screen_height_dp": 600,
                  "target_threshold_dp": 24,
                  "touch_target_violations_count": 1,
                  "total_interactive_elements": 1,
                  "total_views_inspected": 3,
                  "layout_issues_count": 0,
                  "interactive_elements": [
                    {
                      "id": "tiny_badge",
                      "class": "ComposeSemanticsNode(Button)",
                      "width_dp": 16,
                      "height_dp": 16,
                      "passes_48dp": false,
                      "target_threshold_dp": 24,
                      "test_tag": "tiny_badge",
                      "bounds_dp": {"left": 20, "top": 20, "right": 36, "bottom": 36, "width": 16, "height": 16}
                    }
                  ],
                  "defects": []
                }
            """.trimIndent()

            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/screen") ->
                        LoopbackHttpReply(200, """{"screen_fingerprint":"abc","activity":"HomeScreen","elements":[]}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, if (currentScreen == "home") homeAudit else detailAudit)
                    method == "POST" && path == "/v1/act" -> {
                        val payload = body.orEmpty()
                        actBodies.add(payload)
                        if (payload.contains("go_details")) currentScreen = "details"
                        if (payload.contains("__back__")) {
                            LoopbackHttpReply(501, """{"error":"back unsupported"}""")
                        } else {
                            LoopbackHttpReply(200, """{"dispatched":true,"settled":true,"screen_changed":true}""")
                        }
                    }
                    method == "GET" && path.startsWith("/v1/capture") ->
                        LoopbackHttpReply(200, """{"format":"png","encoding":"base64","width_px":800,"height_px":600,"data":"$pngBase64"}""")
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }

            // 1. CLI screen & act
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand("screen", null, "com.example.App", listOf("--driver", "devserver"))
            )
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "act",
                    null,
                    "com.example.App",
                    listOf("--driver", "devserver", "--timeout-ms", "400", """{"name":"TapGo","type":"tap","selector":{"test_tag":"go_details"}}""")
                )
            )
            assertEquals("details", currentScreen)

            // 2. CLI capture via devserver writes PNG bytes
            val capFile = "$dir/desktop_cap.png"
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand("capture", null, "com.example.App", listOf("--driver", "devserver", "-o", capFile))
            )
            val writtenBytes = CliRuntime.readFileBytes(capFile)
            assertNotNull(writtenBytes)
            assertTrue(writtenBytes.contentEquals(pngBytes))

            // 3. Semantic crawl via DevServerAdbRunner discovers both states via POST /v1/act
            currentScreen = "home"
            actBodies.clear()
            val crawlOut = "$dir/crawl.json"
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "crawl",
                    null,
                    "com.example.App",
                    listOf("--driver", "devserver", "--max-states", "3", "--delay", "0", "-o", crawlOut)
                )
            )
            assertTrue(PlatformFileSystem.exists(crawlOut))
            assertTrue(actBodies.any { it.contains("\"test_tag\":\"go_details\"") })
            val crawlJson = PlatformFileSystem.readText(crawlOut).orEmpty()
            assertTrue(crawlJson.contains("HomeScreen"))
            assertTrue(crawlJson.contains("DetailsScreen"))

            // 4. MCP inline_image + new parity tools
            val mcpCaptureReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":20,"method":"tools/call","params":{"name":"fd_capture","arguments":{"driver":"devserver","package":"com.example.App","output_path":"$dir/mcp_inline.png","inline_image":"true"}}}"""
            )!!
            val mcpCaptureResp = FlowDebuggerMcpServer.handleJsonRpcRequest(mcpCaptureReq, seq = 20)!!
            assertTrue(mcpCaptureResp.contains("\"type\":\"image\""))
            assertTrue(mcpCaptureResp.contains("\"mimeType\":\"image/png\""))
            assertTrue(mcpCaptureResp.contains(pngBase64))

            val mcpPlaybackReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":21,"method":"tools/call","params":{"name":"fd_playback","arguments":{"driver":"devserver","package":"com.example.App","action":"play"}}}"""
            )!!
            assertFalse(FlowDebuggerMcpServer.handleJsonRpcRequest(mcpPlaybackReq, seq = 21)!!.contains("\"isError\":true"))

            val mcpScenarioReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":22,"method":"tools/call","params":{"name":"fd_scenario","arguments":{"driver":"devserver","package":"com.example.App","scenario":"vip"}}}"""
            )!!
            assertFalse(FlowDebuggerMcpServer.handleJsonRpcRequest(mcpScenarioReq, seq = 22)!!.contains("\"isError\":true"))

            val mcpCrawlReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":23,"method":"tools/call","params":{"name":"fd_crawl","arguments":{"driver":"devserver","package":"com.example.App","max_states":"2"}}}"""
            )!!
            val mcpCrawlResp = FlowDebuggerMcpServer.handleJsonRpcRequest(mcpCrawlReq, seq = 23)!!
            assertFalse(mcpCrawlResp.contains("\"isError\":true"))
            assertTrue(mcpCrawlResp.contains("mcp_crawl_23.json"))
            PlatformFileSystem.delete(".artifacts/flow-debugger/mcp_crawl_23.json")

            // 5. Reordered MIME headers (Content-Type before Content-Length) + oversized frame drain + fd_crawl stdout isolation via serve()
            val crawlServeJson = """{"jsonrpc":"2.0","id":24,"method":"tools/call","params":{"name":"fd_crawl","arguments":{"driver":"devserver","package":"com.example.App","max_states":"2"}}}"""
            val crawlServeBytes = crawlServeJson.encodeToByteArray()
            val oversizedLen = FlowDebuggerMcpServer.MAX_FRAME_BYTES + 16
            val stdinLines = ArrayDeque(
                listOf(
                    "Content-Type: application/vscode-jsonrpc; charset=utf-8",
                    "Content-Length: $oversizedLen",
                    "",
                    "Content-Type: application/vscode-jsonrpc; charset=utf-8",
                    "Content-Length: ${crawlServeBytes.size}",
                    ""
                )
            )
            val stdinByteQueue = ArrayDeque<ByteArray>()
            var rem = oversizedLen
            while (rem > 0) {
                val n = minOf(rem, 8192)
                stdinByteQueue.addLast(ByteArray(n) { ' '.code.toByte() })
                rem -= n
            }
            stdinByteQueue.addLast(crawlServeBytes)

            val servedFrames = mutableListOf<String>()
            CliRuntime.stdinReaderOverride = { if (stdinLines.isEmpty()) null else stdinLines.removeFirst() }
            CliRuntime.stdinBytesReaderOverride = { count ->
                if (stdinByteQueue.isEmpty()) null else {
                    val head = stdinByteQueue.removeFirst()
                    if (head.size <= count) head else {
                        stdinByteQueue.addFirst(head.copyOfRange(count, head.size))
                        head.copyOf(count)
                    }
                }
            }
            CliRuntime.stdoutWriterOverride = { servedFrames.add(it) }

            assertEquals(0, FlowDebuggerMcpServer.serve())
            assertEquals(2, servedFrames.size)
            assertTrue(servedFrames[0].contains("-32700"))
            val okFrameBody = servedFrames[1].substringAfter("\r\n\r\n")
            val parsedCrawl = SafeJson.parseObjectOrNull(okFrameBody)
            assertNotNull(parsedCrawl, "Expected pure JSON-RPC response for fd_crawl without stdout leakage: ${servedFrames[1]}")
            assertTrue(okFrameBody.contains("mcp_crawl_1.json"))
            PlatformFileSystem.delete(".artifacts/flow-debugger/mcp_crawl_1.json")
        } finally {
            PlatformFileSystem.deleteRecursively(dir)
        }
    }

    @Test
    fun `DevServerClient resolves android adb forward and recovers from stale forward`() {
        val fwdCacheDir = PlatformFileSystem.createTempDir("fd_fwd_cache_")
        val prevCacheDir = DevServerClient.androidForwardCacheDirOverride
        DevServerClient.androidForwardCacheDirOverride = fwdCacheDir
        DevServerClient.clearAndroidForwardCache()
        val adbCalls = mutableListOf<List<String>>()
        var healthy = true
        val prevAdb = DevServerClient.adbCommandRunner
        val prevReq = DevServerClient.requestOverride
        try {
            DevServerClient.adbCommandRunner = { args ->
                adbCalls += args
                when {
                    args.contains("run-as") && args.contains("cat") ->
                        0 to """{"port":45123,"token":"tok-android","platform":"android"}"""
                    args.contains("forward") && args.contains("tcp:0") ->
                        0 to "51999\n"
                    args.contains("forward") && args.contains("--remove") ->
                        0 to ""
                    else -> 1 to ""
                }
            }
            DevServerClient.requestOverride = { port, method, path, token, _ ->
                if (method == "GET" && (path == "/v1/status" || path == "/v1/health") && port == 51999 && token == "tok-android" && healthy) {
                    LoopbackHttpReply(200, """{"status":"ok","platform":"android"}""")
                } else {
                    LoopbackHttpReply(-1, "", "connection refused")
                }
            }

            val first = DevServerClient.resolveAutoEndpoint(
                device = "emulator-5554",
                targetPackage = "com.example.app",
                hasAdbDevice = { true }
            )
            assertNotNull(first)
            assertEquals(51999, first.port)
            assertEquals("android", first.platform)
            assertEquals("tok-android", first.token)

            // Cached hit avoids extra adb forward calls
            val callsAfterFirst = adbCalls.size
            val second = DevServerClient.resolveAutoEndpoint(
                device = "emulator-5554",
                targetPackage = "com.example.app",
                hasAdbDevice = { true }
            )
            assertEquals(51999, second?.port)
            assertEquals(callsAfterFirst, adbCalls.size)

            // Simulate stale forward -> evicts cache, removes old forward, and re-discovers
            healthy = false
            val stale = DevServerClient.resolveAutoEndpoint(
                device = "emulator-5554",
                targetPackage = "com.example.app",
                hasAdbDevice = { true }
            )
            assertEquals(null, stale)
            assertTrue(adbCalls.any { it.contains("--remove") && it.contains("tcp:51999") })
        } finally {
            DevServerClient.adbCommandRunner = prevAdb
            DevServerClient.requestOverride = prevReq
            DevServerClient.clearAndroidForwardCache()
            DevServerClient.androidForwardCacheDirOverride = prevCacheDir
            PlatformFileSystem.deleteRecursively(fwdCacheDir)
        }
    }

    @Test
    fun `MCP fd_capture routes through DevServer with scale and format and fd_act supports steps_json`() {
        val capturedPaths = mutableListOf<String>()
        val prevReq = DevServerClient.requestOverride
        val prevEnv = CliRuntime.getenv("FLOW_DEBUGGER_DEVSERVER_PORT")
        try {
            DevServerClient.requestOverride = { port, method, path, _, body ->
                capturedPaths += "$method $path"
                when {
                    method == "GET" && path.startsWith("/v1/capture") ->
                        LoopbackHttpReply(200, """{"format":"webp","mime_type":"image/webp","encoding":"base64","width_px":540,"height_px":1200,"byte_count":4,"data":"AQIDBA=="}""")
                    method == "POST" && path == "/v1/act/batch" -> {
                        assertTrue(body.orEmpty().contains("steps"))
                        LoopbackHttpReply(200, """{"stepsExecuted":2,"allDispatched":true,"settled":true}""")
                    }
                    else -> LoopbackHttpReply(404, "", "unexpected $method $path")
                }
            }
            val captureReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":30,"method":"tools/call","params":{"name":"fd_capture","arguments":{"driver":"devserver","inline_image":"true","scale":"0.5","format":"webp"}}}"""
            )!!
            // Without env port, DevServerClient falls back cleanly; test via explicit endpoint override using desktop/env?
            // Note: CliRuntime.getenv cannot be mutated, so test DevServerClient.capturePng & dispatchActBatchJson directly + MCP schema check.
            val toolsResp = FlowDebuggerMcpServer.handleJsonRpcRequest(
                SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":31,"method":"tools/list"}""")!!
            )!!
            assertTrue(toolsResp.contains("steps_json"))
            assertTrue(toolsResp.contains("interactive_only"))
            assertTrue(toolsResp.contains("diff_only"))
            assertTrue(toolsResp.contains("scale"))

            val ep = DevServerClient.EndpointConfig(port = 41234, token = "tok", platform = "android")
            val capReply = DevServerClient.capturePng(
                ep,
                DevServerClient.CaptureOptions(
                    bounds = true,
                    touch = true,
                    keepOverlays = false,
                    minTouchTargetDp = 48,
                    keepPullTab = false,
                    scale = 0.5f,
                    format = "webp",
                    quality = 80
                )
            )
            assertEquals(200, capReply.statusCode)
            assertTrue(capturedPaths.any { it.contains("/v1/capture?") && it.contains("scale=0.5") && it.contains("format=webp") })

            val batchReply = DevServerClient.dispatchActBatchJson(ep, """[{"name":"tap","type":"TAP"},{"name":"next","type":"TAP"}]""")
            assertEquals(200, batchReply.statusCode)
            assertTrue(capturedPaths.any { it == "POST /v1/act/batch" })
        } finally {
            DevServerClient.requestOverride = prevReq
            @Suppress("UNUSED_VARIABLE") val unused = prevEnv
        }
    }

    @Test
    fun `DevServerAdbRunner crawl detects 500 error and disconnect with pre-step capture fallback and MCP bundle_dir`() {
        val dir = PlatformFileSystem.createTempDir("fd_devserver_crash_")
        val prevFfmpeg = ToolLocator.ffmpegOverride
        ToolLocator.ffmpegOverride = ""
        try {
            val docsDir = "$dir/Documents"
            assertTrue(PlatformFileSystem.mkdirs(docsDir))
            assertTrue(
                PlatformFileSystem.writeText(
                    "$docsDir/flow_debugger_devserver.json",
                    """{"port":45461,"token":"tok-crash","platform":"desktop"}"""
                )
            )
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    if (argv.contains("get_app_container")) 0 to dir else 0 to ""
                }
            )

            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)
            val pngB64 = Base64.encode(pngBytes)
            val homeAudit = """
                {
                  "activity": "HomeScreen",
                  "density": 2.0,
                  "screen_width_dp": 800,
                  "screen_height_dp": 600,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {
                      "id": "btn_crash_desktop",
                      "class": "ComposeSemanticsNode(Button)",
                      "width_dp": 120,
                      "height_dp": 48,
                      "passes_48dp": true,
                      "test_tag": "btn_crash_desktop",
                      "bounds_dp": {"left": 10, "top": 10, "width": 120, "height": 48}
                    }
                  ],
                  "views": []
                }
            """.trimIndent()

            // Case 1: DevServer disconnects mid-step (-1) -> pre-step cached semantics.json & capture.png fallback
            var crashed = false
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        if (crashed) LoopbackHttpReply(-1, "", "Connection reset") else LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","lastError":null}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        if (crashed) LoopbackHttpReply(-1, "", "Connection reset") else LoopbackHttpReply(200, homeAudit)
                    method == "GET" && path.startsWith("/v1/capture") ->
                        if (crashed) LoopbackHttpReply(-1, "", "Connection reset") else LoopbackHttpReply(200, """{"format":"png","encoding":"base64","data":"$pngB64"}""")
                    method == "POST" && path == "/v1/act" -> {
                        crashed = true
                        LoopbackHttpReply(-1, "", "Connection closed unexpectedly")
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }

            val ep = DevServerClient.EndpointConfig(45461, "tok-crash", "desktop")
            val runner = DevServerAdbRunner(ep)
            val disconnectRes = AutonomousCrawlerEngine.crawl(
                pkg = "devserver.app",
                config = CrawlCommandConfig(maxDepth = 3, maxStates = 5, delayMs = 0L, bundleDir = "$dir/disconnect_bundles"),
                adb = runner
            )
            assertFalse(disconnectRes.isSuccess)
            assertEquals(1, disconnectRes.reproducerBundles.size)
            val dBundle = disconnectRes.reproducerBundles.single()
            assertEquals(ReproducerReason.Crash, dBundle.reason)
            assertEquals(1, dBundle.stepCount)
            assertNotNull(dBundle.capturePath)
            assertTrue(CliRuntime.readFileBytes(dBundle.capturePath!!)!!.contentEquals(pngBytes))
            assertTrue(CompareFiles.read(dBundle.semanticsPath)!!.contains("btn_crash_desktop"))
            assertTrue(CompareFiles.read(dBundle.logsPath!!)!!.contains("Connection"))

            // Case 2: DevServer returns 500 + lastError -> MCP fd_crawl with bundle_dir emits bundle with stack_trace
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","playbackState":"stopped","lastError":"IllegalStateException: Boom\n\tat DesktopClick.kt:42"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, homeAudit)
                    method == "GET" && path.startsWith("/v1/capture") ->
                        LoopbackHttpReply(200, """{"format":"png","encoding":"base64","data":"$pngB64"}""")
                    method == "POST" && path == "/v1/act" ->
                        LoopbackHttpReply(500, """{"error":"IllegalStateException: Boom","stack_trace":"IllegalStateException: Boom\n\tat DesktopClick.kt:42"}""")
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val mcpBundleDir = "$dir/mcp_bundles"
            val mcpReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":32,"method":"tools/call","params":{"name":"fd_crawl","arguments":{"driver":"devserver","package":"devserver.app","max_states":"3","bundle_dir":"$mcpBundleDir"}}}"""
            )!!
            val mcpResp = FlowDebuggerMcpServer.handleJsonRpcRequest(mcpReq, seq = 32)!!
            assertTrue(mcpResp.contains("\"isError\":true"))
            assertTrue(mcpResp.contains("Reproducer Bundles"))
            PlatformFileSystem.delete(".artifacts/flow-debugger/mcp_crawl_32.json")

            val logsFile = "$mcpBundleDir/crash_${disconnectRes.graph.nodes.keys.first().take(8)}_1/logs.txt"
            assertTrue(CliRuntime.fileExists(logsFile))
            assertTrue(CompareFiles.read(logsFile)!!.contains("DesktopClick.kt:42"))
        } finally {
            ToolLocator.ffmpegOverride = prevFfmpeg
            PlatformFileSystem.deleteRecursively(dir)
        }
    }

    @Test
    fun `fd_crawl MCP tool supports baseline format and assert_regressions`() {
        val dir = PlatformFileSystem.createTempDir("fd_mcp_crawl_diff_")
        val prevFwdDir = DevServerClient.androidForwardCacheDirOverride
        DevServerClient.androidForwardCacheDirOverride = dir
        try {
            val docsDir = "$dir/Documents"
            assertTrue(PlatformFileSystem.mkdirs(docsDir))
            assertTrue(
                PlatformFileSystem.writeText(
                    "$docsDir/flow_debugger_devserver.json",
                    """{"port":51901,"token":"tok-diff","platform":"desktop"}"""
                )
            )
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    if (argv.contains("get_app_container")) 0 to dir else 0 to ""
                }
            )

            val homeClean = """
                {
                  "activity": "HomeScreen",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 0,
                  "total_interactive_elements": 1,
                  "total_views_inspected": 1,
                  "interactive_elements": [
                    {"id": "btn_ok", "class": "Button", "left_dp": 0, "top_dp": 0, "width_dp": 120, "height_dp": 48, "passes_48dp": true}
                  ],
                  "views": []
                }
            """.trimIndent()

            var returnViolation = false
            val homeRegressed = """
                {
                  "activity": "HomeScreen",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 1,
                  "total_interactive_elements": 1,
                  "total_views_inspected": 1,
                  "interactive_elements": [
                    {"id": "btn_ok", "class": "Button", "left_dp": 0, "top_dp": 0, "width_dp": 20, "height_dp": 20, "passes_48dp": false}
                  ],
                  "views": []
                }
            """.trimIndent()

            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, if (returnViolation) homeRegressed else homeClean)
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }

            val baseReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":41,"method":"tools/call","params":{"name":"fd_crawl","arguments":{"driver":"devserver","package":"devserver.app","max_states":"1","format":"json"}}}"""
            )!!
            val baseResp = FlowDebuggerMcpServer.handleJsonRpcRequest(baseReq, seq = 41)!!
            assertFalse(baseResp.contains("\"isError\":true"))
            val baselinePath = "$dir/baseline_crawl.json"
            assertTrue(PlatformFileSystem.writeText(baselinePath, CompareFiles.read(".artifacts/flow-debugger/mcp_crawl_41.json")!!))
            PlatformFileSystem.delete(".artifacts/flow-debugger/mcp_crawl_41.json")

            // Same state -> passes with JSON boolean assert_regressions=true
            val cleanDiffReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":42,"method":"tools/call","params":{"name":"fd_crawl","arguments":{"driver":"devserver","package":"devserver.app","max_states":"1","baseline":"$baselinePath","format":"json","assert_regressions":true}}}"""
            )!!
            val cleanDiffResp = FlowDebuggerMcpServer.handleJsonRpcRequest(cleanDiffReq, seq = 42)!!
            assertFalse(cleanDiffResp.contains("\"isError\":true"))
            assertTrue(cleanDiffResp.contains("baseline_diff"))
            PlatformFileSystem.delete(".artifacts/flow-debugger/mcp_crawl_42.json")

            // Regressed state -> fails with isError=true when assert_regressions="true"
            returnViolation = true
            val regDiffReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":43,"method":"tools/call","params":{"name":"fd_crawl","arguments":{"driver":"devserver","package":"devserver.app","max_states":"1","baseline":"$baselinePath","format":"markdown","assert_regressions":"true"}}}"""
            )!!
            val regDiffResp = FlowDebuggerMcpServer.handleJsonRpcRequest(regDiffReq, seq = 43)!!
            assertTrue(regDiffResp.contains("\"isError\":true"))
            assertTrue(regDiffResp.contains("Flow Debugger Crawl"))
            PlatformFileSystem.delete(".artifacts/flow-debugger/mcp_crawl_43.json")

            // Verify fd_crawl MCP tool passes transition_retries (string or int), summary_out, and sarif_out
            var tapFlakes = 0
            var onDetail = false
            DevServerClient.requestOverride = { _, method, path, _, body ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"Home","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        val jsonPayload = if (onDetail) {
                            """{"activity":"Detail","density":2.0,"screen_width_dp":412,"screen_height_dp":892,"touch_target_violations_count":0,"interactive_elements":[],"views":[]}"""
                        } else {
                            """{"activity":"Home","density":2.0,"screen_width_dp":412,"screen_height_dp":892,"touch_target_violations_count":0,"interactive_elements":[{"id":"btn_go","class":"Button","width_dp":100,"height_dp":48,"passes_48dp":true,"test_tag":"btn_go","bounds_dp":{"left":0,"top":0,"width":100,"height":48}}],"views":[]}"""
                        }
                        LoopbackHttpReply(200, jsonPayload)
                    }
                    method == "POST" && path == "/v1/act" -> {
                        val bodyObj = body?.let { SafeJson.parseObjectOrNull(it) }
                        val stepObj = bodyObj?.let { SafeJson.objOrNull(it["step"]) ?: it }
                        val target = stepObj?.let { SafeJson.strOrNull(it["target"]) }.orEmpty()
                        if (target == "__back__") {
                            onDetail = false
                            LoopbackHttpReply(501, """{"error":"Unsupported"}""")
                        } else {
                            tapFlakes++
                            if (tapFlakes == 1) {
                                LoopbackHttpReply(422, """{"error":"Element transiently detached"}""")
                            } else {
                                onDetail = true
                                LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                            }
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val mcpSummary = "$dir/mcp_summary.md"
            val mcpSarif = "$dir/mcp_report.sarif"
            val retryReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":44,"method":"tools/call","params":{"name":"fd_crawl","arguments":{"driver":"devserver","package":"devserver.app","max_states":"4","transition_retries":1,"summary_out":"$mcpSummary","sarif_out":"$mcpSarif","format":"json"}}}"""
            )!!
            val retryResp = FlowDebuggerMcpServer.handleJsonRpcRequest(retryReq, seq = 44)!!
            assertFalse(retryResp.contains("\"isError\":true"))
            assertTrue(CompareFiles.read(".artifacts/flow-debugger/mcp_crawl_44.json")?.contains("\"retried_transitions_count\": 1") == true)
            assertTrue(CompareFiles.read(mcpSummary)?.contains("### Quarantined Flakes (1)") == true)
            assertTrue(CompareFiles.read(mcpSarif)?.contains("FD-CRAWL-FLAKE-QUARANTINED") == true)
            PlatformFileSystem.delete(".artifacts/flow-debugger/mcp_crawl_44.json")
        } finally {
            DevServerClient.androidForwardCacheDirOverride = prevFwdDir
            PlatformFileSystem.deleteRecursively(dir)
        }
    }

    @Test
    fun `DevServerAdbRunner multi-row matrix crawl switches scenarios and detects row 2 regression against baseline`() {
        val dir = PlatformFileSystem.createTempDir("fd_devserver_matrix_")
        val prevStdout = CliRuntime.stdoutWriterOverride
        val prevSleep = CliRuntime.sleeperOverride
        CliRuntime.sleeperOverride = {}
        try {
            val matrixPath = "$dir/matrix.json"
            assertTrue(
                PlatformFileSystem.writeText(
                    matrixPath,
                    """{"parameters":[{"name":"scenario","values":["row_a","row_b"]}]}"""
                )
            )
            val endpoint = DevServerClient.EndpointConfig(port = 51902, token = "tok-matrix", platform = "desktop")
            var currentScenario = "row_a"
            var onDetail = false
            var regressRowB = false
            val recordedCalls = mutableListOf<String>()

            fun auditPayload(activity: String, buttonId: String?): String = if (buttonId != null) {
                """{"activity":"$activity","density":2.0,"screen_width_dp":412,"screen_height_dp":892,"touch_target_violations_count":0,"total_interactive_elements":1,"total_views_inspected":1,"interactive_elements":[{"id":"$buttonId","class":"Button","left_dp":10,"top_dp":100,"width_dp":120,"height_dp":48,"passes_48dp":true}],"views":[]}"""
            } else {
                """{"activity":"$activity","density":2.0,"screen_width_dp":412,"screen_height_dp":892,"touch_target_violations_count":0,"total_interactive_elements":0,"total_views_inspected":0,"interactive_elements":[],"views":[]}"""
            }

            DevServerClient.requestOverride = { _, method, path, _, body ->
                recordedCalls += "$method $path ${body.orEmpty()}"
                when {
                    method == "POST" && path == "/v1/scenario" -> {
                        val obj = body?.let { SafeJson.parseObjectOrNull(it) }
                        currentScenario = obj?.let { SafeJson.strOrNull(it["scenario"]) } ?: "row_a"
                        onDetail = false
                        LoopbackHttpReply(200, """{"ok":true}""")
                    }
                    method == "POST" && path == "/v1/clear-toggles" -> {
                        onDetail = false
                        LoopbackHttpReply(200, """{"ok":true}""")
                    }
                    method == "GET" && path.startsWith("/v1/status") -> {
                        val active = when {
                            currentScenario == "row_a" && onDetail -> "RowADetail"
                            currentScenario == "row_a" -> "RowAHome"
                            onDetail -> "RowBDetail"
                            else -> "RowBHome"
                        }
                        LoopbackHttpReply(200, """{"activeScreen":"$active","playbackState":"stopped"}""")
                    }
                    method == "GET" && path.startsWith("/v1/audit") -> {
                        val bodyJson = when {
                            currentScenario == "row_a" && !onDetail -> auditPayload("RowAHome", "btn_detail_a")
                            currentScenario == "row_a" && onDetail -> auditPayload("RowADetail", null)
                            currentScenario == "row_b" && !onDetail -> auditPayload("RowBHome", "btn_detail_b")
                            else -> auditPayload("RowBDetail", null)
                        }
                        LoopbackHttpReply(200, bodyJson)
                    }
                    method == "POST" && path == "/v1/act" -> {
                        val obj = body?.let { SafeJson.parseObjectOrNull(it) }
                        val target = obj?.let { SafeJson.strOrNull(it["target"]) }.orEmpty()
                        when {
                            target == "__back__" -> {
                                onDetail = false
                                LoopbackHttpReply(200, """{"ok":true}""")
                            }
                            currentScenario == "row_b" && regressRowB ->
                                LoopbackHttpReply(422, """{"error":"Element not found"}""")
                            else -> {
                                onDetail = true
                                LoopbackHttpReply(200, """{"ok":true}""")
                            }
                        }
                    }
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }

            val runner = DevServerAdbRunner(endpoint)
            assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.jefferyforbes.flowdebugger.CLEAR_TOGGLES")).exitCode)
            assertTrue(recordedCalls.any { it.startsWith("POST /v1/clear-toggles") })

            val baseOutPath = "$dir/matrix_base.json"
            val baseStdout = mutableListOf<String>()
            CliRuntime.stdoutWriterOverride = { baseStdout += it }
            val rcBase = CrawlCommand.runWithRunner(
                listOf("--matrix", matrixPath, "--t-way", "1", "--max-depth", "2", "--max-states", "8", "--delay", "0", "--format", "json", "-o", baseOutPath),
                null,
                "devserver.app",
                runner
            )
            assertEquals(0, rcBase)
            assertTrue(recordedCalls.any { it.contains("POST /v1/scenario") && it.contains("\"row_a\"") })
            assertTrue(recordedCalls.any { it.contains("POST /v1/scenario") && it.contains("\"row_b\"") })
            val baseJson = SafeJson.parseObjectOrNull(CompareFiles.read(baseOutPath)!!)!!
            assertEquals(4, SafeJson.intOrNull(baseJson["total_states_discovered"]))

            // Matching matrix crawl passes --assert-regressions with 4 unchanged screens
            val cleanChunks = mutableListOf<String>()
            CliRuntime.stdoutWriterOverride = { cleanChunks += it }
            val rcClean = CrawlCommand.runWithRunner(
                listOf("--matrix", matrixPath, "--t-way", "1", "--max-depth", "2", "--max-states", "8", "--delay", "0", "--baseline", baseOutPath, "--format", "json", "--assert-regressions"),
                null,
                "devserver.app",
                runner
            )
            assertEquals(0, rcClean)
            val cleanEnv = SafeJson.parseObjectOrNull(cleanChunks.joinToString("\n"))!!
            val cleanDiff = SafeJson.objOrNull(cleanEnv["baseline_diff"])!!
            assertEquals(4, SafeJson.intOrNull(cleanDiff["unchanged_screens_count"]))
            assertEquals(false, SafeJson.boolOrNull(cleanDiff["has_regressions"]))

            // Regress row_b's detail transition -> row_b detail becomes unreachable and assert-regressions exits 1
            regressRowB = true
            val regChunks = mutableListOf<String>()
            CliRuntime.stdoutWriterOverride = { regChunks += it }
            val rcReg = CrawlCommand.runWithRunner(
                listOf("--matrix", matrixPath, "--t-way", "1", "--max-depth", "2", "--max-states", "8", "--delay", "0", "--baseline", baseOutPath, "--format", "json", "--assert-regressions"),
                null,
                "devserver.app",
                runner
            )
            assertEquals(1, rcReg)
            val regEnv = SafeJson.parseObjectOrNull(regChunks.joinToString("\n"))!!
            val regDiff = SafeJson.objOrNull(regEnv["baseline_diff"])!!
            assertEquals(true, SafeJson.boolOrNull(regDiff["has_regressions"]))
            val unreachable = regDiff["unreachable_screens"]?.jsonArray.orEmpty()
            assertEquals(1, unreachable.size)
            assertEquals("RowBDetail", SafeJson.strOrNull(unreachable[0].jsonObject["activity"]))
        } finally {
            CliRuntime.stdoutWriterOverride = prevStdout
            CliRuntime.sleeperOverride = prevSleep
            PlatformFileSystem.deleteRecursively(dir)
        }
    }

    @Test
    fun `DevServerAdbRunner delegates host adb commands and reuses settled post-act screen snapshots`() {
        val delegated = mutableListOf<List<String>>()
        val fallback = object : AdbRunner {
            override fun run(args: List<String>): AdbResult {
                delegated += args
                return AdbResult(0, "ok:${args.joinToString(" ")}")
            }
        }
        val endpoint = DevServerClient.EndpointConfig(port = 51905, token = "tok-w2", platform = "android")
        var auditGets = 0
        DevServerClient.requestOverride = { _, method, path, _, _ ->
            when {
                method == "GET" && path.startsWith("/v1/status") ->
                    LoopbackHttpReply(200, """{"activeScreen":"Home"}""")
                method == "GET" && path.startsWith("/v1/audit") -> {
                    auditGets++
                    LoopbackHttpReply(
                        200,
                        """{"activity":"Home","density":2.0,"screen_width_dp":412,"screen_height_dp":892,"touch_target_violations_count":0,"total_interactive_elements":1,"total_views_inspected":1,"interactive_elements":[{"id":"btn_go","class":"Button","left_dp":10,"top_dp":100,"width_dp":120,"height_dp":48,"passes_48dp":true}],"views":[]}"""
                    )
                }
                method == "POST" && path == "/v1/act" -> {
                    LoopbackHttpReply(
                        200,
                        """{"dispatched":true,"step":"Crawl_btn_go","settled":true,"screen_changed":true,"previous_fingerprint":"a","current_fingerprint":"b","screen":{"screen_fingerprint":"b","activity":"Detail","density":2.0,"screen_width_dp":412,"screen_height_dp":892,"target_threshold_dp":48,"touch_target_violations_count":0,"layout_issues_count":0,"total_interactive_elements":0,"elements":[],"defects":[]}}"""
                    )
                }
                else -> LoopbackHttpReply(404, """{"error":"unexpected $path"}""")
            }
        }

        val runner = DevServerAdbRunner(endpoint, hostAdbFallback = fallback)
        assertEquals(0, runner.run(listOf("shell", "wm", "density", "420")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "monkey", "-p", "com.app", "1")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "input", "keyevent", "4")).exitCode)
        assertEquals(0, runner.run(listOf("pull", "/sdcard/x.png", "/tmp/x.png")).exitCode)
        assertEquals(4, delegated.size)

        val result = AutonomousCrawlerEngine.crawl(
            pkg = "com.app",
            config = CrawlCommandConfig(maxDepth = 1, maxStates = 2, delayMs = 0L),
            adb = runner
        )
        assertTrue(result.isSuccess)
        assertEquals(2, result.totalStatesDiscovered)
        // Initial audit + no second GET /v1/audit needed because POST /v1/act returned settled screen snapshot
        assertEquals(1, auditGets)
    }

    @Test
    fun `crawl command auto-discovers active Android package before checking DevServer adb forward`() {
        val prevStdout = CliRuntime.stdoutWriterOverride
        val prevSleep = CliRuntime.sleeperOverride
        val prevDriver = FlowDebuggerCli.driverModeOverride
        CliRuntime.sleeperOverride = {}
        FlowDebuggerCli.driverModeOverride = "auto"
        FlowDebuggerCli.hasResolvedDeviceSerial = false
        FlowDebuggerCli.resolvedDeviceSerialCache = null
        val stdout = mutableListOf<String>()
        CliRuntime.stdoutWriterOverride = { stdout += it }
        val tmpDir = PlatformFileSystem.createTempDir("fd_auto_pkg_")
        DevServerClient.androidForwardCacheDirOverride = "$tmpDir/fwd"
        DevServerClient.clearAndroidForwardCache()

        try {
            val adbCommands = mutableListOf<List<String>>()
            DevServerClient.adbCommandRunner = { argv ->
                adbCommands += argv
                when {
                    argv.contains("run-as") -> 0 to """{"port":45111,"token":"tok-auto","platform":"android"}"""
                    argv.contains("forward") && argv.contains("tcp:0") -> 0 to "55111"
                    else -> 0 to ""
                }
            }
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { argv, _ ->
                when {
                    argv.contains("devices") -> 0 to "List of devices attached\nemulator-5554\tdevice\n"
                    argv.contains("dumpsys") && argv.contains("window") ->
                        0 to "  mCurrentFocus=Window{123 u0 com.example.shop/com.example.shop.MainActivity}"
                    else -> 0 to ""
                }
            })
            DevServerClient.requestOverride = { port, method, path, _, _ ->
                when {
                    port == 55111 && method == "GET" && path == "/v1/status" ->
                        LoopbackHttpReply(200, """{"activeScreen":"ShopHome"}""")
                    port == 55111 && method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, """{"activity":"ShopHome","density":2.0,"screen_width_dp":412,"screen_height_dp":892,"touch_target_violations_count":0,"total_interactive_elements":0,"total_views_inspected":0,"interactive_elements":[],"views":[]}""")
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }

            val rc = FlowDebuggerCli.dispatchCommand(
                "crawl",
                device = null,
                targetPackage = null,
                commandArgs = listOf("--max-depth", "0", "--max-states", "1", "--format", "json")
            )
            assertEquals(0, rc)
            assertTrue(adbCommands.any { it.contains("run-as") && it.contains("com.example.shop") })
            assertTrue(stdout.joinToString("\n").contains("ShopHome"))
        } finally {
            DevServerClient.clearAndroidForwardCache()
            DevServerClient.androidForwardCacheDirOverride = null
            DevServerClient.adbCommandRunner = { args -> CliRuntime.captureProcess(args, mergeStderr = true) }
            FlowDebuggerCli.driverModeOverride = prevDriver
            FlowDebuggerCli.hasResolvedDeviceSerial = false
            FlowDebuggerCli.resolvedDeviceSerialCache = null
            CliRuntime.stdoutWriterOverride = prevStdout
            CliRuntime.sleeperOverride = prevSleep
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `MCP fd_capture supports iOS DevServer endpoints propagates HTTP errors and supports banners`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_mcp_ios_cap_")
        val prevProc = CliRuntime.processExecutorOverride
        val prevReq = DevServerClient.requestOverride
        try {
            val docsDir = "$tmpDir/Documents"
            assertTrue(PlatformFileSystem.mkdirs(docsDir))
            assertTrue(
                PlatformFileSystem.writeText(
                    "$docsDir/flow_debugger_devserver.json",
                    """{"port":49201,"token":"tok-ios","platform":"ios"}"""
                )
            )
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    if (argv.contains("get_app_container")) 0 to tmpDir else 0 to ""
                }
            )

            // 1. iOS DevServer endpoint succeeds through /v1/capture
            val outIos = "$tmpDir/ios_cap.png"
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                if (method == "GET" && path.startsWith("/v1/capture")) {
                    LoopbackHttpReply(200, """{"format":"png","mime_type":"image/png","data":"iVBORw0KGgo="}""")
                } else {
                    LoopbackHttpReply(200, "{}")
                }
            }
            val iosReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":70,"method":"tools/call","params":{"name":"fd_capture","arguments":{"driver":"devserver","package":"com.example.IosApp","output_path":"$outIos"}}}"""
            )!!
            val iosResp = FlowDebuggerMcpServer.handleJsonRpcRequest(iosReq, seq = 70)!!
            assertFalse(iosResp.contains("\"isError\":true"), "iOS DevServer capture should succeed: $iosResp")
            assertTrue(iosResp.contains("Captured png screenshot"))

            // 2. DevServer HTTP 501 propagates real server error instead of "No active DevServer endpoint found"
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                if (method == "GET" && path.startsWith("/v1/capture")) {
                    LoopbackHttpReply(501, """{"error":"No active iOS UIView"}""")
                } else {
                    LoopbackHttpReply(200, "{}")
                }
            }
            val errReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":71,"method":"tools/call","params":{"name":"fd_capture","arguments":{"driver":"devserver","package":"com.example.IosApp","output_path":"$tmpDir/err.png"}}}"""
            )!!
            val errResp = FlowDebuggerMcpServer.handleJsonRpcRequest(errReq, seq = 71)!!
            assertTrue(errResp.contains("\"isError\":true"))
            assertTrue(errResp.contains("HTTP 501"), "Expected real HTTP 501 error in: $errResp")
            assertFalse(errResp.contains("No active DevServer endpoint found"))

            // 3. Banner with driver="devserver" routes to CLI DevServer capture path instead of failing with missing endpoint
            val bannerReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":72,"method":"tools/call","params":{"name":"fd_capture","arguments":{"driver":"devserver","package":"com.example.IosApp","banner":"Title|Sub","output_path":"$tmpDir/banner.png"}}}"""
            )!!
            val bannerResp = FlowDebuggerMcpServer.handleJsonRpcRequest(bannerReq, seq = 72)!!
            assertFalse(bannerResp.contains("No active DevServer endpoint found"), "Banner capture should not report missing endpoint: $bannerResp")
        } finally {
            CliRuntime.processExecutorOverride = prevProc
            DevServerClient.requestOverride = prevReq
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `MCP batch fd_act and run_journey extract nested result screenshot_base64 as inline image`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_mcp_batch_img_")
        val prevProc = CliRuntime.processExecutorOverride
        val prevReq = DevServerClient.requestOverride
        try {
            val docsDir = "$tmpDir/Documents"
            assertTrue(PlatformFileSystem.mkdirs(docsDir))
            assertTrue(
                PlatformFileSystem.writeText(
                    "$docsDir/flow_debugger_devserver.json",
                    """{"port":49202,"token":"tok-batch","platform":"desktop"}"""
                )
            )
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    if (argv.contains("get_app_container")) 0 to tmpDir else 0 to ""
                }
            )
            val b64 = "iVBORw0KGgo="
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                if (method == "POST" && path == "/v1/act/batch") {
                    LoopbackHttpReply(
                        200,
                        """{"stepsExecuted":2,"allDispatched":true,"settled":true,"result":{"step_name":"TapNext","dispatched":true,"settled":true,"screenshot_base64":"$b64","screenshot_mime_type":"image/webp"}}"""
                    )
                } else {
                    LoopbackHttpReply(200, "{}")
                }
            }

            val actBatchReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":73,"method":"tools/call","params":{"name":"fd_act","arguments":{"driver":"devserver","package":"com.example.App","steps_json":"[{\"type\":\"tap\",\"target\":\"next\"}]","include_screenshot":true}}}"""
            )!!
            val actBatchResp = FlowDebuggerMcpServer.handleJsonRpcRequest(actBatchReq, seq = 73)!!
            assertTrue(actBatchResp.contains("\"type\":\"image\""), "Expected MCP image block in batch fd_act reply: $actBatchResp")
            assertTrue(actBatchResp.contains("\"mimeType\":\"image/webp\""))
            assertTrue(actBatchResp.contains("\"data\":\"$b64\""))
            assertTrue(actBatchResp.contains("screenshot_attached"))
            assertFalse(actBatchResp.contains("screenshot_base64"), "Base64 blob must be stripped from text payload")

            val journeyReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":74,"method":"tools/call","params":{"name":"run_journey","arguments":{"driver":"devserver","package":"com.example.App","steps":[{"type":"tap","target":"next"}],"include_screenshot":true}}}"""
            )!!
            val journeyResp = FlowDebuggerMcpServer.handleJsonRpcRequest(journeyReq, seq = 74)!!
            assertTrue(journeyResp.contains("\"type\":\"image\""), "Expected MCP image block in run_journey reply: $journeyResp")
            assertFalse(journeyResp.contains("screenshot_base64"))
        } finally {
            CliRuntime.processExecutorOverride = prevProc
            DevServerClient.requestOverride = prevReq
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `MCP fd_capture fails on invalid base64 and fd_env parses stringified booleans and fd_status uses simctl devserver directly`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_mcp_wave1_")
        val prevProc = CliRuntime.processExecutorOverride
        val prevReq = DevServerClient.requestOverride
        try {
            val docsDir = "$tmpDir/Documents"
            assertTrue(PlatformFileSystem.mkdirs(docsDir))
            assertTrue(
                PlatformFileSystem.writeText(
                    "$docsDir/flow_debugger_devserver.json",
                    """{"port":49203,"token":"tok-wave1","platform":"ios"}"""
                )
            )
            var simctlContainerCalls = 0
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    if (argv.contains("get_app_container")) {
                        simctlContainerCalls++
                        0 to tmpDir
                    } else {
                        0 to ""
                    }
                }
            )
            val seenCalls = mutableListOf<Triple<String, String, String?>>()
            DevServerClient.requestOverride = { _, method, path, _, body ->
                seenCalls += Triple(method, path, body)
                when {
                    path.startsWith("/v1/capture") -> LoopbackHttpReply(200, """{"format":"png","mime_type":"image/png","data":"!!!not-valid-base64!!!"}""")
                    method == "POST" && path == "/v1/env" -> LoopbackHttpReply(200, """{"dark_mode":true,"rtl":false}""")
                    method == "GET" && path == "/v1/status" -> LoopbackHttpReply(200, """{"activeScreen":"IosHome"}""")
                    else -> LoopbackHttpReply(200, "{}")
                }
            }

            // 1. Corrupted base64 in fd_capture must fail with isError=true and write no file
            val badCaptureOut = "$tmpDir/should_not_exist.png"
            val capReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":80,"method":"tools/call","params":{"name":"fd_capture","arguments":{"driver":"devserver","package":"com.example.IosApp","output_path":"$badCaptureOut"}}}"""
            )!!
            val capResp = FlowDebuggerMcpServer.handleJsonRpcRequest(capReq, seq = 80)!!
            assertTrue(capResp.contains("\"isError\":true"), "Corrupted base64 must return isError=true: $capResp")
            assertTrue(capResp.contains("invalid or empty base64"), "Expected explicit decode error: $capResp")
            assertFalse(PlatformFileSystem.exists(badCaptureOut), "Corrupted base64 must not create an output file")

            // 2. Stringified booleans in fd_env must trigger POST /v1/env with typed booleans
            val envReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":81,"method":"tools/call","params":{"name":"fd_env","arguments":{"driver":"devserver","package":"com.example.IosApp","dark_mode":"true","rtl":"false"}}}"""
            )!!
            val envResp = FlowDebuggerMcpServer.handleJsonRpcRequest(envReq, seq = 81)!!
            assertTrue(envResp.contains("\"isError\":false"), "Expected fd_env success: $envResp")
            val envCall = seenCalls.lastOrNull { it.second == "/v1/env" }
            assertNotNull(envCall, "Expected /v1/env request")
            assertEquals("POST", envCall.first, "Stringified dark_mode/rtl must invoke POST /v1/env, not GET")
            assertTrue(envCall.third.orEmpty().contains("\"dark_mode\":true"))
            assertTrue(envCall.third.orEmpty().contains("\"rtl\":false"))

            // 3. fd_status with driver="simctl" must call DevServer directly (single simctl container lookup, no CLI wrapper)
            simctlContainerCalls = 0
            val statusReq = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":82,"method":"tools/call","params":{"name":"fd_status","arguments":{"driver":"simctl","package":"com.example.IosApp"}}}"""
            )!!
            val statusResp = FlowDebuggerMcpServer.handleJsonRpcRequest(statusReq, seq = 82)!!
            assertTrue(statusResp.contains("\"isError\":false"), "Expected simctl fd_status success: $statusResp")
            assertTrue(statusResp.contains("IosHome"))
            assertEquals(1, simctlContainerCalls, "fd_status with driver=simctl should use resolved DevServer endpoint directly without a second CLI fallback resolution")
        } finally {
            CliRuntime.processExecutorOverride = prevProc
            DevServerClient.requestOverride = prevReq
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `MCP stdio rejects colon-prefixed non-JSON lines without hanging and sanitizes spillover tool names`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_mcp_stdio_guard_")
        val prevStdin = CliRuntime.stdinReaderOverride
        val prevStdinBytes = CliRuntime.stdinBytesReaderOverride
        val prevStdout = CliRuntime.stdoutWriterOverride
        val prevBaseDir = CliArtifactPaths.baseDirOverrideForTesting
        try {
            val artifactDir = "$tmpDir/artifacts"
            CliArtifactPaths.baseDirOverrideForTesting = artifactDir
            val lines = ArrayDeque(
                listOf(
                    "Error: unexpected diagnostic line",
                    """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
                )
            )
            val emitted = mutableListOf<String>()
            CliRuntime.stdinReaderOverride = { if (lines.isEmpty()) null else lines.removeFirst() }
            CliRuntime.stdinBytesReaderOverride = { ByteArray(0) }
            CliRuntime.stdoutWriterOverride = { out -> emitted += out.trim() }

            assertEquals(0, FlowDebuggerMcpServer.serve())
            assertEquals(2, emitted.size, "Expected parse error followed by ping response: $emitted")
            assertTrue(emitted[0].contains("-32700"), "Expected JSON-RPC -32700 parse error for non-JSON colon line: ${emitted[0]}")
            assertFalse(emitted[0].startsWith("Content-Length:"), "Newline-delimited error must not switch to Content-Length framing")
            assertTrue(emitted[1].contains("\"id\":1") && emitted[1].contains("\"result\":{}"), "Expected valid ping reply: ${emitted[1]}")

            val escapedTarget = "$tmpDir/escaped_7.txt"
            val largePayload = "X".repeat(5_000)
            val truncated = FlowDebuggerMcpServer.boundWithSpillover("../../escaped", 7, largePayload)
            assertFalse(PlatformFileSystem.exists(escapedTarget), "Unsanitized path traversal must never escape artifact baseDir")
            val expectedSafePath = "$artifactDir/.._.._escaped_7.txt"
            assertTrue(
                truncated.contains(artifactDir) && !truncated.contains("../"),
                "Spillover note must contain sanitized path under artifactDir: $truncated"
            )
            val files = CliRuntime.listRegularFiles(artifactDir)
            assertEquals(1, files.size, "Expected exactly one sanitized spillover file inside artifactDir: $files")
            assertFalse(expectedSafePath.contains("/../"))
        } finally {
            CliRuntime.stdinReaderOverride = prevStdin
            CliRuntime.stdinBytesReaderOverride = prevStdinBytes
            CliRuntime.stdoutWriterOverride = prevStdout
            CliArtifactPaths.baseDirOverrideForTesting = prevBaseDir
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `omitted package auto-discovers foreground android devserver and warm cache skips adb devices`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_auto_pkg_")
        val cacheDir = "$tmpDir/android-forwards"; val stdout = mutableListOf<String>()
        CliRuntime.stdoutWriterOverride = { stdout += it }
        DevServerClient.androidForwardCacheDirOverride = cacheDir
        DevServerClient.clearAndroidForwardCache()
        var adbDevicesCalls = 0; var runAsCalls = 0; var forwardCalls = 0; val monkeyCalls = mutableListOf<List<String>>()
        val handleAdb: (List<String>) -> Pair<Int, String> = { argv ->
            when {
                argv.contains("devices") -> { adbDevicesCalls++; 0 to "List of devices attached\nemulator-5554\tdevice\n" }
                argv.contains("dumpsys") -> 0 to "mCurrentFocus=Window{1 u0 com.example.fg/com.example.fg.Main}"
                argv.contains("run-as") && argv.contains("cat") -> { runAsCalls++; 0 to """{"port":45111,"token":"tok-fg","platform":"android"}""" }
                argv.contains("--list") -> 1 to ""
                argv.contains("tcp:0") -> { forwardCalls++; 0 to "52111\n" }
                argv.contains("monkey") -> { monkeyCalls += argv; 0 to "" }
                else -> 1 to ""
            }
        }
        CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { argv, _ -> handleAdb(argv) })
        DevServerClient.adbCommandRunner = handleAdb
        DevServerClient.requestOverride = { port, _, path, _, _ ->
            if (port != 52111) LoopbackHttpReply(-1, "", "wrong port")
            else when {
                path.startsWith("/v1/screen") -> LoopbackHttpReply(200, """{"activity":"FgMain"}""")
                path.startsWith("/v1/audit") -> LoopbackHttpReply(200, """{"schemaVersion":2,"activity":"FgMain","screenWidthDp":400,"screenHeightDp":800,"touchTargetViolations":0,"interactive_elements":[{"id":"b1","class":"Button","width_dp":100,"height_dp":48,"passes_48dp":true,"actions":["tap"]}],"layoutDefects":[]}""")
                path.startsWith("/v1/events") -> LoopbackHttpReply(200, """{"events":[]}""")
                else -> LoopbackHttpReply(200, """{"ok":true}""")
            }
        }
        try {
            val screenReq = SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"fd_screen","arguments":{"driver":"auto"}}}""")!!
            assertTrue(FlowDebuggerMcpServer.handleJsonRpcRequest(screenReq, 1)!!.contains("\"isError\":false"))
            assertTrue(adbDevicesCalls >= 1); assertEquals(1, runAsCalls); assertEquals(1, forwardCalls)
            val persisted = CliRuntime.listRegularFiles(cacheDir)
            assertEquals(1, persisted.size); assertTrue(CliRuntime.readFileBytes(persisted.single())!!.decodeToString().contains("\"port\":52111"))

            adbDevicesCalls = 0; runAsCalls = 0; forwardCalls = 0
            listOf(
                """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"fd_act","arguments":{"driver":"auto","step_json":"{\"type\":\"tap\",\"target\":\"ok\"}"}}}""",
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"fd_wait_for_idle","arguments":{"driver":"auto"}}}""",
                """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"fd_env","arguments":{"driver":"auto","dark_mode":true}}}""",
                """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"fd_events","arguments":{"driver":"auto"}}}"""
            ).forEachIndexed { idx, raw ->
                assertTrue(FlowDebuggerMcpServer.handleJsonRpcRequest(SafeJson.parseObjectOrNull(raw)!!, idx + 2)!!.contains("\"isError\":false"))
            }
            stdout.clear(); assertEquals(0, FlowDebuggerCli.dispatchCommand("audit", null, null, listOf("--json")))
            assertTrue(stdout.single().contains("FgMain"))
            stdout.clear(); assertEquals(0, FlowDebuggerCli.dispatchCommand("crawl", null, null, listOf("--max-states", "1", "--max-depth", "0", "--delay", "0", "--format", "json")))
            val crawlObj = SafeJson.parseObjectOrNull(stdout.single())!!
            assertTrue((SafeJson.intOrNull(crawlObj["total_states_discovered"]) ?: 0) >= 1)
            assertFalse(monkeyCalls.any { it.contains("devserver.app") })
            assertEquals(0, adbDevicesCalls, "Warm cache must skip adb devices")
            assertEquals(0, runAsCalls, "Warm cache must skip run-as"); assertEquals(0, forwardCalls, "Warm cache must skip adb forward")
        } finally { PlatformFileSystem.deleteRecursively(tmpDir) }
    }

    @Test
    fun `adb forward list reuses healthy port evicts stale port and android devserver fails closed without desktop fallback`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_fwd_reconcile_")
        val cacheDir = "$tmpDir/forwards"; val instancesDir = "$tmpDir/instances"
        DevServerClient.androidForwardCacheDirOverride = cacheDir; DevServerClient.desktopInstancesDirOverride = instancesDir
        DevServerClient.clearAndroidForwardCache(); DevServerClient.foregroundPackageResolver = { "com.example.reconcile" }
        var healthyPorts = setOf(52201, 45999); var tcp0Count = 0; val removedPorts = mutableListOf<String>()
        DevServerClient.requestOverride = { port, _, _, _, _ -> if (port in healthyPorts) LoopbackHttpReply(200, """{"ok":true}""") else LoopbackHttpReply(-1, "", "refused") }
        DevServerClient.adbCommandRunner = { argv ->
            when {
                argv.contains("run-as") -> 0 to """{"port":45200,"token":"tok-rec"}"""
                argv.contains("--list") -> 0 to "emulator-5554 tcp:52201 tcp:45200\n"
                argv.contains("--remove") -> { removedPorts += argv.last(); 0 to "" }
                argv.contains("tcp:0") -> { tcp0Count++; 0 to "52202\n" }
                else -> 1 to ""
            }
        }
        try {
            assertEquals(52201, DevServerClient.resolveFromAdbForward("emulator-5554", null)?.port)
            assertEquals(0, tcp0Count, "Healthy listed forward must be reused without adb forward tcp:0")
            DevServerClient.clearAndroidForwardCache(); healthyPorts = setOf(52202, 45999)
            assertEquals(52202, DevServerClient.resolveFromAdbForward("emulator-5554", null)?.port)
            assertEquals(1, tcp0Count); assertTrue(removedPorts.contains("tcp:52201"))
            CliRuntime.ensurePrivateDir(instancesDir)
            CliRuntime.writePrivateFileAtomic("$instancesDir/desktop.json", """{"port":45999,"token":"desk","platform":"desktop"}""".encodeToByteArray())
            assertEquals(45999, DevServerClient.resolveEndpoint(null, null, TargetConstraint.DESKTOP)?.port)
            DevServerClient.clearAndroidForwardCache(); DevServerClient.adbCommandRunner = { 1 to "" }
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { argv, _ -> if (argv.contains("devices")) 0 to "List of devices attached\nemulator-5554\tdevice\n" else 1 to "" })
            assertNull(CliDevServerBridge.tryResolveForSimctlOrDevServer("devserver", "emulator-5554", "com.example.missing"))
            assertNull(CliDevServerBridge.tryResolveForSimctlOrDevServer("devserver", null, "com.example.missing"))
            assertNull(DevServerClient.resolveEndpoint("emulator-5554", "com.example.missing"))
        } finally { PlatformFileSystem.deleteRecursively(tmpDir) }
    }
}
