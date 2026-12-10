package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.capture.CaptureCommandOptions
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.platform.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.compare.evidence.AtlasResolver
import com.jefferyforbes.flowdebugger.cli.platform.CliArtifactPaths
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.ffmpeg.DrawGraph
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlowDebuggerCliCommandTest {

    private var testArtifactDir: String? = null

    @BeforeTest
    fun setUp() {
        resetOverridesAndCaches()
        val dir = PlatformFileSystem.createTempDir("cli_cmd_artifacts_")
        testArtifactDir = dir
        CliArtifactPaths.baseDirOverrideForTesting = dir
        CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { _, _ -> 1 to "" })
    }

    @AfterTest
    fun resetOverridesAndCaches() {
        FlowDebuggerCli.auditClientOverride = null
        FlowDebuggerCli.hasResolvedDeviceSerial = false
        FlowDebuggerCli.resolvedDeviceSerialCache = null
        CliRuntime.processExecutorOverride = null
        CliRuntime.sleeperOverride = null
        ArgvProcess.executorOverride = null
        ToolLocator.ffmpegOverride = null
        ToolLocator.ffprobeOverride = null
        ToolLocator.drawtextOverride = null
        DrawGraph.fontResolverOverride = null
        AtlasResolver.runnerOverride = null
        CliArtifactPaths.baseDirOverrideForTesting = null
        testArtifactDir?.let { PlatformFileSystem.deleteRecursively(it) }
        testArtifactDir = null
    }

    private fun runGlobal(vararg rawArgs: String): Int {
        val parsed = CliPlatformUtils.parseGlobalCliArgs(rawArgs.toList())
        if (parsed.error != null || parsed.command == null) return 1
        return FlowDebuggerCli.dispatchCommand(
            command = parsed.command,
            device = parsed.device,
            targetPackage = parsed.targetPackage,
            commandArgs = parsed.commandArgs
        )
    }

    @Test
    fun `global flag parsing unknown command and printUsage validate pre-command flags and reject stray post-command flags`() {
        // Arrange
        val parsedValid = CliPlatformUtils.parseGlobalCliArgs(
            listOf("--device=emu-1", "--package=com.example.app", "status", "--json")
        )
        assertNull(parsedValid.error)
        assertEquals("emu-1", parsedValid.device)
        assertEquals("com.example.app", parsedValid.targetPackage)
        assertEquals("status", parsedValid.command)
        assertEquals(listOf("--json"), parsedValid.commandArgs)

        val missingDevice = CliPlatformUtils.parseGlobalCliArgs(listOf("-s"))
        assertNotNull(missingDevice.error)
        val blankEqPkg = CliPlatformUtils.parseGlobalCliArgs(listOf("--package="))
        assertNotNull(blankEqPkg.error)
        val dupDevice = CliPlatformUtils.parseGlobalCliArgs(listOf("-s", "a", "--device=b", "play"))
        assertNotNull(dupDevice.error)
        val dupPkg = CliPlatformUtils.parseGlobalCliArgs(listOf("-p", "a.b", "--package", "c.d", "play"))
        assertNotNull(dupPkg.error)

        // Act & Assert: unknown command and stray post-command flags return 1
        assertEquals(1, FlowDebuggerCli.dispatchCommand("nonexistent_cmd", "emu-1", "com.example.app", emptyList()))
        assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", "emu-1", "com.example.app", listOf("-s", "emu-2")))
        assertEquals(1, FlowDebuggerCli.dispatchCommand("overlay", "emu-1", "com.example.app", listOf("-p", "com.other.app", "on")))
        assertEquals(1, FlowDebuggerCli.dispatchCommand("crawl", "emu-1", "com.example.app", listOf("--device=emu-2")))
        FlowDebuggerCli.printUsage()
    }

    @Test
    fun `playback commands dispatch exact broadcast actions and reject invalid package or failed broadcast`() {
        // Arrange
        val fakeAdb = FakeAdbRunner { args ->
            if (args.contains("com.jefferyforbes.flowdebugger.PAUSE")) AdbResult(1, "boom") else AdbResult(0, "")
        }
        FlowDebuggerCli.auditClientOverride = { AdbAuditClient(fakeAdb, sleepFn = {}) }

        // Act & Assert
        val expected = listOf(
            "play" to "PLAY",
            "PLAY" to "PLAY",
            "stop" to "STOP",
            "next" to "STEP_NEXT",
            "prev" to "STEP_PREV",
            "toggle" to "TOGGLE"
        )
        for ((cmd, action) in expected) {
            assertEquals(0, runGlobal("-p", "com.example.app", cmd), "cmd=$cmd")
            assertTrue(fakeAdb.calls.last().contains("com.jefferyforbes.flowdebugger.$action"))
            assertTrue(fakeAdb.calls.last().contains("com.example.app"))
        }

        // Failure on non-zero broadcast exit, invalid package (must not invoke ADB), or unresolvable active package
        assertEquals(1, runGlobal("-p", "com.example.app", "pause"))
        val callsBeforeInvalidPkg = fakeAdb.callCount
        assertEquals(1, runGlobal("-p", "bad;pkg", "play"))
        assertEquals(callsBeforeInvalidPkg, fakeAdb.callCount)
        val idleAdb = FakeAdbRunner()
        FlowDebuggerCli.auditClientOverride = { AdbAuditClient(idleAdb, sleepFn = {}) }
        assertEquals(1, runGlobal("-p", "bad;pkg", "play"))
        assertEquals(0, idleAdb.callCount)
        FlowDebuggerCli.auditClientOverride = { AdbAuditClient(fakeAdb, sleepFn = {}) }
        assertEquals(1, runGlobal("play"))
    }

    @Test
    fun `audit subcommand handles platform presets custom dp output file write errors and assert-touch`() {
        // Arrange
        val tmpDir = PlatformFileSystem.createTempDir("cli_cmd_audit_")
        var auditJson: String? = """
            {
              "activity": "CheckoutActivity",
              "density": 2.0,
              "screen_width_dp": 412,
              "screen_height_dp": 915,
              "total_views_inspected": 12,
              "total_interactive_elements": 3,
              "target_threshold_dp": 44,
              "touch_target_violations_count": 1,
              "interactive_elements": [
                {"id": "btn_pay", "class": "Button", "width_dp": 36, "height_dp": 32, "passes_48dp": false, "deficit_dp": {"width_deficit": 8, "height_deficit": 12}, "suggested_remediation": "Increase padding"},
                {"id": "btn_ok", "class": "Button", "width_dp": 64, "height_dp": 48, "passes_48dp": true}
              ]
            }
        """.trimIndent()
        val fakeAdb = FakeAdbRunner { args ->
            val joined = args.joinToString(" ")
            when {
                joined.contains("cat files/layout_audit.json") ->
                    if (auditJson != null) AdbResult(0, auditJson!!) else AdbResult(1, "missing")
                else -> AdbResult(0, "")
            }
        }
        FlowDebuggerCli.auditClientOverride = { AdbAuditClient(fakeAdb, sleepFn = {}) }

        try {
            // Invalid flag cases
            assertEquals(1, runGlobal("-p", "com.example.app", "audit", "-o"))
            assertEquals(1, runGlobal("-p", "com.example.app", "audit", "--min-touch-target", "0"))
            assertEquals(1, runGlobal("-p", "com.example.app", "audit", "-P", "watchos"))

            // iOS preset sends 44 and fails --assert-touch when violations > 0
            val iosOut = "$tmpDir/ios_audit.json"
            assertEquals(1, runGlobal("-p", "com.example.app", "audit", "-P", "ios", "--json", "-o", iosOut, "--assert-touch"))
            val broadcastIos = fakeAdb.calls.last { it.contains("com.jefferyforbes.flowdebugger.AUDIT_LAYOUT") }
            assertEquals("44", broadcastIos[broadcastIos.indexOf("min_touch_target") + 1])
            assertTrue(CompareFiles.fileExists(iosOut))
            assertTrue(PlatformFileSystem.readText(iosOut).orEmpty().contains("CheckoutActivity"))

            // Desktop preset sends 24 and succeeds when violations == 0
            auditJson = """{"activity":"Home","touch_target_violations_count":0,"interactive_elements":[]}"""
            assertEquals(0, runGlobal("-p", "com.example.app", "audit", "-P", "desktop", "--assert-touch"))
            val broadcastDesktop = fakeAdb.calls.last { it.contains("com.jefferyforbes.flowdebugger.AUDIT_LAYOUT") }
            assertEquals("24", broadcastDesktop[broadcastDesktop.indexOf("min_touch_target") + 1])

            // Android preset & custom --target-dp
            assertEquals(0, runGlobal("-p", "com.example.app", "audit", "-P", "android"))
            assertEquals(0, runGlobal("-p", "com.example.app", "audit", "--target-dp", "56"))
            val broadcastCustom = fakeAdb.calls.last { it.contains("com.jefferyforbes.flowdebugger.AUDIT_LAYOUT") }
            assertEquals("56", broadcastCustom[broadcastCustom.indexOf("min_touch_target") + 1])

            // Unwritable output path (existing directory) returns 1
            val occupiedDir = "$tmpDir/occupied_dir"
            CompareFiles.mkdirs(occupiedDir)
            assertEquals(1, runGlobal("-p", "com.example.app", "audit", "-o", occupiedDir))

            // Null audit JSON returns 1
            auditJson = null
            assertEquals(1, runGlobal("-p", "com.example.app", "audit"))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `overlay subcommand toggles bounds touch and all with platform thresholds and validates arguments`() {
        // Arrange
        var failTouch = false
        val fakeAdb = FakeAdbRunner { args ->
            if (failTouch && args.any { it.contains("TOUCH_BOUNDS_") }) AdbResult(1, "err") else AdbResult(0, "")
        }
        FlowDebuggerCli.auditClientOverride = { AdbAuditClient(fakeAdb, sleepFn = {}) }

        // Act & Assert: default all on omits min_touch_target when 48
        assertEquals(0, runGlobal("-p", "com.example.app", "overlay"))
        assertTrue(fakeAdb.calls.any { it.contains("com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_ON") })
        val defaultTouch = fakeAdb.calls.last { it.contains("com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_ON") }
        assertFalse(defaultTouch.contains("min_touch_target"))

        // touch off with iOS preset includes min_touch_target=44
        fakeAdb.calls.clear()
        assertEquals(0, runGlobal("-p", "com.example.app", "overlay", "off", "-t", "touch", "-P", "ios"))
        assertFalse(fakeAdb.calls.any { it.any { a -> a.contains("LAYOUT_BOUNDS") } })
        val iosTouch = fakeAdb.calls.single()
        assertTrue(iosTouch.contains("com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_OFF"))
        assertEquals("44", iosTouch[iosTouch.indexOf("min_touch_target") + 1])

        // bounds on skips touch broadcast
        fakeAdb.calls.clear()
        assertEquals(0, runGlobal("-p", "com.example.app", "overlay", "on", "-t", "bounds"))
        assertEquals(1, fakeAdb.calls.size)
        assertTrue(fakeAdb.calls.single().contains("com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_ON"))

        // determineOverlayRestorationActions & restoreOverlayStates covers both false->true and layout failure tolerance
        assertEquals("LAYOUT_BOUNDS_OFF" to "TOUCH_BOUNDS_ON", FlowDebuggerCli.determineOverlayRestorationActions(false to true))
        fakeAdb.calls.clear()
        FlowDebuggerCli.restoreOverlayStates("com.example.app", "emu-1", false to true)
        assertTrue(fakeAdb.calls.any { it.contains("com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_OFF") })
        assertTrue(fakeAdb.calls.any { it.contains("com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_ON") })

        // Validation errors & broadcast failure
        assertEquals(1, runGlobal("-p", "com.example.app", "overlay", "maybe"))
        assertEquals(1, runGlobal("-p", "com.example.app", "overlay", "on", "-t", "grid"))
        assertEquals(1, runGlobal("-p", "com.example.app", "overlay", "on", "-t"))
        assertEquals(1, runGlobal("-p", "com.example.app", "overlay", "on", "-P", "unknown"))
        failTouch = true
        assertEquals(1, runGlobal("-p", "com.example.app", "overlay", "on", "-t", "all"))
    }

    @Test
    fun `capture subcommand manages overlay lifecycle annotation rendering and failure paths`() {
        // Arrange
        val tmpDir = PlatformFileSystem.createTempDir("cli_cmd_capture_")
        val recordedSleeps = mutableListOf<Long>()
        CliRuntime.sleeperOverride = { recordedSleeps += it }
        ToolLocator.ffmpegOverride = "/fake/ffmpeg"
        ToolLocator.ffprobeOverride = "/fake/ffprobe"
        ToolLocator.drawtextOverride = true
        DrawGraph.fontResolverOverride = { null }

        var screencapExit = 0
        var pullExit = 0
        var ffmpegExit = 0
        val exec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                when {
                    argv.contains("screencap") -> screencapExit to ""
                    argv.contains("pull") -> pullExit to ""
                    else -> 0 to ""
                }
            }
        )
        CliRuntime.processExecutorOverride = exec
        val argvExec = FakeProcessExecutor(
            onRun = { _, _, _ -> ffmpegExit },
            onCapture = { argv, _ ->
                when (argv.firstOrNull()) {
                    "/fake/ffprobe" -> 0 to "width=1080\nheight=1920"
                    "/fake/ffmpeg" -> {
                        if (ffmpegExit == 0) CompareFiles.write(argv.last(), "annotated-png")
                        ffmpegExit to ""
                    }
                    else -> ffmpegExit to ""
                }
            }
        )
        ArgvProcess.executorOverride = argvExec

        val fakeAdb = FakeAdbRunner { args ->
            val joined = args.joinToString(" ")
            when {
                joined.contains("FLOW_DEBUGGER_STATUS:I") -> AdbResult(
                    0,
                    """I/FLOW_DEBUGGER_STATUS: {"layoutBoundsOverlay":true,"touchBoundsOverlay":false}"""
                )
                joined.contains("cat files/layout_audit.json") -> AdbResult(
                    0,
                    """{"views":[{"id":"btn_cta","class":"Button","bounds_dp":{"left":10,"top":20,"right":110,"bottom":80}}]}"""
                )
                else -> AdbResult(0, "")
            }
        }
        FlowDebuggerCli.auditClientOverride = { AdbAuditClient(fakeAdb, sleepFn = {}) }

        try {
            val outPng = "$tmpDir/cap.png"
            val annJson = "$tmpDir/ann.json"
            CompareFiles.write(annJson, """{"banner":{"title":"Verify"}}""")
            CompareFiles.write(outPng, "fake-png")

            // Invalid capture options return 1
            assertEquals(1, runGlobal("-p", "com.example.app", "capture", "-o"))
            assertEquals(1, runGlobal("-p", "com.example.app", "capture", "-a", "$tmpDir/missing.json"))
            assertEquals(1, runGlobal("-p", "com.example.app", "capture", "-P", "badplat"))
            assertEquals(1, runGlobal("-p", "com.example.app", "capture", "--min-touch-target", "0"))
            assertEquals(1, runGlobal("-p", "com.example.app", "capture", "--banner"))

            // Full capture with annotations & overlay restore (true, false)
            assertEquals(
                0,
                runGlobal(
                    "-s", "emu-9", "-p", "com.example.app", "capture",
                    "-o", outPng, "-a", annJson,
                    "--highlight", "btn_cta:Tap:#00A859:top",
                    "--callout", "Fixed|PASS|#003ADC|Verified 48dp",
                    "-P", "ios"
                )
            )
            assertTrue(recordedSleeps.contains(350L))
            assertTrue(exec.captureCalls.any { it.contains("screencap") && it.contains("-s") && it.contains("emu-9") })
            assertTrue(exec.captureCalls.any { it.contains("pull") && it.contains(outPng) })
            assertTrue(exec.captureCalls.any { it.contains("rm") && it.contains("/sdcard/flow_debugger_capture_${CliRuntime.processId()}.png") })
            // Restores prior (layout=true, touch=false)
            assertTrue(fakeAdb.calls.any { it.contains("com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_ON") })
            assertTrue(fakeAdb.calls.any { it.contains("com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_OFF") })
            assertTrue(argvExec.captureCalls.any { it.firstOrNull() == "/fake/ffmpeg" })

            // --keep-overlays & --clean skips STATUS query and restore
            fakeAdb.calls.clear()
            assertEquals(0, runGlobal("-s", "emu-9", "-p", "com.example.app", "capture", "-o", outPng, "--keep-overlays", "--clean"))
            assertFalse(fakeAdb.calls.any { it.contains("FLOW_DEBUGGER_STATUS:I") })
            assertTrue(fakeAdb.calls.any { it.contains("com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_OFF") })
            assertTrue(fakeAdb.calls.any { it.contains("com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_OFF") })

            // Annotation render failure returns 1
            ffmpegExit = 1
            assertEquals(1, runGlobal("-s", "emu-9", "-p", "com.example.app", "capture", "-o", outPng, "-b", "Title|Sub"))
            ffmpegExit = 0

            // screencap / pull failure still cleans rm and restores overlays
            fakeAdb.calls.clear()
            screencapExit = 1
            assertEquals(1, runGlobal("-s", "emu-9", "-p", "com.example.app", "capture", "-o", outPng))
            assertTrue(fakeAdb.calls.any { it.contains("com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_ON") })
            screencapExit = 0
            pullExit = 1
            assertEquals(1, runGlobal("-s", "emu-9", "-p", "com.example.app", "capture", "-o", outPng))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `CaptureCommandOptions fromCliArgs exercises all flag variants and validation errors`() {
        // Arrange
        val tmpDir = PlatformFileSystem.createTempDir("cli_cap_opts_")
        try {
            val badJson = "$tmpDir/bad.json"
            CompareFiles.write(badJson, "{not-json")

            assertEquals("Missing annotation JSON path after '-a'.", CaptureCommandOptions.fromCliArgs(listOf("-a")).second)
            assertEquals("Missing minimum touch target dp value after '--target-dp'.", CaptureCommandOptions.fromCliArgs(listOf("--target-dp")).second)
            assertEquals("Invalid minimum touch target dp 'abc'. Must be a positive integer.", CaptureCommandOptions.fromCliArgs(listOf("--min-touch-target", "abc")).second)
            assertEquals("Missing platform name after '-P'.", CaptureCommandOptions.fromCliArgs(listOf("-P")).second)
            assertEquals("Missing highlight value after '--highlight'.", CaptureCommandOptions.fromCliArgs(listOf("--highlight")).second)
            assertEquals("Invalid --highlight syntax ''.", CaptureCommandOptions.fromCliArgs(listOf("--highlight", "")).second)
            assertEquals("Missing callout value after '--callout'.", CaptureCommandOptions.fromCliArgs(listOf("--callout")).second)
            assertEquals("Invalid --callout syntax '   '.", CaptureCommandOptions.fromCliArgs(listOf("--callout", "   ")).second)
            assertEquals("Invalid --banner syntax ''.", CaptureCommandOptions.fromCliArgs(listOf("-b", "")).second)
            assertEquals("Malformed annotations JSON in '$badJson'.", CaptureCommandOptions.fromCliArgs(listOf("-a", badJson)).second)

            val (optsDesktop, errDesktop) = CaptureCommandOptions.fromCliArgs(listOf("-P", "desktop"))
            assertNull(errDesktop)
            assertNotNull(optsDesktop)
            assertEquals(24, optsDesktop.minTouchTargetDp)
            assertTrue(optsDesktop.enableBoundsOverlay)
            assertTrue(optsDesktop.enableTouchOverlay)
            assertFalse(optsDesktop.keepOverlays)

            val (opts, err) = CaptureCommandOptions.fromCliArgs(
                listOf(
                    "--no-bounds", "--no-touch", "--keep-overlays",
                    "-P", "desktop", "--target-dp", "32",
                    "-P", "android",
                    "-o", "$tmpDir/out.png",
                    "-b", "Header|Sub"
                )
            )
            assertNull(err)
            assertNotNull(opts)
            assertTrue(opts.keepOverlays)
            assertFalse(opts.enableBoundsOverlay)
            assertFalse(opts.enableTouchOverlay)
            assertEquals(48, opts.minTouchTargetDp)
            assertEquals("$tmpDir/out.png", opts.outputPath)
            assertEquals("Header", opts.annotationSpec.banner?.title)
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `delay preset push and status commands cover happy and error paths`() {
        // Arrange
        val tmpDir = PlatformFileSystem.createTempDir("cli_cmd_misc_")
        var statusPayload: String? = """{"activeScreen":"Cart","isOpen":true,"playbackState":"PAUSED"}"""
        val fakeAdb = FakeAdbRunner { args ->
            val joined = args.joinToString(" ")
            when {
                joined.contains("FLOW_DEBUGGER_STATUS:I") ->
                    if (statusPayload != null) AdbResult(0, "I/FLOW_DEBUGGER_STATUS: $statusPayload") else AdbResult(1, "")
                else -> AdbResult(0, "")
            }
        }
        FlowDebuggerCli.auditClientOverride = { AdbAuditClient(fakeAdb, sleepFn = {}) }
        var primaryPushCode = 0
        var fallbackPushCode = 0
        val exec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                if (argv.contains("push") && argv.last().contains("flows_com.example.app.json")) primaryPushCode to "push1"
                else if (argv.contains("push")) fallbackPushCode to "push2"
                else 0 to ""
            }
        )
        CliRuntime.processExecutorOverride = exec

        try {
            // Delay
            assertEquals(0, runGlobal("-p", "com.example.app", "delay", "5"))
            val delayArgs = fakeAdb.calls.last()
            assertTrue(delayArgs.contains("com.jefferyforbes.flowdebugger.SET_DELAY"))
            assertEquals("5", delayArgs[delayArgs.indexOf("delay") + 1])
            assertEquals(1, runGlobal("-p", "com.example.app", "delay"))
            assertEquals(1, runGlobal("-p", "com.example.app", "delay", "0"))
            assertEquals(1, runGlobal("-p", "com.example.app", "delay", "abc"))

            // Preset
            assertEquals(0, runGlobal("-p", "com.example.app", "preset", "checkout"))
            assertEquals("load", fakeAdb.calls.last()[fakeAdb.calls.last().indexOf("action") + 1])
            assertEquals(0, runGlobal("-p", "com.example.app", "preset", "checkout", "--play"))
            assertEquals("play", fakeAdb.calls.last()[fakeAdb.calls.last().indexOf("action") + 1])
            assertEquals(1, runGlobal("-p", "com.example.app", "preset"))

            // Push
            val manifest = "$tmpDir/flows.json"
            CompareFiles.write(manifest, """{"presets":[]}""")
            assertEquals(1, runGlobal("-p", "com.example.app", "push"))
            assertEquals(1, runGlobal("-p", "com.example.app", "push", "$tmpDir/missing.json"))
            primaryPushCode = 1
            assertEquals(1, runGlobal("-p", "com.example.app", "push", manifest))
            primaryPushCode = 0
            fallbackPushCode = 1 // secondary push failure is non-fatal warning
            assertEquals(0, runGlobal("-s", "emu-1", "-p", "com.example.app", "push", manifest))
            assertTrue(fakeAdb.calls.last().contains("com.jefferyforbes.flowdebugger.HOT_RELOAD"))
            assertTrue(fakeAdb.calls.last().contains("/data/local/tmp/flows_com.example.app.json"))

            // Status
            assertEquals(0, runGlobal("-p", "com.example.app", "status"))
            assertEquals(0, runGlobal("-p", "com.example.app", "status", "--json"))
            statusPayload = "not-json-object"
            assertEquals(0, runGlobal("-p", "com.example.app", "status"))
            statusPayload = null
            assertEquals(0, runGlobal("-p", "com.example.app", "status"))
            assertEquals(0, runGlobal("-p", "com.example.app", "status", "--json"))
            assertEquals(1, runGlobal("-p", "bad;pkg", "status"))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `scenario state-toggle dispatch-step and clear-toggles cover all aliases and argument variants`() {
        // Arrange
        val fakeAdb = FakeAdbRunner()
        FlowDebuggerCli.auditClientOverride = { AdbAuditClient(fakeAdb, sleepFn = {}) }

        // Act & Assert: scenario
        assertEquals(0, runGlobal("-p", "com.example.app", "scenario", "empty_cart", "--reset"))
        assertTrue(fakeAdb.calls.last().contains("com.jefferyforbes.flowdebugger.SCENARIO"))
        assertTrue(fakeAdb.calls.last().contains("empty_cart"))
        assertTrue(fakeAdb.calls.last().contains("reset_existing"))
        assertEquals(1, runGlobal("-p", "com.example.app", "scenario"))

        // state-toggle aliases & edge boundaries
        assertEquals(0, runGlobal("-p", "com.example.app", "state-toggle", "-k", "dark_mode", "-v", "true", "--reset"))
        assertTrue(fakeAdb.calls.last().contains("--ez"))
        assertEquals(0, runGlobal("-p", "com.example.app", "state_toggle", "tier=clubcard"))
        assertTrue(fakeAdb.calls.last().contains("state_key"))
        assertEquals(0, runGlobal("-p", "com.example.app", "state_toggles", "flag_only"))
        assertTrue(fakeAdb.calls.last().contains("toggle_value"))
        assertEquals(0, runGlobal("-p", "com.example.app", "state-toggle", "flag_two", "false"))
        assertEquals("false", fakeAdb.calls.last()[fakeAdb.calls.last().indexOf("toggle_value") + 1])
        assertEquals(0, runGlobal("-p", "com.example.app", "state-toggle", "--es", "toggle_key", "raw"))
        assertNull(FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("-k")))
        assertNull(FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("-v")))
        assertNull(FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("=val")))
        assertEquals(listOf("--es", "toggle_key", "k1", "--ez", "toggle_value", "true"), FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("-k", "k1", "-x")))
        assertEquals(1, runGlobal("-p", "com.example.app", "state-toggle"))

        // dispatch-step aliases & edge boundaries
        assertEquals(0, runGlobal("-p", "com.example.app", "dispatch-step", """{"type":"TAP"}"""))
        assertTrue(fakeAdb.calls.last().contains("com.jefferyforbes.flowdebugger.DISPATCH_STEP"))
        assertEquals(0, runGlobal("-p", "com.example.app", "dispatch_step", "--step", """{"type":"WAIT"}"""))
        assertEquals(0, runGlobal("-p", "com.example.app", "dispatch-step", "--type", "CLICK", "--target", "btn_go", "--name", "Go"))
        assertTrue(fakeAdb.calls.last().contains("step_type"))
        assertEquals(listOf("--es", "k", "v"), FlowDebuggerCli.buildDispatchStepBroadcastArgs(listOf("--es", "k", "v")))
        assertNull(FlowDebuggerCli.buildDispatchStepBroadcastArgs(listOf("raw_token", "--type")))
        assertEquals(listOf("--step"), FlowDebuggerCli.buildDispatchStepBroadcastArgs(listOf("--step")))
        assertNull(FlowDebuggerCli.buildDispatchStepBroadcastArgs(listOf("--type")))
        assertNull(FlowDebuggerCli.buildDispatchStepBroadcastArgs(listOf("--target")))
        assertNull(FlowDebuggerCli.buildDispatchStepBroadcastArgs(listOf("--name")))
        assertEquals(1, runGlobal("-p", "com.example.app", "dispatch-step"))

        // clear-toggles aliases
        assertEquals(0, runGlobal("-p", "com.example.app", "clear-toggles"))
        assertTrue(fakeAdb.calls.last().contains("com.jefferyforbes.flowdebugger.CLEAR_TOGGLES"))
        assertEquals(0, runGlobal("-p", "com.example.app", "clear_toggles"))
    }

    @Test
    fun `compare subcommand executes help error render compose and skip-record all stages`() {
        // Arrange
        val tmpDir = PlatformFileSystem.createTempDir("cli_cmd_compare_")
        val outDir = "$tmpDir/out"
        CompareFiles.mkdirs(outDir)
        ToolLocator.ffmpegOverride = "/fake/ffmpeg"
        ToolLocator.ffprobeOverride = "/fake/ffprobe"
        ToolLocator.drawtextOverride = false

        var ffprobeOutput = "width=1920\nheight=1080\nnb_read_frames=200\nduration=4.0"
        val argvExec = FakeProcessExecutor(
            onRun = { _, _, _ -> 0 },
            onCapture = { argv, _ ->
                if (argv.firstOrNull() == "/fake/ffprobe") 0 to ffprobeOutput else 0 to ""
            }
        )
        ArgvProcess.executorOverride = argvExec

        try {
            val specPath = "$tmpDir/spec.json"
            CompareFiles.write(
                specPath,
                """
                {
                  "output_dir": "$outDir",
                  "steps_count": 2,
                  "step_duration": 2.0
                }
                """.trimIndent()
            )
            CompareFiles.write("$outDir/journey_baseline.mp4", "mp4")
            CompareFiles.write("$outDir/journey_refreshed.mp4", "mp4")

            // Help and missing options
            assertEquals(0, runGlobal("compare"))
            assertEquals(0, runGlobal("compare", "--help"))
            assertEquals(1, runGlobal("compare", "render"))
            assertEquals(1, runGlobal("compare", "unknown_sub", "--config", specPath))
            assertEquals(1, runGlobal("compare", "render", "-c", "$tmpDir/missing.json"))

            // render stage
            assertEquals(0, runGlobal("-s", "emu-1", "compare", "render", "--config", specPath))
            assertTrue(argvExec.captureCalls.any { it.contains("$outDir/base_canvas.png") })
            assertTrue(argvExec.captureCalls.any { it.contains("$outDir/overlay_step0.png") })
            assertTrue(argvExec.captureCalls.any { it.contains("$outDir/overlay_step1.png") })

            // Fake rendered PNGs so compose stage input check passes
            CompareFiles.write("$outDir/base_canvas.png", "png")
            CompareFiles.write("$outDir/overlay_step0.png", "png")
            CompareFiles.write("$outDir/overlay_step1.png", "png")

            // compose stage & all --skip-record with platform/target flags
            assertEquals(0, runGlobal("compare", "compose", "-c", specPath))
            assertEquals(
                0,
                runGlobal(
                    "compare", "all", "--config", specPath, "--skip-record",
                    "-s", "emu-2", "-P", "desktop", "--assert-touch", "--min-touch-target", "24"
                )
            )
            assertTrue(argvExec.captureCalls.any { it.contains("$outDir/ui_comparison.mp4") })

            // StreamVerifier failure fails compare compose
            ffprobeOutput = "width=1280\nheight=720\nnb_read_frames=200\nduration=4.0"
            assertEquals(1, runGlobal("compare", "compose", "-c", specPath))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `crawl and explore routes execute end to end and resolveTargetDevice caches serial`() {
        // Arrange
        val auditJson = """
            {
              "activity": "HomeActivity",
              "density": 1.0,
              "screen_width_dp": 412,
              "screen_height_dp": 892,
              "touch_target_violations_count": 0,
              "interactive_elements": []
            }
        """.trimIndent()
        val exec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                val joined = argv.joinToString(" ")
                when {
                    joined.endsWith("adb devices") ->
                        0 to "List of devices attached\nemulator-5554\tdevice\npixel-8\tdevice\n"
                    joined.contains("dumpsys window") ->
                        0 to "mCurrentFocus=Window{1 u0 com.example.app/com.example.app.HomeActivity}"
                    joined.contains("cat files/layout_audit.json") ->
                        0 to auditJson
                    else -> 0 to ""
                }
            }
        )
        CliRuntime.processExecutorOverride = exec
        CliRuntime.sleeperOverride = {}

        // Act & Assert: explicit & cached device resolution
        assertEquals("explicit-1", FlowDebuggerCli.resolveTargetDevice("explicit-1"))
        if (CliRuntime.getenv("ANDROID_SERIAL").isNullOrBlank()) {
            assertEquals("emulator-5554", FlowDebuggerCli.resolveTargetDevice(null))
            assertTrue(FlowDebuggerCli.hasResolvedDeviceSerial)
            assertEquals("emulator-5554", FlowDebuggerCli.resolvedDeviceSerialCache)
            assertEquals(1, exec.captureCalls.count { it == listOf("adb", "devices") })
            // Second call uses cache without spawning adb devices again
            assertEquals("emulator-5554", FlowDebuggerCli.resolveTargetDevice(null))
            assertEquals(1, exec.captureCalls.count { it == listOf("adb", "devices") })
        }

        // Reset cache and run crawl & explore routes through real Adb(device) + ProcessExecutor
        FlowDebuggerCli.hasResolvedDeviceSerial = false
        FlowDebuggerCli.resolvedDeviceSerialCache = null
        assertEquals(0, runGlobal("-s", "emu-crawl", "-p", "com.example.app", "crawl", "--max-depth", "0", "--max-states", "1", "--delay", "0"))
        assertEquals(0, runGlobal("-s", "emu-crawl", "-p", "com.example.app", "explore", "--max-depth", "0", "--max-states", "1", "--delay", "0"))
        assertEquals(1, runGlobal("-s", "emu-crawl", "-p", "com.example.app", "crawl", "--t-way", "9"))
        assertTrue(exec.captureCalls.any { it.contains("emu-crawl") && it.any { a -> a.contains("layout_audit.json") } })
    }

    @Test
    fun `CompareCommand record stage respects platform min touch target presets and missing flag values`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_cmd_cmp_opts_")
        try {
            val outDir = "$tmpDir/out"
            CompareFiles.mkdirs(outDir)
            val specPath = "$tmpDir/spec.json"
            CompareFiles.write(
                specPath,
                """
                {
                  "output_dir": "$outDir",
                  "package": "com.example.app",
                  "activity": ".MainActivity",
                  "steps_count": 1,
                  "step_duration": 1.0,
                  "setup_device": false
                }
                """.trimIndent()
            )
            val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(30_000)
            ToolLocator.ffmpegOverride = "/fake/ffmpeg"
            ToolLocator.ffprobeOverride = "/fake/ffprobe"
            val fakeExecutor = FakeProcessExecutor(
                onRun = { _, stdoutFile, _ ->
                    if (stdoutFile != null) {
                        PlatformFileSystem.writeBytes(stdoutFile, pngMagic)
                    }
                    0
                },
                onCapture = { argv, _ ->
                    when {
                        argv.any { it.contains("layout_audit.json") } -> 0 to """{"activity":"Main","touch_target_violations_count":1,"interactive_elements":[]}"""
                        else -> 0 to ""
                    }
                }
            )
            CliRuntime.sleeperOverride = {}
            CliRuntime.processExecutorOverride = fakeExecutor

            // -P ios -> 44 passed to AUDIT_LAYOUT; --assert-touch fails when violations > 0
            assertEquals(1, runGlobal("compare", "record", "--config", specPath, "-s", "emu-7", "-P", "ios", "--assert-touch"))
            val iosAudit = fakeExecutor.calls.last { it.contains("com.jefferyforbes.flowdebugger.AUDIT_LAYOUT") }
            assertEquals("44", iosAudit[iosAudit.indexOf("min_touch_target") + 1])

            // Strict validation rejects unknown -P platform, non-positive --min-touch-target, unknown flags, and missing -c
            assertEquals(1, runGlobal("compare", "record", "-c", specPath, "-P", "unknown"))
            assertEquals(1, runGlobal("compare", "record", "-c", specPath, "--min-touch-target", "0"))
            assertEquals(1, runGlobal("compare", "record", "-c", specPath, "--unknown-flag"))
            assertEquals(1, runGlobal("compare", "record", "-c"))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `wave3 hardens broadcast arg builders and crawl fails fast before probing adb`() {
        assertNull(FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("-k", "-v")))
        assertNull(FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("-k", "k1", "-v")))
        assertNull(FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("--es", "k1")))
        assertNull(FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("--ei", "k1", "not_int")))
        assertNull(FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("--ez", "k1", "maybe")))
        assertNull(FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("--es", "k1", "v1", "-n", "evil/Comp")))
        assertEquals(
            listOf("--es", "k1", "v1", "--ez", "reset_existing", "true"),
            FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("--es", "k1", "v1", "--reset"))
        )
        assertNull(FlowDebuggerCli.buildDispatchStepBroadcastArgs(listOf("--type")))
        assertNull(FlowDebuggerCli.buildDispatchStepBroadcastArgs(listOf("--target", "--name")))

        val mixedDispatch = FlowDebuggerCli.buildDispatchStepBroadcastArgs(
            listOf("--type", "ROUTE", "--target", "/cart", "--es", "tier", "vip")
        )
        assertEquals(listOf("--es", "step_type", "ROUTE", "--es", "target", "/cart", "--es", "tier", "vip"), mixedDispatch)

        val adbCalls = mutableListOf<List<String>>()
        CliRuntime.processExecutorOverride = FakeProcessExecutor(
            onCapture = { argv, _ ->
                adbCalls += argv
                0 to ""
            }
        )
        assertEquals(1, runGlobal("crawl", "--unknown-flag"))
        assertEquals(0, runGlobal("compare", "--help"))
        assertEquals(1, runGlobal("compare", "record", "-s"))
        assertEquals(1, runGlobal("compare", "record", "-P"))
        assertEquals(1, runGlobal("compare", "bogus_sub", "-c", "x.json"))
        assertEquals(1, runGlobal("compare", "record", "extra_pos", "-c", "x.json"))
        assertEquals(1, runGlobal("overlay", "-t"))
        assertEquals(1, runGlobal("-p", "com.example.app", "overlay", "sideways"))
        assertEquals(1, runGlobal("-p", "com.example.app", "overlay", "-t", "unknown_type", "on"))
        assertEquals(1, runGlobal("-p", "com.example.app", "overlay", "--min-touch-target", "0", "on"))
        assertTrue(adbCalls.isEmpty())
    }
}
