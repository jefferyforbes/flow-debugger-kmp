package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationSpec
import com.jefferyforbes.flowdebugger.cli.capture.CaptureHighlight
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.platform.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class CliTest {

    @AfterTest
    fun tearDown() {
        FlowDebuggerCli.auditClientOverride = null
        FlowDebuggerCli.hasResolvedDeviceSerial = false
        FlowDebuggerCli.resolvedDeviceSerialCache = null
        CliRuntime.sleeperOverride = null
        CliRuntime.processExecutorOverride = null
        ArgvProcess.executorOverride = null
    }

    @Test
    fun testComputeExitCodeWindows() {
        assertEquals(0, CliPlatformUtils.computeExitCode(0, HostOs.WINDOWS))
        assertEquals(1, CliPlatformUtils.computeExitCode(1, HostOs.WINDOWS))
        assertEquals(42, CliPlatformUtils.computeExitCode(42, HostOs.WINDOWS))
        assertEquals(-1, CliPlatformUtils.computeExitCode(-1, HostOs.WINDOWS))
    }

    @Test
    fun testComputeExitCodePosix() {
        assertEquals(0, CliPlatformUtils.computeExitCode(0, HostOs.MACOSX))
        assertEquals(1, CliPlatformUtils.computeExitCode(256, HostOs.MACOSX))
        assertEquals(2, CliPlatformUtils.computeExitCode(512, HostOs.LINUX))
        assertEquals(255, CliPlatformUtils.computeExitCode(65280, HostOs.LINUX))
        assertEquals(137, CliPlatformUtils.computeExitCode(9, HostOs.MACOSX))
        assertEquals(139, CliPlatformUtils.computeExitCode(11, HostOs.LINUX))
        assertEquals(143, CliPlatformUtils.computeExitCode(15, HostOs.MACOSX))
        assertEquals(-1, CliPlatformUtils.computeExitCode(-1, HostOs.MACOSX))
    }

    @Test
    fun testEscapeShellArgWindows() {
        assertEquals("\"\"", CliPlatformUtils.escapeShellArg("", HostOs.WINDOWS))
        assertEquals("\"hello\"", CliPlatformUtils.escapeShellArg("hello", HostOs.WINDOWS))
        assertEquals("\"hello world\"", CliPlatformUtils.escapeShellArg("hello world", HostOs.WINDOWS))
        assertEquals("\"quote\\\"test\"", CliPlatformUtils.escapeShellArg("quote\"test", HostOs.WINDOWS))
        assertEquals("\"C:\\\\path\\\\with space\"", CliPlatformUtils.escapeShellArg("C:\\\\path\\\\with space", HostOs.WINDOWS))
    }

    @Test
    fun testEscapeShellArgPosix() {
        assertEquals("''", CliPlatformUtils.escapeShellArg("", HostOs.MACOSX))
        assertEquals("'hello'", CliPlatformUtils.escapeShellArg("hello", HostOs.MACOSX))
        assertEquals("'hello world'", CliPlatformUtils.escapeShellArg("hello world", HostOs.MACOSX))
        assertEquals("'it'\\''s'", CliPlatformUtils.escapeShellArg("it's", HostOs.MACOSX))
    }

    @Test
    fun testIsValidPackageName() {
        assertTrue(CliPlatformUtils.isValidPackageName("com.example.app"))
        assertTrue(CliPlatformUtils.isValidPackageName("com.jefferyforbes.flowdebugger.debug"))
        assertFalse(CliPlatformUtils.isValidPackageName(""))
        assertFalse(CliPlatformUtils.isValidPackageName("singleword"))
        assertFalse(CliPlatformUtils.isValidPackageName("com.example.app; rm -rf /"))
        assertFalse(CliPlatformUtils.isValidPackageName("123.invalid.start"))
    }

    @Test
    fun testExtractBalancedJsonObjectsAndLastPayload() {
        val input = "Log 1: {\"activity\": \"First\"}\nLog 2: {\"activity\": \"Second\", \"count\": 2}"
        val objects = CliPlatformUtils.extractBalancedJsonObjects(input)
        assertEquals(2, objects.size)
        assertEquals("{\"activity\": \"First\"}", objects[0])
        assertEquals("{\"activity\": \"Second\", \"count\": 2}", objects[1])
        assertEquals("{\"activity\": \"Second\", \"count\": 2}", CliPlatformUtils.extractLastJsonPayload(input))
    }

    @Test
    fun testExtractLastJsonPayloadSingleObject() {
        val input = "Header text\n{\"activity\": \"Main\"}\nFooter text"
        assertEquals("{\"activity\": \"Main\"}", CliPlatformUtils.extractLastJsonPayload(input))
    }

    @Test
    fun testExtractLastJsonPayloadNestedObjects() {
        val input = "Prefix {\"outer\": {\"inner\": true, \"value\": 42}} Suffix"
        assertEquals("{\"outer\": {\"inner\": true, \"value\": 42}}", CliPlatformUtils.extractLastJsonPayload(input))
    }

    @Test
    fun testExtractLastJsonPayloadNoJsonReturnsNull() {
        assertEquals(null, CliPlatformUtils.extractLastJsonPayload("No braces here"))
        assertEquals(null, CliPlatformUtils.extractLastJsonPayload("{ unmatched opening"))
        assertEquals(null, CliPlatformUtils.extractLastJsonPayload("unmatched closing }"))
    }

    @Test
    fun testExtractLastJsonPayloadWithEscapedQuotesAndBracesInStrings() {
        val input = "Log: {\"message\": \"Closing brace } inside string \\\"with quote\\\"\", \"count\": 1}"
        assertEquals("{\"message\": \"Closing brace } inside string \\\"with quote\\\"\", \"count\": 1}", CliPlatformUtils.extractLastJsonPayload(input))
    }

    @Test
    fun testBuildStateToggleBroadcastArgs() {
        val positionalBool = FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("dark_mode", "true"))
        assertEquals(
            listOf("--es", "toggle_key", "dark_mode", "--ez", "toggle_value", "true"),
            positionalBool
        )

        val keyValueBool = FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("dark_mode=false"))
        assertEquals(
            listOf("--es", "toggle_key", "dark_mode", "--ez", "toggle_value", "false"),
            keyValueBool
        )

        val positionalExtra = FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("user_tier", "gold"))
        assertEquals(
            listOf("--es", "state_key", "user_tier", "--es", "state_value", "gold"),
            positionalExtra
        )

        val withReset = FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("dark_mode", "true", "--reset"))
        assertEquals(
            listOf("--es", "toggle_key", "dark_mode", "--ez", "toggle_value", "true", "--ez", "reset_existing", "true"),
            withReset
        )

        val namedFlags = FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("--key", "vip_user", "--value", "true"))
        assertEquals(
            listOf("--es", "toggle_key", "vip_user", "--ez", "toggle_value", "true"),
            namedFlags
        )

        val defaultTrue = FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("experimental_ui"))
        assertEquals(
            listOf("--es", "toggle_key", "experimental_ui", "--ez", "toggle_value", "true"),
            defaultTrue
        )

        val rawPassthrough = FlowDebuggerCli.buildStateToggleBroadcastArgs(listOf("--es", "custom_key", "val"))
        assertEquals(listOf("--es", "custom_key", "val"), rawPassthrough)

        assertNull(FlowDebuggerCli.buildStateToggleBroadcastArgs(emptyList()))
    }

    @Test
    fun testBuildScenarioBroadcastArgs() {
        val scenarioArgs = FlowDebuggerCli.buildScenarioBroadcastArgs(listOf("onboarding_flow"))
        assertEquals(listOf("--es", "scenario", "onboarding_flow"), scenarioArgs)

        val scenarioWithReset = FlowDebuggerCli.buildScenarioBroadcastArgs(listOf("onboarding_flow", "--reset"))
        assertEquals(
            listOf("--es", "scenario", "onboarding_flow", "--ez", "reset_existing", "true"),
            scenarioWithReset
        )

        val namedScenario = FlowDebuggerCli.buildScenarioBroadcastArgs(listOf("--scenario", "checkout_v2"))
        assertEquals(listOf("--es", "scenario", "checkout_v2"), namedScenario)

        assertNull(FlowDebuggerCli.buildScenarioBroadcastArgs(emptyList()))
    }

    @Test
    fun testBuildDispatchStepBroadcastArgs() {
        val jsonStep = "{\"name\":\"tap_btn\",\"type\":\"TAP\"}"
        val stepArgs = FlowDebuggerCli.buildDispatchStepBroadcastArgs(listOf(jsonStep))
        assertEquals(listOf("--es", "step", jsonStep), stepArgs)

        val namedStep = FlowDebuggerCli.buildDispatchStepBroadcastArgs(listOf("--step", jsonStep))
        assertEquals(listOf("--es", "step", jsonStep), namedStep)

        val componentArgs = FlowDebuggerCli.buildDispatchStepBroadcastArgs(
            listOf("--type", "TAP", "--target", "btn_submit", "--name", "submit_step")
        )
        assertEquals(
            listOf("--es", "step_type", "TAP", "--es", "target", "btn_submit", "--es", "name", "submit_step"),
            componentArgs
        )

        assertNull(FlowDebuggerCli.buildDispatchStepBroadcastArgs(emptyList()))
    }

    @Test
    fun testResolveCommandRoute() {
        assertEquals("state_toggle", FlowDebuggerCli.resolveCommandRoute("state-toggle"))
        assertEquals("state_toggle", FlowDebuggerCli.resolveCommandRoute("STATE_TOGGLE"))
        assertEquals("state_toggle", FlowDebuggerCli.resolveCommandRoute("state_toggle"))
        assertEquals("scenario", FlowDebuggerCli.resolveCommandRoute("scenario"))
        assertEquals("scenario", FlowDebuggerCli.resolveCommandRoute("SCENARIO"))
        assertEquals("dispatch_step", FlowDebuggerCli.resolveCommandRoute("dispatch-step"))
        assertEquals("dispatch_step", FlowDebuggerCli.resolveCommandRoute("DISPATCH_STEP"))
        assertEquals("clear_toggles", FlowDebuggerCli.resolveCommandRoute("clear-toggles"))
        assertEquals("clear_toggles", FlowDebuggerCli.resolveCommandRoute("clear_toggles"))
        assertEquals("clear_toggles", FlowDebuggerCli.resolveCommandRoute("CLEAR_TOGGLES"))
        assertNull(FlowDebuggerCli.resolveCommandRoute("unknown_command"))
    }

    @Test
    fun `generated CLI_VERSION matches release semver`() {
        assertTrue(CLI_VERSION.isNotBlank())
        assertTrue(Regex("""^\d+\.\d+\.\d+([-.].+)?$""").matches(CLI_VERSION))
    }

    @Test
    fun `CliRuntime exposes positive processId env lookup and file existence checks`() {
        assertTrue(CliRuntime.processId() > 0)
        assertNotNull(CliRuntime.getenv("PATH"))
        assertFalse(CliRuntime.fileExists("/nonexistent/flow_debugger_cli_runtime_probe_xyz"))
    }

    @Test
    fun `ArgvProcess uses executorOverride when set and resets cleanly`() {
        val fakeExecutor = FakeProcessExecutor(defaultCapture = 0 to "mock-stdout")
        ArgvProcess.executorOverride = fakeExecutor
        try {
            val result = ArgvProcess.run(listOf("echo", "hello"))
            assertTrue(result.ok)
            assertEquals("mock-stdout", result.output)
            assertEquals(listOf(listOf("echo", "hello")), fakeExecutor.calls)
        } finally {
            ArgvProcess.executorOverride = null
        }
    }

    @Test
    fun `hostOsFromName classifies Darwin and Mac OS X as MACOSX before Windows`() {
        assertEquals(HostOs.MACOSX, hostOsFromName("Darwin"))
        assertEquals(HostOs.MACOSX, hostOsFromName("Mac OS X"))
        assertEquals(HostOs.WINDOWS, hostOsFromName("Windows 11"))
        assertEquals(HostOs.LINUX, hostOsFromName("Linux"))
        assertEquals(HostOs.OTHER, hostOsFromName("FreeBSD"))
    }

    @Test
    fun `CliRuntime rejects directories for isExecutable readFileBytes and removeDir`() {
        val tempDir = PlatformFileSystem.createTempDir("cli_runtime_parity_")
        val tempRegularFile = "$tempDir/sample.txt"
        try {
            assertTrue(PlatformFileSystem.writeText(tempRegularFile, "hello"))
            assertFalse(CliRuntime.isExecutable(tempDir))
            assertFalse(CliRuntime.isExecutable(tempRegularFile))
            assertNull(CliRuntime.readFileBytes(tempDir))
            assertFalse(CliRuntime.removeDir(tempRegularFile))
            assertTrue(CliRuntime.fileExists(tempRegularFile))
        } finally {
            CliRuntime.removeFile(tempRegularFile)
            CliRuntime.removeDir(tempDir)
        }
    }

    @Test
    fun `parseGlobalCliArgs consumes -s and -p only before command`() {
        val preCommand = CliPlatformUtils.parseGlobalCliArgs(listOf("-s", "emu-1", "-p", "com.example.app", "audit", "--json"))
        assertNull(preCommand.error)
        assertEquals("emu-1", preCommand.device)
        assertEquals("com.example.app", preCommand.targetPackage)
        assertEquals("audit", preCommand.command)
        assertEquals(listOf("--json"), preCommand.commandArgs)

        val scenarioWithS = CliPlatformUtils.parseGlobalCliArgs(listOf("scenario", "-s", "checkout_v2", "--reset"))
        assertNull(scenarioWithS.error)
        assertNull(scenarioWithS.device)
        assertNull(scenarioWithS.targetPackage)
        assertEquals("scenario", scenarioWithS.command)
        assertEquals(listOf("-s", "checkout_v2", "--reset"), scenarioWithS.commandArgs)

        val compareWithS = CliPlatformUtils.parseGlobalCliArgs(listOf("compare", "all", "-c", "spec.json", "-s", "emu-2"))
        assertNull(compareWithS.error)
        assertNull(compareWithS.device)
        assertEquals("compare", compareWithS.command)
        assertEquals(listOf("all", "-c", "spec.json", "-s", "emu-2"), compareWithS.commandArgs)

        val bothGlobalAndScenarioS = CliPlatformUtils.parseGlobalCliArgs(
            listOf("-s", "emu-1", "--package", "com.example.app", "scenario", "-s", "checkout_v2")
        )
        assertNull(bothGlobalAndScenarioS.error)
        assertEquals("emu-1", bothGlobalAndScenarioS.device)
        assertEquals("com.example.app", bothGlobalAndScenarioS.targetPackage)
        assertEquals("scenario", bothGlobalAndScenarioS.command)
        assertEquals(listOf("-s", "checkout_v2"), bothGlobalAndScenarioS.commandArgs)

        val strayPostCommand = CliPlatformUtils.parseGlobalCliArgs(listOf("audit", "-s", "emu-1", "-p", "com.example.app"))
        assertNull(strayPostCommand.error)
        assertNull(strayPostCommand.device)
        assertNull(strayPostCommand.targetPackage)
        assertEquals("audit", strayPostCommand.command)
        assertEquals(listOf("-s", "emu-1", "-p", "com.example.app"), strayPostCommand.commandArgs)

        val missingDevice = CliPlatformUtils.parseGlobalCliArgs(listOf("-s"))
        assertNotNull(missingDevice.error)
        assertNull(missingDevice.command)

        val missingPackage = CliPlatformUtils.parseGlobalCliArgs(listOf("-p", "--json"))
        assertNotNull(missingPackage.error)
        assertNull(missingPackage.command)

        val equalsDevice = CliPlatformUtils.parseGlobalCliArgs(listOf("--device=emu-9", "audit", "--json"))
        assertNull(equalsDevice.error)
        assertEquals("emu-9", equalsDevice.device)
        assertNull(equalsDevice.targetPackage)
        assertEquals("audit", equalsDevice.command)
        assertEquals(listOf("--json"), equalsDevice.commandArgs)

        val equalsPackage = CliPlatformUtils.parseGlobalCliArgs(listOf("--package=com.app", "play"))
        assertNull(equalsPackage.error)
        assertNull(equalsPackage.device)
        assertEquals("com.app", equalsPackage.targetPackage)
        assertEquals("play", equalsPackage.command)
        assertEquals(emptyList(), equalsPackage.commandArgs)

        for (badGlobal in listOf(
            listOf("--device=", "audit"),
            listOf("--device=   ", "audit"),
            listOf("--device=-emu", "audit"),
            listOf("--package=", "play"),
            listOf("--package=  ", "play"),
            listOf("--package=-com.app", "play"),
            listOf("-s", "a", "--device=b", "audit"),
            listOf("--device=a", "-s", "b", "audit"),
            listOf("-s", "a", "-s", "b", "audit"),
            listOf("-p", "com.a", "--package=com.b", "play"),
            listOf("--package=com.a", "-p", "com.b", "play"),
            listOf("-p", "com.a", "-p", "com.b", "play")
        )) {
            val res = CliPlatformUtils.parseGlobalCliArgs(badGlobal)
            assertNotNull(res.error, "Expected error for $badGlobal")
            assertNull(res.command, "Expected null command for $badGlobal")
        }
    }

    @Test
    fun `buildScenarioBroadcastArgs prioritizes -s and --scenario over positional args and rejects missing flag value`() {
        assertEquals(
            listOf("--es", "scenario", "checkout_v2"),
            FlowDebuggerCli.buildScenarioBroadcastArgs(listOf("--other", "ignored_pos", "--scenario", "checkout_v2"))
        )
        assertEquals(
            listOf("--es", "scenario", "checkout_v2", "--ez", "reset_existing", "true"),
            FlowDebuggerCli.buildScenarioBroadcastArgs(listOf("-s", "checkout_v2", "--reset"))
        )
        assertNull(FlowDebuggerCli.buildScenarioBroadcastArgs(listOf("-s")))
        assertNull(FlowDebuggerCli.buildScenarioBroadcastArgs(listOf("-s", "--reset")))
        assertNull(FlowDebuggerCli.buildScenarioBroadcastArgs(listOf("--scenario", "--reset")))
        assertNull(FlowDebuggerCli.buildScenarioBroadcastArgs(listOf("ignored_pos", "-s")))
    }

    @Test
    fun `dispatchCommand rejects stray post-command global flags while preserving valid -s ownership`() {
        assertNull(FlowDebuggerCli.findStrayGlobalFlag("scenario", listOf("-s", "checkout_v2")))
        assertNull(FlowDebuggerCli.findStrayGlobalFlag("compare", listOf("all", "-c", "spec.json", "-s", "emu-1")))
        assertNull(FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--es", "custom_key", "-s")))
        assertNull(FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--ez", "flag", "-s")))
        assertNull(FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--ei", "num", "-p")))
        assertNull(FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--es", "key")))
        assertEquals("-s", FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--es", "-s")))
        assertNull(FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--reset", "--es", "key", "-s")))
        assertNull(FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--es", "key", "-s", "--reset")))
        assertNull(FlowDebuggerCli.findStrayGlobalFlag("dispatch_step", listOf("--es", "step", "-p")))
        assertEquals("-p", FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--es", "custom_key", "val", "-p", "com.app")))
        assertEquals("-s", FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--es", "key", "-s", "emu")))
        assertEquals("-s", FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--reset", "--es", "key", "-s", "emu")))
        assertEquals("-p", FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--es", "key", "-p", "com.app")))
        assertEquals("--device", FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--es", "key", "--device", "emu")))
        assertEquals("--package", FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--es", "key", "--package", "com.app")))
        assertEquals("--device=emu", FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--es", "key", "--device=emu")))
        assertEquals("--package=com.app", FlowDebuggerCli.findStrayGlobalFlag("state_toggle", listOf("--es", "key", "--package=com.app")))
        assertEquals("-p", FlowDebuggerCli.findStrayGlobalFlag("scenario", listOf("-s", "id", "-p", "com.app")))
        assertEquals("--device=emu", FlowDebuggerCli.findStrayGlobalFlag("scenario", listOf("-s", "id", "--device=emu")))
        assertEquals("--package=com.app", FlowDebuggerCli.findStrayGlobalFlag("compare", listOf("-s", "id", "--package=com.app")))
        assertEquals("--device", FlowDebuggerCli.findStrayGlobalFlag("compare", listOf("--device", "emu-1")))
        assertEquals("--device=emu", FlowDebuggerCli.findStrayGlobalFlag("audit", listOf("--device=emu")))
        assertEquals("--package=com.app", FlowDebuggerCli.findStrayGlobalFlag("audit", listOf("--package=com.app")))

        assertEquals(1, FlowDebuggerCli.dispatchCommand("unknown_cmd", null, null, emptyList()))

        val nonOwningCommands = listOf(
            "play", "pause", "stop", "next", "prev", "toggle",
            "audit", "overlay", "capture", "status", "delay",
            "preset", "push", "state-toggle", "dispatch-step",
            "clear-toggles", "crawl", "explore"
        )
        for (cmd in nonOwningCommands) {
            for (flag in listOf("-s", "--device", "-p", "--package")) {
                assertEquals(
                    1,
                    FlowDebuggerCli.dispatchCommand(cmd, null, null, listOf(flag, "value")),
                    "Expected $cmd with post-command $flag to fail with exit code 1"
                )
            }
            for (eqFlag in listOf("--device=emu", "--package=com.app")) {
                assertEquals(
                    1,
                    FlowDebuggerCli.dispatchCommand(cmd, null, null, listOf(eqFlag)),
                    "Expected $cmd with post-command $eqFlag to fail with exit code 1"
                )
            }
        }
        for (ownedCmd in listOf("scenario", "compare")) {
            for (flag in listOf("-p", "--package", "--device")) {
                assertEquals(
                    1,
                    FlowDebuggerCli.dispatchCommand(ownedCmd, null, null, listOf(flag, "value")),
                    "Expected $ownedCmd with post-command $flag to fail with exit code 1"
                )
            }
            for (eqFlag in listOf("--device=emu", "--package=com.app")) {
                assertEquals(
                    1,
                    FlowDebuggerCli.dispatchCommand(ownedCmd, null, null, listOf(eqFlag)),
                    "Expected $ownedCmd with post-command $eqFlag to fail with exit code 1"
                )
            }
        }
    }

    @Test
    fun `escapeAdbShellArg single-quotes mksh metacharacters independently of host OS and rejects NUL`() {
        assertEquals("AZaz09", CliPlatformUtils.escapeAdbShellArg("AZaz09"))
        assertEquals("09azAZ_./:=,@+-", CliPlatformUtils.escapeAdbShellArg("09azAZ_./:=,@+-"))
        assertEquals("--es", CliPlatformUtils.escapeAdbShellArg("--es"))
        assertEquals("com.example.app", CliPlatformUtils.escapeAdbShellArg("com.example.app"))
        assertEquals("is_logged_in=true", CliPlatformUtils.escapeAdbShellArg("is_logged_in=true"))
        assertEquals("/data/local/tmp/flows.json", CliPlatformUtils.escapeAdbShellArg("/data/local/tmp/flows.json"))
        assertEquals("abc+def/ghi=", CliPlatformUtils.escapeAdbShellArg("abc+def/ghi="))
        assertEquals("a@b,c:d-e_f", CliPlatformUtils.escapeAdbShellArg("a@b,c:d-e_f"))

        assertEquals("''", CliPlatformUtils.escapeAdbShellArg(""))
        assertEquals("'['", CliPlatformUtils.escapeAdbShellArg("["))
        assertEquals("'`'", CliPlatformUtils.escapeAdbShellArg("`"))
        assertEquals("'{'", CliPlatformUtils.escapeAdbShellArg("{"))
        assertEquals("'hello world'", CliPlatformUtils.escapeAdbShellArg("hello world"))
        assertEquals("'it'\\''s'", CliPlatformUtils.escapeAdbShellArg("it's"))
        assertEquals("'{\"name\":\"tap btn\"}'", CliPlatformUtils.escapeAdbShellArg("{\"name\":\"tap btn\"}"))
        assertEquals("'\$HOME; rm -rf /'", CliPlatformUtils.escapeAdbShellArg("\$HOME; rm -rf /"))
        assertEquals("'`id`'", CliPlatformUtils.escapeAdbShellArg("`id`"))
        assertEquals("'a|b&c>d<e(f)*?~#{}[]!\\'", CliPlatformUtils.escapeAdbShellArg("a|b&c>d<e(f)*?~#{}[]!\\"))
        assertEquals("'abc\n'", CliPlatformUtils.escapeAdbShellArg("abc\n"))

        assertFailsWith<IllegalArgumentException> {
            CliPlatformUtils.escapeAdbShellArg("bad\u0000arg")
        }
    }

    @Test
    fun `Adb broadcast builds escaped args and rejects invalid inputs before invoking executor`() {
        var nextReturnCode = 0
        val fakeExecutor = FakeProcessExecutor(
            onRun = { _, _, _ -> nextReturnCode }
        )
        val adb = Adb("emulator-5554", fakeExecutor)

        assertFailsWith<IllegalArgumentException> { adb.broadcast("", "com.example.app") }
        assertFailsWith<IllegalArgumentException> { adb.broadcast("ACTION", "invalid;pkg") }
        assertFailsWith<IllegalArgumentException> { adb.broadcast("ACTION", "com.example.app", listOf("bad\u0000val")) }
        assertEquals(0, fakeExecutor.runCalls.size)

        nextReturnCode = 42
        val code = adb.broadcast(
            action = "com.jefferyforbes.flowdebugger.DISPATCH_STEP",
            pkg = "com.example.app",
            extraArgs = listOf("--es", "step", "{\"name\":\"tap btn\"}", "--es", "note", "it's $(id)")
        )
        assertEquals(42, code)
        assertEquals(1, fakeExecutor.runCalls.size)
        assertEquals(
            listOf(
                "adb", "-s", "emulator-5554",
                "shell", "am", "broadcast",
                "-a", "com.jefferyforbes.flowdebugger.DISPATCH_STEP",
                "-p", "com.example.app",
                "--es", "step", "'{\"name\":\"tap btn\"}'",
                "--es", "note", "'it'\\''s $(id)'"
            ),
            fakeExecutor.runCalls.single()
        )

        val untargeted = Adb.buildBroadcastArgs("ADB_INPUT_B64", pkg = null, extraArgs = listOf("--es", "msg", "aGVsbG8="))
        assertEquals(
            listOf("shell", "am", "broadcast", "-a", "ADB_INPUT_B64", "--es", "msg", "aGVsbG8="),
            untargeted
        )
    }

    @Test
    fun `Adb startActivity validates inputs supports stopFirst flag and single-quotes metacharacters once`() {
        val fakeExecutor = FakeProcessExecutor()
        val adb = Adb("emu-9", fakeExecutor)

        assertFailsWith<IllegalArgumentException> { adb.startActivity("invalid;pkg", ".MainActivity") }
        assertFailsWith<IllegalArgumentException> { adb.startActivity("com.example.app", "   ") }
        assertFailsWith<IllegalArgumentException> {
            adb.startActivity("com.example.app", ".MainActivity", listOf("--es", "mode", "bad\u0000x"))
        }
        assertEquals(0, fakeExecutor.runCalls.size)

        val exitCode = adb.startActivity(
            pkg = "com.example.app",
            activity = ".Main;id",
            extraArgs = listOf("--es", "EXTRA_MODE", "after 'v2' $(id)", "--ei", "EXTRA_STEP", "0"),
            stopFirst = true
        )
        assertEquals(0, exitCode)
        assertEquals(
            listOf(
                "adb", "-s", "emu-9",
                "shell", "am", "start", "-S", "-n", "'com.example.app/.Main;id'",
                "--es", "EXTRA_MODE", "'after '\\''v2'\\'' $(id)'",
                "--ei", "EXTRA_STEP", "0"
            ),
            fakeExecutor.runCalls.single()
        )

        val noStopArgs = Adb.buildStartActivityArgs(
            pkg = "com.example.app",
            activity = ".MainActivity",
            extraArgs = listOf("--es", "EXTRA_MODE", "baseline"),
            stopFirst = false
        )
        assertEquals(
            listOf("shell", "am", "start", "-n", "com.example.app/.MainActivity", "--es", "EXTRA_MODE", "baseline"),
            noStopArgs
        )
    }

    @Test
    fun `CliPlatformUtils parses multiline logcat audit blocks device serials and parent temp paths`() {
        val logcat = """
            --------- beginning of main
            01-02 03:04:05.000 100 100 I FLOW_DEBUGGER_AUDIT: {"activity":"Old"}
            01-02 03:04:05.100 100 100 D Noise: ignore me
            01-02 03:04:06.000 100 100 I FLOW_DEBUGGER_AUDIT: {
              "activity": "NewScreen",
              "touch_target_violations_count": 0
            }
            01-02 03:04:06.200 100 100 I OtherTag: end block
        """.trimIndent()
        val parsedAudit = CliPlatformUtils.parseLogcatAuditOutput(logcat)
        assertNotNull(parsedAudit)
        assertTrue(parsedAudit.contains("NewScreen"))
        assertNull(CliPlatformUtils.parseLogcatAuditOutput("no audit tag here"))

        val serials = CliPlatformUtils.parseDeviceSerials(
            "List of devices attached\n\n12345\tdevice\nemulator-5554\tdevice\noffline-dev\toffline\n"
        )
        assertEquals(listOf("12345", "emulator-5554"), serials)
        assertNull(CliPlatformUtils.selectPreferredDevice(emptyList()))
        assertEquals("only-one", CliPlatformUtils.selectPreferredDevice(listOf("only-one")))
        assertEquals("emulator-5554", CliPlatformUtils.selectPreferredDevice(serials))
        assertEquals("dev-a", CliPlatformUtils.selectPreferredDevice(listOf("dev-a", "dev-b")))

        assertEquals(".", CliPlatformUtils.resolveParentDir("", HostOs.LINUX))
        assertEquals(".", CliPlatformUtils.resolveParentDir("file.png", HostOs.LINUX))
        assertEquals("/", CliPlatformUtils.resolveParentDir("/file.png", HostOs.LINUX))
        assertEquals("/tmp", CliPlatformUtils.resolveParentDir("/tmp//file.png", HostOs.LINUX))
        assertEquals("C:\\", CliPlatformUtils.resolveParentDir("C:\\file.png", HostOs.WINDOWS))
        assertEquals("C:\\dir", CliPlatformUtils.resolveParentDir("C:\\dir\\file.png", HostOs.WINDOWS))

        assertEquals("/", CliPlatformUtils.resolveTempDir(HostOs.LINUX) { if (it == "TMPDIR") "/" else null })
        assertEquals("/var/tmp", CliPlatformUtils.resolveTempDir(HostOs.LINUX) { if (it == "TMP") "/var/tmp/" else null })
        assertEquals("C:\\", CliPlatformUtils.resolveTempDir(HostOs.WINDOWS) { if (it == "TEMP") "C:\\" else null })
        assertEquals("/tmp", CliPlatformUtils.resolveTempDir(HostOs.LINUX) { null })

        val recovered = CliPlatformUtils.extractBalancedJsonObjectsRecoveringPrefix(
            "{\"broken\": 1\n{\"ok\":true}{\"also\":2}"
        )
        assertEquals(listOf("{\"ok\":true}", "{\"also\":2}"), recovered)
        val truncated = CliPlatformUtils.extractBalancedJsonObjectsRecoveringPrefix("{\"unclosed\": \"val\"")
        assertTrue(truncated.isEmpty())
    }

    @Test
    fun `formatParsedStatusLines formats StatusPayload booleans and safely skips JsonNull and wrong-type fields`() {
        // Arrange
        val statusObj = SafeJson.parseObjectOrNull(
            """
            {
              "activeScreen": "CheckoutScreen",
              "isOpen": true,
              "playbackState": "PLAYING",
              "isKeepScreenOn": true,
              "touchBoundsOverlay": true,
              "layoutBoundsOverlay": false,
              "delaySeconds": 5,
              "lastAuditViolations": 2,
              "activePreset": { "name": "Checkout Flow", "id": "checkout", "currentStep": 1, "totalSteps": 4 },
              "activeScenario": "vip_user",
              "activeStateToggles": { "vip": true, "badObj": {}, "badNull": null, "strBool": "false" },
              "activeStateExtras": { "tier": "gold", "retries": 3, "badArr": [], "badNull": null },
              "lastError": null
            }
            """.trimIndent()
        )
        assertNotNull(statusObj)

        // Act
        val lines = FlowDebuggerCli.formatParsedStatusLines(statusObj)

        // Assert
        assertTrue(lines.contains("Active Screen:          CheckoutScreen"))
        assertTrue(lines.contains("Drawer Open:            true"))
        assertTrue(lines.contains("Keep Screen Awake:      true"))
        assertTrue(lines.contains("Touch Bounds Overlay:   true"))
        assertTrue(lines.contains("Layout Bounds Overlay:  false"))
        assertTrue(lines.contains("Active Preset:          Checkout Flow (checkout)"))
        assertTrue(lines.contains("Active Scenario:        vip_user"))
        assertTrue(lines.contains("Active State Toggles:   vip=true, strBool=false"))
        assertTrue(lines.contains("Active State Extras:    tier=gold, retries=3"))
        assertFalse(lines.any { it.startsWith("Last Error:") })

        val degradedObj = SafeJson.parseObjectOrNull(
            """
            {
              "activeScreen": null,
              "isOpen": "not_bool",
              "isKeepScreenOn": {},
              "touchBoundsOverlay": [],
              "layoutBoundsOverlay": null,
              "activePreset": null,
              "activeScenario": {},
              "activeStateToggles": { "onlyNull": null, "onlyObj": {} },
              "activeStateExtras": { "onlyArr": [], "onlyNull": null },
              "lastError": 123
            }
            """.trimIndent()
        )
        assertNotNull(degradedObj)
        val degradedLines = FlowDebuggerCli.formatParsedStatusLines(degradedObj)
        assertTrue(degradedLines.contains("Active Screen:          unknown"))
        assertTrue(degradedLines.contains("Drawer Open:            unknown"))
        assertTrue(degradedLines.contains("Keep Screen Awake:      false"))
        assertTrue(degradedLines.contains("Touch Bounds Overlay:   false"))
        assertTrue(degradedLines.contains("Layout Bounds Overlay:  false"))
        assertTrue(degradedLines.contains("Active Preset:          Unknown (Unknown)"))
        assertFalse(degradedLines.any { it.startsWith("Active State Toggles:") })
        assertFalse(degradedLines.any { it.startsWith("Active State Extras:") })
        assertFalse(degradedLines.any { it.startsWith("Active Scenario:") })
        assertFalse(degradedLines.any { it.startsWith("Last Error:") })
    }

    @Test
    fun `queryOverlayStates and fetchStatusObject handle StatusPayload booleans and reject non-object JSON`() {
        // Arrange
        var statusPayload = """{"layoutBoundsOverlay":true,"touchBoundsOverlay":false}"""
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            if (cmd.contains("FLOW_DEBUGGER_STATUS:I")) AdbResult(0, "FLOW_DEBUGGER_STATUS: $statusPayload")
            else AdbResult(0, "")
        }
        FlowDebuggerCli.auditClientOverride = { AdbAuditClient(fakeAdb, sleepFn = {}) }

        // Act & Assert
        assertEquals(Pair(true, false), FlowDebuggerCli.queryOverlayStates("com.example.app", null))

        statusPayload = """{"layoutBoundsOverlay":null,"touchBoundsOverlay":"not_bool"}"""
        assertEquals(Pair(false, false), FlowDebuggerCli.queryOverlayStates("com.example.app", null))

        statusPayload = """[1, 2, 3]"""
        assertNull(FlowDebuggerCli.fetchStatusObject("com.example.app", null))
        assertNull(FlowDebuggerCli.queryOverlayStates("com.example.app", null))
    }

    @Test
    fun `cmdAudit and printHumanAuditReport reject non-object JSON and safely tolerate null or wrong-type fields`() {
        // Arrange
        var auditPayload = """[1, 2, 3]"""
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            if (cmd.contains("cat files/layout_audit.json")) AdbResult(0, auditPayload)
            else AdbResult(0, "")
        }
        FlowDebuggerCli.auditClientOverride = { AdbAuditClient(fakeAdb, sleepFn = {}) }

        // Act & Assert: non-object JSON returns exit code 1 without throwing
        assertEquals(
            1,
            FlowDebuggerCli.processAuditJson(
                "[1, 2, 3]",
                FlowDebuggerCli.AuditCommandConfig(asJson = true, outputPath = null, assertTouch = false)
            )
        )
        assertEquals(
            1,
            FlowDebuggerCli.processAuditJson(
                "null",
                FlowDebuggerCli.AuditCommandConfig(asJson = false, outputPath = null, assertTouch = false)
            )
        )
        val nonObjectExit = FlowDebuggerCli.cmdAudit(
            device = null,
            explicitPackage = "com.example.app",
            config = FlowDebuggerCli.AuditCommandConfig(asJson = true, outputPath = null, assertTouch = false)
        )
        assertEquals(1, nonObjectExit)

        auditPayload = """
            {
              "activity": null,
              "density": {},
              "touch_target_violations_count": 1,
              "interactive_elements": [
                null,
                "bad",
                {
                  "passes_48dp": false,
                  "id": null,
                  "class": [],
                  "width_dp": "bad",
                  "height_dp": 32,
                  "deficit_dp": "bad",
                  "suggested_remediation": null
                },
                {
                  "passes_48dp": true,
                  "id": "ok_btn"
                }
              ]
            }
        """.trimIndent()
        val assertTouchExit = FlowDebuggerCli.cmdAudit(
            device = null,
            explicitPackage = "com.example.app",
            config = FlowDebuggerCli.AuditCommandConfig(asJson = false, outputPath = null, assertTouch = true)
        )
        assertEquals(1, assertTouchExit)

        val tempDir = PlatformFileSystem.createTempDir("cli_audit_test_")
        val outFile = "$tempDir/audit_out.json"
        try {
            auditPayload = """{"activity":"Home","touch_target_violations_count":0,"views":[{"id":"btn_x","class":"Button","bounds_dp":{"left":10,"top":20,"right":60,"bottom":70}}]}"""
            val okExit = FlowDebuggerCli.cmdAudit(
                device = null,
                explicitPackage = "com.example.app",
                config = FlowDebuggerCli.AuditCommandConfig(asJson = true, outputPath = outFile, assertTouch = true)
            )
            assertEquals(0, okExit)
            assertNotNull(SafeJson.parseObjectOrNull(PlatformFileSystem.readText(outFile).orEmpty()))

            val spec = CaptureAnnotationSpec(highlights = listOf(CaptureHighlight(target = "btn_x")))
            val resolvedSpec = FlowDebuggerCli.resolveAnnotationSpecAgainstDevice("com.example.app", null, spec)
            assertEquals(listOf(10, 20, 60, 70), resolvedSpec.highlights.single().box)

            auditPayload = """[]"""
            val unresolvedSpec = FlowDebuggerCli.resolveAnnotationSpecAgainstDevice("com.example.app", null, spec)
            assertTrue(unresolvedSpec.highlights.isEmpty())
        } finally {
            CliRuntime.removeFile(outFile)
            CliRuntime.removeDir(tempDir)
        }
    }

    @Test
    fun `splitCommandLine parses single double quotes backslash escapes empty args and rejects unclosed quotes`() {
        // Arrange
        val validCases = listOf(
            "" to emptyList(),
            "   \t \n  " to emptyList(),
            "  adb\t shell  input   text  abc " to listOf("adb", "shell", "input", "text", "abc"),
            """am broadcast --es msg "it's a test" """ to listOf("am", "broadcast", "--es", "msg", "it's a test"),
            """--es json '{"a": "b\\c"}'""" to listOf("--es", "json", """{"a": "b\\c"}"""),
            """--es key="val with spaces"""" to listOf("--es", "key=val with spaces"),
            """'it'\''s'""" to listOf("it's"),
            """cmd "" ''""" to listOf("cmd", "", ""),
            "echo hello\\ world \"a\\\"b\\\\c\\n\\\$d\\`e\" " to listOf("echo", "hello world", "a\"b\\c\\n\$d`e")
        )
        val invalidCommands = listOf(
            """"unclosed double""",
            """'unclosed single""",
            """echo trailing\""",
            """echo "trailing escape\"""
        )

        // Act & Assert
        for ((command, expected) in validCases) {
            assertEquals(expected, CliPlatformUtils.splitCommandLine(command), "command=$command")
        }
        for (badCommand in invalidCommands) {
            assertFailsWith<IllegalArgumentException>("Expected failure for $badCommand") {
                CliPlatformUtils.splitCommandLine(badCommand)
            }
        }
    }

    @Test
    fun `formatStepProgressLabel formats zero and positive step counts cleanly`() {
        // Arrange & Act & Assert
        assertEquals("No steps loaded", CliPlatformUtils.formatStepProgressLabel(0, 0))
        assertEquals("No steps loaded", CliPlatformUtils.formatStepProgressLabel(1, -1))
        assertEquals("Step 1 of 1", CliPlatformUtils.formatStepProgressLabel(0, 1))
        assertEquals("Step 3 of 5", CliPlatformUtils.formatStepProgressLabel(2, 5))
    }

    @Test
    fun `resolveTempDir normalizes posix and windows environment candidates`() {
        assertEquals("/tmp", CliPlatformUtils.resolveTempDir(HostOs.MACOSX) { null })
        assertEquals(".", CliPlatformUtils.resolveTempDir(HostOs.WINDOWS) { null })
        assertEquals("/", CliPlatformUtils.resolveTempDir(HostOs.LINUX) { if (it == "TMPDIR") "///" else null })
        assertEquals("C:\\", CliPlatformUtils.resolveTempDir(HostOs.WINDOWS) { if (it == "TEMP") "C:\\\\" else null })
        assertEquals("/var/tmp", CliPlatformUtils.resolveTempDir(HostOs.MACOSX) { if (it == "TMP") "/var/tmp/" else null })
    }

    @Test
    fun `resolveCommandRoute and dispatchCommand reject unknown commands cleanly`() {
        assertEquals("playback", FlowDebuggerCli.resolveCommandRoute("PLAY"))
        assertEquals("crawl", FlowDebuggerCli.resolveCommandRoute("explore"))
        assertEquals("state_toggle", FlowDebuggerCli.resolveCommandRoute("state-toggle"))
        assertNull(FlowDebuggerCli.resolveCommandRoute("nonexistent_cmd"))
        assertEquals(1, FlowDebuggerCli.dispatchCommand("nonexistent_cmd", null, null, emptyList()))
    }
}
