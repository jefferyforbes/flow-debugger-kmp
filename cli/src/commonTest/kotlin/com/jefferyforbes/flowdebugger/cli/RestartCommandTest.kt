package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RestartCommandTest {

    private val stdout = mutableListOf<String>()
    private val adbCalls = mutableListOf<List<String>>()
    private val originalAdbRunner = DevServerClient.adbCommandRunner

    @BeforeTest
    fun setUp() {
        stdout.clear()
        adbCalls.clear()
        CliRuntime.stdoutWriterOverride = { stdout += it }
        CliRuntime.sleeperOverride = { }
        FlowDebuggerCli.resolvedDeviceSerialCache = null
        FlowDebuggerCli.hasResolvedDeviceSerial = false
        DevServerClient.androidForwardCacheDirOverride = null
        DevServerClient.clearAndroidForwardCache()
    }

    @AfterTest
    fun tearDown() {
        CliRuntime.stdoutWriterOverride = null
        CliRuntime.sleeperOverride = null
        DevServerClient.requestOverride = null
        DevServerClient.adbCommandRunner = originalAdbRunner
        DevServerClient.androidForwardCacheDirOverride = null
        FlowDebuggerCli.resolvedDeviceSerialCache = null
        FlowDebuggerCli.hasResolvedDeviceSerial = false
        DevServerClient.clearAndroidForwardCache()
    }

    @Test
    fun `restart stops launches reconnects and evaluates screen http and healthy assertions`() {
        val tempDir = CliRuntime.createTempDir("/tmp", "fd-restart-test-")
        DevServerClient.androidForwardCacheDirOverride = tempDir
        var restartEpoch = 1
        DevServerClient.adbCommandRunner = { args ->
            adbCalls += args
            when {
                args.contains("resolve-activity") -> 0 to "com.example.relay/.MainActivity"
                args.contains("force-stop") -> {
                    restartEpoch++
                    0 to ""
                }
                args.contains("start") -> 0 to "Status: ok"
                args.contains("cat") -> 0 to """{"port":54322,"token":"tok-$restartEpoch","package":"com.example.relay","pid":${999 + restartEpoch},"platform":"android"}"""
                args.contains("forward") -> 0 to "54322"
                else -> 0 to ""
            }
        }
        DevServerClient.requestOverride = { _, _, path, _, _ ->
            when {
                path == "/v1/health" -> LoopbackHttpReply(200, """{"status":"ok"}""")
                path == "/v1/status" -> LoopbackHttpReply(200, """{"activeScreen":"task_list"}""")
                path.startsWith("/v1/events") -> LoopbackHttpReply(
                    200,
                    """{"events":[{"seq":1,"timestamp_ms":10,"kind":"http","name":"POST /v1/auth/refresh","status_code":200}]}"""
                )
                path == "/v1/diagnostics" -> LoopbackHttpReply(
                    200,
                    """{"healthy":true,"active_screen":"task_list","failed_errors":0,"failed_warnings":0,"failed_http_count":0,"exception_count":0,"checks":[]}"""
                )
                else -> LoopbackHttpReply(404, "{}")
            }
        }
        try {
            val okRc = RestartCommand.run(
                device = "pixel-10",
                targetPackage = "com.example.relay",
                args = listOf(
                    "--settle-ms", "0",
                    "--assert-screen", "task_list",
                    "--assert-http", "POST /v1/auth/refresh:200",
                    "--assert-healthy"
                )
            )
            assertEquals(0, okRc)
            assertTrue(adbCalls.any { it.contains("force-stop") && it.contains("com.example.relay") })
            assertTrue(adbCalls.any { it.contains("start") && it.contains("'com.example.relay/.MainActivity'") })
            assertTrue(stdout.last().contains("\"assertions_passed\":true"))

            val badRc = RestartCommand.run(
                device = "pixel-10",
                targetPackage = "com.example.relay",
                args = listOf("--settle-ms", "0", "--assert-screen", "auth")
            )
            assertEquals(1, badRc)
            assertTrue(stdout.last().contains("\"assertions_passed\":false"))
        } finally {
            CliRuntime.removeDir(tempDir)
        }
    }

    @Test
    fun `restart rejects shell injection in package and activity and detects am start errors`() {
        assertEquals(1, RestartCommand.run("pixel-10", "com.bad;rm -rf /", emptyList()))
        assertEquals(1, RestartCommand.run("pixel-10", "com.example.relay", listOf("--activity", "com.example.relay/.Main;id")))

        val tempDir = CliRuntime.createTempDir("/tmp", "fd-restart-err-")
        DevServerClient.androidForwardCacheDirOverride = tempDir
        DevServerClient.adbCommandRunner = { args ->
            when {
                args.contains("resolve-activity") -> 0 to "com.example.relay/.MainActivity"
                args.contains("force-stop") -> 0 to ""
                args.contains("start") -> 0 to "Error: Activity class does not exist."
                else -> 0 to ""
            }
        }
        try {
            assertEquals(1, RestartCommand.run("pixel-10", "com.example.relay", listOf("--settle-ms", "0")))
        } finally {
            CliRuntime.removeDir(tempDir)
        }
    }

    @Test
    fun `restart rejects stale devserver token and fails on non 2xx post restart reply`() {
        val tempDir = CliRuntime.createTempDir("/tmp", "fd-restart-stale-")
        DevServerClient.androidForwardCacheDirOverride = tempDir
        var catCalls = 0
        DevServerClient.adbCommandRunner = { args ->
            when {
                args.contains("resolve-activity") -> 0 to "com.example.relay/.MainActivity"
                args.contains("force-stop") -> 0 to ""
                args.contains("start") -> 0 to "Status: ok"
                args.contains("cat") -> {
                    catCalls++
                    val tok = if (catCalls <= 2) "tok-old" else "tok-new"
                    0 to """{"port":54322,"token":"$tok","package":"com.example.relay","pid":${100 + catCalls},"platform":"android"}"""
                }
                args.contains("forward") -> 0 to "54322"
                else -> 0 to ""
            }
        }
        DevServerClient.requestOverride = { _, _, path, _, _ ->
            when {
                path == "/v1/status" -> LoopbackHttpReply(200, """{"activeScreen":"task_list"}""")
                path.startsWith("/v1/events") -> LoopbackHttpReply(200, """{"events":[]}""")
                path == "/v1/diagnostics" -> LoopbackHttpReply(500, """{"error":"boom"}""")
                else -> LoopbackHttpReply(404, "{}")
            }
        }
        try {
            val rc = RestartCommand.run("pixel-10", "com.example.relay", listOf("--settle-ms", "0", "--timeout-ms", "2000"))
            assertEquals(1, rc)
            assertTrue(catCalls >= 3, "Expected awaitDevServer to reject stale token and re-poll")
        } finally {
            CliRuntime.removeDir(tempDir)
        }
    }

    @Test
    fun `faults command rejects invalid flag values and conflicting persistence flags`() {
        assertEquals(1, AutonomousCliCommands.dispatchFaults("dev-1", "com.example.relay", listOf("--no-persist", "--consume-once")))
        assertEquals(1, AutonomousCliCommands.dispatchFaults("dev-1", "com.example.relay", listOf("--persist", "--no-persist")))
        assertEquals(1, AutonomousCliCommands.dispatchFaults("dev-1", "com.example.relay", listOf("--offline", "maybe")))
        assertEquals(1, AutonomousCliCommands.dispatchFaults("dev-1", "com.example.relay", listOf("--offline=maybe")))
        assertEquals(1, AutonomousCliCommands.dispatchFaults("dev-1", "com.example.relay", listOf("--offline")))
        assertEquals(1, AutonomousCliCommands.dispatchFaults("dev-1", "com.example.relay", listOf("--clock-offset-ms", "abc")))
        assertEquals(1, AutonomousCliCommands.dispatchFaults("dev-1", "com.example.relay", listOf("--clock-offset-ms=abc")))
        assertEquals(1, AutonomousCliCommands.dispatchFaults("dev-1", "com.example.relay", listOf("--clock-offset-ms")))
        assertEquals(1, AutonomousCliCommands.dispatchFaults("dev-1", "com.example.relay", listOf("--override", "bad-spec")))
        assertEquals(1, AutonomousCliCommands.dispatchFaults("dev-1", "com.example.relay", listOf("--override", "   =500")))
        assertEquals(1, AutonomousCliCommands.dispatchFaults("dev-1", "com.example.relay", listOf("--override", "/a=500:10:extra")))
        assertEquals(1, AutonomousCliCommands.dispatchFaults("dev-1", "com.example.relay", listOf("--override", "/a=500:-5")))
    }

    @Test
    fun `restart rejects mismatched activity package and quotes inner class component`() {
        assertEquals(1, RestartCommand.run("pixel-10", "com.example.a", listOf("--activity", "com.example.b/.Main")))

        val tempDir = CliRuntime.createTempDir("/tmp", "fd-restart-dollar-")
        DevServerClient.androidForwardCacheDirOverride = tempDir
        var restartEpoch = 1
        DevServerClient.adbCommandRunner = { args ->
            adbCalls += args
            when {
                args.contains("force-stop") -> {
                    restartEpoch++
                    0 to ""
                }
                args.contains("start") -> 0 to "Status: ok"
                args.contains("cat") -> 0 to """{"port":54322,"token":"tok-$restartEpoch","package":"com.example.relay","pid":${200 + restartEpoch},"platform":"android"}"""
                args.contains("forward") -> 0 to "54322"
                else -> 0 to ""
            }
        }
        DevServerClient.requestOverride = { _, _, path, _, _ ->
            when {
                path == "/v1/status" -> LoopbackHttpReply(200, """{"activeScreen":"task_list"}""")
                path.startsWith("/v1/events") -> LoopbackHttpReply(
                    200,
                    """{"events":[{"seq":1,"timestamp_ms":1,"kind":"http","name":"GET /v1/fail","status_code":null}]}"""
                )
                path == "/v1/diagnostics" -> LoopbackHttpReply(200, """{"healthy":true,"failed_errors":0,"failed_warnings":0,"checks":[]}""")
                else -> LoopbackHttpReply(404, "{}")
            }
        }
        try {
            val rc = RestartCommand.run(
                device = "pixel-10",
                targetPackage = "com.example.relay",
                args = listOf(
                    "--activity", "com.example.relay/.Outer\$Inner",
                    "--settle-ms", "0",
                    "--assert-http", "GET /v1/fail:0"
                )
            )
            assertEquals(0, rc)
            assertTrue(adbCalls.any { it.contains("'com.example.relay/.Outer\$Inner'") })
        } finally {
            CliRuntime.removeDir(tempDir)
        }
    }
}
