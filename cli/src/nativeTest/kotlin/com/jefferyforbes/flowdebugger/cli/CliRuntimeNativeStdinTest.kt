@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.cli

import com.orion.nativeio.fs.PlatformFileSystem
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.usePinned
import platform.posix.STDIN_FILENO
import platform.posix.clearerr
import platform.posix.close
import platform.posix.dup
import platform.posix.dup2
import platform.posix.pipe
import platform.posix.stdin
import platform.posix.write
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliRuntimeNativeStdinTest {

    @Test
    fun `readStdinLine reassembles multi-byte UTF-8 characters split across 4096-byte fgets boundary`() {
        // Place multi-byte UTF-8 sequences ("🚀" 4 bytes + "é" 2 bytes) directly across byte 4095
        val prefix = "A".repeat(4093)
        val boundaryUtf8 = "🚀éCafé"
        val suffix = "Z".repeat(256)
        val expectedLine = "$prefix$boundaryUtf8$suffix"
        val rawBody = """{"utf8":"$boundaryUtf8","pad":"${"B".repeat(50)}"}"""
        val wireBytes = "$expectedLine\n$rawBody".encodeToByteArray()

        withPipedStdin(wireBytes) {
            val readLine = CliRuntime.readStdinLine()
            assertEquals(expectedLine, readLine)

            val expectedBodyBytes = rawBody.encodeToByteArray()
            val readBody = CliRuntime.readStdinBytes(expectedBodyBytes.size)
            assertNotNull(readBody)
            assertTrue(readBody.contentEquals(expectedBodyBytes))
            assertNull(CliRuntime.readStdinLine())
        }
    }

    @Test
    fun `writeFileBytes creates missing nested parent directories and fails cleanly when parent is a file`() {
        val baseDir = PlatformFileSystem.createTempDir("fd_native_write_bytes_")
        try {
            val nestedFile = "$baseDir/deep/nested/dir/capture.png"
            val payload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A)
            assertTrue(CliRuntime.writeFileBytes(nestedFile, payload))
            val readBack = CliRuntime.readFileBytes(nestedFile)
            assertNotNull(readBack)
            assertTrue(readBack.contentEquals(payload))

            val blockingFile = "$baseDir/not_a_dir"
            assertTrue(CliRuntime.writeFileBytes(blockingFile, byteArrayOf(1, 2, 3)))
            assertFalse(CliRuntime.writeFileBytes("$blockingFile/child/out.png", payload))
        } finally {
            PlatformFileSystem.deleteRecursively(baseDir)
        }
    }

    @Test
    fun `readStdinLine ignores embedded NUL byte without merging subsequent JSON-RPC line`() {
        val firstPrefix = """{"jsonrpc":"2.0","id":1,"note":"before""".encodeToByteArray()
        val firstSuffix = """after"}""".encodeToByteArray()
        val secondLine = """{"jsonrpc":"2.0","id":2,"method":"ping"}"""
        val wireBytes = firstPrefix + byteArrayOf(0) + firstSuffix + "\n$secondLine\n".encodeToByteArray()

        withPipedStdin(wireBytes) {
            val first = CliRuntime.readStdinLine()
            val second = CliRuntime.readStdinLine()
            val eof = CliRuntime.readStdinLine()

            assertEquals("""{"jsonrpc":"2.0","id":1,"note":"beforeafter"}""", first)
            assertEquals(secondLine, second)
            assertNull(eof)
        }
    }

    private fun withPipedStdin(bytes: ByteArray, block: () -> Unit) {
        val savedStdinFd = dup(STDIN_FILENO)
        assertTrue(savedStdinFd >= 0)
        memScoped {
            val fds = allocArray<IntVar>(2)
            assertEquals(0, pipe(fds))
            val readFd = fds[0]
            val writeFd = fds[1]
            try {
                var offset = 0
                bytes.usePinned { pinned ->
                    while (offset < bytes.size) {
                        val written = write(writeFd, pinned.addressOf(offset), (bytes.size - offset).convert()).toInt()
                        assertTrue(written > 0)
                        offset += written
                    }
                }
                close(writeFd)
                assertTrue(dup2(readFd, STDIN_FILENO) >= 0)
                close(readFd)
                clearerr(stdin)
                block()
            } finally {
                dup2(savedStdinFd, STDIN_FILENO)
                close(savedStdinFd)
                clearerr(stdin)
            }
        }
    }
}
