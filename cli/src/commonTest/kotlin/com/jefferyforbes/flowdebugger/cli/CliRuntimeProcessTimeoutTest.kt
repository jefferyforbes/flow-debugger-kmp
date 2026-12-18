package com.jefferyforbes.flowdebugger.cli

import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class CliRuntimeProcessTimeoutTest {
    @Test
    fun `runProcess captureProcess awaitProcess enforce timeoutMs and private files write atomically`() {
        val m1 = TimeSource.Monotonic.markNow(); assertEquals(PROCESS_TIMEOUT_EXIT_CODE, CliRuntime.runProcess(listOf("sh", "-c", "sleep 5"), timeoutMs = 100L)); assertTrue(m1.elapsedNow().inWholeMilliseconds < 500L)
        val m2 = TimeSource.Monotonic.markNow(); assertEquals(PROCESS_TIMEOUT_EXIT_CODE to "", CliRuntime.captureProcess(listOf("sh", "-c", "sleep 5"), timeoutMs = 100L)); assertTrue(m2.elapsedNow().inWholeMilliseconds < 500L)
        val handle = CliRuntime.spawnProcess(listOf("sleep", "5")); assertTrue(handle > 0)
        val m3 = TimeSource.Monotonic.markNow(); assertEquals(PROCESS_TIMEOUT_EXIT_CODE, CliRuntime.awaitProcess(handle, timeoutMs = 100L)); assertTrue(m3.elapsedNow().inWholeMilliseconds < 500L)
        val m4 = TimeSource.Monotonic.markNow(); assertEquals(0 to "hi", CliRuntime.captureProcess(listOf("sh", "-c", "(sleep 5) & echo hi"), timeoutMs = 100L)); assertTrue(m4.elapsedNow().inWholeMilliseconds < 500L)
        val tmpDir = PlatformFileSystem.createTempDir("cli_private_atomic_")
        try {
            assertFalse(CliRuntime.ensurePrivateDir("")); assertFalse(CliRuntime.writePrivateFileAtomic("", byteArrayOf(1)))
            val dir = "$tmpDir/nested/private_dir"; val filePath = "$dir/state.json"; assertTrue(CliRuntime.ensurePrivateDir(dir))
            val first = "{\"port\":1234}".encodeToByteArray(); val second = "{\"port\":9}".encodeToByteArray()
            assertTrue(CliRuntime.writePrivateFileAtomic(filePath, first)); assertContentEquals(first, CliRuntime.readFileBytes(filePath))
            assertTrue(CliRuntime.writePrivateFileAtomic(filePath, second)); assertContentEquals(second, CliRuntime.readFileBytes(filePath))
        } finally { PlatformFileSystem.deleteRecursively(tmpDir) }
    }
}
