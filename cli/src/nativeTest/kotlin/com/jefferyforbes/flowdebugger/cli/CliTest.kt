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
}
