package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.diagnostics.DiagnosticsRegistry
import com.jefferyforbes.flowdebugger.faults.FaultRegistry
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class DevServerRouterTest {

    @BeforeTest
    fun setUp() {
        FlowDebuggerController.resetForTesting()
        FaultRegistry.resetForTesting()
        DiagnosticsRegistry.clear()
        TelemetryRingBuffer.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        FlowDebuggerController.resetForTesting()
        FaultRegistry.resetForTesting()
        DiagnosticsRegistry.clear()
        TelemetryRingBuffer.resetForTesting()
    }

    @Test
    fun `health endpoint is unauthenticated while protected routes require token`() = runTest {
        val health = DevServerRouter.handleRequestSuspend(
            HttpFrameCodec.HttpRequest("GET", "/v1/health", emptyMap(), emptyMap(), ""),
            expectedToken = "secret-token"
        )
        assertEquals(200, health.statusCode)
        assertTrue(health.bodyJson.contains("\"status\":\"ok\""))

        val unauth = DevServerRouter.handleRequestSuspend(
            HttpFrameCodec.HttpRequest("GET", "/v1/status", emptyMap(), emptyMap(), ""),
            expectedToken = "secret-token"
        )
        assertEquals(401, unauth.statusCode)

        val wrong = DevServerRouter.handleRequestSuspend(
            HttpFrameCodec.HttpRequest(
                method = "GET",
                path = "/v1/status",
                query = emptyMap(),
                headers = mapOf("x-flowdebugger-token" to "wrong-token"),
                body = ""
            ),
            expectedToken = "secret-token"
        )
        assertEquals(401, wrong.statusCode)
    }

    @Test
    fun `manifest upload preset playback scenario state toggles and overlay routes update controller`() = runTest {
        val token = "tok-123"
        val headers = mapOf("x-flowdebugger-token" to token)
        val manifest = """
            {
              "version": 2,
              "flows": [
                {
                  "id": "smoke",
                  "name": "Smoke Journey",
                  "steps": [
                    { "name": "Home", "type": "route", "target": "home" },
                    { "name": "Cart", "type": "route", "target": "cart" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val upload = DevServerRouter.handleRequestSuspend(
            HttpFrameCodec.HttpRequest("POST", "/v1/manifest", emptyMap(), headers, manifest),
            token
        )
        assertEquals(200, upload.statusCode)
        assertEquals("smoke", FlowDebuggerController.activePreset.value.id)

        assertEquals(
            200,
            DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest("POST", "/v1/delay", emptyMap(), headers, """{"seconds":7}"""),
                token
            ).statusCode
        )
        assertEquals(7, FlowDebuggerController.delaySeconds.value)

        assertEquals(
            200,
            DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest("POST", "/v1/overlay", emptyMap(), headers, """{"bounds":true,"touch":true,"min_touch":44}"""),
                token
            ).statusCode
        )
        assertTrue(FlowDebuggerController.isLayoutBoundsEnabled.value)
        assertTrue(FlowDebuggerController.isTouchTargetOverlayEnabled.value)
        assertEquals(44, FlowDebuggerController.minTouchTargetDp.value)

        assertEquals(
            200,
            DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest("POST", "/v1/scenario", emptyMap(), headers, """{"scenario":"vip_user"}"""),
                token
            ).statusCode
        )
        assertEquals("vip_user", FlowDebuggerController.activeScenario.value)

        assertEquals(
            200,
            DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest("POST", "/v1/state-toggle", emptyMap(), headers, """{"key":"promo_banner","value":"true"}"""),
                token
            ).statusCode
        )
        assertEquals(true, FlowDebuggerController.stateToggles.value["promo_banner"])

        assertEquals(
            200,
            DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest("POST", "/v1/playback/next", emptyMap(), headers, ""),
                token
            ).statusCode
        )
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(PlaybackState.PAUSED, FlowDebuggerController.playbackState.value)

        assertEquals(
            200,
            DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest("POST", "/v1/playback/next", emptyMap(), headers, ""),
                token
            ).statusCode
        )
        assertEquals(1, FlowDebuggerController.currentStepIndex.value)

        assertEquals(
            200,
            DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest("POST", "/v1/clear-toggles", emptyMap(), headers, ""),
                token
            ).statusCode
        )
        assertTrue(FlowDebuggerController.stateToggles.value.isEmpty())

        assertEquals(
            200,
            DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest("POST", "/v1/playback/stop", emptyMap(), headers, ""),
                token
            ).statusCode
        )
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)
    }

    @Test
    fun `HttpFrameCodec rejects oversized Content-Length and decodes query parameters`() {
        val hugeHeader = "POST /v1/manifest HTTP/1.1\r\nContent-Length: ${HttpFrameCodec.MAX_BODY_BYTES + 1}\r\n\r\n"
            .encodeToByteArray()
        var offset = 0
        val outcome = HttpFrameCodec.readRequest { buf ->
            if (offset >= hugeHeader.size) return@readRequest -1
            val n = minOf(buf.size, hugeHeader.size - offset)
            for (i in 0 until n) buf[i] = hugeHeader[offset + i]
            offset += n
            n
        }
        assertTrue(outcome is HttpFrameCodec.ParseOutcome.Error)
        assertEquals(413, outcome.statusCode)

        val (path, query) = HttpFrameCodec.splitPathAndQuery("/v1/preset?id=my+flow&play=true")
        assertEquals("/v1/preset", path)
        assertEquals("my flow", query["id"])
        assertEquals("true", query["play"])
        assertFalse(DevServerRouter.constantTimeEquals("abc", ""))
    }

    @Test
    fun `HttpFrameCodec handles multi-space request line and rejects invalid Content-Length or chunked encoding`() {
        fun readBytes(raw: String): HttpFrameCodec.ParseOutcome {
            val bytes = raw.encodeToByteArray()
            var pos = 0
            return HttpFrameCodec.readRequest { buf ->
                if (pos >= bytes.size) return@readRequest -1
                val n = minOf(buf.size, bytes.size - pos)
                for (i in 0 until n) buf[i] = bytes[pos + i]
                pos += n
                n
            }
        }

        val multiSpace = readBytes("GET   /v1/health   HTTP/1.1\r\n\r\n")
        assertTrue(multiSpace is HttpFrameCodec.ParseOutcome.Parsed)
        assertEquals("/v1/health", multiSpace.request.path)

        val invalidLen = readBytes("POST /v1/manifest HTTP/1.1\r\nContent-Length: abc\r\n\r\n")
        assertTrue(invalidLen is HttpFrameCodec.ParseOutcome.Error)
        assertEquals(400, invalidLen.statusCode)

        val chunked = readBytes("POST /v1/manifest HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n")
        assertTrue(chunked is HttpFrameCodec.ParseOutcome.Error)
        assertEquals(501, chunked.statusCode)
    }

    @Test
    fun `HttpFrameCodec emits keep-alive connection header when requested and batch act validates bounds`() = runTest {
        val resp = HttpFrameCodec.HttpResponse(200, "OK", """{"status":"ok"}""")
        val keepAliveBytes = HttpFrameCodec.formatResponse(resp, keepAlive = true).decodeToString()
        val closeBytes = HttpFrameCodec.formatResponse(resp, keepAlive = false).decodeToString()
        assertTrue(keepAliveBytes.contains("Connection: keep-alive\r\n\r\n"))
        assertTrue(closeBytes.contains("Connection: close\r\n\r\n"))

        val emptyBatch = DevServerRouter.handleRequestSuspend(
            HttpFrameCodec.HttpRequest(
                method = "POST",
                path = "/v1/act/batch",
                query = emptyMap(),
                headers = mapOf("x-flowdebugger-token" to "secret-token"),
                body = """{"steps":[]}"""
            ),
            expectedToken = "secret-token"
        )
        assertEquals(400, emptyBatch.statusCode)
    }

    @Test
    fun `DevServerRouter exposes GET and POST v1 faults backed by FaultRegistry`() = runTest {
        FaultRegistry.clear()
        val headers = mapOf("x-flowdebugger-token" to "secret-token")
        val setResp = DevServerRouter.handleRequestSuspend(
            HttpFrameCodec.HttpRequest(
                method = "POST",
                path = "/v1/faults",
                query = emptyMap(),
                headers = headers,
                body = """{"clock_offset_ms":60000,"offline_mode":true,"http_overrides":{"/api/pay":{"status_code":503,"delay_ms":120}}}"""
            ),
            expectedToken = "secret-token"
        )
        assertEquals(200, setResp.statusCode)
        assertTrue(setResp.bodyJson.contains("\"clock_offset_ms\":60000"))
        assertTrue(setResp.bodyJson.contains("\"offline_mode\":true"))
        assertEquals(503, FaultRegistry.overrideFor("/api/pay")?.statusCode)

        val getResp = DevServerRouter.handleRequestSuspend(
            HttpFrameCodec.HttpRequest("GET", "/v1/faults", emptyMap(), headers, ""),
            expectedToken = "secret-token"
        )
        assertEquals(200, getResp.statusCode)
        assertTrue(getResp.bodyJson.contains("\"/api/pay\""))

        val resetResp = DevServerRouter.handleRequestSuspend(
            HttpFrameCodec.HttpRequest("POST", "/v1/faults", emptyMap(), headers, """{"reset":true}"""),
            expectedToken = "secret-token"
        )
        assertEquals(200, resetResp.statusCode)
        assertTrue(resetResp.bodyJson.contains("\"offline_mode\":false"))
        assertEquals(0L, FaultRegistry.clockOffsetMs)
    }

    @Test
    fun `handleRawBytesSuspend emits Connection close while handleConnectionFrameSuspend supports keep-alive`() = runTest {
        val rawReq = ("GET /v1/health HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: keep-alive\r\n\r\n").encodeToByteArray()

        var pos1 = 0
        val singleShotBytes = DevServerRouter.handleRawBytesSuspend(
            readChunk = { buf ->
                val rem = rawReq.size - pos1
                if (rem <= 0) 0 else {
                    val count = minOf(rem, buf.size)
                    rawReq.copyInto(buf, 0, pos1, pos1 + count)
                    pos1 += count
                    count
                }
            },
            expectedToken = "tok"
        )
        val singleShotText = singleShotBytes.decodeToString()
        assertTrue(singleShotText.contains("Connection: close"))

        var pos2 = 0
        val (frameBytes, keepAlive) = DevServerRouter.handleConnectionFrameSuspend(
            readChunk = { buf ->
                val rem = rawReq.size - pos2
                if (rem <= 0) 0 else {
                    val count = minOf(rem, buf.size)
                    rawReq.copyInto(buf, 0, pos2, pos2 + count)
                    pos2 += count
                    count
                }
            },
            expectedToken = "tok",
            allowKeepAlive = true
        )
        assertTrue(keepAlive)
        assertTrue(frameBytes.decodeToString().contains("Connection: keep-alive"))
    }

    @Test
    fun `DevServerRouter rejects out of range HTTP fault status codes with 400 without mutating FaultRegistry`() = runTest {
        FaultRegistry.clear()
        val headers = mapOf("x-flowdebugger-token" to "secret-token")
        FaultRegistry.configure(overrides = mapOf("/api/keep" to FaultRegistry.HttpFaultOverride(statusCode = 503)))

        for (badCode in listOf(-1, 0, 99, 600, 999)) {
            val resp = DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest(
                    method = "POST",
                    path = "/v1/faults",
                    query = emptyMap(),
                    headers = headers,
                    body = """{"offline_mode":true,"http_overrides":{"/api/bad":{"status_code":$badCode}}}"""
                ),
                expectedToken = "secret-token"
            )
            assertEquals(400, resp.statusCode, "Expected 400 for status_code=$badCode")
            assertTrue(resp.bodyJson.contains("100..599"), "Expected range message in ${resp.bodyJson}")
            assertFailsWith<IllegalArgumentException> {
                FaultRegistry.HttpFaultOverride(statusCode = badCode)
            }
        }

        assertFalse(FaultRegistry.offlineMode, "Invalid /v1/faults request must not partially apply offline_mode")
        assertEquals(503, FaultRegistry.overrideFor("/api/keep")?.statusCode)
        assertEquals(null, FaultRegistry.overrideFor("/api/bad"))
    }

    @Test
    fun `BufferedFrameReader preserves pipelined keep-alive frames and accepts under-16KB headers coalesced with body`() = runTest {
        val delayBody = """{"seconds":4}"""
        val pipelinedWire = (
            "GET /v1/health HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: keep-alive\r\n\r\n" +
                "POST /v1/delay HTTP/1.1\r\nHost: 127.0.0.1\r\nX-FlowDebugger-Token: tok\r\n" +
                "Content-Type: application/json\r\nContent-Length: ${delayBody.length}\r\nConnection: keep-alive\r\n\r\n$delayBody" +
                "GET /v1/status HTTP/1.1\r\nHost: 127.0.0.1\r\nX-FlowDebugger-Token: tok\r\nConnection: close\r\n\r\n"
            ).encodeToByteArray()

        var wirePos = 0
        val reader = BufferedFrameReader { dest ->
            val rem = pipelinedWire.size - wirePos
            if (rem <= 0) -1 else {
                val count = minOf(rem, dest.size)
                pipelinedWire.copyInto(dest, 0, wirePos, wirePos + count)
                wirePos += count
                count
            }
        }

        reader.beginFrame()
        val (resp1, keep1) = DevServerRouter.handleConnectionFrameSuspend(reader, expectedToken = "tok", allowKeepAlive = true)
        assertTrue(reader.sawBytesInCurrentFrame)
        assertTrue(keep1)
        assertTrue(resp1.decodeToString().startsWith("HTTP/1.1 200 OK"))

        reader.beginFrame()
        val (resp2, keep2) = DevServerRouter.handleConnectionFrameSuspend(reader, expectedToken = "tok", allowKeepAlive = true)
        assertTrue(reader.sawBytesInCurrentFrame)
        assertTrue(keep2)
        val resp2Text = resp2.decodeToString()
        assertTrue(resp2Text.startsWith("HTTP/1.1 200 OK"))
        assertTrue(resp2Text.contains("\"delay_seconds\":4"))
        assertEquals(4, FlowDebuggerController.delaySeconds.value)

        reader.beginFrame()
        val (resp3, keep3) = DevServerRouter.handleConnectionFrameSuspend(reader, expectedToken = "tok", allowKeepAlive = true)
        assertTrue(reader.sawBytesInCurrentFrame)
        assertFalse(keep3)
        val resp3Text = resp3.decodeToString()
        assertTrue(resp3Text.startsWith("HTTP/1.1 200 OK"))
        assertTrue(resp3Text.contains("\"delaySeconds\":4"))

        reader.beginFrame()
        DevServerRouter.handleConnectionFrameSuspend(reader, expectedToken = "tok", allowKeepAlive = true)
        assertFalse(reader.sawBytesInCurrentFrame)

        // Coalesced <16 KB headers + 4 KB body in a single read chunk must parse cleanly without false 431
        val largeHeader = "H".repeat(15_000)
        val largeBody = """{"note":"${"B".repeat(4_000)}"}"""
        val coalescedReq = (
            "POST /v1/delay HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pad: $largeHeader\r\n" +
                "Content-Length: ${largeBody.length}\r\n\r\n$largeBody"
            ).encodeToByteArray()
        var bigPos = 0
        val parsed = HttpFrameCodec.readRequest(
            BufferedFrameReader { dest ->
                val rem = coalescedReq.size - bigPos
                if (rem <= 0) -1 else {
                    val count = minOf(rem, dest.size)
                    coalescedReq.copyInto(dest, 0, bigPos, bigPos + count)
                    bigPos += count
                    count
                }
            }
        )
        assertTrue(parsed is HttpFrameCodec.ParseOutcome.Parsed, "Expected Parsed outcome for <16 KB headers, got: $parsed")
        assertEquals(largeBody, parsed.request.body)
    }

    @Test
    fun `faults persist and consume once flags and diagnostics route return structured json`() = runTest {
        val token = "tok-diag"
        val headers = mapOf("x-flowdebugger-token" to token)
        FaultRegistry.resetForTesting()
        DiagnosticsRegistry.clear()
        TelemetryRingBuffer.resetForTesting()
        try {
            val missingStoreResp = DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest(
                    method = "POST",
                    path = "/v1/faults",
                    query = emptyMap(),
                    headers = headers,
                    body = """{"clock_offset_ms":1200000,"persist":true,"consume_once":true}"""
                ),
                token
            )
            assertEquals(501, missingStoreResp.statusCode)

            val conflictResp = DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest(
                    method = "POST",
                    path = "/v1/faults",
                    query = emptyMap(),
                    headers = headers,
                    body = """{"persist":false,"consume_once":true}"""
                ),
                token
            )
            assertEquals(400, conflictResp.statusCode)

            FaultRegistry.persistHook = { _, _ -> true }
            val faultResp = DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest(
                    method = "POST",
                    path = "/v1/faults",
                    query = emptyMap(),
                    headers = headers,
                    body = """{"clock_offset_ms":1200000,"persist":true,"consume_once":true}"""
                ),
                token
            )
            assertEquals(200, faultResp.statusCode)
            assertTrue(faultResp.bodyJson.contains("\"persisted\":true"))
            assertTrue(faultResp.bodyJson.contains("\"consume_once\":true"))
            assertEquals(1_200_000L, FaultRegistry.clockOffsetMs)

            val diagResp = DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest("GET", "/v1/diagnostics", emptyMap(), headers, ""),
                token
            )
            assertEquals(200, diagResp.statusCode)
            assertTrue(diagResp.bodyJson.contains("\"healthy\":true"))
            assertTrue(diagResp.bodyJson.contains("\"runtime.http_failures\""))

            FaultRegistry.persistHook = { _, _ -> false }
            val implicitFailResp = DevServerRouter.handleRequestSuspend(
                HttpFrameCodec.HttpRequest(
                    method = "POST",
                    path = "/v1/faults",
                    query = emptyMap(),
                    headers = headers,
                    body = """{"clock_offset_ms":9000}"""
                ),
                token
            )
            assertEquals(500, implicitFailResp.statusCode)
            assertEquals(1_200_000L, FaultRegistry.clockOffsetMs)
        } finally {
            FaultRegistry.resetForTesting()
            DiagnosticsRegistry.clear()
            TelemetryRingBuffer.resetForTesting()
        }
    }
}
