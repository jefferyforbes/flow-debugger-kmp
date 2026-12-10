package com.jefferyforbes.flowdebugger.telemetry

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.server.DevServerRouter
import com.jefferyforbes.flowdebugger.server.HttpFrameCodec
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TelemetryRingBufferTest {

    @BeforeTest
    fun setUp() {
        FlowDebuggerController.resetForTesting()
        TelemetryRingBuffer.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        FlowDebuggerController.resetForTesting()
        TelemetryRingBuffer.resetForTesting()
    }

    @Test
    fun `ring buffer enforces capacity wraparound and monotonic sequence numbers`() {
        TelemetryRingBuffer.resetForTesting(capacity = 3)
        var now = 100L
        TelemetryRingBuffer.clockProvider = { now.also { now += 10L } }

        val e1 = TelemetryRingBuffer.record(TelemetryEventKind.Breadcrumb, "first")
        val e2 = TelemetryRingBuffer.record(TelemetryEventKind.Http, "GET /items", statusCode = 200, durationMs = 15L)
        val e3 = TelemetryRingBuffer.record(TelemetryEventKind.Navigation, "CheckoutScreen")
        val e4 = TelemetryRingBuffer.record(TelemetryEventKind.Exception, "crash", faultInjected = true)

        assertEquals(1L, e1.seq)
        assertEquals(4L, e4.seq)
        assertEquals(4L, TelemetryRingBuffer.latestSeq())
        assertEquals(3, TelemetryRingBuffer.size())

        val all = TelemetryRingBuffer.query()
        assertEquals(listOf(2L, 3L, 4L), all.map { it.seq })
        assertEquals(listOf(3L, 4L), TelemetryRingBuffer.query(sinceSeq = 2L).map { it.seq })
        assertEquals(listOf(e2), TelemetryRingBuffer.query(kind = TelemetryEventKind.Http))
        assertEquals(listOf(e4), TelemetryRingBuffer.query(limit = 1))
    }

    @Test
    fun `ring buffer redacts sensitive attributes and truncates long values`() {
        val longVal = "A".repeat(800)
        val ev = TelemetryRingBuffer.record(
            kind = TelemetryEventKind.Http,
            name = "POST /login",
            attributes = mapOf(
                "Authorization" to "Bearer secret-jwt",
                "Cookie" to "sid=123",
                "x-api-key" to "k-999",
                "password_hint" to "hunter2",
                "safe_field" to longVal
            )
        )

        assertEquals("[REDACTED]", ev.attributes["Authorization"])
        assertEquals("[REDACTED]", ev.attributes["Cookie"])
        assertEquals("[REDACTED]", ev.attributes["x-api-key"])
        assertEquals("[REDACTED]", ev.attributes["password_hint"])
        assertEquals(512, ev.attributes["safe_field"]?.length)
    }

    @Test
    fun `controller records navigation errors and breadcrumbs into telemetry ring buffer`() {
        FlowDebuggerController.updateActiveScreen("BasketScreen")
        FlowDebuggerController.recordBreadcrumb("checkout_clicked", mapOf("cart_size" to "3"))
        FlowDebuggerController.recordException("network", IllegalStateException("timeout"))

        val events = TelemetryRingBuffer.query()
        assertTrue(events.any { it.kind == TelemetryEventKind.Navigation && it.name == "BasketScreen" })
        assertTrue(events.any { it.kind == TelemetryEventKind.Breadcrumb && it.name == "checkout_clicked" })
        assertTrue(events.any { it.kind == TelemetryEventKind.Exception && it.name == "network" && it.attributes["message"] == "timeout" })
    }

    @Test
    fun `DevServer events endpoint filters by kind and since_seq and clears cleanly`() = runTest {
        val token = "tok-events"
        val headers = mapOf("x-flowdebugger-token" to token)
        val e1 = TelemetryRingBuffer.record(TelemetryEventKind.Http, "GET /v1/cart", statusCode = 500, durationMs = 42L, faultInjected = true)
        TelemetryRingBuffer.record(TelemetryEventKind.Breadcrumb, "retrying")

        val filtered = DevServerRouter.handleRequestSuspend(
            HttpFrameCodec.HttpRequest("GET", "/v1/events", mapOf("kind" to "http", "limit" to "10"), headers, ""),
            token
        )
        assertEquals(200, filtered.statusCode)
        assertTrue(filtered.bodyJson.contains("\"GET /v1/cart\""))
        assertTrue(filtered.bodyJson.contains("\"fault_injected\":true"))
        assertFalse(filtered.bodyJson.contains("retrying"))

        val cursor = DevServerRouter.handleRequestSuspend(
            HttpFrameCodec.HttpRequest("GET", "/v1/events", mapOf("since_seq" to e1.seq.toString()), headers, ""),
            token
        )
        assertEquals(200, cursor.statusCode)
        assertTrue(cursor.bodyJson.contains("retrying"))
        assertFalse(cursor.bodyJson.contains("GET /v1/cart"))

        val badKind = DevServerRouter.handleRequestSuspend(
            HttpFrameCodec.HttpRequest("GET", "/v1/events", mapOf("kind" to "bogus"), headers, ""),
            token
        )
        assertEquals(400, badKind.statusCode)

        val cleared = DevServerRouter.handleRequestSuspend(
            HttpFrameCodec.HttpRequest("POST", "/v1/events/clear", emptyMap(), headers, ""),
            token
        )
        assertEquals(200, cleared.statusCode)
        assertEquals(0, TelemetryRingBuffer.size())
        assertNull(TelemetryRingBuffer.parseKindOrNull("invalid"))
    }
}
