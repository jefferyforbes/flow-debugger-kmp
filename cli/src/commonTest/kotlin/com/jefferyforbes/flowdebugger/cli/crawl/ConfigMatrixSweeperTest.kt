package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConfigMatrixSweeperTest {

    @AfterTest
    fun tearDown() {
        DevServerClient.requestOverride = null
    }

    @Test
    fun `resolveCsv validates presets and sweep restores defaults in finally`() {
        val (cells, err) = ConfigMatrixCell.resolveCsv("default,font_2x,dark,rtl,recreate")
        assertNull(err)
        assertEquals(5, cells?.size)
        assertEquals(2.0f, cells!![1].fontScale)
        assertTrue(cells[4].recreate)

        val (bad, badErr) = ConfigMatrixCell.resolveCsv("font_2x,unknown_cell")
        assertNull(bad)
        assertNotNull(badErr)

        val calls = mutableListOf<String>()
        var lastBody = ""
        DevServerClient.requestOverride = { _, method, path, _, body ->
            calls += "$method $path ${body.orEmpty()}".trim()
            when {
                path == "/v1/env" -> {
                    lastBody = body.orEmpty()
                    LoopbackHttpReply(200, "{}")
                }
                path.startsWith("/v1/waitForIdle") -> LoopbackHttpReply(200, """{"idle":true}""")
                path.startsWith("/v1/screen") -> {
                    val defects = if (lastBody.contains("2.0")) {
                        """[{"type":"text_overflow","severity":"ERROR","element_id":"title","message":"clipped"}]"""
                    } else {
                        "[]"
                    }
                    LoopbackHttpReply(200, """{"touch_target_violations_count":0,"defects":$defects}""")
                }
                else -> LoopbackHttpReply(404, "{}")
            }
        }

        val ep = DevServerClient.EndpointConfig(port = 41222, token = "tok", platform = "desktop")
        val outcomes = ConfigMatrixSweeper.sweep(ep, listOf(cells[0], cells[1]))
        assertEquals(2, outcomes.size)
        assertTrue(outcomes[0].passed)
        assertFalse(outcomes[1].passed)
        assertEquals(1, outcomes[1].errorDefectsCount)
        val envPosts = calls.filter { it.startsWith("POST /v1/env") }
        assertTrue(envPosts.size == 3 && envPosts.all { it.contains("\"reset\":true") })
    }

    @Test
    fun `CLI and MCP expose env command config-matrix flag and fd_env within 15 tools`() {
        assertEquals("env", FlowDebuggerCli.resolveCommandRoute("env"))
        val (cfg, err) = CrawlCommand.parseCrawlArgs(listOf("--config-matrix", "font_2x,rtl"))
        assertNull(err)
        assertEquals("font_2x,rtl", cfg?.configMatrixSpec)

        val listRaw = FlowDebuggerMcpServer.handleJsonRpcRequest(
            SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":14,"method":"tools/list"}""")!!
        )!!
        val tools = SafeJson.arrayOrNull(SafeJson.objOrNull(SafeJson.parseObjectOrNull(listRaw)!!["result"])?.get("tools"))!!
        assertTrue(tools.size <= 15, "Expected <= 15 tools, got ${tools.size}")
        assertTrue(listRaw.contains("\"fd_env\""))
        assertTrue(listRaw.contains("\"config_matrix\""))
    }
}
