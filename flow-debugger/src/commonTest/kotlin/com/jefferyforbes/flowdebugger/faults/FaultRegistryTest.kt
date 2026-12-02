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
}
