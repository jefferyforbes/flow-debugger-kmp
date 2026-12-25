package com.jefferyforbes.flowdebugger.faults

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidFaultStoreTest {

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("fd-fault-store-test-").toFile()
        FaultRegistry.resetForTesting()
        AndroidFaultStore.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        FaultRegistry.resetForTesting()
        AndroidFaultStore.resetForTesting()
        tempDir.deleteRecursively()
    }

    @Test
    fun `attachAndRestore persists atomically restores consume once and deletes file`() {
        AndroidFaultStore.attachAndRestore(tempDir)
        val savedOk = FaultRegistry.configure(
            clockOffsetMs = 1_200_000L,
            offlineMode = false,
            overrides = mapOf("POST /v1/auth/refresh" to FaultRegistry.HttpFaultOverride(statusCode = 503)),
            persist = true,
            consumeOnce = true
        )
        assertTrue(savedOk)
        val faultFile = File(tempDir, AndroidFaultStore.FAULT_FILE_NAME)
        assertTrue(faultFile.exists())
        assertTrue(faultFile.canRead())
        assertTrue(faultFile.canWrite())

        // Simulate cold restart
        FaultRegistry.resetForTesting()
        AndroidFaultStore.resetForTesting()
        AndroidFaultStore.attachAndRestore(tempDir)

        assertEquals(1_200_000L, FaultRegistry.clockOffsetMs)
        assertEquals(503, FaultRegistry.overrideFor("/v1/auth/refresh", "POST")?.statusCode)
        assertFalse(FaultRegistry.persistedAcrossRestart)
        assertFalse(FaultRegistry.consumeOnce)
        assertFalse(faultFile.exists())
    }

    @Test
    fun `attachAndRestore deletes corrupt snapshot cleanly`() {
        val faultFile = File(tempDir, AndroidFaultStore.FAULT_FILE_NAME)
        faultFile.writeText("{not valid json", Charsets.UTF_8)

        AndroidFaultStore.attachAndRestore(tempDir)

        assertEquals(0L, FaultRegistry.clockOffsetMs)
        assertFalse(faultFile.exists())
    }

    @Test
    fun `persist hook ignores stale out of order revisions`() {
        AndroidFaultStore.attachAndRestore(tempDir)
        val hook = checkNotNull(FaultRegistry.persistHook)
        val newerSnapshot = PersistedFaultSnapshot(clockOffsetMs = 2_000L, offlineMode = false, consumeOnce = false)
        val olderSnapshot = PersistedFaultSnapshot(clockOffsetMs = 1_000L, offlineMode = true, consumeOnce = false)

        assertTrue(hook(10L, newerSnapshot))
        assertTrue(hook(5L, olderSnapshot))

        FaultRegistry.resetForTesting()
        AndroidFaultStore.resetForTesting()
        AndroidFaultStore.attachAndRestore(tempDir)
        assertEquals(2_000L, FaultRegistry.clockOffsetMs)
        assertFalse(FaultRegistry.offlineMode)
    }

    @Test
    fun `persistent snapshot with consume once false survives multiple cold restarts`() {
        AndroidFaultStore.attachAndRestore(tempDir)
        assertTrue(FaultRegistry.configure(clockOffsetMs = 30_000L, persist = true, consumeOnce = false))
        val faultFile = File(tempDir, AndroidFaultStore.FAULT_FILE_NAME)
        assertTrue(faultFile.exists())

        repeat(2) {
            FaultRegistry.resetForTesting()
            AndroidFaultStore.resetForTesting()
            AndroidFaultStore.attachAndRestore(tempDir)
            assertEquals(30_000L, FaultRegistry.clockOffsetMs)
            assertTrue(FaultRegistry.persistedAcrossRestart)
            assertTrue(faultFile.exists())
        }
    }
}
