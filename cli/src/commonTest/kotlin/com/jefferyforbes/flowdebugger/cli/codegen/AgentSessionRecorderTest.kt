package com.jefferyforbes.flowdebugger.cli.codegen

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentSessionRecorderTest {

    @AfterTest
    fun tearDown() {
        AgentSessionRecorder.clear()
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

    private fun extractText(rpcRaw: String): String {
        val root = SafeJson.parseObjectOrNull(rpcRaw) ?: return ""
        val result = SafeJson.objOrNull(root["result"]) ?: return ""
        val first = SafeJson.arrayOrNull(result["content"])?.firstOrNull()?.let { SafeJson.objOrNull(it) }
        return SafeJson.strOrNull(first?.get("text")).orEmpty()
    }
}
