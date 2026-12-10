package com.jefferyforbes.flowdebugger.cli.codegen

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import com.jefferyforbes.flowdebugger.cli.mcp.McpArgs
import com.jefferyforbes.flowdebugger.cli.mcp.McpFileWriter
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentSessionRecorderTest {

    @AfterTest
    fun tearDown() {
        AgentSessionRecorder.clear()
        DevServerClient.requestOverride = null
        CliRuntime.processExecutorOverride = null
    }

    @Test
    fun `recorder captures steps with fallback selectors and exports ComposeUiTest and FlowManifest`() {
        AgentSessionRecorder.start()
        AgentSessionRecorder.recordStepJson("""{"type":"tap","selector":{"test_tag":"buy_now"}}""")
        AgentSessionRecorder.recordStepJson("""{"type":"long_press","selector":{"content_desc":"More options"}}""")
        AgentSessionRecorder.recordStepJson("""{"type":"swipe","selector":{"text":"Cart items"},"direction":"left"}""")
        AgentSessionRecorder.recordStepJson("""{"type":"assert","selector":{"test_tag":"total_label"},"expected_text":"£12.00"}""")
        AgentSessionRecorder.recordStepJson("""{"type":"back"}""")

        val recorded = AgentSessionRecorder.stop()
        assertFalse(AgentSessionRecorder.isRecording())
        assertEquals(5, recorded.size)

        val composeCode = JourneyTestExporter.exportComposeUiTest("CheckoutFlow", recorded)
        assertTrue(composeCode.contains("""onNodeWithTag("buy_now").performClick()"""))
        assertTrue(composeCode.contains("""onNodeWithContentDescription("More options").performTouchInput { longClick() }"""))
        assertTrue(composeCode.contains("""onNodeWithText("Cart items").performTouchInput { swipeLeft() }"""))
        assertTrue(composeCode.contains("""assertTextContains("£12.00", substring = true)"""))
        assertTrue(composeCode.contains("// System back navigation"))

        val manifestJson = JourneyTestExporter.exportFlowManifest("checkout_flow", recorded, "com.store.app")
        assertTrue(manifestJson.contains("\"app_id\":\"com.store.app\""))
        assertTrue(manifestJson.contains("\"long_press\""))
    }

    @Test
    fun `MCP fd_playback record_start stop and export_test work end to end`() {
        val startResp = FlowDebuggerMcpServer.handleJsonRpcRequest(
            SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"fd_playback","arguments":{"action":"record_start"}}}""")!!
        )!!
        assertTrue(extractText(startResp).contains("\"recording\":true"))

        AgentSessionRecorder.recordStepJson("""{"type":"tap","selector":{"test_tag":"ok_btn"}}""")

        val stopResp = FlowDebuggerMcpServer.handleJsonRpcRequest(
            SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"fd_playback","arguments":{"action":"record_stop"}}}""")!!
        )!!
        assertTrue(extractText(stopResp).contains("\"recorded_steps\":1"))

        val exportResp = FlowDebuggerMcpServer.handleJsonRpcRequest(
            SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"fd_playback","arguments":{"action":"export_test","test_name":"Smoke","format":"compose"}}}""")!!
        )!!
        val exportText = extractText(exportResp)
        assertTrue(exportText.contains("class SmokeTest"))
        assertTrue(exportText.contains("ok_btn"))
    }

    @Test
    fun `MCP fd_act resolves screen refs into exported tests and skips failed steps`() {
        val dir = PlatformFileSystem.createTempDir("mcp_ref_record_")
        try {
            CompareFiles.mkdirs("$dir/Documents")
            CompareFiles.write(
                "$dir/Documents/flow_debugger_devserver.json",
                """{"port":41234,"token":"tok","platform":"ios"}"""
            )
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    if (argv.contains("get_app_container")) 0 to dir else 0 to ""
                }
            )
            var shouldFailAct = false
            DevServerClient.requestOverride = { _, _, path, _, _ ->
                when {
                    path == "/v1/status" -> LoopbackHttpReply(200, """{"ok":true}""")
                    path.startsWith("/v1/screen") -> LoopbackHttpReply(
                        200,
                        """{"elements":[{"ref":"e1","test_tag":"checkout_btn","text":"Checkout"}]}"""
                    )
                    path == "/v1/act" && shouldFailAct -> LoopbackHttpReply(422, """{"error":"Missing element"}""")
                    path == "/v1/act" -> LoopbackHttpReply(200, """{"dispatched":true,"settled":true,"screen":{"elements":[]}}""")
                    else -> LoopbackHttpReply(200, "{}")
                }
            }

            // Start recording and observe screen so ref e1 is indexed
            FlowDebuggerMcpServer.handleJsonRpcRequest(
                SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"fd_playback","arguments":{"action":"record_start"}}}""")!!
            )
            FlowDebuggerMcpServer.handleJsonRpcRequest(
                SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"fd_screen","arguments":{"driver":"simctl","package":"com.example.app"}}}""")!!
            )

            // Failed act must NOT be recorded
            shouldFailAct = true
            val failedAct = FlowDebuggerMcpServer.handleJsonRpcRequest(
                SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"fd_act","arguments":{"driver":"simctl","package":"com.example.app","ref":"e1","action":"tap"}}}""")!!
            )!!
            assertTrue(failedAct.contains("\"isError\":true"))
            assertEquals(0, AgentSessionRecorder.snapshot().size)

            // Successful ref-based act graduates into durable test_tag selector
            shouldFailAct = false
            val okAct = FlowDebuggerMcpServer.handleJsonRpcRequest(
                SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":13,"method":"tools/call","params":{"name":"fd_act","arguments":{"driver":"simctl","package":"com.example.app","ref":"e1","action":"tap"}}}""")!!
            )!!
            assertTrue(okAct.contains("\"isError\":false"))
            assertEquals(1, AgentSessionRecorder.snapshot().size)

            val exportResp = FlowDebuggerMcpServer.handleJsonRpcRequest(
                SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":14,"method":"tools/call","params":{"name":"fd_playback","arguments":{"action":"export_test","test_name":"RefFlow","format":"compose"}}}""")!!
            )!!
            val exportText = extractText(exportResp)
            assertTrue(exportText.contains("""onNodeWithTag("checkout_btn").performClick()"""))
        } finally {
            PlatformFileSystem.deleteRecursively(dir)
        }
    }

    @Test
    fun `McpArgs coerces typed JSON integers and McpFileWriter creates nested parent directories`() {
        val args = SafeJson.parseObjectOrNull("""{"max_states":20,"min_touch_target":"48","assert_touch":true}""")!!
        assertEquals(20, McpArgs.int(args, "max_states"))
        assertEquals(48, McpArgs.int(args, "min_touch_target"))
        assertTrue(McpArgs.isTruthy(args["assert_touch"]))

        val tmpRoot = PlatformFileSystem.createTempDir("mcp_writer_test")
        try {
            val nestedFile = "$tmpRoot/a/b/c/exported.kt"
            val (ok, err) = McpFileWriter.writeText(nestedFile, "class Test")
            assertTrue(ok, "Expected nested write success, err=$err")
            assertTrue(CliRuntime.fileExists(nestedFile))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpRoot)
        }
    }

    private fun extractText(rpcRaw: String): String {
        val root = SafeJson.parseObjectOrNull(rpcRaw) ?: return ""
        val result = SafeJson.objOrNull(root["result"]) ?: return ""
        val first = SafeJson.arrayOrNull(result["content"])?.firstOrNull()?.let { SafeJson.objOrNull(it) }
        return SafeJson.strOrNull(first?.get("text")).orEmpty()
    }
}
