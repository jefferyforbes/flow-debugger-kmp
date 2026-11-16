package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.compare.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbResult
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

@OptIn(ExperimentalNativeApi::class)
class CliTest {

    @Test
    fun testComputeExitCodeWindows() {
        assertEquals(0, CliPlatformUtils.computeExitCode(0, OsFamily.WINDOWS))
        assertEquals(1, CliPlatformUtils.computeExitCode(1, OsFamily.WINDOWS))
        assertEquals(42, CliPlatformUtils.computeExitCode(42, OsFamily.WINDOWS))
        assertEquals(-1, CliPlatformUtils.computeExitCode(-1, OsFamily.WINDOWS))
    }

    @Test
    fun testComputeExitCodePosix() {
        assertEquals(0, CliPlatformUtils.computeExitCode(0, OsFamily.MACOSX))
        assertEquals(1, CliPlatformUtils.computeExitCode(256, OsFamily.MACOSX))
        assertEquals(2, CliPlatformUtils.computeExitCode(512, OsFamily.LINUX))
        assertEquals(255, CliPlatformUtils.computeExitCode(65280, OsFamily.LINUX))
        assertEquals(-1, CliPlatformUtils.computeExitCode(-1, OsFamily.MACOSX))
    }

    @Test
    fun testEscapeShellArgWindows() {
        assertEquals("\"\"", CliPlatformUtils.escapeShellArg("", OsFamily.WINDOWS))
        assertEquals("\"hello\"", CliPlatformUtils.escapeShellArg("hello", OsFamily.WINDOWS))
        assertEquals("\"hello world\"", CliPlatformUtils.escapeShellArg("hello world", OsFamily.WINDOWS))
        assertEquals("\"quote\\\"test\"", CliPlatformUtils.escapeShellArg("quote\"test", OsFamily.WINDOWS))
        assertEquals("\"C:\\\\path\\\\with space\"", CliPlatformUtils.escapeShellArg("C:\\\\path\\\\with space", OsFamily.WINDOWS))
    }

