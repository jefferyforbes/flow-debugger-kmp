package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import com.jefferyforbes.flowdebugger.cli.mcp.McpToolCatalog
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CliAndMcpSurfaceContractTest {

    @AfterTest
    fun tearDown() {
        CliRuntime.processExecutorOverride = null
        CliRuntime.stdoutWriterOverride = null
        DevServerClient.requestOverride = null
    }

    @Test
    fun `McpToolCatalog exposes at most 15 unique tools and every tool is dispatched by FlowDebuggerMcpServer`() {
        val catalog = McpToolCatalog.buildToolsListResult()
        val tools = SafeJson.arrayOrNull(catalog["tools"]) ?: emptyList()
        assertTrue(tools.isNotEmpty(), "MCP tool catalog must not be empty")
        assertTrue(tools.size <= 15, "MCP tool catalog must stay <= 15 tools (found ${tools.size})")

        val names = tools.mapNotNull { el ->
            val obj = SafeJson.objOrNull(el)
            val name = SafeJson.strOrNull(obj?.get("name"))
            val desc = SafeJson.strOrNull(obj?.get("description"))
            assertTrue(!desc.isNullOrBlank(), "Tool '$name' must have a non-empty description")
            name
        }
        assertTrue(names.size == tools.size, "Every catalog entry must declare a string name")
        assertTrue(names.toSet().size == names.size, "MCP tool names must be unique")

        CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { _, _ -> 1 to "" })
        DevServerClient.requestOverride = { _, _, _, _, _ -> LoopbackHttpReply(500, "{}") }

        for ((index, toolName) in names.withIndex()) {
            val req = SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":${index + 1},"method":"tools/call","params":{"name":"$toolName","arguments":{"driver":"devserver"}}}"""
            )!!
            val resp = FlowDebuggerMcpServer.handleJsonRpcRequest(req, seq = index + 1).orEmpty()
            assertFalse(
                resp.contains("Unknown tool"),
                "Cataloged MCP tool '$toolName' was rejected as unknown by FlowDebuggerMcpServer: $resp"
            )
        }
    }

    @Test
    fun `FlowDebuggerCli printUsage documents every routed command`() {
        val lines = mutableListOf<String>()
        CliRuntime.stdoutWriterOverride = { line -> lines += line }
        FlowDebuggerCli.printUsage()
        val usage = lines.joinToString("\n")

        for (route in FlowDebuggerCli.routedCommandNames) {
            val kebab = route.replace('_', '-')
            assertTrue(
                usage.contains(route) || usage.contains(kebab),
                "Routed CLI command '$route' (or '$kebab') is missing from FlowDebuggerCli.printUsage()"
            )
        }
    }
}
