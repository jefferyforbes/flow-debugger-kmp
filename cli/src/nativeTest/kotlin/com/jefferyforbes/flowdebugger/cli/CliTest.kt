package com.jefferyforbes.flowdebugger.cli

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.test.Test
import kotlin.test.assertEquals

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
        // POSIX status shifted by 8: status 256 is exit code 1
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
    fun testExtractLastJsonPayloadSingleObject() {
        val input = "Header text\n{\"activity\": \"Main\"}\nFooter text"
        assertEquals("{\"activity\": \"Main\"}", CliPlatformUtils.extractLastJsonPayload(input))
    }

    @Test
    fun testExtractLastJsonPayloadMultipleObjectsExtractsLast() {
        val input = "Log 1: {\"activity\": \"First\"}\nLog 2: {\"activity\": \"Second\", \"count\": 2}"
        assertEquals("{\"activity\": \"Second\", \"count\": 2}", CliPlatformUtils.extractLastJsonPayload(input))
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
}
