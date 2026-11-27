package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.compare.CompareCommand
import com.jefferyforbes.flowdebugger.cli.compare.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.compare.compose.StreamVerifier
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbResult
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlCommand
import com.orion.nativeio.fs.PlatformFileSystem
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliOutputJvmTest {

    @BeforeTest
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
            CliRuntime.processExecutorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> =
                    if (argv.contains("push") && argv.last().contains("flows_com.example.app.json")) push1Exit to "p1err"
                    else if (argv.contains("push")) push2Exit to "p2err"
                    else 0 to ""
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }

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
                auditJson = """{"activity":"CleanScreen","touch_target_violations_count":0,"interactive_elements":[]}"""
                assertEquals(0, FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", emptyList()))
                assertEquals(1, FlowDebuggerCli.processAuditJson("{broken", FlowDebuggerCli.AuditCommandConfig(asJson = false, outputPath = null, assertTouch = false)))
                auditJson = null
                assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", emptyList()))
            }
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
            assertTrue(auditOut.contains("        Remediation: Pad to 48dp"))
            assertTrue(auditOut.contains("[+] Audit JSON saved to: $savedAuditPath"))
            assertTrue(auditOut.contains("All interactive components satisfy"))
            assertTrue(auditOut.contains("\"activity\": \"BasketActivity\""))
            assertTrue(auditErr.contains("Failed to write audit JSON"))
            assertTrue(auditErr.contains("Malformed audit JSON"))
            assertTrue(auditErr.contains("Failed to retrieve layout audit JSON"))

            // Status human, json, fallback null json & human
            val (statusOut, _) = captureStdio {
                assertEquals(0, FlowDebuggerCli.dispatchCommand("status", "emu-1", "com.example.app", emptyList()))
                assertEquals(0, FlowDebuggerCli.dispatchCommand("status", "emu-1", "com.example.app", listOf("--json")))
                FlowDebuggerCli.printHumanStatusReport("com.example.app", "raw-non-json")
                statusJson = null
                assertEquals(0, FlowDebuggerCli.dispatchCommand("status", "emu-1", "com.example.app", emptyList()))
                assertEquals(0, FlowDebuggerCli.dispatchCommand("status", "emu-1", "com.example.app", listOf("--json")))
            }
            assertTrue(statusOut.contains("FLOW DEBUGGER STATUS: com.example.app"))
            assertTrue(statusOut.contains("Active Screen:          Basket"))
            assertTrue(statusOut.contains("raw-non-json"))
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
                failBroadcast = true
                assertEquals(1, FlowDebuggerCli.dispatchCommand("clear-toggles", "emu-1", "com.example.app", emptyList()))
            }
            assertTrue(cmdOut.contains("Playback started"))
            assertTrue(cmdOut.contains("Playback paused"))
            assertTrue(cmdOut.contains("Overlay 'all' set to 'on'"))
            assertTrue(cmdOut.contains("Playback delay set to 4s"))
            assertTrue(cmdOut.contains("Loaded preset 'p1' and started playback"))
            assertTrue(cmdOut.contains("State toggle applied"))
            assertTrue(cmdOut.contains("Active scenario updated"))
            assertTrue(cmdOut.contains("Step dispatched"))
            assertTrue(cmdOut.contains("State toggles and scenario cleared"))
            assertTrue(cmdErr.contains("Invalid overlay state"))
            assertTrue(cmdErr.contains("Invalid overlay type"))
            assertTrue(cmdErr.contains("Broadcast 'CLEAR_TOGGLES'"))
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

            val (crawlOut, crawlErr) = captureStdio {
                assertEquals(1, CrawlCommand.runWithRunner(listOf("--t-way", "9"), null, "com.example.app", fakeAdb))
                assertEquals(1, CrawlCommand.runWithRunner(emptyList(), null, null, fakeAdb))
                assertEquals(1, CrawlCommand.runWithRunner(emptyList(), null, "bad;pkg", fakeAdb))
                assertEquals(1, CrawlCommand.runWithRunner(listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--matrix", matrixFile, "-o", occupiedDir), null, "com.example.app", fakeAdb))
                assertEquals(1, CrawlCommand.runWithRunner(listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--assert-touch"), null, "com.example.app", failAdb))
            }
            assertTrue(crawlOut.contains("AUTONOMOUS UI SEMANTICS CRAWLER: com.example.app"))
            assertTrue(crawlOut.contains("Variation Matrix: $matrixFile"))
            assertTrue(crawlOut.contains("States Discovered:"))
            assertTrue(crawlOut.contains("DISCOVERED STATE DIAGRAM:"))
            assertTrue(crawlErr.contains("Could not detect target package"))
            assertTrue(crawlErr.contains("Failed to write crawl graph"))
            assertTrue(crawlErr.contains("Found 2 touch target violations"))

            val (cmpOut, _) = captureStdio {
                assertEquals(0, CompareCommand.run(emptyList(), null))
                assertEquals(1, CompareCommand.run(listOf("render"), null))
                assertEquals(1, CompareCommand.run(listOf("render", "-c", "$tmpDir/missing.json"), null))
            }
            assertTrue(cmpOut.contains("Usage: flow_debugger compare"))
            assertTrue(cmpOut.contains("Missing subcommand or --config"))
            assertTrue(cmpOut.contains("compare failed:"))

            ToolLocator.ffprobeOverride = ""
            val (svOut, _) = captureStdio {
                assertFalse(StreamVerifier.verify("x.mp4", 2.0))
                ToolLocator.ffprobeOverride = "/fake/ffprobe"
                var probeOut = "width=1920\nheight=1080\nnb_read_frames=100\nduration=4.0"
                var probeCode = 0
                ArgvProcess.executorOverride = object : ProcessExecutor {
                    override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                    override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> = probeCode to probeOut
                    override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                    override fun await(handle: Int): Int = 0
                }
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
}
