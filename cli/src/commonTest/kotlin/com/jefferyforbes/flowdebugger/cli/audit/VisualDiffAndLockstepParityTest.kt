package com.jefferyforbes.flowdebugger.cli.audit

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.mcp.FlowDebuggerMcpServer
import com.jefferyforbes.flowdebugger.cli.parity.ParityCommand
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VisualDiffAndLockstepParityTest {

    @AfterTest
    fun tearDown() {
        DevServerClient.requestOverride = null
    }

    @Test
    fun `VisualDiffEngine parses SSIM output clusters changed regions and fast-paths identical files`() {
        assertEquals(0.992345, VisualDiffEngine.parseSsimAll("[Parsed_ssim_1 @ 0x0] SSIM Y:0.991 U:0.995 V:0.996 All:0.992345 (21.15)"))
        assertNull(VisualDiffEngine.parseSsimAll("no ssim line"))

        val gray = ByteArray(64 * 64) { 0 }
        for (y in 8 until 16) {
            for (x in 16 until 32) {
                gray[y * 64 + x] = 120.toByte()
            }
        }
        val (ratio, regions) = VisualDiffEngine.extractChangedRegions(gray, 64, 64)
        assertTrue(ratio > 0.03)
        assertEquals(1, regions.size)
        val region = regions.single()
        assertEquals(0.25, region.xPct, 0.001)
        assertEquals(0.125, region.yPct, 0.001)
        assertEquals(0.25, region.widthPct, 0.001)
        assertEquals(0.125, region.heightPct, 0.001)

        val dir = CliRuntime.createTempDir("/tmp", "fd_vdiff_test_")
        try {
            val imgA = "$dir/a.png"
            val imgB = "$dir/b.png"
            val sampleBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
            assertTrue(CliRuntime.writeFileBytes(imgA, sampleBytes))
            assertTrue(CliRuntime.writeFileBytes(imgB, sampleBytes))

            val identical = VisualDiffEngine.compareImages(imgA, imgB)
            assertTrue(identical.passed)
            assertEquals(1.0, identical.ssim)
            assertEquals(0.0, identical.changedPixelRatio)

            val missing = VisualDiffEngine.compareImages(imgA, "$dir/missing.png")
            assertFalse(missing.passed)
            assertNotNull(missing.error)
        } finally {
            CliRuntime.removeDir(dir)
        }
    }

    @Test
    fun `ParityCommand lockstep detects exact step of divergence between two endpoints`() {
        var stepCounterA = 0
        var stepCounterB = 0
        DevServerClient.requestOverride = { port, _, path, _, _ ->
            if (path == "/v1/act") {
                if (port == 41001) {
                    val idx = stepCounterA++
                    val elems = if (idx == 0) """[{"test_tag":"home","class":"Box"}]""" else """[{"test_tag":"checkout","class":"Box"},{"test_tag":"pay_btn","class":"Button"}]"""
                    LoopbackHttpReply(200, """{"dispatched":true,"settled":true,"screen":{"elements":$elems,"defects":[]}}""")
                } else {
                    val idx = stepCounterB++
                    val elems = if (idx == 0) """[{"test_tag":"home","class":"Box"}]""" else """[{"test_tag":"checkout","class":"Box"}]"""
                    LoopbackHttpReply(200, """{"dispatched":true,"settled":true,"screen":{"elements":$elems,"defects":[]}}""")
                }
            } else {
                LoopbackHttpReply(404, "{}")
            }
        }

        val epA = DevServerClient.EndpointConfig(41001, "tokA", "android")
        val epB = DevServerClient.EndpointConfig(41002, "tokB", "ios")
        val steps = listOf("""{"name":"open","type":"tap"}""", """{"name":"checkout","type":"tap"}""")
        val result = ParityCommand.compareJourneyLockstep(epA, epB, steps, minTouchA = 48, minTouchB = 44)

        assertFalse(result.inSync)
        assertEquals(2, result.stepsExecuted)
        assertEquals(1, result.firstDivergenceStep)
        assertTrue(result.stepReports[0].inSync)
        assertFalse(result.stepReports[1].inSync)
        assertEquals(listOf("pay_btn|Button"), result.stepReports[1].missingInB)
    }

    @Test
    fun `MCP tools list has exactly 15 tools including fd_parity and routes visual-diff CLI`() {
        assertEquals("visual_diff", FlowDebuggerCli.resolveCommandRoute("visual-diff"))

        val listRaw = FlowDebuggerMcpServer.handleJsonRpcRequest(
            SafeJson.parseObjectOrNull("""{"jsonrpc":"2.0","id":15,"method":"tools/list"}""")!!
        )!!
        val tools = SafeJson.arrayOrNull(SafeJson.objOrNull(SafeJson.parseObjectOrNull(listRaw)!!["result"])?.get("tools"))!!
        assertEquals(15, tools.size)
        assertTrue(listRaw.contains("\"fd_events\""))
        assertTrue(listRaw.contains("\"fd_env\""))
        assertTrue(listRaw.contains("\"fd_parity\""))
        assertTrue(listRaw.contains("\"baseline_image\""))

        DevServerClient.requestOverride = { _, _, path, _, _ ->
            if (path == "/v1/act") {
                LoopbackHttpReply(200, """{"dispatched":true,"settled":true,"screen":{"elements":[{"test_tag":"cta","class":"Button"}],"defects":[]}}""")
            } else {
                LoopbackHttpReply(200, """{"idle":true}""")
            }
        }
        val parityRpc = FlowDebuggerMcpServer.handleJsonRpcRequest(
            SafeJson.parseObjectOrNull(
                """{"jsonrpc":"2.0","id":16,"method":"tools/call","params":{"name":"fd_parity","arguments":{"port_a":41001,"port_b":41002,"steps_json":"[{\"name\":\"tap\",\"type\":\"tap\"}]","assert":true}}}"""
            )!!
        )!!
        assertTrue(parityRpc.contains("in_sync"))
        assertTrue(parityRpc.contains("\"isError\":false"))
    }

    @Test
    fun `ParityCommand compareEndpoints fails when endpoints return transport or HTTP errors`() {
        val epA = DevServerClient.EndpointConfig(41001, "tokA", "android")
        val epB = DevServerClient.EndpointConfig(41002, "tokB", "ios")

        DevServerClient.requestOverride = { _, _, _, _, _ ->
            LoopbackHttpReply(0, "", "Connection refused")
        }
        val deadResult = ParityCommand.compareEndpoints(epA, epB)
        assertFalse(deadResult.inSync)
        assertTrue(deadResult.reportJson.contains("\"in_sync\":false"))
        assertTrue(deadResult.reportJson.contains("\"status_a\":0"))
        assertTrue(deadResult.reportJson.contains("\"status_b\":0"))
        assertTrue(deadResult.reportJson.contains("Connection refused"))

        DevServerClient.requestOverride = { _, _, _, _, _ ->
            LoopbackHttpReply(401, """{"error":"Unauthorized"}""")
        }
        val unauthResult = ParityCommand.compareEndpoints(epA, epB)
        assertFalse(unauthResult.inSync)
        assertTrue(unauthResult.reportJson.contains("\"status_a\":401"))
        assertTrue(unauthResult.reportJson.contains("\"status_b\":401"))

        DevServerClient.requestOverride = { port, _, _, _, _ ->
            if (port == 41001) {
                LoopbackHttpReply(200, """{"elements":[{"test_tag":"home","class":"Box"}]}""")
            } else {
                LoopbackHttpReply(500, """{"error":"boom"}""")
            }
        }
        val partialFail = ParityCommand.compareEndpoints(epA, epB)
        assertFalse(partialFail.inSync)
        assertTrue(partialFail.reportJson.contains("\"status_a\":200"))
        assertTrue(partialFail.reportJson.contains("\"status_b\":500"))
        assertEquals(listOf("home|Box"), partialFail.missingInB)
    }
}