    @Test
    fun testEscapeShellArgPosix() {
        assertEquals("''", CliPlatformUtils.escapeShellArg("", OsFamily.MACOSX))
        assertEquals("'hello'", CliPlatformUtils.escapeShellArg("hello", OsFamily.MACOSX))
        assertEquals("'hello world'", CliPlatformUtils.escapeShellArg("hello world", OsFamily.MACOSX))
        assertEquals("'it'\\''s'", CliPlatformUtils.escapeShellArg("it's", OsFamily.MACOSX))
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
    fun testExtractLastJsonPayloadChunkedMultilineLogcat() {
        val chunk1 = "{\n  \"activity\": \"MainActivity\",\n  \"density\": 2.0,"
        val chunk2 = "\n  \"total_views\": 42\n}"
        val joined = (chunk1 + chunk2).trim()
        val extracted = CliPlatformUtils.extractLastJsonPayload(joined)
        assertEquals(joined, extracted)
    }

    @Test
    fun testParseLogcatAuditOutputWithTaggedPerLine() {
        val logcat = """
            --------- beginning of main
            04-18 10:20:30.123  1234  5678 I FLOW_DEBUGGER_AUDIT: {
            04-18 10:20:30.124  1234  5678 I FLOW_DEBUGGER_AUDIT:   "activity": "MainActivity",
            04-18 10:20:30.125  1234  5678 I FLOW_DEBUGGER_AUDIT:   "density": 2.0,
            04-18 10:20:30.126  1234  5678 I FLOW_DEBUGGER_AUDIT:   "total_views": 10
            04-18 10:20:30.127  1234  5678 I FLOW_DEBUGGER_AUDIT: }
        """.trimIndent()
        val expected = "{\n  \"activity\": \"MainActivity\",\n  \"density\": 2.0,\n  \"total_views\": 10\n}"
        val parsed = CliPlatformUtils.parseLogcatAuditOutput(logcat)
        assertEquals(expected, parsed)
    }

    @Test
    fun testParseLogcatAuditOutputWithUntaggedContinuations() {
        val logcat = """
            --------- beginning of main
            04-18 10:20:30.123  1234  5678 I FLOW_DEBUGGER_AUDIT: {
              "activity": "MainActivity",
              "density": 2.0,
              "total_views": 10
            }
        """.trimIndent()
        val expected = "{\n  \"activity\": \"MainActivity\",\n  \"density\": 2.0,\n  \"total_views\": 10\n}"
        val parsed = CliPlatformUtils.parseLogcatAuditOutput(logcat)
        assertEquals(expected, parsed)
    }

    @Test
    fun testParseLogcatAuditOutputWithTrailingLogcatEntriesAndBraces() {
        val logcat = """
            --------- beginning of main
            04-18 10:20:30.123  1234  5678 I FLOW_DEBUGGER_AUDIT: {
              "activity": "MainActivity",
              "density": 2.0,
              "total_views": 10
            }
            04-18 10:20:30.150  1000  1001 I ActivityManager: ActivityRecord{4a1b2c3 u0 com.example/com.example.MainActivity t123}
            04-18 10:20:30.155  1000  1001 D WindowManager: win=Window{9f8e7d6 u0 com.example}
        """.trimIndent()
        val expected = "{\n  \"activity\": \"MainActivity\",\n  \"density\": 2.0,\n  \"total_views\": 10\n}"
        val parsed = CliPlatformUtils.parseLogcatAuditOutput(logcat)
        assertEquals(expected, parsed)
    }

    @Test
    fun testParseLogcatAuditOutputSelectsLastAuditBlockWhenMultiplePresent() {
        val logcat = """
            04-18 10:20:30.123  1234  5678 I FLOW_DEBUGGER_AUDIT: {
            04-18 10:20:30.124  1234  5678 I FLOW_DEBUGGER_AUDIT:   "run": 1
            04-18 10:20:30.125  1234  5678 I FLOW_DEBUGGER_AUDIT: }
            04-18 10:20:35.000  1000  1001 I ActivityManager: ActivityRecord{4a1b2c3}
            04-18 10:20:40.123  1234  5678 I FLOW_DEBUGGER_AUDIT: {
            04-18 10:20:40.124  1234  5678 I FLOW_DEBUGGER_AUDIT:   "run": 2
            04-18 10:20:40.125  1234  5678 I FLOW_DEBUGGER_AUDIT: }
        """.trimIndent()
        val expected = "{\n  \"run\": 2\n}"
        val parsed = CliPlatformUtils.parseLogcatAuditOutput(logcat)
        assertEquals(expected, parsed)
    }

    @Test
    fun testParseLogcatAuditOutputRecoversFromTruncatedPriorAudit() {
        val logcat = """
            04-18 10:20:30.123  1234  5678 I FLOW_DEBUGGER_AUDIT: {
            04-18 10:20:30.124  1234  5678 I FLOW_DEBUGGER_AUDIT:   "incomplete": true
            04-18 10:20:35.000  1000  1001 I ActivityManager: Process crashed
            04-18 10:20:40.123  1234  5678 I FLOW_DEBUGGER_AUDIT: {
            04-18 10:20:40.124  1234  5678 I FLOW_DEBUGGER_AUDIT:   "run": 3
            04-18 10:20:40.125  1234  5678 I FLOW_DEBUGGER_AUDIT: }
        """.trimIndent()
        val expected = "{\n  \"run\": 3\n}"
        val parsed = CliPlatformUtils.parseLogcatAuditOutput(logcat)
        assertEquals(expected, parsed)
    }

    @Test
    fun testParseDeviceSerialsFiltersOnlyOnlineDevices() {
        val output = """
            List of devices attached
            adb-5B240DLCQ0010G-vWITiF._adb-tls-connect._tcp	device
            emulator-5554	device
            offline-device	offline
            unauthorized-device	unauthorized
        """.trimIndent()

        val serials = CliPlatformUtils.parseDeviceSerials(output)
        assertEquals(listOf("adb-5B240DLCQ0010G-vWITiF._adb-tls-connect._tcp", "emulator-5554"), serials)
    }

    @Test
    fun testSelectPreferredDevicePrioritizesEmulatorWhenMultipleAttached() {
        val devices = listOf("adb-5B240DLCQ0010G-vWITiF._adb-tls-connect._tcp", "emulator-5554")
        val selected = CliPlatformUtils.selectPreferredDevice(devices)
        assertEquals("emulator-5554", selected)
    }

    @Test
    fun testSelectPreferredDeviceReturnsSingleDevice() {
        val devices = listOf("single-phone-serial")
        assertEquals("single-phone-serial", CliPlatformUtils.selectPreferredDevice(devices))
    }

    @Test
    fun testSelectPreferredDeviceReturnsNullOnEmpty() {
        assertEquals(null, CliPlatformUtils.selectPreferredDevice(emptyList()))
    }

    @Test
    fun testFormatStepProgressLabelWhenNoStepsLoaded() {
        assertEquals("No steps loaded", CliPlatformUtils.formatStepProgressLabel(0, 0))
        assertEquals("Step 1 of 3", CliPlatformUtils.formatStepProgressLabel(0, 3))
        assertEquals("Step 3 of 3", CliPlatformUtils.formatStepProgressLabel(2, 3))
    }

    @Test
    fun testParseGlobalCliArgsValidAndMissingFlagValues() {
        val valid = CliPlatformUtils.parseGlobalCliArgs(listOf("-s", "emulator-5554", "-p", "com.example.app", "audit", "--json"))
        assertNull(valid.error)
        assertEquals("emulator-5554", valid.device)
        assertEquals("com.example.app", valid.targetPackage)
        assertEquals("audit", valid.command)
        assertEquals(listOf("--json"), valid.commandArgs)

        val missingDevice = CliPlatformUtils.parseGlobalCliArgs(listOf("-s"))
        assertNotNull(missingDevice.error)

        val missingPackage = CliPlatformUtils.parseGlobalCliArgs(listOf("audit", "-p"))
        assertNotNull(missingPackage.error)
    }

    @Test
    fun `isValidPackageName rejects path traversal trailing dot and flags`() {
        assertFalse(CliPlatformUtils.isValidPackageName("../com.example"))
        assertFalse(CliPlatformUtils.isValidPackageName("com.example."))
        assertFalse(CliPlatformUtils.isValidPackageName("--package"))
        assertFalse(CliPlatformUtils.isValidPackageName("com.example app"))
    }

    @Test
    fun `AdbAuditClient sendActionBroadcast qualifies short action names and preserves custom actions`() {
        val fakeAdb = FakeAdbRunner(defaultResult = AdbResult(0, "Broadcasting: result=0"))
        val client = AdbAuditClient(fakeAdb, sleepFn = {})

        val shortRes = client.sendActionBroadcast(
            "com.example.app",
            "SET_DELAY",
            listOf("--ei", "delay", "5")
        )
        assertEquals(0, shortRes.exitCode)
        assertEquals(
            listOf(
                "shell", "am", "broadcast",
                "-a", "com.jefferyforbes.flowdebugger.SET_DELAY",
                "-p", "com.example.app",
                "--ei", "delay", "5"
            ),
            fakeAdb.calls.last()
        )

        client.sendActionBroadcast("com.example.app", "com.custom.PING")
        assertEquals(
            listOf("shell", "am", "broadcast", "-a", "com.custom.PING", "-p", "com.example.app"),
            fakeAdb.calls.last()
        )
    }

    @Test
    fun testDetermineOverlayRestorationActions() {
        assertEquals(
            Pair("LAYOUT_BOUNDS_ON", "TOUCH_BOUNDS_ON"),
            determineOverlayRestorationActions(Pair(true, true))
        )
        assertEquals(
            Pair("LAYOUT_BOUNDS_OFF", "TOUCH_BOUNDS_OFF"),
            determineOverlayRestorationActions(Pair(false, false))
        )
        assertEquals(
            Pair("LAYOUT_BOUNDS_ON", "TOUCH_BOUNDS_OFF"),
            determineOverlayRestorationActions(Pair(true, false))
        )
        assertEquals(
            Pair("LAYOUT_BOUNDS_OFF", "TOUCH_BOUNDS_ON"),
            determineOverlayRestorationActions(Pair(false, true))
        )
        assertNull(determineOverlayRestorationActions(null))

        val iosPlan = buildOverlayRestorationPlan(layoutOn = true, touchOn = true, minTouchTargetDp = 44)
        assertEquals("LAYOUT_BOUNDS_ON", iosPlan.layoutAction)
        assertEquals("TOUCH_BOUNDS_ON", iosPlan.touchAction)
        assertEquals(listOf("--ei", "min_touch_target", "44"), iosPlan.touchExtraArgs)

        val defaultPlan = buildOverlayRestorationPlan(layoutOn = false, touchOn = true, minTouchTargetDp = 48)
        assertEquals(emptyList<String>(), defaultPlan.touchExtraArgs)

        val disabledPlan = buildOverlayRestorationPlan(layoutOn = false, touchOn = false, minTouchTargetDp = 44)
        assertEquals("TOUCH_BOUNDS_OFF", disabledPlan.touchAction)
        assertEquals(emptyList<String>(), disabledPlan.touchExtraArgs)

        val parsedCustom = parseOverlaySnapshot(
            buildJsonObject {
                put("layoutBoundsOverlay", "true")
                put("touchBoundsOverlay", "true")
                put("minTouchTargetDp", 44)
            }
        )
        assertEquals(
            OverlayRestorePlan("LAYOUT_BOUNDS_ON", "TOUCH_BOUNDS_ON", listOf("--ei", "min_touch_target", "44"), 44),
            parsedCustom
        )

        val parsedLegacy = parseOverlaySnapshot(
            buildJsonObject {
                put("layoutBoundsOverlay", "false")
                put("touchBoundsOverlay", "true")
            }
        )
        assertEquals(
            OverlayRestorePlan("LAYOUT_BOUNDS_OFF", "TOUCH_BOUNDS_ON", emptyList(), 48),
            parsedLegacy
        )
    }

    @Test
    fun testFormatParsedStatusLinesOutputsRichFields() {
        val rootWithFields = buildJsonObject {
            put("activeScreen", "HomeScreen")
            put("isOpen", "false")
            put("playbackState", "IDLE")
            put("isKeepScreenOn", "true")
            put("delaySeconds", 2)
            put("touchBoundsOverlay", "true")
            put("layoutBoundsOverlay", "false")
            put("minTouchTargetDp", 44)
            put("lastAuditViolations", 3)
            put("activeScenario", "checkout_flow")
            putJsonObject("activeStateToggles") {
                put("dark_mode", true)
                put("compact_view", false)
            }
            putJsonObject("activeStateExtras") {
                put("user_tier", "gold")
            }
            put("lastError", "Device disconnected")
        }

        val lines = formatParsedStatusLines(rootWithFields)
        assertTrue(lines.contains("Active Screen:          HomeScreen"))
        assertTrue(lines.contains("Touch Target Threshold: 44dp"))
        assertTrue(lines.contains("Last Audit Violations:  3"))
        assertTrue(lines.contains("Active Scenario:        checkout_flow"))
        assertTrue(lines.any { it.startsWith("Active State Toggles:") && it.contains("dark_mode=true") })
        assertTrue(lines.contains("Active State Extras:    user_tier=gold"))
        assertTrue(lines.contains("Last Error:             Device disconnected"))

        val rootWithoutFields = buildJsonObject {
            put("activeScreen", "LoginScreen")
        }
        val emptyLines = formatParsedStatusLines(rootWithoutFields)
        assertFalse(emptyLines.any { it.startsWith("Touch Target Threshold:") })
        assertFalse(emptyLines.any { it.startsWith("Active Scenario:") })
        assertFalse(emptyLines.any { it.startsWith("Active State Toggles:") })
        assertFalse(emptyLines.any { it.startsWith("Active State Extras:") })
        assertFalse(emptyLines.any { it.startsWith("Last Error:") })
    }

    @Test
    fun testBuildStateToggleBroadcastArgs() {
        val positionalBool = buildStateToggleBroadcastArgs(listOf("dark_mode", "true"))
        assertEquals(
            listOf("--es", "toggle_key", "dark_mode", "--ez", "toggle_value", "true"),
            positionalBool
        )

        val keyValueBool = buildStateToggleBroadcastArgs(listOf("dark_mode=false"))
        assertEquals(
            listOf("--es", "toggle_key", "dark_mode", "--ez", "toggle_value", "false"),
            keyValueBool
        )

        val positionalExtra = buildStateToggleBroadcastArgs(listOf("user_tier", "gold"))
        assertEquals(
            listOf("--es", "state_key", "user_tier", "--es", "state_value", "gold"),
            positionalExtra
        )

        val withReset = buildStateToggleBroadcastArgs(listOf("dark_mode", "true", "--reset"))
        assertEquals(
            listOf("--es", "toggle_key", "dark_mode", "--ez", "toggle_value", "true", "--ez", "reset_existing", "true"),
            withReset
        )

        val namedFlags = buildStateToggleBroadcastArgs(listOf("--key", "vip_user", "--value", "true"))
        assertEquals(
            listOf("--es", "toggle_key", "vip_user", "--ez", "toggle_value", "true"),
            namedFlags
        )

        val defaultTrue = buildStateToggleBroadcastArgs(listOf("experimental_ui"))
        assertEquals(
            listOf("--es", "toggle_key", "experimental_ui", "--ez", "toggle_value", "true"),
            defaultTrue
        )

        val rawPassthrough = buildStateToggleBroadcastArgs(listOf("--es", "custom_key", "val"))
        assertEquals(listOf("--es", "custom_key", "val"), rawPassthrough)

        assertNull(buildStateToggleBroadcastArgs(emptyList()))
    }

    @Test
    fun testBuildScenarioBroadcastArgs() {
        val scenarioArgs = buildScenarioBroadcastArgs(listOf("onboarding_flow"))
        assertEquals(listOf("--es", "scenario", "onboarding_flow"), scenarioArgs)

        val scenarioWithReset = buildScenarioBroadcastArgs(listOf("onboarding_flow", "--reset"))
        assertEquals(
            listOf("--es", "scenario", "onboarding_flow", "--ez", "reset_existing", "true"),
            scenarioWithReset
        )

        val namedScenario = buildScenarioBroadcastArgs(listOf("--scenario", "checkout_v2"))
        assertEquals(listOf("--es", "scenario", "checkout_v2"), namedScenario)

        assertNull(buildScenarioBroadcastArgs(emptyList()))
    }

    @Test
    fun testBuildDispatchStepBroadcastArgs() {
        val jsonStep = "{\"name\":\"tap_btn\",\"type\":\"TAP\"}"
        val stepArgs = buildDispatchStepBroadcastArgs(listOf(jsonStep))
        assertEquals(listOf("--es", "step", jsonStep), stepArgs)

        val namedStep = buildDispatchStepBroadcastArgs(listOf("--step", jsonStep))
        assertEquals(listOf("--es", "step", jsonStep), namedStep)

        val componentArgs = buildDispatchStepBroadcastArgs(
            listOf("--type", "TAP", "--target", "btn_submit", "--name", "submit_step")
        )
        assertEquals(
            listOf("--es", "step_type", "TAP", "--es", "target", "btn_submit", "--es", "name", "submit_step"),
            componentArgs
        )

        assertNull(buildDispatchStepBroadcastArgs(emptyList()))
    }

    @Test
    fun testResolveCommandRoute() {
        assertEquals("state_toggle", resolveCommandRoute("state-toggle"))
        assertEquals("state_toggle", resolveCommandRoute("STATE_TOGGLE"))
        assertEquals("state_toggle", resolveCommandRoute("state_toggle"))
        assertEquals("scenario", resolveCommandRoute("scenario"))
        assertEquals("scenario", resolveCommandRoute("SCENARIO"))
        assertEquals("dispatch_step", resolveCommandRoute("dispatch-step"))
        assertEquals("dispatch_step", resolveCommandRoute("DISPATCH_STEP"))
        assertEquals("clear_toggles", resolveCommandRoute("clear-toggles"))
        assertEquals("clear_toggles", resolveCommandRoute("clear_toggles"))
        assertEquals("clear_toggles", resolveCommandRoute("CLEAR_TOGGLES"))
        assertNull(resolveCommandRoute("unknown_command"))
    }
}
