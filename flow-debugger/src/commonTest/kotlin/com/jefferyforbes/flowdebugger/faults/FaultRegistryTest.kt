package com.jefferyforbes.flowdebugger.faults

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FaultRegistryTest {

    @AfterTest
    fun tearDown() {
        FaultRegistry.clear()
    }

    @Test
    fun `defaults are cleared and neutral`() {
        FaultRegistry.clear()
        assertEquals(0L, FaultRegistry.clockOffsetMs)
        assertFalse(FaultRegistry.offlineMode)
        assertNull(FaultRegistry.overrideFor("/api/items"))
    }

    @Test
    fun `configure updates clock offset offline mode and http overrides`() {
        val override = FaultRegistry.HttpFaultOverride(
            statusCode = 503,
            delayMs = 250L,
            body = """{"error":"unavailable"}"""
        )
        FaultRegistry.configure(
            clockOffsetMs = 60_000L,
            offlineMode = true,
            overrides = mapOf("/api/orders" to override)
        )

        assertEquals(60_000L, FaultRegistry.clockOffsetMs)
        assertTrue(FaultRegistry.offlineMode)
        val resolved = FaultRegistry.overrideFor("/api/orders")
        assertEquals(503, resolved?.statusCode)
        assertEquals(250L, resolved?.delayMs)
        assertEquals("""{"error":"unavailable"}""", resolved?.body)
        assertNull(FaultRegistry.overrideFor("/api/other"))
    }

    @Test
    fun `configure preserves existing overrides when empty map passed`() {
        FaultRegistry.configure(
            overrides = mapOf("/api/v1" to FaultRegistry.HttpFaultOverride(statusCode = 429))
        )
        FaultRegistry.configure(clockOffsetMs = 1_500L)

        assertEquals(1_500L, FaultRegistry.clockOffsetMs)
        assertEquals(429, FaultRegistry.overrideFor("/api/v1")?.statusCode)
    }

    @Test
    fun `clear resets all configured faults`() {
        FaultRegistry.configure(
            clockOffsetMs = 5_000L,
            offlineMode = true,
            overrides = mapOf("/api/x" to FaultRegistry.HttpFaultOverride(statusCode = 500))
        )
        FaultRegistry.clear()

        assertEquals(0L, FaultRegistry.clockOffsetMs)
        assertFalse(FaultRegistry.offlineMode)
        assertNull(FaultRegistry.overrideFor("/api/x"))
    }

    @Test
    fun `wildcard and method scoped matching selects most specific route and applies clock offset`() {
        FaultRegistry.configure(
            clockOffsetMs = 60_000L,
            overrides = mapOf(
                "/*" to FaultRegistry.HttpFaultOverride(500),
                "/api/cart/*" to FaultRegistry.HttpFaultOverride(502),
                "POST /api/cart/*" to FaultRegistry.HttpFaultOverride(429),
                "POST /api/cart/submit" to FaultRegistry.HttpFaultOverride(409)
            )
        )

        assertEquals(409, FaultRegistry.overrideFor("/api/cart/submit?retry=1", "POST")?.statusCode)
        assertEquals(429, FaultRegistry.overrideFor("/api/cart/items", "POST")?.statusCode)
        assertEquals(502, FaultRegistry.overrideFor("/api/cart/items", "GET")?.statusCode)
        assertEquals(500, FaultRegistry.overrideFor("/other", "GET")?.statusCode)
        assertEquals(1_060_000L, FaultRegistry.currentTimeMillis(1_000_000L))
    }

    @Test
    fun `configure supports atomic reset with new overrides and normalizes lowercase HTTP methods`() {
        FaultRegistry.configure(
            clockOffsetMs = 10_000L,
            offlineMode = true,
            overrides = mapOf("POST /api/old" to FaultRegistry.HttpFaultOverride(503))
        )

        FaultRegistry.configure(
            offlineMode = false,
            overrides = mapOf("get /api/orders?page=1" to FaultRegistry.HttpFaultOverride(429, delayMs = 50L)),
            reset = true
        )

        assertEquals(0L, FaultRegistry.clockOffsetMs)
        assertFalse(FaultRegistry.offlineMode)
        assertNull(FaultRegistry.overrideFor("/api/old", "POST"))
        assertEquals(429, FaultRegistry.overrideFor("/api/orders", "GET")?.statusCode)
        assertEquals(429, FaultRegistry.overrideFor("/api/orders?sort=asc", "get")?.statusCode)
    }
}
