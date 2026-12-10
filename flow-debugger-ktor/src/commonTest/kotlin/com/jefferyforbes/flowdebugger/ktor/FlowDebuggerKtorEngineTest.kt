package com.jefferyforbes.flowdebugger.ktor

import com.jefferyforbes.flowdebugger.faults.FaultRegistry
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FlowDebuggerKtorEngineTest {

    @BeforeTest
    fun setUp() {
        FaultRegistry.clear()
        TelemetryRingBuffer.clear()
    }

    @AfterTest
    fun tearDown() {
        FaultRegistry.clear()
        TelemetryRingBuffer.clear()
    }

    @Test
    fun `Ktor engine enforces offline mode and records telemetry event`() = runTest {
        FaultRegistry.configure(offlineMode = true)
        val mock = MockEngine { respond("ok") }
        val client = HttpClient(FlowDebuggerKtorEngine(mock))

        assertFailsWith<IOException> {
            client.get("https://api.example.com/v1/orders?token=secret")
        }

        val events = TelemetryRingBuffer.query(kind = TelemetryEventKind.Http)
        assertEquals(1, events.size)
        assertEquals("GET /v1/orders", events.single().name)
        assertTrue(events.single().faultInjected)
        assertFalse(events.single().attributes.values.any { it.contains("token=secret") })
        client.close()
    }

    @Test
    fun `Ktor engine injects synthetic fault response and records passthrough calls`() = runTest {
        val delays = mutableListOf<Long>()
        FaultRegistry.configure(
            overrides = mapOf(
                "POST /v1/pay" to FaultRegistry.HttpFaultOverride(503, delayMs = 40L, body = """{"retry":true}""")
            )
        )
        val mock = MockEngine {
            respond(
                content = """{"ok":true}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = HttpClient(FlowDebuggerKtorEngine(mock, delayFn = { delays += it }))

        val faultResp = client.post("https://api.example.com/v1/pay")
        assertEquals(503, faultResp.status.value)
        assertEquals("""{"retry":true}""", faultResp.bodyAsText())
        assertEquals(listOf(40L), delays)

        val okResp = client.get("https://api.example.com/v1/catalog")
        assertEquals(200, okResp.status.value)
        assertEquals("""{"ok":true}""", okResp.bodyAsText())

        val events = TelemetryRingBuffer.query(kind = TelemetryEventKind.Http)
        assertEquals(2, events.size)
        assertTrue(events[0].faultInjected)
        assertFalse(events[1].faultInjected)
        assertEquals(200, events[1].statusCode)
        client.close()
        mock.close()
    }

    @Test
    fun `Ktor engine delegates supportedCapabilities so HttpTimeout installs and executes`() = runTest {
        val mock = MockEngine { respond("ok") }
        val wrapped = FlowDebuggerKtorEngine(mock)
        assertEquals(mock.supportedCapabilities, wrapped.supportedCapabilities)
        assertTrue(HttpTimeoutCapability in wrapped.supportedCapabilities)

        val client = HttpClient(wrapped) {
            install(HttpTimeout) {
                requestTimeoutMillis = 5_000L
            }
        }
        val resp = client.get("https://api.example.com/v1/health")
        assertEquals(200, resp.status.value)
        assertEquals("ok", resp.bodyAsText())
        client.close()
        mock.close()
    }
}
