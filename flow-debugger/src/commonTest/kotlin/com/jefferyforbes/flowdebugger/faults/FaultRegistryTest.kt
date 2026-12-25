package com.jefferyforbes.flowdebugger.faults

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FaultRegistryTest {

    @BeforeTest
    fun setUp() {
        FaultRegistry.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        FaultRegistry.resetForTesting()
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

    @Test
    fun `persist and consume once restore snapshot and clear persisted hook on cold start`() {
        val stored = mutableListOf<PersistedFaultSnapshot?>()
        FaultRegistry.persistHook = { _, snap ->
            stored += snap
            true
        }

        val ok = FaultRegistry.configure(
            clockOffsetMs = 1_200_000L,
            offlineMode = false,
            overrides = mapOf("POST /v1/auth/refresh" to FaultRegistry.HttpFaultOverride(statusCode = 401)),
            persist = true,
            consumeOnce = true
        )

        assertTrue(ok)
        assertTrue(FaultRegistry.persistedAcrossRestart)
        assertTrue(FaultRegistry.consumeOnce)
        val saved = stored.last()
        assertEquals(1_200_000L, saved?.clockOffsetMs)
        assertEquals(true, saved?.consumeOnce)
        assertEquals(401, saved?.httpOverrides?.get("POST /v1/auth/refresh")?.statusCode)

        // Simulate process restart with same persist hook
        FaultRegistry.resetForTesting()
        val clearedEvents = mutableListOf<PersistedFaultSnapshot?>()
        FaultRegistry.persistHook = { _, snap ->
            clearedEvents += snap
            true
        }
        FaultRegistry.restorePersisted(saved!!)

        assertEquals(1_200_000L, FaultRegistry.clockOffsetMs)
        assertEquals(401, FaultRegistry.overrideFor("/v1/auth/refresh", "POST")?.statusCode)
        assertFalse(FaultRegistry.persistedAcrossRestart)
        assertFalse(FaultRegistry.consumeOnce)
        assertEquals(listOf<PersistedFaultSnapshot?>(null), clearedEvents)
    }

    @Test
    fun `reset clears persisted state and notifies persist hook with null`() {
        val stored = mutableListOf<PersistedFaultSnapshot?>()
        FaultRegistry.persistHook = { _, snap ->
            stored += snap
            true
        }

        FaultRegistry.configure(clockOffsetMs = 60_000L, persist = true)
        FaultRegistry.configure(reset = true)

        assertFalse(FaultRegistry.persistedAcrossRestart)
        assertFalse(FaultRegistry.consumeOnce)
        assertEquals(0L, FaultRegistry.clockOffsetMs)
        assertNull(stored.last())
    }

    @Test
    fun `consume once implies persist and rejects explicit persist false`() {
        val stored = mutableListOf<PersistedFaultSnapshot?>()
        FaultRegistry.persistHook = { _, snap ->
            stored += snap
            true
        }

        val ok = FaultRegistry.configure(offlineMode = true, consumeOnce = true)
        assertTrue(ok)
        assertTrue(FaultRegistry.persistedAcrossRestart)
        assertTrue(FaultRegistry.consumeOnce)
        assertEquals(true, stored.last()?.consumeOnce)

        assertFailsWith<IllegalArgumentException> {
            FaultRegistry.configure(persist = false, consumeOnce = true)
        }
    }

    @Test
    fun `configure does not report persisted when store is missing or fails`() {
        val withoutStore = FaultRegistry.configure(clockOffsetMs = 1_000L, persist = true)
        assertFalse(withoutStore)
        assertFalse(FaultRegistry.persistedAcrossRestart)
        assertFalse(FaultRegistry.consumeOnce)

        FaultRegistry.persistHook = { _, _ -> false }
        val failedWrite = FaultRegistry.configure(clockOffsetMs = 2_000L, persist = true, consumeOnce = true)
        assertFalse(failedWrite)
        assertFalse(FaultRegistry.persistedAcrossRestart)
        assertFalse(FaultRegistry.consumeOnce)
    }

    @Test
    fun `currentTimeMillis saturates on overflow and underflow`() {
        FaultRegistry.configure(clockOffsetMs = Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE, FaultRegistry.currentTimeMillis(1_000L))

        FaultRegistry.configure(clockOffsetMs = Long.MIN_VALUE)
        assertEquals(Long.MIN_VALUE, FaultRegistry.currentTimeMillis(-1_000L))
    }

    @Test
    fun `persist hook receives monotonically increasing revisions`() {
        val revisions = mutableListOf<Long>()
        FaultRegistry.persistHook = { rev, _ ->
            revisions += rev
            true
        }
        FaultRegistry.configure(clockOffsetMs = 100L, persist = true)
        FaultRegistry.configure(clockOffsetMs = 200L)
        FaultRegistry.clear()

        assertEquals(3, revisions.size)
        assertTrue(revisions[0] < revisions[1] && revisions[1] < revisions[2])
    }

    @Test
    fun `configure rolls back in memory state on persist failure and retains persisted flag on delete failure`() {
        FaultRegistry.persistHook = { _, _ -> false }
        val writeFailed = FaultRegistry.configure(clockOffsetMs = 999L, offlineMode = true, persist = true)
        assertFalse(writeFailed)
        assertEquals(0L, FaultRegistry.clockOffsetMs)
        assertFalse(FaultRegistry.offlineMode)
        assertFalse(FaultRegistry.persistedAcrossRestart)

        FaultRegistry.persistHook = { _, _ -> true }
        assertTrue(FaultRegistry.configure(clockOffsetMs = 500L, persist = true))
        assertTrue(FaultRegistry.persistedAcrossRestart)

        FaultRegistry.persistHook = { _, _ -> false }
        assertFalse(FaultRegistry.configure(clockOffsetMs = 1_500L))
        assertEquals(500L, FaultRegistry.clockOffsetMs)
        assertTrue(FaultRegistry.persistedAcrossRestart)

        assertFalse(FaultRegistry.configure(reset = true))
        assertTrue(FaultRegistry.persistedAcrossRestart)
    }
}
