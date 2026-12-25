package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DoctorCommandTest {

    private val stdout = mutableListOf<String>()
    private val originalAdbRunner = DevServerClient.adbCommandRunner

    private val originalProcessExecutor = CliRuntime.processExecutorOverride

    @BeforeTest
    fun setUp() {
        stdout.clear()
        CliRuntime.stdoutWriterOverride = { stdout += it }
        FlowDebuggerCli.resolvedDeviceSerialCache = null
        FlowDebuggerCli.hasResolvedDeviceSerial = false
        DevServerClient.androidForwardCacheDirOverride = null
        DevServerClient.clearAndroidForwardCache()
        CliRuntime.processExecutorOverride = null
    }

    @AfterTest
    fun tearDown() {
        CliRuntime.stdoutWriterOverride = null
        CliRuntime.processExecutorOverride = originalProcessExecutor
        DevServerClient.requestOverride = null
        DevServerClient.adbCommandRunner = originalAdbRunner
        DevServerClient.androidForwardCacheDirOverride = null
        FlowDebuggerCli.resolvedDeviceSerialCache = null
        FlowDebuggerCli.hasResolvedDeviceSerial = false
        DevServerClient.clearAndroidForwardCache()
    }

    @Test
    fun `doctor assert fails when unhealthy and passes when healthy`() {
        val tempDir = CliRuntime.createTempDir("/tmp", "fd-doctor-test-")
        DevServerClient.androidForwardCacheDirOverride = tempDir
        DevServerClient.adbCommandRunner = { args ->
            when {
                args.contains("cat") -> 0 to """{"port":54321,"token":"tok-1","package":"com.example.app","pid":123,"platform":"android"}"""
                args.contains("forward") -> 0 to "54321"
                else -> 0 to ""
            }
        }
        try {
            DevServerClient.requestOverride = { _, _, path, _, _ ->
                if (path == "/v1/diagnostics") {
                    LoopbackHttpReply(200, """{"healthy":false,"active_screen":"auth","failed_errors":1,"failed_warnings":0,"failed_http_count":1,"exception_count":0,"checks":[]}""")
                } else {
                    LoopbackHttpReply(200, """{"status":"ok"}""")
                }
            }
            val failRc = DoctorCommand.run("dev-1", "com.example.app", listOf("--assert"))
            assertEquals(1, failRc)
            assertTrue(stdout.last().contains("\"healthy\":false"))

            DevServerClient.requestOverride = { _, _, path, _, _ ->
                if (path == "/v1/diagnostics") {
                    LoopbackHttpReply(200, """{"healthy":true,"active_screen":"task_list","failed_errors":0,"failed_warnings":1,"failed_http_count":0,"exception_count":0,"checks":[]}""")
                } else {
                    LoopbackHttpReply(200, """{"status":"ok"}""")
                }
            }
            assertEquals(0, DoctorCommand.run("dev-1", "com.example.app", listOf("--assert")))
            assertEquals(1, DoctorCommand.run("dev-1", "com.example.app", listOf("--assert", "--strict")))
            assertEquals(1, DoctorCommand.run("dev-1", "com.example.app", listOf("--strict")))

            // Missing failed_warnings fails closed under --strict
            DevServerClient.requestOverride = { _, _, path, _, _ ->
                if (path == "/v1/diagnostics") {
                    LoopbackHttpReply(200, """{"healthy":true,"active_screen":"task_list","failed_errors":0}""")
                } else {
                    LoopbackHttpReply(200, """{"status":"ok"}""")
                }
            }
            assertEquals(1, DoctorCommand.run("dev-1", "com.example.app", listOf("--strict")))

            // Malformed JSON fails closed under --assert / --strict
            DevServerClient.requestOverride = { _, _, path, _, _ ->
                if (path == "/v1/diagnostics") {
                    LoopbackHttpReply(200, "{not-json")
                } else {
                    LoopbackHttpReply(200, """{"status":"ok"}""")
                }
            }
            assertEquals(1, DoctorCommand.run("dev-1", "com.example.app", listOf("--assert")))
        } finally {
            DevServerClient.androidForwardCacheDirOverride = null
            CliRuntime.removeDir(tempDir)
        }
    }
}
