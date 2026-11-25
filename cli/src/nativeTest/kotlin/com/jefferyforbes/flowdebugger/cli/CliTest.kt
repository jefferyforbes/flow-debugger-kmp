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
}
