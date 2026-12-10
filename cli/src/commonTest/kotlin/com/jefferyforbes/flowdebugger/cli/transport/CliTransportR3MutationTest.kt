package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationSpec
import com.jefferyforbes.flowdebugger.cli.capture.CaptureCommandOptions
import com.jefferyforbes.flowdebugger.cli.capture.CaptureHighlight
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlElement
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.ios.IosSimctlClient
import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.orion.nativeio.fs.PlatformFileSystem
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliTransportR3MutationTest {

    @AfterTest
    fun tearDown() {
        DevServerClient.requestOverride = null
        CliRuntime.processExecutorOverride = null
        CliRuntime.stdoutWriterOverride = null
        CliRuntime.sleeperOverride = null
        FlowDebuggerCli.driverModeOverride = AdbAuditClient.DRIVER_AUTO
    }

    private fun testEndpoint(platform: String = "desktop") =
        DevServerClient.EndpointConfig(port = 45799, token = "tok-r3", platform = platform)

    @Test
    fun `CliDevServerBridge handles HTTP failure validation stdout formatting and capture errors`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_bridge_r3_")
        val stdout = mutableListOf<String>()
        CliRuntime.stdoutWriterOverride = { stdout += it }
        CliRuntime.sleeperOverride = {}
        try {
            val endpoint = testEndpoint()

            assertEquals(0, CliDevServerBridge.checkReply("ok", LoopbackHttpReply(200, "ok")))
            assertEquals(1, CliDevServerBridge.checkReply("fail", LoopbackHttpReply(500, """{"e":1}""", "err")))
            assertEquals(1, CliDevServerBridge.checkReply("fail-body", LoopbackHttpReply(502, "  bad gateway ", "  ")))
            assertEquals(1, CliDevServerBridge.checkReply("fail-empty", LoopbackHttpReply(503, "   ", null)))

            val manifestPath = "$tmpDir/flows.json"
            CompareFiles.write(manifestPath, """{"flows":[]}""")
            DevServerClient.requestOverride = { _, _, path, _, _ ->
                when (path) {
                    "/v1/manifest" -> LoopbackHttpReply(500, "err")
                    "/v1/status" -> LoopbackHttpReply(500, "down")
                    "/v1/state-toggle" -> LoopbackHttpReply(500, "toggle-err")
                    "/v1/scenario" -> LoopbackHttpReply(500, "scenario-err")
                    "/v1/step" -> LoopbackHttpReply(500, "step-err")
                    "/v1/screen" -> LoopbackHttpReply(500, "screen-err")
                    "/v1/act" -> LoopbackHttpReply(500, "act-err")
                    else -> LoopbackHttpReply(500, "fail")
                }
            }
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { argv, _ ->
                if (argv.contains("get_app_container")) 0 to tmpDir else 0 to ""
            })
            val simDocs = "$tmpDir/Documents"
            PlatformFileSystem.mkdirs(simDocs)
            PlatformFileSystem.writeText("$simDocs/flow_debugger_devserver.json", """{"port":45799,"token":"tok-r3","platform":"ios"}""")

            assertEquals(1, CliDevServerBridge.pushManifest("booted", "com.r3", null))
            assertEquals(1, CliDevServerBridge.pushManifest("booted", "com.r3", "$tmpDir/missing.json"))
            assertEquals(1, CliDevServerBridge.pushManifest("booted", "com.r3", manifestPath))
            assertEquals(1, CliDevServerBridge.printStatus("booted", "com.r3", asJson = true))
            assertEquals(1, CliDevServerBridge.dispatchStateToggle(endpoint, emptyList()))
            assertEquals(1, CliDevServerBridge.dispatchStateToggle(endpoint, listOf("--key", "flag", "--value", "true")))
            assertEquals(1, CliDevServerBridge.dispatchScenario(endpoint, emptyList()))
            assertEquals(1, CliDevServerBridge.dispatchScenario(endpoint, listOf("login")))
            assertEquals(1, CliDevServerBridge.dispatchStep(endpoint, emptyList()))
            assertEquals(1, CliDevServerBridge.dispatchStep(endpoint, listOf("--step")))
            assertEquals(1, CliDevServerBridge.dispatchStep(endpoint, listOf("--step", """{"type":"tap"}""")))
            assertEquals(1, CliDevServerBridge.printScreen(endpoint, 48))
            assertEquals(1, CliDevServerBridge.actAndSettle(endpoint, """{"type":"tap"}"""))

            // Happy paths assert exact stdout and exit 0
            val capturedPayloads = mutableListOf<String?>()
            DevServerClient.requestOverride = { _, _, path, _, body ->
                capturedPayloads += "$path::$body"
                when {
                    path == "/v1/status" -> LoopbackHttpReply(200, """{"activeScreen":"Checkout","playbackState":"playing"}""")
                    path.startsWith("/v1/screen") -> LoopbackHttpReply(200, """{"activity":"Checkout"}""")
                    path == "/v1/act" -> LoopbackHttpReply(200, """{"ok":true,"settled":true}""")
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            stdout.clear()
            assertEquals(0, CliDevServerBridge.pushManifest("booted", "com.r3", manifestPath))
            assertTrue(stdout.single().contains("Successfully pushed manifest"))

            stdout.clear()
            assertEquals(0, CliDevServerBridge.printStatus("booted", "com.r3", asJson = true))
            assertTrue(stdout.single().contains("Checkout"))
            stdout.clear()
            assertEquals(0, CliDevServerBridge.printStatus("booted", "com.r3", asJson = false))
            assertTrue(stdout.any { it.contains("Checkout") })

            stdout.clear()
            assertEquals(0, CliDevServerBridge.dispatchStateToggle(endpoint, listOf("-k", "mode", "-v", "dark")))
            assertTrue(stdout.single().contains("State toggle applied"))
            stdout.clear()
            assertEquals(0, CliDevServerBridge.dispatchStateToggle(endpoint, listOf("--reset")))
            assertTrue(stdout.single().contains("State toggle applied"))

            stdout.clear()
            assertEquals(0, CliDevServerBridge.dispatchScenario(endpoint, listOf("--reset")))
            assertTrue(stdout.single().contains("Active scenario updated"))

            stdout.clear()
            assertEquals(0, CliDevServerBridge.dispatchStep(endpoint, listOf("--step", """{"type":"tap"}""")))
            assertTrue(stdout.single().contains("Step dispatched"))

            stdout.clear()
            assertEquals(0, CliDevServerBridge.printScreen(endpoint, 48))
            assertTrue(stdout.single().contains("Checkout"))

            stdout.clear()
            assertEquals(0, CliDevServerBridge.actAndSettle(endpoint, """{"type":"tap"}"""))
            assertTrue(stdout.single().contains("settled"))

            // Capture error cases: 500, missing data, invalid base64, unwritable output, invalid annotation target render
            val shotOut = "$tmpDir/shot.png"
            DevServerClient.requestOverride = { _, _, _, _, _ -> LoopbackHttpReply(500, "cap-err") }
            assertEquals(1, CliDevServerBridge.captureScreenshot(endpoint, CaptureCommandOptions(outputPath = shotOut)))

            DevServerClient.requestOverride = { _, _, _, _, _ -> LoopbackHttpReply(200, """{"no_data":true}""") }
            assertEquals(1, CliDevServerBridge.captureScreenshot(endpoint, CaptureCommandOptions(outputPath = shotOut)))

            DevServerClient.requestOverride = { _, _, _, _, _ -> LoopbackHttpReply(200, """{"data":"!!!not_base64!!!"}""") }
            assertEquals(1, CliDevServerBridge.captureScreenshot(endpoint, CaptureCommandOptions(outputPath = shotOut)))

            val tinyPngB64 = minimalValidPngBase64()
            DevServerClient.requestOverride = { _, _, path, _, _ ->
                if (path.startsWith("/v1/capture")) LoopbackHttpReply(200, """{"data":"$tinyPngB64"}""")
                else LoopbackHttpReply(200, """{"elements":[]}""")
            }
            PlatformFileSystem.mkdirs("$tmpDir/dir_as_target")
            assertEquals(1, CliDevServerBridge.captureScreenshot(endpoint, CaptureCommandOptions(outputPath = "$tmpDir/dir_as_target")))

            stdout.clear()
            assertEquals(
                0,
                CliDevServerBridge.captureScreenshot(
                    endpoint,
                    CaptureCommandOptions(
                        outputPath = shotOut,
                        annotationSpec = CaptureAnnotationSpec(highlights = listOf(CaptureHighlight(target = "btn_ok", box = null)))
                    )
                )
            )
            assertTrue(stdout.single().contains(shotOut))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `DevServerAdbRunner covers shell broadcast branches selector priority extra keys and boundaries`() {
        val calls = mutableListOf<Triple<String, String, String?>>()
        DevServerClient.requestOverride = { _, method, path, _, body ->
            calls += Triple(method, path, body)
            LoopbackHttpReply(200, """{"ok":true,"data":"${minimalValidPngBase64()}"}""")
        }
        val runner = DevServerAdbRunner(testEndpoint("android"), simctlDevice = "booted", useSimctlScreenshots = true)

        assertEquals(1, runner.run(emptyList()).exitCode)
        assertEquals(0, runner.run(listOf("unknown")).exitCode)
        assertEquals(0, runner.run(listOf("shell")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "getprop")).exitCode)
        assertEquals(0, runner.run(listOf("pull", "/tmp/a")).exitCode)

        // Overlay min_touch_target present vs omitted
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.pkg.TOUCH_BOUNDS_ON", "--ei", "min_touch_target", "36")).exitCode)
        assertTrue(calls.last().third!!.contains("\"min_touch\":36"))
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.pkg.LAYOUT_BOUNDS_OFF")).exitCode)
        assertTrue(calls.last().third!!.contains("\"bounds\":false"))

        // STATE_TOGGLE skipping reset key and matching --ez / --ei / --es
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.pkg.STATE_TOGGLE", "--es", "reset", "true", "--ez", "dark", "true")).exitCode)
        val toggleObj = SafeJson.parseObjectOrNull(calls.last().third!!)!!
        assertEquals("dark", toggleObj["key"]?.jsonPrimitive?.content)
        assertEquals("true", toggleObj["value"]?.jsonPrimitive?.content)

        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.pkg.STATE_TOGGLE", "--es", "reset", "true")).exitCode)
        assertNull(SafeJson.parseObjectOrNull(calls.last().third!!)?.get("key"))

        // ACTION state_toggle variants and preset branches
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.pkg.ACTION", "--es", "action", "state_toggle", "--ez", "reset", "true")).exitCode)
        assertEquals("true", SafeJson.parseObjectOrNull(calls.last().third!!)?.get("reset")?.jsonPrimitive?.content)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.pkg.ACTION", "--es", "action", "state_toggle")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.pkg.ACTION", "--es", "action", "state_toggle", "--es", "scenario", "flagOnly")).exitCode)
        assertEquals("flagOnly", SafeJson.parseObjectOrNull(calls.last().third!!)?.get("key")?.jsonPrimitive?.content)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.pkg.ACTION", "--es", "action", "state_toggle", "--es", "scenario", "k=v")).exitCode)
        assertEquals("v", SafeJson.parseObjectOrNull(calls.last().third!!)?.get("value")?.jsonPrimitive?.content)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.pkg.ACTION", "--es", "action", "load")).exitCode)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.pkg.ACTION", "--es", "action", "play", "--es", "preset", "p1")).exitCode)
        assertEquals("true", SafeJson.parseObjectOrNull(calls.last().third!!)?.get("play")?.jsonPrimitive?.content)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.pkg.SET_DELAY")).exitCode)
        assertEquals("3", SafeJson.parseObjectOrNull(calls.last().third!!)?.get("seconds")?.jsonPrimitive?.content)
        assertEquals(0, runner.run(listOf("shell", "am", "broadcast", "-a", "com.pkg.UNKNOWN_ACT")).exitCode)

        // Selector priority: testTag -> contentDesc -> text -> id (skipping blank values)
        val elTag = CrawlElement("id1", "Button", 0, 0, 10, 10, true, text = "t", contentDesc = "d", testTag = "tag1")
        val elDesc = CrawlElement("id2", "Button", 0, 0, 10, 10, true, text = "t", contentDesc = "d", testTag = "  ")
        val elText = CrawlElement("id3", "Button", 0, 0, 10, 10, true, text = "t", contentDesc = "", testTag = null)
        val elFallback = CrawlElement("id4", "Button", 0, 0, 10, 10, true, text = " ", contentDesc = null, testTag = null)

        runner.executeCrawlAction(elTag, null)
        assertEquals("tag1", SafeJson.parseObjectOrNull(calls.last().third!!)?.get("step")?.jsonObject?.get("selector")?.jsonObject?.get("test_tag")?.jsonPrimitive?.content)
        runner.executeCrawlAction(elDesc, null)
        assertEquals("d", SafeJson.parseObjectOrNull(calls.last().third!!)?.get("step")?.jsonObject?.get("selector")?.jsonObject?.get("content_desc")?.jsonPrimitive?.content)
        runner.executeCrawlAction(elText, "hello")
        assertEquals("t", SafeJson.parseObjectOrNull(calls.last().third!!)?.get("step")?.jsonObject?.get("selector")?.jsonObject?.get("text")?.jsonPrimitive?.content)
        runner.executeCrawlAction(elFallback, null)
        assertEquals("id4", SafeJson.parseObjectOrNull(calls.last().third!!)?.get("step")?.jsonObject?.get("selector")?.jsonObject?.get("test_tag")?.jsonPrimitive?.content)

        // DevServerClient boundary clamps on dispatchActJson, dispatchActBatchJson, dispatchOverlay
        calls.clear()
        DevServerClient.dispatchActJson(
            testEndpoint(),
            """{"type":"tap"}""",
            DevServerClient.ActOptions(timeoutMs = 49L, minQuietFrames = 0, minTouchTargetDp = 0, scale = 0.25f, format = "WEBP", quality = 10)
        )
        val act1 = SafeJson.parseObjectOrNull(calls.last().third!!)!!
        assertEquals("50", act1["timeout_ms"]?.jsonPrimitive?.content)
        assertEquals("1", act1["min_quiet_frames"]?.jsonPrimitive?.content)
        assertNull(act1["min_touch"])
        assertEquals("webp", act1["format"]?.jsonPrimitive?.content)
        assertEquals("10", act1["quality"]?.jsonPrimitive?.content)
        assertNotNull(act1["scale"])

        DevServerClient.dispatchActJson(
            testEndpoint(),
            """{"type":"tap"}""",
            DevServerClient.ActOptions(timeoutMs = 5000L, minQuietFrames = 9, minTouchTargetDp = 1, scale = 1.01f, format = "bmp", quality = 101)
        )
        val act2 = SafeJson.parseObjectOrNull(calls.last().third!!)!!
        assertEquals("3500", act2["timeout_ms"]?.jsonPrimitive?.content)
        assertEquals("5", act2["min_quiet_frames"]?.jsonPrimitive?.content)
        assertEquals("1", act2["min_touch"]?.jsonPrimitive?.content)
        assertNull(act2["scale"])
        assertNull(act2["format"])
        assertNull(act2["quality"])

        DevServerClient.dispatchActBatchJson(
            testEndpoint(),
            """[{"type":"tap"}]""",
            DevServerClient.ActBatchOptions(
                act = DevServerClient.ActOptions(timeoutMs = 1500L, minQuietFrames = 2, minTouchTargetDp = 48, scale = 1.0f, format = "PNG", quality = 100)
            )
        )
        val batchObj = SafeJson.parseObjectOrNull(calls.last().third!!)!!
        assertEquals("100", batchObj["quality"]?.jsonPrimitive?.content)
        assertEquals("png", batchObj["format"]?.jsonPrimitive?.content)
        assertEquals("48", batchObj["min_touch"]?.jsonPrimitive?.content)

        DevServerClient.dispatchOverlay(testEndpoint(), "both", enabled = false, minTouchTargetDp = 0)
        val ovObj = SafeJson.parseObjectOrNull(calls.last().third!!)!!
        assertEquals("false", ovObj["bounds"]?.jsonPrimitive?.content)
        assertEquals("false", ovObj["touch"]?.jsonPrimitive?.content)
        assertNull(ovObj["min_touch"])

        DevServerClient.dispatchOverlay(testEndpoint(), "touch", enabled = true, minTouchTargetDp = 48)
        assertEquals("48", SafeJson.parseObjectOrNull(calls.last().third!!)?.get("min_touch")?.jsonPrimitive?.content)
    }

    @Test
    fun `FlowDebuggerMcpServer handles fd_capture inline vs file fd_crawl flags fd_audit fd_overlay fd_dispatch_step and fd_scenario reset`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_mcp_r3_")
        CliRuntime.sleeperOverride = {}
        try {
            val simDocs = "$tmpDir/Documents"
            PlatformFileSystem.mkdirs(simDocs)
            PlatformFileSystem.writeText("$simDocs/flow_debugger_devserver.json", """{"port":45799,"token":"tok-r3","platform":"desktop"}""")
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { argv, _ ->
                if (argv.contains("get_app_container")) 0 to tmpDir else 0 to ""
            })
            val b64 = minimalValidPngBase64()
            val auditJson = """{"schemaVersion":2,"activity":"Home","density":1.0,"screenWidthDp":400,"screenHeightDp":800,"touchTargetViolations":0,"touch_target_violations_count":0,"total_interactive_elements":1,"total_views_inspected":1,"interactive_elements":[{"id":"b1","class":"Button","width_dp":100,"height_dp":48,"passes_48dp":true,"actions":["tap"]}],"layoutDefects":[]}"""
            val seenPaths = mutableListOf<String>()
            DevServerClient.requestOverride = { _, _, path, _, body ->
                seenPaths += "$path::$body"
                when {
                    path.startsWith("/v1/capture") -> LoopbackHttpReply(200, """{"data":"$b64","mime_type":"image/webp","format":"webp"}""")
                    path.startsWith("/v1/audit") -> LoopbackHttpReply(200, auditJson)
                    path == "/v1/status" -> LoopbackHttpReply(200, """{"activeScreen":"Home","playbackState":"idle"}""")
                    path == "/v1/step" -> LoopbackHttpReply(500, """{"error":"step failed"}""")
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }

            fun callTool(name: String, argsJson: String, seq: Int = 99): kotlinx.serialization.json.JsonObject {
                val req = SafeJson.parseObjectOrNull(
                    """{"jsonrpc":"2.0","id":$seq,"method":"tools/call","params":{"name":"$name","arguments":$argsJson}}"""
                )!!
                val respStr = FlowDebuggerMcpServer.handleJsonRpcRequest(req, seq)!!
                return SafeJson.parseObjectOrNull(respStr)!!["result"]!!.jsonObject
            }

            // fd_capture inline_image=true without output_path returns image block + omits file write
            val capInline = callTool("fd_capture", """{"driver":"devserver","package":"com.mcp","inline_image":"true","scale":"0.5","format":"webp","quality":"80"}""", 91)
            assertEquals(false, capInline["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(2, capInline["content"]!!.jsonArray.size)
            assertEquals("image", capInline["content"]!!.jsonArray[1].jsonObject["type"]?.jsonPrimitive?.content)
            assertEquals("image/webp", capInline["content"]!!.jsonArray[1].jsonObject["mimeType"]?.jsonPrimitive?.content)

            // fd_capture with explicit output_path writes file and omits inline image
            PlatformFileSystem.mkdirs("$tmpDir/sub")
            val explicitCapPath = "$tmpDir/sub/shot.webp"
            val capFile = callTool("fd_capture", """{"driver":"devserver","package":"com.mcp","output_path":"$explicitCapPath"}""", 92)
            assertTrue(CliRuntime.fileExists(explicitCapPath))
            assertEquals(1, capFile["content"]!!.jsonArray.size)

            // fd_capture with driver="devserver" and missing DevServer returns error
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { _, _ -> 1 to "" })
            val capMissing = callTool("fd_capture", """{"driver":"devserver","package":"com.missing"}""", 93)
            assertEquals(true, capMissing["isError"]?.jsonPrimitive?.booleanOrNull)

            // Restore DevServer discovery
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { argv, _ ->
                if (argv.contains("get_app_container")) 0 to tmpDir else 0 to ""
            })

            // fd_crawl with all optional parameters + summary_out + sarif_out + baseline
            val basePath = "$tmpDir/base.json"
            CompareFiles.write(basePath, """{"graph":{"nodes":{},"transitions":[]},"total_steps_executed":0,"total_states_discovered":0,"total_violations_count":0,"is_success":true}""")
            val sumOut = "$tmpDir/crawl_sum.md"
            val sarifOut = "$tmpDir/crawl.sarif"
            val crawlRes = callTool(
                "fd_crawl",
                """{"driver":"devserver","package":"com.mcp","max_states":"2","max_depth":"1","strength":"1","min_touch_target":"48","bundle_dir":"$tmpDir/b","baseline":"$basePath","format":"json","transition_retries":1,"summary_out":"$sumOut","sarif_out":"$sarifOut","assert_touch":"true","assert_regressions":true}""",
                94
            )
            assertEquals(false, crawlRes["isError"]?.jsonPrimitive?.booleanOrNull, crawlRes.toString())
            assertTrue(crawlRes["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("Crawl artifact saved"))
            assertTrue(CliRuntime.fileExists(sumOut))
            assertTrue(CliRuntime.fileExists(sarifOut))

            // fd_audit, fd_overlay defaults, fd_dispatch_step HTTP 500 error, fd_scenario reset
            val auditRes = callTool("fd_audit", """{"driver":"devserver","package":"com.mcp"}""", 95)
            assertEquals(false, auditRes["isError"]?.jsonPrimitive?.booleanOrNull)
            assertTrue(auditRes["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("Home"))

            val ovRes = callTool("fd_overlay", """{"driver":"devserver","package":"com.mcp"}""", 96)
            assertEquals(false, ovRes["isError"]?.jsonPrimitive?.booleanOrNull)

            val stepErr = callTool("fd_dispatch_step", """{"driver":"devserver","package":"com.mcp","step_json":"{}"}""", 97)
            assertEquals(true, stepErr["isError"]?.jsonPrimitive?.booleanOrNull)

            val scenReset = callTool("fd_scenario", """{"driver":"devserver","package":"com.mcp","scenario":"vip","reset":"true"}""", 98)
            assertEquals(false, scenReset["isError"]?.jsonPrimitive?.booleanOrNull)
            assertTrue(seenPaths.any { it.startsWith("/v1/scenario::") && it.contains("\"reset\":true") })

            // Verify unknown method returns -32601 and notification returns null
            val notif = FlowDebuggerMcpServer.handleJsonRpcRequest(SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")!!)
            assertNull(notif)
            val unknown = FlowDebuggerMcpServer.handleJsonRpcRequest(SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":7,"method":"unknown/m"}""")!!)!!
            assertTrue(unknown.contains("-32601"))

            // Missing tool name / unknown tool / tools/list
            val listResp = FlowDebuggerMcpServer.handleJsonRpcRequest(SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":8,"method":"tools/list"}""")!!)!!
            assertTrue(listResp.contains("fd_crawl"))
            val missingName = FlowDebuggerMcpServer.handleJsonRpcRequest(SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"arguments":{}}}""")!!)!!
            assertTrue(missingName.contains("\"isError\":true") && missingName.contains("Unknown MCP tool"))
            val unknownTool = callTool("fd_nonexistent", "{}", 10)
            assertEquals(true, unknownTool["isError"]?.jsonPrimitive?.booleanOrNull)
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
            CliRuntime.removeFile(".artifacts/flow-debugger/mcp_crawl_94.json")
            CliRuntime.removeFile(".artifacts/flow-debugger/mcp_audit_95.json")
        }
    }

    @Test
    @OptIn(ExperimentalEncodingApi::class)
    fun `FlowDebuggerMcpServer covers remaining tools truncation bounds error branches and capture fallback`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_mcp_extra_r3_")
        CliRuntime.sleeperOverride = {}
        try {
            val simDocs = "$tmpDir/Documents"
            PlatformFileSystem.mkdirs(simDocs)
            PlatformFileSystem.writeText("$simDocs/flow_debugger_devserver.json", """{"port":45799,"token":"tok-r3","platform":"desktop"}""")
            val b64 = minimalValidPngBase64()
            val hugeBody = "x".repeat(4200)
            var devCaptureStatus = 200
            var devStatusCode = 200
            var auditJsonPayload = """{"activity":"Home","touch_target_violations_count":0,"layout_issues_count":0,"interactive_elements":[],"defects":[]}"""
            val requests = mutableListOf<String>()
            DevServerClient.requestOverride = { _, _, path, _, body ->
                requests += "$path::$body"
                when {
                    path.startsWith("/v1/screen") -> LoopbackHttpReply(200, """{"huge":"$hugeBody"}""")
                    path.startsWith("/v1/waitForIdle") -> LoopbackHttpReply(200, """{"idle":true}""")
                    path == "/v1/wait" -> LoopbackHttpReply(200, """{"matched":true,"elapsed_ms":12,"screenshot_base64":"$b64","screenshot_mime_type":"image/png"}""")
                    path == "/v1/act/batch" -> LoopbackHttpReply(200, """{"ok":true}""")
                    path == "/v1/act" -> LoopbackHttpReply(200, """{"settled":true}""")
                    path.startsWith("/v1/playback/") || path == "/v1/preset" || path == "/v1/delay" || path == "/v1/faults" ->
                        LoopbackHttpReply(200, """{"ok":true,"offline_mode":true}""")
                    path.startsWith("/v1/audit") -> LoopbackHttpReply(200, auditJsonPayload)
                    path == "/v1/status" -> LoopbackHttpReply(devStatusCode, """{"activeScreen":"Cart"}""", if (devStatusCode >= 500) "down" else null)
                    path.startsWith("/v1/capture") -> LoopbackHttpReply(devCaptureStatus, """{"data":"$b64","mime_type":"image/png","format":"png"}""", if (devCaptureStatus >= 500) "cap-down" else null)
                    else -> LoopbackHttpReply(404, """{"error":"unexpected path $path"}""")
                }
            }
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { argv, _ ->
                when {
                    argv.contains("get_app_container") -> 0 to tmpDir
                    argv.contains("devices") -> 0 to "List of devices attached\n"
                    argv.contains("screenshot") || argv.contains("screencap") -> {
                        val outPath = argv.lastOrNull()
                        if (outPath != null && outPath.endsWith(".png")) {
                            PlatformFileSystem.writeBytes(outPath, Base64.decode(minimalValidPngBase64()))
                        }
                        0 to ""
                    }
                    else -> 0 to ""
                }
            })

            fun callTool(name: String, argsJson: String, seq: Int = 200): kotlinx.serialization.json.JsonObject {
                val req = SafeJson.parseObjectOrNull(
                    """{"jsonrpc":"2.0","id":$seq,"method":"tools/call","params":{"name":"$name","arguments":$argsJson}}"""
                )!!
                val respStr = FlowDebuggerMcpServer.handleJsonRpcRequest(req, seq)!!
                return SafeJson.parseObjectOrNull(respStr)!!["result"]!!.jsonObject
            }

            // fd_screen, observe_screen (truncates > 4096), fd_wait_for_idle, run_journey, assert_invariants
            val scr = callTool("fd_screen", """{"driver":"devserver","package":"com.mcp","min_touch_target":"44","interactive_only":"true"}""", 201)
            assertEquals(false, scr["isError"]?.jsonPrimitive?.booleanOrNull)
            assertTrue(requests.any { it.startsWith("/v1/screen?min_touch=44&interactive_only=true") })

            val obs = callTool("observe_screen", """{"driver":"devserver","package":"com.mcp"}""", 202)
            assertEquals(false, obs["isError"]?.jsonPrimitive?.booleanOrNull)
            val obsText = obs["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            assertTrue(obsText.contains("Truncated 4083 chars"))
            assertTrue(PlatformFileSystem.readText(".artifacts/flow-debugger/observe_screen_202.txt")?.contains("truncated to 4KB") == true)

            val idle = callTool("fd_wait_for_idle", """{"driver":"devserver","package":"com.mcp","timeout_ms":"500","min_quiet_frames":"3"}""", 203)
            assertEquals(false, idle["isError"]?.jsonPrimitive?.booleanOrNull)
            assertTrue(requests.any { it.startsWith("/v1/waitForIdle?timeoutMs=500&minQuietFrames=3") })

            val waitCond = callTool("fd_wait_for_idle", """{"driver":"devserver","package":"com.mcp","text":"Checkout","include_screenshot":true}""", 2031)
            assertEquals(false, waitCond["isError"]?.jsonPrimitive?.booleanOrNull)
            assertTrue(requests.any { it.startsWith("/v1/wait::") })
            assertEquals(2, waitCond["content"]!!.jsonArray.size)
            assertEquals("image", waitCond["content"]!!.jsonArray[1].jsonObject["type"]!!.jsonPrimitive.content)

            val jrnMissing = callTool("run_journey", """{"driver":"devserver","package":"com.mcp"}""", 204)
            assertEquals(true, jrnMissing["isError"]?.jsonPrimitive?.booleanOrNull)
            val jrnOk = callTool("run_journey", """{"driver":"devserver","package":"com.mcp","steps":[{"type":"tap"}],"stop_on_failure":"false"}""", 205)
            assertEquals(false, jrnOk["isError"]?.jsonPrimitive?.booleanOrNull)
            val jrnStringSteps = callTool("run_journey", """{"driver":"devserver","package":"com.mcp","steps":"[{\"ref\":\"e1\"}]"}""", 2051)
            assertEquals(false, jrnStringSteps["isError"]?.jsonPrimitive?.booleanOrNull)

            val invPass = callTool("assert_invariants", """{"driver":"devserver","package":"com.mcp"}""", 206)
            assertEquals(false, invPass["isError"]?.jsonPrimitive?.booleanOrNull)
            assertTrue(invPass["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("\"passed\":true"))

            auditJsonPayload = """{"activity":"Home","touch_target_violations_count":1,"layout_issues_count":0,"interactive_elements":[{"id":"btn_sm","passes_48dp":false}],"defects":[]}"""
            val invFail = callTool("assert_invariants", """{"driver":"devserver","package":"com.mcp"}""", 2061)
            assertEquals(true, invFail["isError"]?.jsonPrimitive?.booleanOrNull)
            assertTrue(invFail["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("\"passed\":false"))

            // fd_act single + ref + batch + missing
            assertEquals(true, callTool("fd_act", """{"driver":"devserver","package":"com.mcp"}""", 207)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(false, callTool("fd_act", """{"driver":"devserver","package":"com.mcp","ref":"e1","action":"tap"}""", 2071)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(false, callTool("fd_act", """{"driver":"devserver","package":"com.mcp","step_json":"{\"type\":\"tap\"}","diff_only":"true"}""", 208)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(false, callTool("fd_act", """{"driver":"devserver","package":"com.mcp","steps_json":"[{\"type\":\"tap\"}]","stop_on_failure":"false","settle_between_steps":"false"}""", 209)["isError"]?.jsonPrimitive?.booleanOrNull)

            // fd_playback branches
            assertEquals(true, callTool("fd_playback", """{"driver":"devserver","package":"com.mcp"}""", 210)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(false, callTool("fd_playback", """{"driver":"devserver","package":"com.mcp","action":"play"}""", 211)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, callTool("fd_playback", """{"driver":"devserver","package":"com.mcp","action":"preset"}""", 212)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(false, callTool("fd_playback", """{"driver":"devserver","package":"com.mcp","action":"preset","preset_id":"hero"}""", 213)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, callTool("fd_playback", """{"driver":"devserver","package":"com.mcp","action":"delay"}""", 214)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(false, callTool("fd_playback", """{"driver":"devserver","package":"com.mcp","action":"delay","delay_seconds":"2"}""", 215)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, callTool("fd_playback", """{"driver":"devserver","package":"com.mcp","action":"bogus"}""", 216)["isError"]?.jsonPrimitive?.booleanOrNull)

            // fd_scenario missing key value / empty + fault injection via fd_scenario
            assertEquals(true, callTool("fd_scenario", """{"driver":"devserver","package":"com.mcp","key":"k"}""", 217)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, callTool("fd_scenario", """{"driver":"devserver","package":"com.mcp"}""", 218)["isError"]?.jsonPrimitive?.booleanOrNull)
            val faultScenario = callTool("fd_scenario", """{"driver":"devserver","package":"com.mcp","offline":true,"clock_offset_ms":5000}""", 2181)
            assertEquals(false, faultScenario["isError"]?.jsonPrimitive?.booleanOrNull)
            assertTrue(requests.any { it.startsWith("/v1/faults::") && it.contains("\"offline_mode\":true") })

            // fd_status HTTP 500 -> isError=true
            devStatusCode = 500
            assertEquals(true, callTool("fd_status", """{"driver":"devserver","package":"com.mcp"}""", 219)["isError"]?.jsonPrimitive?.booleanOrNull)
            devStatusCode = 200

            // fd_capture with driver="devserver" + banner routes cleanly through CLI DevServer capture + inline encode
            val capDevBanner = callTool("fd_capture", """{"driver":"devserver","package":"com.mcp","banner":"Hdr","inline_image":"true"}""", 219)
            assertEquals(false, capDevBanner["isError"]?.jsonPrimitive?.booleanOrNull, capDevBanner.toString())
            assertEquals("image", capDevBanner["content"]!!.jsonArray[1].jsonObject["type"]?.jsonPrimitive?.content)
            val capBanner = callTool("fd_capture", """{"driver":"simctl","package":"com.mcp","banner":"Hdr","inline_image":"true"}""", 220)
            assertEquals(false, capBanner["isError"]?.jsonPrimitive?.booleanOrNull, capBanner.toString())
            assertEquals("image", capBanner["content"]!!.jsonArray[1].jsonObject["type"]?.jsonPrimitive?.content)

            // fd_capture with driver="auto" when DevServer returns 500 falls back to CLI path
            devCaptureStatus = 500
            val capAutoFallback = callTool("fd_capture", """{"driver":"auto","package":"com.mcp","output_path":"$tmpDir/auto_fallback.png"}""", 221)
            assertEquals(true, capAutoFallback["isError"]?.jsonPrimitive?.booleanOrNull) // desktop DevServer fail + no adb devices -> error or simctl

            // Missing DevServer for explicit devserver driver
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { _, _ -> 1 to "" })
            assertEquals(true, callTool("fd_screen", """{"driver":"devserver","package":"com.missing"}""", 222)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, callTool("fd_wait_for_idle", """{"driver":"devserver","package":"com.missing"}""", 223)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, callTool("fd_run_journey", """{"driver":"devserver","package":"com.missing","steps":[]}""", 224)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, callTool("fd_act", """{"driver":"devserver","package":"com.missing","step_json":"{}"}""", 225)["isError"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, callTool("fd_capture", """{"driver":"devserver","package":"com.missing"}""", 226)["isError"]?.jsonPrimitive?.booleanOrNull)
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
            CliRuntime.removeFile(".artifacts/flow-debugger/fd_screen_201.txt")
            CliRuntime.removeFile(".artifacts/flow-debugger/observe_screen_202.txt")
            CliRuntime.removeFile(".artifacts/flow-debugger/assert_invariants_206.txt")
            CliRuntime.removeFile(".artifacts/flow-debugger/mcp_audit_206.json")
            CliRuntime.removeFile(".artifacts/flow-debugger/mcp_audit_2061.json")
            CliRuntime.removeFile(".artifacts/flow-debugger/mcp_capture_219.png")
            CliRuntime.removeFile(".artifacts/flow-debugger/mcp_capture_220.png")
        }
    }

    @Test
    @OptIn(ExperimentalEncodingApi::class)
    fun `CliDevServerBridge auto ADB detection and IosSimctlClient URL and capture paths kill remaining transport mutations`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_ios_r3_")
        val stdout = mutableListOf<String>()
        CliRuntime.stdoutWriterOverride = { stdout += it }
        CliRuntime.sleeperOverride = {}
        try {
            val simDocs = "$tmpDir/Documents"
            PlatformFileSystem.mkdirs(simDocs)
            PlatformFileSystem.writeText("$simDocs/flow_debugger_devserver.json", """{"port":45799,"token":"tok-r3","platform":"desktop"}""")
            CompareFiles.write("$simDocs/flow_debugger_audit.json", """{"activity":"IosHome","elements":[]}""")

            // 1. tryResolveForSimctlOrDevServer("auto", ...): adb devices exit!=0, header-only, offline -> skips adb run-as; online -> invokes adb run-as
            val adbCmds = mutableListOf<List<String>>()
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { argv, _ ->
                adbCmds += argv
                when {
                    argv.contains("devices") -> 1 to "adb error"
                    else -> 1 to ""
                }
            })
            CliDevServerBridge.tryResolveForSimctlOrDevServer("auto", null, "com.app")
            assertFalse(adbCmds.any { it.contains("run-as") })

            adbCmds.clear()
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { argv, _ ->
                adbCmds += argv
                when {
                    argv.contains("devices") -> 0 to "List of devices attached\nemu-1\toffline\n"
                    else -> 1 to ""
                }
            })
            CliDevServerBridge.tryResolveForSimctlOrDevServer("auto", null, "com.app")
            assertFalse(adbCmds.any { it.contains("run-as") })

            adbCmds.clear()
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { argv, _ ->
                adbCmds += argv
                when {
                    argv.contains("devices") -> 0 to "emu-header-line\tdevice\n   \n"
                    else -> 1 to ""
                }
            })
            CliDevServerBridge.tryResolveForSimctlOrDevServer("auto", null, "com.app")
            assertFalse(adbCmds.any { it.contains("run-as") })

            adbCmds.clear()
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { argv, _ ->
                adbCmds += argv
                when {
                    argv.contains("devices") -> 0 to "List of devices attached\nemu-1\tdevice\n"
                    else -> 1 to ""
                }
            })
            assertNull(CliDevServerBridge.tryResolveForSimctlOrDevServer("auto", null, "com.app"))
            assertTrue(adbCmds.any { it.contains("run-as") })

            // 2. IosSimctlClient percentEncode, target, data container, fetchAuditJson, commands, captureAndAnnotate
            assertEquals("abcXYZ019-_.~", IosSimctlClient.percentEncode("abcXYZ019-_.~"))
            assertEquals("hello%20world%2F%C3%A9", IosSimctlClient.percentEncode("hello world/é"))
            assertEquals("booted", IosSimctlClient.resolveSimulatorTarget("   "))
            assertEquals("SIM-1", IosSimctlClient.resolveSimulatorTarget(" SIM-1 "))

            val openUrls = mutableListOf<String>()
            var failOpenUrl = false
            var failContainer = false
            var failScreenshot = false
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { argv, _ ->
                when {
                    argv.contains("openurl") -> {
                        openUrls += argv.last()
                        if (failOpenUrl) 1 to "open failed" else 0 to ""
                    }
                    argv.contains("get_app_container") -> {
                        if (failContainer) 1 to "no app" else 0 to "\n  $tmpDir/ \n"
                    }
                    argv.contains("screenshot") -> {
                        if (failScreenshot) 1 to "shot failed" else {
                            PlatformFileSystem.writeBytes(argv.last(), Base64.decode(minimalValidPngBase64()))
                            0 to ""
                        }
                    }
                    else -> 0 to ""
                }
            })

            assertEquals("$tmpDir/", IosSimctlClient.resolveDataContainer(null, "com.ios"))
            assertTrue(IosSimctlClient.fetchAuditJson(null, "com.ios", 0)?.contains("IosHome") == true)
            assertTrue(openUrls.any { it.contains("min_touch=1") })

            assertEquals(0, IosSimctlClient.dispatchSimpleCommand(null, "clear-toggles"))
            assertTrue(openUrls.last().endsWith("clear_toggles"))
            assertEquals(1, IosSimctlClient.dispatchSimpleCommand(null, "unknown-cmd"))
            assertEquals(0, IosSimctlClient.dispatchOverlay(null, "bounds", true))
            assertTrue(openUrls.last().endsWith("bounds=true"))
            assertEquals(0, IosSimctlClient.dispatchOverlay(null, "touch", false))
            assertTrue(openUrls.last().endsWith("touch=false"))
            assertEquals(0, IosSimctlClient.dispatchOverlay(null, "both", true))
            assertTrue(openUrls.last().endsWith("bounds=true&touch=true"))
            assertEquals(0, IosSimctlClient.dispatchPreset(null, "a b", autoPlay = true))
            assertTrue(openUrls.last().contains("id=a%20b&play=true"))
            assertEquals(0, IosSimctlClient.dispatchDelay(null, 3))
            assertTrue(openUrls.last().endsWith("seconds=3"))

            // Failure paths
            failContainer = true
            assertNull(IosSimctlClient.resolveDataContainer(null, "com.ios"))
            assertNull(IosSimctlClient.fetchAuditJson(null, "com.ios", 48))
            failContainer = false

            failOpenUrl = true
            assertNull(IosSimctlClient.fetchAuditJson(null, "com.ios", 48))
            assertEquals(1, IosSimctlClient.dispatchSimpleCommand(null, "play"))
            assertEquals(1, IosSimctlClient.dispatchOverlay(null, "bounds", true))
            assertEquals(1, IosSimctlClient.dispatchPreset(null, "p", false))
            assertEquals(1, IosSimctlClient.dispatchDelay(null, 1))
            failOpenUrl = false

            val outShot = "$tmpDir/ios_shot.png"
            openUrls.clear()
            assertEquals(
                0,
                IosSimctlClient.captureAndAnnotate(
                    null,
                    "com.ios",
                    CaptureCommandOptions(
                        outputPath = outShot,
                        enableBoundsOverlay = true,
                        enableTouchOverlay = true,
                        keepOverlays = false,
                        minTouchTargetDp = 44,
                        annotationSpec = CaptureAnnotationSpec(highlights = listOf(CaptureHighlight(target = "btn", box = null)))
                    )
                )
            )
            assertTrue(openUrls.last().endsWith("bounds=false&touch=false"))
            assertTrue(stdout.last().contains(outShot))

            failScreenshot = true
            assertEquals(1, IosSimctlClient.captureAndAnnotate(null, "com.ios", CaptureCommandOptions(outputPath = outShot)))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun minimalValidPngBase64(): String {
        // 1x1 RGBA PNG
        val bytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
            0x89.toByte(), 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
            0x54, 0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00,
            0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, 0xB4.toByte(), 0x00,
            0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(),
            0x42, 0x60, 0x82.toByte()
        )
        return Base64.encode(bytes)
    }
}
