package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlowDebuggerCliMutationTest {

    @AfterTest
    fun tearDown() {
        DevServerClient.requestOverride = null
        CliRuntime.processExecutorOverride = null
        CliRuntime.stdoutWriterOverride = null
        CliRuntime.sleeperOverride = null
        FlowDebuggerCli.driverModeOverride = AdbAuditClient.DRIVER_AUTO
        FlowDebuggerCli.allowLogcatFallbackOverride = false
        FlowDebuggerCli.hasResolvedDeviceSerial = false
        FlowDebuggerCli.resolvedDeviceSerialCache = null
    }

    private fun setupFakeSimctlAndDevServer(tmpDir: String) {
        CliRuntime.sleeperOverride = {}
        val simDocs = "$tmpDir/Documents"
        PlatformFileSystem.mkdirs(simDocs)
        PlatformFileSystem.writeText("$simDocs/flow_debugger_devserver.json", """{"port":45710,"token":"tok-cli","platform":"desktop"}""")
        CliRuntime.processExecutorOverride = FakeProcessExecutor(
            onRun = { _, _, _ -> 0 },
            onCapture = { argv, _ ->
                when {
                    argv.contains("get_app_container") -> 0 to tmpDir
                    argv.contains("devices") -> 0 to "List of devices attached\nemulator-5554\tdevice\n"
                    argv.contains("dumpsys") -> 0 to "mCurrentFocus=Window{1 u0 com.example.cli/com.example.cli.Main}"
                    else -> 0 to ""
                }
            }
        )
        DevServerClient.requestOverride = { _, _, path, _, _ ->
            when {
                path == "/v1/status" -> LoopbackHttpReply(200, """{"activeScreen":"Main","playbackState":"idle"}""")
                path.startsWith("/v1/screen") -> LoopbackHttpReply(200, """{"activity":"Main"}""")
                else -> LoopbackHttpReply(200, """{"ok":true}""")
            }
        }
    }

    @Test
    fun `simple playback commands route across devserver simctl and sdk drivers`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_mut_pb_")
        val stdout = mutableListOf<String>()
        CliRuntime.stdoutWriterOverride = { stdout += it }
        try {
            setupFakeSimctlAndDevServer(tmpDir)
            assertEquals(0, FlowDebuggerCli.dispatchCommand("play", "booted", "com.example.cli", listOf("--driver=simctl")))
            assertTrue(stdout.last().contains("com.example.cli"))
            assertEquals(0, FlowDebuggerCli.dispatchCommand("play", "emu-1", "com.example.cli", listOf("--driver", "sdk")))
            assertTrue(stdout.last().contains("com.example.cli"))
            for (cmd in listOf("play", "pause", "stop", "next", "prev", "toggle")) {
                stdout.clear()
                assertEquals(0, FlowDebuggerCli.dispatchCommand(cmd, null, "com.example.cli", listOf("--driver", "devserver")))
                assertTrue(stdout.single().contains("com.example.cli"))
            }
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `transport flag validation and override restoration work cleanly`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_mut_flags_")
        CliRuntime.stdoutWriterOverride = {}
        try {
            setupFakeSimctlAndDevServer(tmpDir)
            assertEquals(1, FlowDebuggerCli.dispatchCommand("nonexistent_cmd", null, null, emptyList()))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("play", null, null, listOf("-p", "com.x")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("status", null, "com.x", listOf("--driver", "devserver", "--driver", "simctl")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("status", null, "com.x", listOf("--driver")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("status", null, "com.x", listOf("--driver", "bogus")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("status", null, "com.x", listOf("--driver=bogus")))

            FlowDebuggerCli.driverModeOverride = "uiautomator"
            FlowDebuggerCli.allowLogcatFallbackOverride = false
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "clear-toggles",
                    null,
                    "com.example.cli",
                    listOf("--driver", "devserver", "--allow-logcat-fallback")
                )
            )
            assertEquals("uiautomator", FlowDebuggerCli.driverModeOverride)
            assertFalse(FlowDebuggerCli.allowLogcatFallbackOverride)
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `overlay status push screen act state-toggle scenario step delay preset and crawl route cleanly`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_mut_cmds_")
        val stdout = mutableListOf<String>()
        CliRuntime.stdoutWriterOverride = { stdout += it }
        try {
            setupFakeSimctlAndDevServer(tmpDir)
            val manifestFile = "$tmpDir/flows.json"
            CompareFiles.write(manifestFile, """{"version":1,"flows":[]}""")

            assertEquals(0, FlowDebuggerCli.dispatchCommand("overlay", null, "com.example.cli", listOf("--driver", "devserver", "on", "--type", "touch", "--min-touch-target", "32")))
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("overlay", "booted", "com.example.cli", listOf("--driver", "simctl", "off", "--type", "bounds")))
            assertTrue(stdout.single().contains("on iOS simulator"))
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("overlay", "emu-1", "com.example.cli", listOf("--driver", "sdk", "on", "--type", "all", "--min-touch-target", "24")))
            assertTrue(stdout.single().contains("Overlay 'all' set to 'on'"))

            assertEquals(0, FlowDebuggerCli.dispatchCommand("status", null, "com.example.cli", listOf("--driver", "devserver", "--json")))
            assertEquals(0, FlowDebuggerCli.dispatchCommand("push", null, "com.example.cli", listOf("--driver", "devserver", manifestFile)))
            assertEquals(0, FlowDebuggerCli.dispatchCommand("screen", null, "com.example.cli", listOf("--driver", "devserver", "--min-touch-target", "32")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("screen", null, "com.example.cli", listOf("--driver", "devserver", "--min-touch-target", "abc")))
            assertEquals(0, FlowDebuggerCli.dispatchCommand("act", null, "com.example.cli", listOf("--driver", "devserver", "-t", "500", "-q", "1", "--min-touch-target", "24", """{"type":"tap","target":"ok"}""")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("act", null, "com.example.cli", listOf("--driver", "devserver")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("act", null, "com.example.cli", listOf("--driver", "devserver", "-t")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("act", null, "com.example.cli", listOf("--driver", "devserver", "-q")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("act", null, "com.example.cli", listOf("--driver", "devserver", "--min-touch-target", "0")))

            assertEquals(0, FlowDebuggerCli.dispatchCommand("state-toggle", "emu-1", "com.example.cli", listOf("--driver", "sdk", "--es", "driver", "value")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("state-toggle", "emu-1", "com.example.cli", listOf("--driver", "sdk")))
            assertEquals(0, FlowDebuggerCli.dispatchCommand("scenario", "emu-1", "com.example.cli", listOf("--driver", "sdk", "vip")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("scenario", "emu-1", "com.example.cli", listOf("--driver", "sdk")))
            assertEquals(0, FlowDebuggerCli.dispatchCommand("dispatch-step", "emu-1", "com.example.cli", listOf("--driver", "sdk", """{"type":"tap"}""")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("dispatch-step", "emu-1", "com.example.cli", listOf("--driver", "sdk")))
            assertEquals(0, FlowDebuggerCli.dispatchCommand("clear-toggles", "booted", "com.example.cli", listOf("--driver", "simctl")))
            assertEquals(0, FlowDebuggerCli.dispatchCommand("clear-toggles", "emu-1", "com.example.cli", listOf("--driver", "sdk")))
            assertEquals(0, FlowDebuggerCli.dispatchCommand("delay", "booted", "com.example.cli", listOf("--driver", "simctl", "2")))
            assertEquals(0, FlowDebuggerCli.dispatchCommand("preset", "booted", "com.example.cli", listOf("--driver", "simctl", "demo", "--play")))

            assertEquals(1, FlowDebuggerCli.dispatchCommand("crawl", null, "com.example.cli", listOf("--unknown-flag")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("crawl", null, "com.example.cli", listOf("--baseline", "$tmpDir/missing.json")))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `missing devserver fails cleanly with exit 1 across all commands`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_mut_down_")
        CliRuntime.stdoutWriterOverride = {}
        CliRuntime.sleeperOverride = {}
        try {
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { _, _ -> 1 to "" })
            DevServerClient.requestOverride = { _, _, _, _, _ -> LoopbackHttpReply(-1, "", "down") }
            assertEquals(1, FlowDebuggerCli.dispatchCommand("status", null, "com.example.cli", listOf("--driver", "devserver")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("play", null, "com.example.cli", listOf("--driver", "devserver")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("overlay", null, "com.example.cli", listOf("--driver", "devserver", "on")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("screen", null, "com.example.cli", listOf("--driver", "devserver")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("act", null, "com.example.cli", listOf("--driver", "devserver", "{}")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("state-toggle", null, "com.example.cli", listOf("--driver", "devserver", "k=v")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("scenario", null, "com.example.cli", listOf("--driver", "devserver", "s")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("dispatch-step", null, "com.example.cli", listOf("--driver", "devserver", "{}")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("clear-toggles", null, "com.example.cli", listOf("--driver", "devserver")))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `audit capture push status and act handle remote driver failures stdout assertions and flags`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_mut_remote_")
        val stdout = mutableListOf<String>()
        CliRuntime.stdoutWriterOverride = { stdout += it }
        CliRuntime.sleeperOverride = {}
        try {
            setupFakeSimctlAndDevServer(tmpDir)
            val manifestFile = "$tmpDir/flows.json"
            CompareFiles.write(manifestFile, """{"version":1,"flows":[]}""")

            // Assert exact stdout on status, push, screen, act, clear-toggles, overlay
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("status", null, "com.example.cli", listOf("--driver", "devserver", "--json")))
            assertTrue(stdout.single().contains("activeScreen"))
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("push", null, "com.example.cli", listOf("--driver", "devserver", manifestFile)))
            assertTrue(stdout.single().contains(manifestFile))
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("screen", null, "com.example.cli", listOf("--driver", "devserver")))
            assertTrue(stdout.single().contains("Main"))
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("act", null, "com.example.cli", listOf("--driver", "devserver", """{"type":"tap"}""")))
            assertTrue(stdout.single().contains("ok"))
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("overlay", null, "com.example.cli", listOf("--driver", "devserver", "on", "--type", "bounds")))
            assertTrue(stdout.single().contains("Overlay 'bounds' set to 'on'"))
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("clear-toggles", null, "com.example.cli", listOf("--driver", "devserver")))
            assertTrue(stdout.single().contains("State toggles and scenario cleared via DevServer"))

            // DevServer HTTP 500 failure across audit, status, overlay, capture, act
            DevServerClient.requestOverride = { _, _, _, _, _ -> LoopbackHttpReply(500, """{"error":"boom"}""") }
            assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", null, "com.example.cli", listOf("--driver", "devserver")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", "booted", "com.example.cli", listOf("--driver", "simctl")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", null, "com.example.cli", emptyList()))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("overlay", null, "com.example.cli", listOf("--driver", "devserver", "on")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("capture", null, "com.example.cli", listOf("--driver", "devserver", "-o", "$tmpDir/out.png")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("act", null, "com.example.cli", listOf("--driver", "devserver", """{"type":"tap"}""")))

            // Simctl audit with invalid bundle ID and failed simctl JSON fetch (no DevServer running)
            assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", "booted", "bad..id", listOf("--driver", "simctl")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", "booted", null, listOf("--driver", "simctl")))
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { _, _ -> 1 to "" })
            assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", "booted", "com.example.sim", listOf("--driver", "simctl")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("status", "booted", "com.example.sim", listOf("--driver", "simctl")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("push", "booted", "com.example.sim", listOf("--driver", "simctl", manifestFile)))

            // Simctl audit with DevServer endpoint returning valid audit JSON
            setupFakeSimctlAndDevServer(tmpDir)
            DevServerClient.requestOverride = { _, _, path, _, _ ->
                if (path.startsWith("/v1/audit")) {
                    LoopbackHttpReply(200, """{"schemaVersion":2,"activity":"Main","screenWidthDp":400,"screenHeightDp":800,"touchTargetViolations":0,"layoutDefects":[]}""")
                } else {
                    LoopbackHttpReply(200, """{"ok":true}""")
                }
            }
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("audit", "booted", "com.example.cli", listOf("--driver", "simctl", "--json")))
            assertTrue(stdout.single().contains("\"schemaVersion\""))
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("audit", null, "com.example.cli", listOf("--driver", "devserver", "--json")))
            assertTrue(stdout.single().contains("\"schemaVersion\""))
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("audit", null, "com.example.cli", listOf("--json")))
            assertTrue(stdout.single().contains("\"schemaVersion\""))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `FlowDebuggerCli playback preset delay toggle scenario overlay audit flags and usage paths kill entry mutations`() {
        val tmpDir = PlatformFileSystem.createTempDir("cli_entry_r3_")
        val stdout = mutableListOf<String>()
        CliRuntime.stdoutWriterOverride = { stdout += it }
        CliRuntime.sleeperOverride = {}
        try {
            val simDocs = "$tmpDir/Documents"
            PlatformFileSystem.mkdirs(simDocs)
            PlatformFileSystem.writeText("$simDocs/flow_debugger_devserver.json", """{"port":45799,"token":"tok-r3","platform":"desktop"}""")

            val seenBroadcasts = mutableListOf<String>()
            val seenOpenUrls = mutableListOf<String>()
            var failAdb = false
            var failSimctl = false
            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { argv, _ ->
                val joined = argv.joinToString(" ")
                when {
                    argv.contains("get_app_container") -> 0 to tmpDir
                    argv.contains("openurl") -> {
                        seenOpenUrls += argv.last()
                        if (failSimctl) 1 to "sim err" else 0 to ""
                    }
                    joined.contains("am broadcast") -> {
                        seenBroadcasts += joined
                        if (failAdb) 1 to "adb err" else 0 to "Broadcast completed: result=0"
                    }
                    else -> 0 to ""
                }
            })

            var devReplyCode = 200
            val seenDevPaths = mutableListOf<String>()
            DevServerClient.requestOverride = { _, _, path, _, _ ->
                seenDevPaths += path
                when {
                    path == "/v1/status" -> LoopbackHttpReply(200, """{"activeScreen":"Cart"}""")
                    path.startsWith("/v1/audit") -> LoopbackHttpReply(
                        200,
                        """{"activity":"Cart","touch_target_violations_count":0,"layout_issues_count":2,"defects":[{"type":"overlap","element_id":"btn","message":"overlaps"}]}"""
                    )
                    else -> LoopbackHttpReply(devReplyCode, """{"ok":true}""")
                }
            }

            // 1. resolveMinTouchTarget & printUsage & printFallbackStatus & printHumanStatusReport
            assertEquals(44 to null, FlowDebuggerCli.resolveMinTouchTarget(listOf("-P", "ios")))
            assertEquals(24 to null, FlowDebuggerCli.resolveMinTouchTarget(listOf("--platform", "desktop")))
            assertEquals(24 to null, FlowDebuggerCli.resolveMinTouchTarget(listOf("-P", "web")))
            assertEquals(48 to null, FlowDebuggerCli.resolveMinTouchTarget(listOf("-P", "android")))
            assertNotNull(FlowDebuggerCli.resolveMinTouchTarget(listOf("-P", "palm")).second)
            assertNotNull(FlowDebuggerCli.resolveMinTouchTarget(listOf("--min-touch-target", "0")).second)
            assertNotNull(FlowDebuggerCli.resolveMinTouchTarget(listOf("--min-touch-target")).second)

            stdout.clear()
            FlowDebuggerCli.printUsage()
            assertTrue(stdout.single().contains("Usage: flow_debugger"))

            stdout.clear()
            FlowDebuggerCli.printFallbackStatus("com.ex", asJson = true)
            assertTrue(stdout.single().contains("\"status\": \"running\""))
            stdout.clear()
            FlowDebuggerCli.printFallbackStatus("com.ex", asJson = false)
            assertTrue(stdout.single().contains("com.ex is active on device"))
            stdout.clear()
            FlowDebuggerCli.printHumanStatusReport("com.ex", "not-json")
            assertTrue(stdout.any { it == "not-json" })

            // 2. resolveCommandRoute aliases
            assertEquals("crawl", FlowDebuggerCli.resolveCommandRoute("explore"))
            assertEquals("clear_toggles", FlowDebuggerCli.resolveCommandRoute("clear_toggles"))
            assertNull(FlowDebuggerCli.dispatchSimplePlaybackCommand("not_a_cmd", null, "com.ex"))

            // 3. dispatchOverlayCommand validation errors & dispatchAuditCommand flags
            assertEquals(1, FlowDebuggerCli.dispatchOverlayCommand(null, "com.ex", listOf("-t")))
            assertEquals(1, FlowDebuggerCli.dispatchOverlayCommand(null, "com.ex", listOf("bogus")))
            assertEquals(1, FlowDebuggerCli.dispatchOverlayCommand(null, "com.ex", listOf("on", "-t", "bogus")))
            assertEquals(1, FlowDebuggerCli.dispatchOverlayCommand(null, "com.ex", listOf("on", "-P", "bogus")))
            assertEquals(1, FlowDebuggerCli.dispatchAuditCommand(null, "com.ex", listOf("--format", "bogus")))
            assertEquals(1, FlowDebuggerCli.dispatchAuditCommand(null, "com.ex", listOf("--format")))
            assertEquals(1, FlowDebuggerCli.dispatchAuditCommand(null, "com.ex", listOf("-o")))
            assertEquals(1, FlowDebuggerCli.dispatchAuditCommand(null, "com.ex", listOf("--baseline")))

            // --assert-defects triggers exit 1 when layout_issues_count > 0; malformed or missing baseline returns exit 1; matching baseline passes
            assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", null, "com.ex", listOf("--driver", "devserver", "--assert-defects")))
            val badBase = "$tmpDir/bad_base.json"
            CompareFiles.write(badBase, "{not-json")
            assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", null, "com.ex", listOf("--driver", "devserver", "--baseline", badBase)))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("audit", null, "com.ex", listOf("--driver", "devserver", "--baseline", "$tmpDir/missing_base.json")))
            val sameBase = "$tmpDir/same_base.json"
            CompareFiles.write(sameBase, """{"activity":"Cart","touch_target_violations_count":0,"layout_issues_count":2,"defects":[{"type":"overlap","element_id":"btn","message":"overlaps"}]}""")
            assertEquals(0, FlowDebuggerCli.dispatchCommand("audit", null, "com.ex", listOf("--driver", "devserver", "--assert-defects", "--baseline", sameBase)))

            // 4. Delay & Preset across sdk, simctl, devserver
            assertEquals(1, FlowDebuggerCli.dispatchCommand("delay", null, "com.ex", listOf("0")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("preset", null, "com.ex", emptyList()))

            for (driver in listOf("sdk", "simctl", "devserver")) {
                stdout.clear()
                assertEquals(0, FlowDebuggerCli.dispatchCommand("delay", null, "com.ex", listOf("--driver", driver, "3")))
                assertTrue(stdout.single().contains("3s"))

                stdout.clear()
                assertEquals(0, FlowDebuggerCli.dispatchCommand("preset", null, "com.ex", listOf("--driver", driver, "vip_flow", "--play")))
                assertTrue(stdout.single().contains("vip_flow") && (driver == "devserver" || stdout.single().contains("playback")))

                stdout.clear()
                assertEquals(0, FlowDebuggerCli.dispatchCommand("preset", null, "com.ex", listOf("--driver", driver, "vip_load")))
                assertTrue(stdout.single().contains("vip_load"))
                assertFalse(stdout.single().contains("started playback"))

                stdout.clear()
                assertEquals(0, FlowDebuggerCli.dispatchCommand("play", null, "com.ex", listOf("--driver", driver)))
                assertTrue(stdout.single().contains("Playback started"))
            }

            // 5. Simple playback under auto (devserver active vs fallback to ADB)
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("pause", null, "com.ex", listOf("--driver", "auto")))
            assertTrue(stdout.single().contains("Playback paused"))

            // 6. State-toggle, scenario, dispatch-step under sdk and missing-devserver error
            assertEquals(1, FlowDebuggerCli.dispatchCommand("state-toggle", null, "com.ex", listOf("--driver", "sdk")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("scenario", null, "com.ex", listOf("--driver", "sdk")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("dispatch-step", null, "com.ex", listOf("--driver", "sdk")))

            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("state-toggle", null, "com.ex", listOf("--driver", "sdk", "k", "true")))
            assertTrue(stdout.single().contains("State toggle applied"))
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("scenario", null, "com.ex", listOf("--driver", "sdk", "checkout")))
            assertTrue(stdout.single().contains("Active scenario updated"))
            stdout.clear()
            assertEquals(0, FlowDebuggerCli.dispatchCommand("dispatch-step", null, "com.ex", listOf("--driver", "sdk", """{"type":"tap"}""")))
            assertTrue(stdout.single().contains("Step dispatched"))

            // Failure paths
            failSimctl = true
            assertEquals(1, FlowDebuggerCli.dispatchCommand("delay", null, "com.ex", listOf("--driver", "simctl", "2")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("preset", null, "com.ex", listOf("--driver", "simctl", "p1")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("stop", null, "com.ex", listOf("--driver", "simctl")))
            failSimctl = false

            devReplyCode = 500
            assertEquals(1, FlowDebuggerCli.dispatchCommand("delay", null, "com.ex", listOf("--driver", "devserver", "2")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("preset", null, "com.ex", listOf("--driver", "devserver", "p1")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("next", null, "com.ex", listOf("--driver", "devserver")))

            CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { _, _ -> 1 to "" })
            assertEquals(1, FlowDebuggerCli.dispatchCommand("state-toggle", null, "com.missing", listOf("--driver", "devserver", "k", "v")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("scenario", null, "com.missing", listOf("--driver", "devserver", "s")))
            assertEquals(1, FlowDebuggerCli.dispatchCommand("dispatch-step", null, "com.missing", listOf("--driver", "devserver", "{}")))
            assertTrue(seenBroadcasts.isNotEmpty() && seenOpenUrls.isNotEmpty() && seenDevPaths.isNotEmpty())
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }
}
