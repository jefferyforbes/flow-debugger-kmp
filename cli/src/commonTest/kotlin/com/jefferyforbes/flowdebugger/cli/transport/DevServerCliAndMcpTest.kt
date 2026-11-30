package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DevServerCliAndMcpTest {

    @AfterTest
    fun tearDown() {
        DevServerClient.requestOverride = null
        CliRuntime.processExecutorOverride = null
        FlowDebuggerCli.driverModeOverride = AdbAuditClient.DRIVER_AUTO
    }

    @Test
    fun `simctl with devserver discovery supports push status scenario toggle step and crawl`() {
        val dir = PlatformFileSystem.createTempDir("fd_devserver_cli_")
        val fakeExec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                if (argv.contains("get_app_container")) 0 to dir else 0 to ""
            }
        )
        CliRuntime.processExecutorOverride = fakeExec
        try {
            val docsDir = "$dir/Documents"
            assertTrue(PlatformFileSystem.mkdirs(docsDir))
            assertTrue(
                PlatformFileSystem.writeText(
                    "$docsDir/flow_debugger_devserver.json",
                    """{"port":45454,"token":"ios-tok","platform":"ios"}"""
                )
            )
            val manifestPath = "$dir/flows.json"
            assertTrue(
                PlatformFileSystem.writeText(
                    manifestPath,
                    """{"version":2,"flows":[{"id":"demo","name":"Demo","steps":[{"name":"Home","type":"route","target":"home"}]}]}"""
                )
            )
            val baselinePath = "$dir/baseline.json"
            val auditPayload = """
                {
                  "activity": "HomeScreen",
                  "density": 2.0,
                  "screen_width_dp": 390,
                  "screen_height_dp": 844,
                  "target_threshold_dp": 44,
                  "touch_target_violations_count": 0,
                  "total_interactive_elements": 1,
                  "total_views_inspected": 2,
                  "layout_issues_count": 0,
                  "interactive_elements": [
                    {
                      "id": "cta_next",
                      "class": "ComposeSemanticsNode(Button)",
                      "width_dp": 120,
                      "height_dp": 48,
                      "passes_48dp": true,
                      "target_threshold_dp": 44,
                      "bounds_dp": {"left": 20, "top": 100, "right": 140, "bottom": 148, "width": 120, "height": 48}
                    }
                  ],
                  "defects": []
                }
            """.trimIndent()
            assertTrue(PlatformFileSystem.writeText(baselinePath, auditPayload))

            val calls = mutableListOf<String>()
            DevServerClient.requestOverride = { port, method, path, token, body ->
                assertEquals(45454, port)
                assertEquals("ios-tok", token)
                calls.add("$method $path :: ${body.orEmpty()}")
                when {
                    path == "/v1/status" -> LoopbackHttpReply(200, """{"activeScreen":"HomeScreen","playbackState":"idle"}""")
                    path.startsWith("/v1/audit") -> LoopbackHttpReply(200, auditPayload)
                    else -> LoopbackHttpReply(200, """{"ok":true}""")
                }
            }

            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "push", "BOOTED", "com.example.App", listOf("--driver", "simctl", manifestPath)
                )
            )
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "status", "BOOTED", "com.example.App", listOf("--driver", "simctl", "--json")
                )
            )
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "scenario", "BOOTED", "com.example.App", listOf("--driver", "simctl", "vip_mode")
                )
            )
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "state-toggle", "BOOTED", "com.example.App", listOf("--driver", "simctl", "promo", "true")
                )
            )
            val stepJson = """{"name":"TapNext","type":"tap","selector":{"test_tag":"cta_next"}}"""
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "dispatch-step", "BOOTED", "com.example.App", listOf("--driver", "simctl", stepJson)
                )
            )
            val sarifOut = "$dir/audit.sarif"
            assertEquals(
                0,
                FlowDebuggerCli.dispatchCommand(
                    "audit",
                    "BOOTED",
                    "com.example.App",
                    listOf("--driver", "simctl", "--baseline", baselinePath, "--format", "sarif", "-o", sarifOut, "--assert-touch", "--assert-defects")
                )
            )
            assertTrue(PlatformFileSystem.exists(sarifOut))
            assertTrue(calls.any { it.startsWith("POST /v1/manifest") })
            assertTrue(calls.any { it.startsWith("POST /v1/scenario") })
            assertTrue(calls.any { it.startsWith("POST /v1/state-toggle") })
            assertTrue(calls.any { it.startsWith("POST /v1/step") })
            assertTrue(calls.any { it.startsWith("GET /v1/audit") })
        } finally {
            PlatformFileSystem.deleteRecursively(dir)
        }
    }

    @Test
    fun `FlowDebuggerMcpServer handles initialize tools list and bounded tool call spillover`() {
        val initReq = SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""")!!
        val initRes = FlowDebuggerMcpServer.handleJsonRpcRequest(initReq)
        assertNotNull(initRes)
        assertTrue(initRes.contains("flow_debugger"))

        val listReq = SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")!!
        val listRes = FlowDebuggerMcpServer.handleJsonRpcRequest(listReq)
        assertNotNull(listRes)
        assertTrue(listRes.contains("fd_audit"))
        assertTrue(listRes.contains("fd_dispatch_step"))
        assertTrue(listRes.contains("fd_push_manifest"))

        val hugePayload = "X".repeat(5000)
        val bounded = FlowDebuggerMcpServer.boundWithSpillover("fd_audit", 99, hugePayload)
        assertTrue(bounded.length < 4096)
        assertTrue(bounded.contains(".artifacts/flow-debugger/fd_audit_99.txt"))
        PlatformFileSystem.delete(".artifacts/flow-debugger/fd_audit_99.txt")
    }
}
