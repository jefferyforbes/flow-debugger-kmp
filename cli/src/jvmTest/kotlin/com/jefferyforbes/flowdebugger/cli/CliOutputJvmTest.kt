package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.compare.CompareCommand
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.compare.compose.StreamVerifier
import com.jefferyforbes.flowdebugger.cli.platform.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.platform.CliArtifactPaths
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlCommand
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlElement
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlReportFormatter
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlResult
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlStateGraph
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlStateNode
import com.jefferyforbes.flowdebugger.cli.ffmpeg.DrawGraph
import com.jefferyforbes.flowdebugger.cli.ffmpeg.FfmpegImage
import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import com.orion.nativeio.fs.PlatformFileSystem
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliOutputJvmTest {

    private var testArtifactDir: String? = null

    @BeforeTest
    fun setUpTest() {
        resetOverrides()
        val dir = PlatformFileSystem.createTempDir("cli_jvm_artifacts_")
        testArtifactDir = dir
        CliArtifactPaths.baseDirOverrideForTesting = dir
    }

    @AfterTest
    fun resetOverrides() {
        FlowDebuggerCli.auditClientOverride = null
        FlowDebuggerCli.hasResolvedDeviceSerial = false
        FlowDebuggerCli.resolvedDeviceSerialCache = null
        CliRuntime.processExecutorOverride = null
        CliRuntime.sleeperOverride = null
        ArgvProcess.executorOverride = null
        ToolLocator.ffmpegOverride = null
        ToolLocator.ffprobeOverride = null
        ToolLocator.drawtextOverride = null
        DevServerClient.requestOverride = null
        DevServerClient.androidForwardCacheDirOverride = null
        CliRuntime.stdinReaderOverride = null
        CliRuntime.stdinBytesReaderOverride = null
        CliRuntime.stdoutWriterOverride = null
        FlowDebuggerCli.driverModeOverride = AdbAuditClient.DRIVER_AUTO
        DrawGraph.resetWarningForTest()
        CliArtifactPaths.baseDirOverrideForTesting = null
        testArtifactDir?.let { PlatformFileSystem.deleteRecursively(it) }
        testArtifactDir = null
    }

    private fun captureStdio(block: () -> Unit): Pair<String, String> {
        val origOut = System.out
        val origErr = System.err
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        System.setOut(PrintStream(outBuf, true, Charsets.UTF_8))
        System.setErr(PrintStream(errBuf, true, Charsets.UTF_8))
        try {
            block()
        } finally {
            System.setOut(origOut)
            System.setErr(origErr)
        }
        return outBuf.toString(Charsets.UTF_8) to errBuf.toString(Charsets.UTF_8)
    }

    @Test
    fun `FlowDebuggerCli prints usage errors reports and status messages across stdout and stderr`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_jvm_stdio_")
        try {
            val occupiedDir = "$tmpDir/occupied_dir"
            CompareFiles.mkdirs(occupiedDir)
            val manifest = "$tmpDir/flows.json"
            CompareFiles.write(manifest, """{"presets":[]}""")

            var statusJson: String? = """{"activeScreen":"Basket","isOpen":false,"playbackState":"STOPPED"}"""
            var auditJson: String? = """
                {
                  "activity": "BasketActivity",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 915,
                  "total_views_inspected": 4,
                  "total_interactive_elements": 1,
                  "target_threshold_dp": 48,
                  "touch_target_violations_count": 1,
                  "interactive_elements": [
                    {"id": "btn_small", "class": "Button", "width_dp": 30, "height_dp": 30, "passes_48dp": false, "deficit_dp": {"width_deficit": 18, "height_deficit": 18}, "suggested_remediation": "Pad to 48dp"}
                  ]
                }
            """.trimIndent()
            var failBroadcast = false
            val fakeAdb = FakeAdbRunner { args ->
                val joined = args.joinToString(" ")
                when {
                    failBroadcast && joined.contains("am broadcast") -> AdbResult(1, "broadcast_err")
                    joined.contains("FLOW_DEBUGGER_STATUS:I") ->
                        if (statusJson != null) AdbResult(0, "I/FLOW_DEBUGGER_STATUS: $statusJson") else AdbResult(1, "")
                    joined.contains("cat files/layout_audit.json") ->
                        if (auditJson != null) AdbResult(0, auditJson!!) else AdbResult(1, "")
                    else -> AdbResult(0, "")
                }
            }
            FlowDebuggerCli.auditClientOverride = { AdbAuditClient(fakeAdb, sleepFn = {}) }

            var push1Exit = 0
            var push2Exit = 0
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    if (argv.contains("push") && argv.last().contains("flows_com.example.app.json")) push1Exit to "p1err"
                    else if (argv.contains("push")) push2Exit to "p2err"
                    else 0 to ""
                }
            )

            // Unknown command & stray flag print stderr + usage without invoking ADB
            val callsBefore = fakeAdb.callCount
            val (unknownOut, unknownErr) = captureStdio {
                assertEquals(1, FlowDebuggerCli.dispatchCommand("unknown_op", null, "com.example.app", emptyList()))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", null, "com.example.app", listOf("-s", "emu-2")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("play", null, "bad;pkg", emptyList()))
                assertEquals(callsBefore, fakeAdb.callCount)
                assertEquals(1, FlowDebuggerCli.dispatchCommand("play", null, null, emptyList()))
            }
            val idleAdb = FakeAdbRunner()
            FlowDebuggerCli.auditClientOverride = { AdbAuditClient(idleAdb, sleepFn = {}) }
            assertEquals(1, FlowDebuggerCli.dispatchCommand("play", null, "bad;pkg", emptyList()))
            assertEquals(0, idleAdb.callCount)
            FlowDebuggerCli.auditClientOverride = { AdbAuditClient(fakeAdb, sleepFn = {}) }
            assertTrue(unknownOut.contains("Usage: flow_debugger"))
            assertTrue(unknownErr.contains("Unknown command 'unknown_op'"))
            assertTrue(unknownErr.contains("Global option '-s' must be placed before 'audit'"))
            assertTrue(unknownErr.contains("Invalid Android package name 'bad;pkg'"))
            assertTrue(unknownErr.contains("Unable to detect active application package"))

            // Audit human report (violations > 0, violations == 0, json, write fail, malformed, missing)
            val savedAuditPath = "$tmpDir/saved_human_audit.json"
            val (auditOut, auditErr) = captureStdio {
                assertEquals(0, FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", listOf("-o", savedAuditPath)))
                assertEquals(0, FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", listOf("--json")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", listOf("-o", occupiedDir)))
                auditJson = """{"activity":"DefectScreen","touch_target_violations_count":0,"layout_issues_count":1,"audit_source":"uiautomator","defects":[{"type":"overlap","element_id":"btn_x","bounds_dp":{"left":0,"top":0,"right":50,"bottom":50,"width":50,"height":50},"message":"Overlaps btn_y"}],"interactive_elements":[]}"""
                assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", listOf("--assert-defects")))
                auditJson = """{"activity":"CleanScreen","touch_target_violations_count":0,"interactive_elements":[]}"""
                assertEquals(0, FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", emptyList()))
                assertEquals(1, FlowDebuggerCli.processAuditJson("{broken", FlowDebuggerCli.AuditCommandConfig(asJson = false, outputPath = null, assertTouch = false)))
                auditJson = null
                assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", emptyList()))
            }
            assertTrue(auditOut.contains("[DEFECT:overlap] btn_x: Overlaps btn_y"))
            assertTrue(auditOut.contains("================================================================================"))
            assertTrue(auditOut.contains("SCREEN LAYOUT AUDIT: BasketActivity"))
            assertTrue(auditOut.contains("Density: 2.0x | Screen: 412x915 dp | Target: 48x48 dp"))
            assertTrue(auditOut.contains("Total Views Inspected:       4"))
            assertTrue(auditOut.contains("Interactive Elements Found:  1"))
            assertTrue(auditOut.contains("\u001B[91m1\u001B[0m"))
            assertTrue(auditOut.contains("\u001B[92m0\u001B[0m"))
            assertTrue(auditOut.contains("--------------------------------------------------------------------------------"))
            assertTrue(auditOut.contains("VIOLATING TOUCH TARGETS"))
            assertTrue(auditOut.contains(" [FAIL] ID: btn_small (Button)"))
            assertTrue(auditOut.contains("        Dimensions: 30x30 dp  |  Deficit: W=18dp, H=18dp"))
            assertTrue(auditOut.contains("        Remediation: Pad to 48dp\n--------------------------------------------------------------------------------"))
            assertTrue(auditOut.contains("[+] Audit JSON saved to: $savedAuditPath"))
            assertTrue(auditOut.contains("All interactive components satisfy the 48x48dp minimum touch target boundary!\n--------------------------------------------------------------------------------"))
            assertTrue(auditOut.contains("\"activity\": \"BasketActivity\""))
            assertTrue(auditOut.contains("\n    \"activity\": \"BasketActivity\""))
            assertTrue(auditErr.contains("Failed to write audit JSON"))
            assertTrue(auditErr.contains("Malformed audit JSON"))
            assertTrue(auditErr.contains("Failed to retrieve layout audit JSON"))

            // Status human, json, fallback null json & human
            lateinit var statusOnlyJson: String
            lateinit var rawStatusAlone: String
            val (statusOut, _) = captureStdio {
                assertEquals(0, FlowDebuggerCli.dispatchCommand("status", "emu-1", "com.example.app", emptyList()))
                statusOnlyJson = captureStdio {
                    assertEquals(0, FlowDebuggerCli.dispatchCommand("status", "emu-1", "com.example.app", listOf("--json")))
                }.first
                rawStatusAlone = captureStdio {
                    FlowDebuggerCli.printHumanStatusReport("com.example.app", "raw-non-json")
                }.first
                statusJson = null
                assertEquals(0, FlowDebuggerCli.dispatchCommand("status", "emu-1", "com.example.app", emptyList()))
                assertEquals(0, FlowDebuggerCli.dispatchCommand("status", "emu-1", "com.example.app", listOf("--json")))
            }
            assertEquals("""{"activeScreen":"Basket","isOpen":false,"playbackState":"STOPPED"}""", statusOnlyJson.trim())
            assertTrue(
                rawStatusAlone.trimEnd().startsWith(
                    "================================================================================\n" +
                        " FLOW DEBUGGER STATUS: com.example.app\n" +
                        "================================================================================\n" +
                        "raw-non-json\n" +
                        "================================================================================"
                )
            )
            assertTrue(statusOut.contains("Active Screen:          Basket"))
            assertTrue(statusOut.contains("did not report flow debugger state"))
            assertTrue(statusOut.contains(""""status": "running""""))

            // Push errors, secondary warning, success
            val (pushOut, pushErr) = captureStdio {
                assertEquals(1, FlowDebuggerCli.dispatchCommand("push", "emu-1", "com.example.app", emptyList()))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("push", "emu-1", "com.example.app", listOf("$tmpDir/none.json")))
                push1Exit = 1
                assertEquals(1, FlowDebuggerCli.dispatchCommand("push", "emu-1", "com.example.app", listOf(manifest)))
                push1Exit = 0
                push2Exit = 1
                assertEquals(0, FlowDebuggerCli.dispatchCommand("push", "emu-1", "com.example.app", listOf(manifest)))
            }
            assertTrue(pushOut.contains("Successfully pushed manifest"))
            assertTrue(pushErr.contains("Missing manifest file path"))
            assertTrue(pushErr.contains("Unable to read file"))
            assertTrue(pushErr.contains("Failed to push manifest"))
            assertTrue(pushErr.contains("Secondary push to"))

            // Playback, overlay, delay, preset, state-toggle, scenario, dispatch-step, clear-toggles stdio
            val (cmdOut, cmdErr) = captureStdio {
                for (c in listOf("play", "pause", "stop", "next", "prev", "toggle")) {
                    assertEquals(0, FlowDebuggerCli.dispatchCommand(c, "emu-1", "com.example.app", emptyList()))
                }
                assertEquals(0, FlowDebuggerCli.dispatchCommand("overlay", "emu-1", "com.example.app", listOf("on")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("overlay", "emu-1", "com.example.app", listOf("bad")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("overlay", "emu-1", "com.example.app", listOf("on", "-t", "bad")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("overlay", "emu-1", "com.example.app", listOf("on", "-t")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("overlay", "emu-1", "com.example.app", listOf("on", "-P", "bad")))
                assertEquals(0, FlowDebuggerCli.dispatchCommand("delay", "emu-1", "com.example.app", listOf("4")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("delay", "emu-1", "com.example.app", listOf("0")))
                assertEquals(0, FlowDebuggerCli.dispatchCommand("preset", "emu-1", "com.example.app", listOf("p1")))
                assertEquals(0, FlowDebuggerCli.dispatchCommand("preset", "emu-1", "com.example.app", listOf("p1", "--play")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("preset", "emu-1", "com.example.app", emptyList()))
                assertEquals(0, FlowDebuggerCli.dispatchCommand("state-toggle", "emu-1", "com.example.app", listOf("k", "true")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("state-toggle", "emu-1", "com.example.app", emptyList()))
                assertEquals(0, FlowDebuggerCli.dispatchCommand("scenario", "emu-1", "com.example.app", listOf("s1")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("scenario", "emu-1", "com.example.app", emptyList()))
                assertEquals(0, FlowDebuggerCli.dispatchCommand("dispatch-step", "emu-1", "com.example.app", listOf("""{"type":"TAP"}""")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("dispatch-step", "emu-1", "com.example.app", emptyList()))
                assertEquals(0, FlowDebuggerCli.dispatchCommand("clear-toggles", "emu-1", "com.example.app", emptyList()))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", listOf("-o")))
            }
            assertTrue(cmdOut.contains("Playback started"))
            assertTrue(cmdOut.contains("Playback paused"))
            assertTrue(cmdOut.contains("Overlay 'all' set to 'on'"))
            assertTrue(cmdOut.contains("Playback delay set to 4s"))
            assertTrue(cmdOut.contains("Loaded preset 'p1' for com.example.app."))
            assertTrue(cmdOut.contains("Loaded preset 'p1' and started playback"))
            assertTrue(cmdOut.contains("State toggle applied"))
            assertTrue(cmdOut.contains("Active scenario updated"))
            assertTrue(cmdOut.contains("Step dispatched"))
            assertTrue(cmdOut.contains("State toggles and scenario cleared"))
            assertTrue(cmdErr.contains("Invalid overlay state"))
            assertTrue(cmdErr.contains("Invalid overlay type"))
            assertTrue(cmdErr.contains("Missing overlay type"))
            assertTrue(cmdErr.contains("Invalid or missing delay value"))
            assertTrue(cmdErr.contains("Missing preset ID"))
            assertTrue(cmdErr.contains("Missing key/value for state toggle"))
            assertTrue(cmdErr.contains("Missing scenario ID"))
            assertTrue(cmdErr.contains("Missing step payload"))
            assertTrue(cmdErr.contains("Missing output file path"))

            val (failOut, failErr) = captureStdio {
                failBroadcast = true
                assertEquals(1, FlowDebuggerCli.dispatchCommand("clear-toggles", "emu-1", "com.example.app", emptyList()))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("delay", "emu-1", "com.example.app", listOf("4")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("preset", "emu-1", "com.example.app", listOf("p1")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("state-toggle", "emu-1", "com.example.app", listOf("k", "true")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("scenario", "emu-1", "com.example.app", listOf("s1")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("dispatch-step", "emu-1", "com.example.app", listOf("""{"type":"TAP"}""")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("overlay", "emu-1", "com.example.app", listOf("on")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("overlay", "emu-1", "com.example.app", listOf("on", "--min-touch-target", "0")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("push", "emu-1", "com.example.app", listOf(manifest)))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", listOf("--min-touch-target", "0")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", listOf("-P", "bogus")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("capture", "emu-1", "com.example.app", listOf("--min-touch-target", "0")))
                assertEquals(1, FlowDebuggerCli.dispatchCommand("crawl", "emu-1", "com.example.app", listOf("--unknown")))
                failBroadcast = false
            }
            assertEquals("", failOut)
            assertTrue(failErr.contains("Broadcast 'CLEAR_TOGGLES'"))
            assertTrue(failErr.contains("Broadcast 'SET_DELAY'"))
            assertEquals(3, failErr.split("Invalid minimum touch target").size - 1)
            assertTrue(failErr.contains("Unknown option '--unknown' for crawl"))

            // Capture stdout/stderr diagnostics (custom touch dp, screencap error, annotation render error)
            var capExit = 0
            val capOutPng = "$tmpDir/cap_ok.png"
            val missingAnnotPng = "$tmpDir/cap_missing.png"
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    when {
                        argv.contains("screencap") -> capExit to "caperr"
                        else -> 0 to ""
                    }
                }
            )
            val (capOut, capErr) = captureStdio {
                assertEquals(0, FlowDebuggerCli.dispatchCommand("capture", "emu-1", "com.example.app", listOf("-o", capOutPng, "--touch", "--min-touch-target", "40")))
                capExit = 5
                assertEquals(1, FlowDebuggerCli.dispatchCommand("capture", "emu-1", "com.example.app", listOf("-o", capOutPng)))
                capExit = 0
                ToolLocator.ffmpegOverride = ""
                assertEquals(1, FlowDebuggerCli.dispatchCommand("capture", "emu-1", "com.example.app", listOf("-o", missingAnnotPng, "-b", "BannerTitle")))
                ToolLocator.ffmpegOverride = null
            }
            assertTrue(capOut.contains("[+] Annotated layout screenshot captured: $capOutPng"))
            assertTrue(capErr.contains("Error capturing screenshot (status: 5)"))
            assertTrue(capErr.contains("Error rendering custom annotations onto $missingAnnotPng"))

            // Capture overlay failure warning + FLAG_SECURE stderr + logcat/brace recovery edge cases
            val overlayWarnAdb = FakeAdbRunner { args ->
                val joined = args.joinToString(" ")
                when {
                    joined.contains("LAYOUT_BOUNDS_ON") -> AdbResult(1, "bcast err")
                    joined.contains("uiautomator") -> AdbResult(1, "ERROR: FLAG_SECURE set")
                    else -> AdbResult(0, "")
                }
            }
            FlowDebuggerCli.auditClientOverride = {
                AdbAuditClient(overlayWarnAdb, driverMode = AdbAuditClient.DRIVER_UIAUTOMATOR, allowLogcatFallback = false)
            }
            val (_, secAndOverlayErr) = captureStdio {
                assertEquals(2, FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", emptyList()))
                assertEquals(0, FlowDebuggerCli.dispatchCommand("capture", "emu-1", "com.example.app", listOf("-o", capOutPng, "--keep-pull-tab")))
            }
            assertTrue(secAndOverlayErr.contains("[-] Blocked:"))
            assertTrue(secAndOverlayErr.contains("Warning: Capture overlay broadcast failed for com.example.app"))
            assertEquals(1, overlayWarnAdb.calls.count { args -> args.any { it.contains("LAYOUT_BOUNDS_ON") } })
            assertEquals(0, overlayWarnAdb.calls.count { args -> args.any { it.contains("SUPPRESS_UI") } })
            FlowDebuggerCli.auditClientOverride = { AdbAuditClient(fakeAdb, sleepFn = {}) }

            val escRecovered = CliPlatformUtils.extractBalancedJsonObjectsRecoveringPrefix(
                "{\"k\":\"v\\\\\"}{\"m\":2}\n{\"open\":1"
            )
            assertEquals(listOf("""{"k":"v\\"}""", """{"m":2}"""), escRecovered)
            val parsedLog = CliPlatformUtils.parseLogcatAuditOutput(
                "01-01 12:00:00.000  100  100 I FLOW_DEBUGGER_AUDIT: {\"a\":\n" +
                    "01-01 12:00:00.001  100  100 I OTHER: skip me\n" +
                    "  still_indented\n" +
                    "01-01 12:00:00.002  100  100 I FLOW_DEBUGGER_AUDIT: {\"ok\":1}"
            )
            assertEquals("""{"ok":1}""", parsedLog)

            // --driver=... and --allow-logcat-fallback + escaped JSON brace recovery
            val drvParsed = CliPlatformUtils.parseGlobalCliArgs(listOf("--driver=uiautomator", "--allow-logcat-fallback", "status"))
            assertEquals("uiautomator", drvParsed.driver)
            assertEquals(true, drvParsed.allowLogcatFallback)
            val missingDrv = CliPlatformUtils.parseGlobalCliArgs(listOf("--driver"))
            assertTrue(missingDrv.error != null)
            val recovered = CliPlatformUtils.extractBalancedJsonObjectsRecoveringPrefix(
                "{\"a\":\"hi \\\"q\\\"\"}\n{ \"trunc\": 1\n{not_json\n{\"b\":2}"
            )
            assertEquals(2, recovered.size)
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `CrawlCommand CompareCommand and StreamVerifier print expected stdout and stderr diagnostics`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_jvm_crawl_cmp_")
        try {
            val matrixFile = "$tmpDir/matrix.json"
            CompareFiles.write(matrixFile, """{"parameters":[{"name":"ui_mode","values":["light"]}]}""")
            val occupiedDir = "$tmpDir/occupied_dir"
            CompareFiles.mkdirs(occupiedDir)
            val auditOk = """{"activity":"Home","density":1.0,"screen_width_dp":400,"screen_height_dp":800,"touch_target_violations_count":0,"interactive_elements":[]}"""
            val auditFail = """{"activity":"Home","density":1.0,"screen_width_dp":400,"screen_height_dp":800,"touch_target_violations_count":2,"interactive_elements":[]}"""
            val fakeAdb = FakeAdbRunner(responses = mapOf("files/layout_audit.json" to AdbResult(0, auditOk)))
            val failAdb = FakeAdbRunner(responses = mapOf("files/layout_audit.json" to AdbResult(0, auditFail)))

            val savedCrawlPath = "$tmpDir/nested_crawl/graph.json"
            val (crawlOut, crawlErr) = captureStdio {
                assertEquals(1, CrawlCommand.runWithRunner(listOf("--t-way", "9"), null, "com.example.app", fakeAdb))
                assertEquals(1, CrawlCommand.runWithRunner(emptyList(), null, null, fakeAdb))
                assertEquals(1, CrawlCommand.runWithRunner(emptyList(), null, "bad;pkg", fakeAdb))
                assertEquals(1, CrawlCommand.runWithRunner(listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--matrix", matrixFile, "-o", occupiedDir), null, "com.example.app", fakeAdb))
                assertEquals(0, CrawlCommand.runWithRunner(listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "-o", savedCrawlPath), null, "com.example.app", fakeAdb))
                assertEquals(1, CrawlCommand.runWithRunner(listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--assert-touch"), null, "com.example.app", failAdb))
            }
            assertTrue(crawlOut.contains("AUTONOMOUS UI SEMANTICS CRAWLER: com.example.app"))
            assertTrue(crawlOut.contains("Max States: 1 | Strength: 3-way | Delay: 0ms"))
            assertTrue(crawlOut.contains("Variation Matrix: $matrixFile"))
            assertTrue(crawlOut.contains("States Discovered:"))
            assertTrue(crawlOut.contains("Total Actions Executed:"))
            assertTrue(crawlOut.contains("\u001B[92m0\u001B[0m"))
            assertTrue(crawlOut.contains("\u001B[91m2\u001B[0m"))
            assertTrue(crawlOut.contains("[+] Crawl state graph saved to: $savedCrawlPath"))
            assertTrue(crawlOut.contains("DISCOVERED STATE DIAGRAM:"))
            assertTrue(File(savedCrawlPath).exists())
            assertTrue(crawlErr.contains("Could not detect target package"))
            assertTrue(crawlErr.contains("Failed to write crawl graph"))
            assertTrue(crawlErr.contains("Found 2 touch target violations"))

            val envMatrixFile = "$tmpDir/env_matrix.json"
            CompareFiles.write(
                envMatrixFile,
                """{"parameters":[{"name":"font_scale","values":["0.49","0.5","2.0","2.01"]},{"name":"night_mode","values":["bogus","auto"]},{"name":"scenario","values":["s1"]},{"name":"custom_key","values":["v1"]}]}"""
            )
            val envWarnAdb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("font_scale 2.0") -> AdbResult(1, "settings err")
                    cmd.contains("SCENARIO") || cmd.contains("ACTION") -> AdbResult(1, "bcast err")
                    cmd.contains("files/layout_audit.json") -> AdbResult(0, auditOk)
                    else -> AdbResult(0, "")
                }
            }
            val (_, envErr) = captureStdio {
                assertEquals(
                    0,
                    CrawlCommand.runWithRunner(
                        listOf("--max-depth", "0", "--max-states", "10", "--delay", "0", "--t-way", "1", "--matrix", envMatrixFile),
                        null,
                        "com.example.app",
                        envWarnAdb
                    )
                )
            }
            assertTrue(envErr.contains("Invalid/failed font_scale=0.49"))
            assertTrue(envErr.contains("Invalid/failed font_scale=2.0"))
            assertTrue(envErr.contains("Invalid/failed font_scale=2.01"))
            assertFalse(envErr.contains("Invalid/failed font_scale=0.5"))
            assertTrue(envErr.contains("Invalid/failed night_mode=bogus"))
            assertFalse(envErr.contains("Invalid/failed night_mode=auto"))
            assertTrue(envErr.contains("Scenario broadcast failed (s1)"))
            assertTrue(envErr.contains("State toggle broadcast failed (custom_key=v1)"))

            // Tap & scroll failure diagnostics logged cleanly via logWarn
            val failActionAudit = """{"activity":"WarnAct","density":1.0,"screen_width_dp":400,"screen_height_dp":800,"touch_target_violations_count":0,"interactive_elements":[{"id":"btn_fail","class":"Button","width_dp":80,"height_dp":48,"passes_48dp":true,"bounds_dp":{"left":10,"top":10,"width":80,"height":48}},{"id":"sc_fail","class":"ScrollView","width_dp":200,"height_dp":1,"passes_48dp":true,"actions":["ScrollBy"],"bounds_dp":{"left":10,"top":100,"width":200,"height":1}}],"views":[]}"""
            val actionFailAdb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("files/layout_audit.json") -> AdbResult(0, failActionAudit)
                    cmd.contains("input tap") -> AdbResult(2, "tap err")
                    cmd.contains("input swipe") -> AdbResult(3, "swipe err")
                    else -> AdbResult(0, "")
                }
            }
            val (_, actionWarnErr) = captureStdio {
                assertEquals(
                    0,
                    CrawlCommand.runWithRunner(listOf("--max-depth", "2", "--max-states", "4", "--delay", "0"), null, "com.example.app", actionFailAdb)
                )
            }
            assertTrue(actionWarnErr.contains("Tap failed (exit=2) on 'btn_fail'"))
            assertTrue(actionWarnErr.contains("Scroll swipe failed (exit=3) on 'sc_fail'"))

            val (cmpOut, _) = captureStdio {
                assertEquals(0, CompareCommand.run(emptyList(), null))
                assertEquals(1, CompareCommand.run(listOf("render"), null))
                assertEquals(1, CompareCommand.run(listOf("render", "-c", "$tmpDir/missing.json"), null))
                assertEquals(1, CompareCommand.run(listOf("record", "-s"), null))
                assertEquals(1, CompareCommand.run(listOf("record", "--min-touch-target", "0"), null))
                assertEquals(1, CompareCommand.run(listOf("record", "-P", "bogus"), null))
                assertEquals(1, CompareCommand.run(listOf("record", "--bad"), null))
                assertEquals(1, CompareCommand.run(listOf("bogus", "-c", "x.json"), null))
                assertEquals(1, CompareCommand.run(listOf("record", "extra", "-c", "x.json"), null))
            }
            assertTrue(cmpOut.contains("Usage: flow_debugger compare"))
            assertTrue(cmpOut.contains("Missing subcommand or --config"))
            assertTrue(cmpOut.contains("compare failed:"))
            assertTrue(cmpOut.contains("Missing device serial after '-s'."))
            assertTrue(cmpOut.contains("Invalid minimum touch target dp '0'."))
            assertTrue(cmpOut.contains("Unknown platform 'bogus'."))
            assertTrue(cmpOut.contains("Unknown compare option '--bad'."))
            assertTrue(cmpOut.contains("Unknown compare subcommand 'bogus'."))
            assertTrue(cmpOut.contains("Unexpected positional argument 'extra'."))

            ToolLocator.ffprobeOverride = ""
            val (svOut, _) = captureStdio {
                assertFalse(StreamVerifier.verify("x.mp4", 2.0))
                ToolLocator.ffprobeOverride = "/fake/ffprobe"
                var probeOut = "width=1920\nheight=1080\nnb_read_frames=100\nduration=4.0"
                var probeCode = 0
                ArgvProcess.executorOverride = FakeProcessExecutor(
                    onCapture = { _, _ -> probeCode to probeOut }
                )
                assertTrue(StreamVerifier.verify("ok.mp4", 4.0))
                probeCode = 1
                assertFalse(StreamVerifier.verify("fail.mp4", 4.0))
                probeCode = 0
                probeOut = "width=1920\nheight=1080\nnb_read_frames=100"
                assertFalse(StreamVerifier.verify("nodur.mp4", 4.0))
                probeOut = "width=1920\nheight=1080\nduration=4.0"
                assertFalse(StreamVerifier.verify("nofrm.mp4", 4.0))
            }
            assertTrue(svOut.contains("[-] ffprobe not found"))
            assertTrue(svOut.contains("verify: duration=4.0 (expected 4.0) resolution=1920x1080 nb_frames=100"))
            assertTrue(svOut.contains("[-] ffprobe failed"))
            assertTrue(svOut.contains("[-] missing duration"))
            assertTrue(svOut.contains("[-] missing nb_frames"))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `CliRuntime jvm exercises real ProcessBuilder execution file helpers and sleep`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_jvm_runtime_")
        try {
            val outFile = "$tmpDir/stdout.txt"
            assertEquals(0, CliRuntime.runProcess(listOf("sh", "-c", "echo hello_jvm"), stdoutFile = outFile, mergeStderr = false))
            assertTrue(File(outFile).readText().contains("hello_jvm"))
            assertEquals(7, CliRuntime.runProcess(listOf("sh", "-c", "exit 7"), stdoutFile = null, mergeStderr = true))
            assertEquals(127, CliRuntime.runProcess(listOf("nonexistent_cmd_flow_debugger_xyz")))

            val (capOk, capOut) = CliRuntime.captureProcess(listOf("sh", "-c", "echo std_out; echo std_err >&2"), mergeStderr = true)
            assertEquals(0, capOk)
            assertTrue(capOut.contains("std_out"))
            assertTrue(capOut.contains("std_err"))

            val (capNoErrCode, capNoErrOut) = CliRuntime.captureProcess(listOf("sh", "-c", "echo only_out; echo hidden_err >&2"), mergeStderr = false)
            assertEquals(0, capNoErrCode)
            assertTrue(capNoErrOut.contains("only_out"))
            assertFalse(capNoErrOut.contains("hidden_err"))
            assertEquals(127 to "", CliRuntime.captureProcess(listOf("nonexistent_cmd_flow_debugger_xyz")))

            val handle = CliRuntime.spawnProcess(listOf("sh", "-c", "exit 3"), stdoutFile = null, mergeStderr = false)
            assertTrue(handle >= 1)
            assertEquals(3, CliRuntime.awaitProcess(handle))
            assertEquals(-1, CliRuntime.awaitProcess(-1))
            assertEquals(-1, CliRuntime.awaitProcess(999999))
            assertEquals(-1, CliRuntime.spawnProcess(listOf("nonexistent_cmd_flow_debugger_xyz")))

            // File/Dir helpers
            assertFalse(CliRuntime.isExecutable(outFile))
            assertFalse(CliRuntime.isExecutable(tmpDir))
            assertTrue(CliRuntime.readFileBytes(outFile)!!.decodeToString().contains("hello_jvm"))
            assertNull(CliRuntime.readFileBytes(tmpDir))
            assertNull(CliRuntime.readFileBytes("$tmpDir/missing"))

            val subDir = "$tmpDir/sub"
            PlatformFileSystem.mkdirs(subDir)
            val nestedFile = "$subDir/a.txt"
            CompareFiles.write(nestedFile, "x")
            assertFalse(CliRuntime.removeDir(outFile))
            assertFalse(CliRuntime.removeDir(subDir))
            assertTrue(CliRuntime.removeFile(nestedFile))
            assertFalse(CliRuntime.removeFile(nestedFile))
            assertTrue(CliRuntime.removeDir(subDir))
            assertFalse(CliRuntime.renameFile("$tmpDir/missing", "$tmpDir/dst"))

            assertTrue(CliRuntime.processId() > 0)
            CliRuntime.sleepMs(0L)
            CliRuntime.sleepMs(1L)
            assertTrue(CliRuntime.hostOs != HostOs.WINDOWS || System.getProperty("os.name").lowercase().contains("win"))
            assertEquals(".", CliPlatformUtils.resolveParentDir(""))
            assertEquals(".", CliPlatformUtils.resolveParentDir("file.txt"))
            assertEquals("/", CliPlatformUtils.resolveParentDir("/rootfile", HostOs.MACOSX))
            assertEquals("a", CliPlatformUtils.resolveParentDir("a//b", HostOs.MACOSX))
            assertEquals("C:\\dir", CliPlatformUtils.resolveParentDir("C:\\dir\\\\file.txt", HostOs.WINDOWS))

            val realTarget = "$tmpDir/real_jvm.txt"
            val symlinkOut = "$tmpDir/link_jvm.txt"
            CompareFiles.write(realTarget, "untouched")
            Files.createSymbolicLink(Path.of(symlinkOut), Path.of(realTarget))
            assertFailsWith<IllegalArgumentException> {
                CliRuntime.runProcess(listOf("sh", "-c", "echo hijack"), stdoutFile = symlinkOut)
            }
            assertEquals("untouched", File(realTarget).readText())

            val sleepHandle = CliRuntime.spawnProcess(listOf("sleep", "30"))
            assertTrue(sleepHandle >= 1)
            val killedCode = CliRuntime.defaultProcessExecutor.killAndAwait(sleepHandle)
            assertTrue(killedCode != 0)
            assertEquals(-1, CliRuntime.defaultProcessExecutor.killAndAwait(-1))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `DrawGraph and FfmpegImage route no-drawtext and error diagnostics to stderr without corrupting json or mcp stdout`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_jvm_drawtext_stderr_")
        try {
            val tinyPng = byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
            )
            ToolLocator.ffmpegOverride = "/fake/ffmpeg"
            ToolLocator.ffprobeOverride = ""
            ToolLocator.drawtextOverride = false
            ArgvProcess.executorOverride = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    val outPath = argv.lastOrNull()
                    if (argv.contains("-frames:v") && outPath != null) {
                        File(outPath).writeBytes(tinyPng)
                    }
                    0 to ""
                }
            )

            // 1. CrawlCommand --assert-touch --format json emits reproducer bundle without polluting stdout
            DrawGraph.resetWarningForTest()
            val violAudit = """
                {
                  "activity": "WarnAct",
                  "density": 1.0,
                  "screen_width_dp": 400,
                  "screen_height_dp": 800,
                  "touch_target_violations_count": 1,
                  "interactive_elements": [
                    {"id": "btn_small", "class": "Button", "left_dp": 10, "top_dp": 10, "width_dp": 24, "height_dp": 24, "passes_48dp": false}
                  ],
                  "views": []
                }
            """.trimIndent()
            val fakeAdb = FakeAdbRunner { args ->
                when {
                    args.joinToString(" ").contains("files/layout_audit.json") -> AdbResult(0, violAudit)
                    args.firstOrNull() == "pull" -> {
                        File(args.last()).writeBytes(tinyPng)
                        AdbResult(0, "")
                    }
                    else -> AdbResult(0, "")
                }
            }
            val bundleDir1 = "$tmpDir/bundles_cli"
            val (crawlOut, crawlErr) = captureStdio {
                assertEquals(
                    1,
                    CrawlCommand.runWithRunner(
                        listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--assert-touch", "--format", "json", "--bundle-dir", bundleDir1),
                        null,
                        "com.example.app",
                        fakeAdb
                    )
                )
            }
            assertFalse(crawlOut.contains("drawtext filter enabled"))
            val parsedCrawl = SafeJson.parseObjectOrNull(crawlOut)
            assertNotNull(parsedCrawl)
            assertTrue("graph" in parsedCrawl)
            assertTrue(crawlErr.contains("[!] Note: ffmpeg build does not have drawtext filter enabled"))

            // 2. FlowDebuggerMcpServer fd_crawl keeps Content-Length framing clean on System.out
            DrawGraph.resetWarningForTest()
            val fwdDir = "$tmpDir/fwd"
            PlatformFileSystem.mkdirs("$fwdDir/Documents")
            PlatformFileSystem.writeText(
                "$fwdDir/Documents/flow_debugger_devserver.json",
                """{"port":51903,"token":"tok-mcp-stdio","platform":"desktop"}"""
            )
            DevServerClient.androidForwardCacheDirOverride = fwdDir
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onCapture = { argv, _ -> if (argv.contains("get_app_container")) 0 to fwdDir else 0 to "" }
            )
            val pngBase64 = Base64.getEncoder().encodeToString(tinyPng)
            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when {
                    method == "GET" && path.startsWith("/v1/status") ->
                        LoopbackHttpReply(200, """{"activeScreen":"WarnAct","playbackState":"stopped"}""")
                    method == "GET" && path.startsWith("/v1/audit") ->
                        LoopbackHttpReply(200, violAudit)
                    method == "GET" && path.startsWith("/v1/capture") ->
                        LoopbackHttpReply(200, """{"data":"$pngBase64"}""")
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            val bundleDir2 = "$tmpDir/bundles_mcp"
            val rpcBody = """{"jsonrpc":"2.0","id":77,"method":"tools/call","params":{"name":"fd_crawl","arguments":{"driver":"devserver","package":"devserver.app","max_states":"1","max_depth":"0","assert_touch":true,"format":"json","bundle_dir":"$bundleDir2"}}}"""
            val rpcBytes = rpcBody.toByteArray(Charsets.UTF_8)
            val stdinLines = ArrayDeque(listOf("Content-Length: ${rpcBytes.size}", ""))
            var bodyRead = false
            CliRuntime.stdinReaderOverride = { if (stdinLines.isEmpty()) null else stdinLines.removeFirst() }
            CliRuntime.stdinBytesReaderOverride = { n ->
                if (!bodyRead && n == rpcBytes.size) {
                    bodyRead = true
                    rpcBytes
                } else {
                    null
                }
            }

            val (mcpOut, mcpErr) = captureStdio {
                assertEquals(0, FlowDebuggerMcpServer.serve())
            }
            assertTrue(mcpOut.startsWith("Content-Length: "), "Expected Content-Length framing first, got: ${mcpOut.take(120)}")
            assertFalse(mcpOut.substringBefore("Content-Length:").contains("drawtext"))
            assertTrue(mcpErr.contains("[!] Note: ffmpeg build does not have drawtext filter enabled"))

            // 3. FfmpegImage.render failure logs to stderr, not stdout
            ArgvProcess.executorOverride = FakeProcessExecutor(onCapture = { _, _ -> 1 to "encoder failed" })
            val graph = DrawGraph("$tmpDir/draw_text", "img")
            val (imgOut, imgErr) = captureStdio {
                assertFalse(FfmpegImage.render(graph, "0x0F172A@1.0", "$tmpDir/out.png"))
            }
            assertEquals("", imgOut)
            assertTrue(imgErr.contains("[-] ffmpeg failed for $tmpDir/out.png: encoder failed"))
        } finally {
            PlatformFileSystem.delete(".artifacts/flow-debugger/mcp_crawl_1.json")
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `formatJunitXml produces valid XML 1_0 parseable by DocumentBuilderFactory with control characters and special chars`() {
        val badElem = CrawlElement(
            id = "btn\u001B[31m_bad\u0000&<>'\"",
            className = "Button",
            leftDp = 0,
            topDp = 0,
            widthDp = 24,
            heightDp = 24,
            passes48dp = false
        )
        val node = CrawlStateNode(
            id = "state_0",
            hash = "h_xml_1",
            activityName = "Main\u001B[0mActivity",
            screenWidthDp = 412,
            screenHeightDp = 892,
            density = 2.0f,
            interactiveElements = listOf(badElem),
            touchTargetViolationsCount = 1
        )
        val res = CrawlResult(
            graph = CrawlStateGraph(nodes = linkedMapOf(node.hash to node)),
            totalStepsExecuted = 1,
            totalStatesDiscovered = 1,
            totalViolationsCount = 1,
            isSuccess = false,
            errorMessage = "Crash\u0000\u001B[31m\nDetail & <>'\""
        )
        val xml = CrawlReportFormatter.formatJunitXml(res)
        val doc = DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(InputSource(StringReader(xml)))
        assertEquals("testsuite", doc.documentElement.tagName)
        assertEquals("2", doc.documentElement.getAttribute("failures"))
        val failures = doc.getElementsByTagName("failure")
        assertEquals(2, failures.length)
        assertTrue(failures.item(0).attributes.getNamedItem("message").nodeValue.contains("Detail & <>'\""))
        assertTrue(failures.item(1).attributes.getNamedItem("message").nodeValue.contains("btn[31m_bad&<>'\""))
    }

    @Test
    fun `CliRuntime jvm enforces 0700 and 0600 permissions rejects symlinks and terminates descendants on timeout`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_jvm_perms_timeout_")
        try {
            val privDir = "$tmpDir/priv_dir"; val privFile = "$privDir/secret.json"; val dirLink = "$tmpDir/dir_link"; val fileLink = "$tmpDir/file_link"
            assertTrue(CliRuntime.ensurePrivateDir(privDir)); assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(Path.of(privDir))))
            assertTrue(CliRuntime.writePrivateFileAtomic(privFile, "{\"ok\":true}".encodeToByteArray())); assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(Path.of(privFile))))
            Files.createSymbolicLink(Path.of(dirLink), Path.of(privDir)); Files.createSymbolicLink(Path.of(fileLink), Path.of(privFile))
            assertFalse(CliRuntime.ensurePrivateDir(dirLink)); assertFalse(CliRuntime.ensurePrivateDir("$dirLink/"))
            assertFalse(CliRuntime.writePrivateFileAtomic(fileLink, "hijack".encodeToByteArray())); assertEquals("{\"ok\":true}", File(privFile).readText())
            val pidFile = "$tmpDir/child.pid"
            assertEquals(PROCESS_TIMEOUT_EXIT_CODE, CliRuntime.runProcess(listOf("sh", "-c", "sleep 30 & echo \$! > '$pidFile'; wait"), timeoutMs = 200L))
            val childPid = File(pidFile).takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull()
            assertNotNull(childPid); assertFalse(ProcessHandle.of(childPid).map { it.isAlive }.orElse(false))
        } finally { PlatformFileSystem.deleteRecursively(tmpDir) }
    }
}
