package com.jefferyforbes.flowdebugger.okhttp

import com.jefferyforbes.flowdebugger.faults.FaultRegistry
import com.jefferyforbes.flowdebugger.okhttp.fixtures.FakeOkHttpChain
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FlowDebuggerOkHttpInterceptorTest {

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
    fun `offline mode throws IOException and records fault-injected HTTP event`() {
        FaultRegistry.configure(offlineMode = true)
        val interceptor = FlowDebuggerOkHttpInterceptor()
        val req = Request.Builder().url("https://api.example.com/v1/cart?secret=abc").build()

        assertFailsWith<IOException> {
            interceptor.intercept(FakeOkHttpChain(req))
        }

        val events = TelemetryRingBuffer.query(kind = TelemetryEventKind.Http)
        assertEquals(1, events.size)
        assertEquals("GET /v1/cart", events.single().name)
        assertEquals(0, events.single().statusCode)
        assertTrue(events.single().faultInjected)
        assertFalse(events.single().attributes.values.any { it.contains("secret=abc") })
    }

    @Test
    fun `wildcard and method-scoped fault overrides inject response and sleep delay`() {
        val slept = mutableListOf<Long>()
        FaultRegistry.configure(
            overrides = mapOf(
                "/v1/*" to FaultRegistry.HttpFaultOverride(statusCode = 500, delayMs = 25L, body = """{"fail":true}"""),
                "POST /v1/checkout" to FaultRegistry.HttpFaultOverride(statusCode = 429, delayMs = 50L)
            )
        )
        val interceptor = FlowDebuggerOkHttpInterceptor(sleepFn = { slept += it })

        val postReq = Request.Builder()
            .url("https://api.example.com/v1/checkout")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        val postResp = interceptor.intercept(FakeOkHttpChain(postReq))
        assertEquals(429, postResp.code)
        assertEquals(listOf(50L), slept)

        val getReq = Request.Builder().url("https://api.example.com/v1/items").build()
        val getResp = interceptor.intercept(FakeOkHttpChain(getReq))
        assertEquals(500, getResp.code)
        assertEquals("""{"fail":true}""", getResp.body?.string())
        assertEquals(listOf(50L, 25L), slept)

        val events = TelemetryRingBuffer.query(kind = TelemetryEventKind.Http)
        assertEquals(2, events.size)
        assertTrue(events.all { it.faultInjected })
    }

    @Test
    fun `passthrough records real response status and propagates IOException`() {
        val interceptor = FlowDebuggerOkHttpInterceptor()
        val okReq = Request.Builder().url("https://api.example.com/health").build()
        val okResp = interceptor.intercept(FakeOkHttpChain(okReq, responseCode = 201))
        assertEquals(201, okResp.code)

        assertFailsWith<IOException> {
            interceptor.intercept(FakeOkHttpChain(okReq, throwError = IOException("reset by peer")))
        }

        val events = TelemetryRingBuffer.query(kind = TelemetryEventKind.Http)
        assertEquals(2, events.size)
        assertEquals(201, events[0].statusCode)
        assertFalse(events[0].faultInjected)
        assertEquals(0, events[1].statusCode)
        assertEquals("reset by peer", events[1].attributes["error"])
    }
}
