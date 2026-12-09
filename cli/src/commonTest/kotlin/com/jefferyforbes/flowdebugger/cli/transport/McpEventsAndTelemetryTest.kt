package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.AutonomousCliCommands
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class McpEventsAndTelemetryTest {

    @AfterTest
    fun tearDown() {
        DevServerClient.requestOverride = null
        CliRuntime.stdoutWriterOverride = null
    }

    @Test
    fun `MCP tools list stays within 15 tool cap and exposes fd_events and include_events`() {
        val listReq = SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")!!
        val listRaw = FlowDebuggerMcpServer.handleJsonRpcRequest(listReq)
        assertNotNull(listRaw)
        val root = SafeJson.parseObjectOrNull(listRaw)!!
        val tools = SafeJson.arrayOrNull(SafeJson.objOrNull(root["result"])?.get("tools"))!!
        assertTrue(tools.size <= 15, "Expected <= 15 MCP tools, found ${tools.size}")
        assertTrue(listRaw.contains("\"fd_events\""))
        assertTrue(listRaw.contains("\"include_events\""))
    }

    @Test
    fun `DevServerClient and CLI events subcommand query and clear telemetry ring buffer`() {
        val seen = mutableListOf<String>()
        val stdout = StringBuilder()
        CliRuntime.stdoutWriterOverride = { stdout.append(it) }
        DevServerClient.requestOverride = { _, method, path, _, body ->
            seen += "$method $path ${body.orEmpty()}".trim()
            when {
                path.startsWith("/v1/events/clear") -> LoopbackHttpReply(200, """{"ok":true,"command":"clear_events"}""")
                path.startsWith("/v1/events") -> LoopbackHttpReply(200, """{"latest_seq":3,"count":1,"events":[{"seq":3,"kind":"http","name":"POST /cart","status_code":500}]}""")
                path == "/v1/act" -> LoopbackHttpReply(200, """{"dispatched":true,"step":"tap","settled":true,"screen_changed":false,"previous_fingerprint":"a","current_fingerprint":"a","screen":{"screen_fingerprint":"a","activity":"A","density":1.0,"screen_width_dp":400,"screen_height_dp":800,"target_threshold_dp":48,"touch_target_violations_count":0,"layout_issues_count":0,"total_interactive_elements":0},"events":[{"seq":3,"kind":"http","name":"POST /cart","status_code":500}]}""")
                else -> LoopbackHttpReply(404, """{"error":"not found"}""")
            }
        }

        val ep = DevServerClient.EndpointConfig(port = 43210, token = "tok", platform = "desktop")
        val evReply = DevServerClient.fetchEventsJson(ep, sinceSeq = 2L, kind = "HTTP", limit = 10)
        assertEquals(200, evReply.statusCode)
        assertTrue(seen.any { it.contains("GET /v1/events?since_seq=2&kind=http&limit=10") })

        val clrReply = DevServerClient.clearEvents(ep)
        assertEquals(200, clrReply.statusCode)
        assertTrue(seen.any { it.startsWith("POST /v1/events/clear") })

        val actReply = DevServerClient.dispatchActJson(
            ep,
            """{"name":"tap","type":"tap"}""",
            DevServerClient.ActOptions(includeEvents = true)
        )
        assertEquals(200, actReply.statusCode)
        assertTrue(seen.any { it.contains("POST /v1/act") && it.contains("\"include_events\":true") })

        assertEquals("events", FlowDebuggerCli.resolveCommandRoute("events"))
    }
}
