@file:OptIn(
    ExperimentalForeignApi::class,
    ObsoleteWorkersApi::class,
    NativeRuntimeApi::class
)

package com.jefferyforbes.flowdebugger.cli.platform

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.PROCESS_TIMEOUT_EXIT_CODE
import com.orion.nativeio.fs.PlatformFileSystem
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import platform.posix.ECHILD
import platform.posix.O_CREAT
import platform.posix.O_RDONLY
import platform.posix.SIGKILL
import platform.posix.SIGUSR1
import platform.posix.STDERR_FILENO
import platform.posix.WNOHANG
import platform.posix.close
import platform.posix.getpid
import platform.posix.lstat
import platform.posix.open
import platform.posix.posix_errno
import platform.posix.siginterrupt
import platform.posix.signal
import platform.posix.stat
import platform.posix.symlink
import platform.posix.waitpid
import kotlin.concurrent.AtomicInt
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class ProcTest {

    @Test
    fun `run returns child exit codes across boundaries and 127 for missing executable`() {
        val cases = listOf(
            listOf("sh", "-c", "exit 0") to 0,
            listOf("sh", "-c", "exit 1") to 1,
            listOf("sh", "-c", "exit 42") to 42,
            listOf("sh", "-c", "exit 255") to 255,
            listOf("/nonexistent/flow_debugger_missing_binary_xyz") to 127
        )
        for ((argv, expectedCode) in cases) {
            assertEquals(expectedCode, Proc.run(argv), "Unexpected exit code for $argv")
        }
    }

    @Test
    fun `spawn rejects empty argv sleepMs respects sleeper override and readBytes returns null for missing file`() {
        var callCount = 0
        val prevSleeper = Proc.sleeper
        var observedSleepMs = -1L
        Proc.sleeper = { ms ->
            callCount++
            observedSleepMs = ms
        }
        try {
            Proc.sleepMs(25L)
            assertEquals(1, callCount)
            assertEquals(25L, observedSleepMs)

            callCount = 0
            assertFailsWith<IllegalArgumentException> {
                Proc.spawn(emptyList())
                callCount++
            }
            assertEquals(0, callCount)
        } finally {
            Proc.sleeper = prevSleeper
        }
        assertEquals(-1, Proc.await(0))
        assertEquals(-1, Proc.await(-1))
        assertNull(Proc.readBytes("/nonexistent/flow_debugger_missing_probe_xyz"))
    }

    @Test
    fun `spawn redirects stdout and optionally merges stderr`() {
        val tempDir = PlatformFileSystem.createTempDir("proc_test_redirect_")
        val outOnly = "$tempDir/out.txt"
        val merged = "$tempDir/merged.txt"
        try {
            val rc1 = Proc.run(listOf("sh", "-c", "printf 'hello-out'; printf 'hello-err' >&2"), stdoutFile = outOnly, mergeStderr = false)
            assertEquals(0, rc1)
            assertEquals("hello-out", Proc.readBytes(outOnly)?.decodeToString())

            val rc2 = Proc.run(listOf("sh", "-c", "printf 'hello-out'; printf 'hello-err' >&2"), stdoutFile = merged, mergeStderr = true)
            assertEquals(0, rc2)
            val mergedText = Proc.readBytes(merged)?.decodeToString().orEmpty()
            assertTrue(mergedText.contains("hello-out"))
            assertTrue(mergedText.contains("hello-err"))

            val (capCode, capText) = Proc.capture(listOf("sh", "-c", "echo captured-line; echo err-line >&2"), mergeStderr = true)
            assertEquals(0, capCode)
            assertTrue(capText.contains("captured-line"))
            assertTrue(capText.contains("err-line"))
        } finally {
            PlatformFileSystem.deleteRecursively(tempDir)
        }
    }

    @Test
    fun `spawn exits with 126 when stdout file cannot be opened`() {
        val tempDir = PlatformFileSystem.createTempDir("proc_test_open_fail_")
        try {
            assertEquals(126, Proc.run(listOf("sh", "-c", "exit 0"), stdoutFile = tempDir))
            assertEquals(126, Proc.run(listOf("sh", "-c", "exit 0"), stdoutFile = "$tempDir/missing_sub/out.txt"))
        } finally {
            PlatformFileSystem.deleteRecursively(tempDir)
        }
    }

    @Test
    fun `spawn closes inherited file descriptors above stderr`() {
        val tempDir = PlatformFileSystem.createTempDir("proc_test_fd_close_")
        val secretFile = "$tempDir/secret.txt"
        PlatformFileSystem.writeText(secretFile, "secret-data")
        val leakedFd = open(secretFile, O_RDONLY or O_CREAT, 0b110_100_100)
        assertTrue(leakedFd > STDERR_FILENO, "Expected leaked FD > STDERR_FILENO, got $leakedFd")
        try {
            val rc = Proc.run(listOf("sh", "-c", "cat <&$leakedFd"))
            assertNotEquals(0, rc, "Child process must not inherit leaked FD $leakedFd")
        } finally {
            close(leakedFd)
            PlatformFileSystem.deleteRecursively(tempDir)
        }
    }

    @Test
    fun `await rejects non-positive or already-reaped pids and retries on EINTR`() {
        assertEquals(-1, Proc.await(0))
        assertEquals(-1, Proc.await(-1))

        val shortPid = Proc.spawn(listOf("sh", "-c", "exit 0"))
        assertTrue(shortPid > 0)
        assertEquals(0, Proc.await(shortPid))
        assertEquals(-1, Proc.await(shortPid))

        val prevHandler = signal(SIGUSR1, staticCFunction { _: Int -> })
        siginterrupt(SIGUSR1, 1)
        var childPid = -1
        var signalerPid = -1
        try {
            val myPid = getpid()
            childPid = Proc.spawn(listOf("sh", "-c", "sleep 0.2; exit 7"))
            signalerPid = Proc.spawn(listOf("sh", "-c", "sleep 0.05; kill -USR1 $myPid"))
            assertTrue(childPid > 0)
            assertTrue(signalerPid > 0)
            assertEquals(7, Proc.await(childPid))
            childPid = -1
            assertEquals(0, Proc.await(signalerPid))
            signalerPid = -1
        } finally {
            if (signalerPid > 0) {
                Proc.kill(signalerPid)
                Proc.await(signalerPid)
            }
            if (childPid > 0) {
                Proc.kill(childPid)
                Proc.await(childPid)
            }
            siginterrupt(SIGUSR1, 0)
            signal(SIGUSR1, prevHandler)
        }
    }

    @Test
    fun `kill ignores non-positive pids and terminates active child with SIGKILL`() {
        Proc.kill(0)
        Proc.kill(-1)

        val pid = Proc.spawn(listOf("sleep", "30"))
        assertTrue(pid > 0)
        Proc.kill(pid)
        assertEquals(128 + SIGKILL, Proc.await(pid))
    }

    @Test
    fun `spawn remains deadlock-free across rapid forks under concurrent Worker allocations and GC`() {
        val tempDir = PlatformFileSystem.createTempDir("proc_test_gc_stress_")
        val outFile = "$tempDir/out.txt"
        val stopFlag = AtomicInt(0)
        val worker = Worker.start()
        val future = worker.execute(TransferMode.SAFE, { stopFlag }) { flag ->
            var tick = 0
            while (flag.value == 0) {
                val garbage = Array(32) { idx -> "worker-alloc-$tick-$idx-${"x".repeat(64)}" }
                if (garbage.isNotEmpty() && tick % 4 == 0) {
                    GC.collect()
                }
                tick++
            }
        }
        try {
            for (iter in 0 until 40) {
                val rc = Proc.run(
                    argv = listOf("sh", "-c", "printf 'iter-$iter'"),
                    stdoutFile = outFile,
                    mergeStderr = (iter % 2 == 0)
                )
                assertEquals(0, rc, "Expected exit code 0 at iteration $iter")
                assertEquals("iter-$iter", Proc.readBytes(outFile)?.decodeToString())
            }
        } finally {
            stopFlag.value = 1
            future.result
            worker.requestTermination().result
            PlatformFileSystem.deleteRecursively(tempDir)
        }
    }

    @Test
    fun `spawn redirects child stdin to dev null and returns immediate EOF`() {
        val (code, out) = Proc.capture(listOf("cat"))
        assertEquals(0, code)
        assertEquals("", out)
    }

    @Test
    fun `spawn refuses symlink stdout redirection with O_NOFOLLOW and killAndAwait cleans up`() {
        val tempDir = PlatformFileSystem.createTempDir("proc_test_symlink_")
        try {
            val realTarget = "$tempDir/real.txt"
            val linkPath = "$tempDir/link.txt"
            PlatformFileSystem.writeText(realTarget, "untouched")
            assertEquals(0, symlink(realTarget, linkPath))
            assertEquals(126, Proc.run(listOf("sh", "-c", "printf 'overwrite'"), stdoutFile = linkPath))
            assertEquals("untouched", PlatformFileSystem.readText(realTarget))

            assertEquals(-1, Proc.killAndAwait(0))
            val pid = Proc.spawn(listOf("sleep", "30"))
            assertTrue(pid > 0)
            assertEquals(128 + SIGKILL, Proc.killAndAwait(pid))
        } finally {
            PlatformFileSystem.deleteRecursively(tempDir)
        }
    }

    @Test
    fun `native timeout reaps child with zero zombies and CliRuntime enforces 0700 and 0600 rejecting symlinks`() {
        val pid = Proc.spawn(listOf("sleep", "30")); assertTrue(pid > 0); val mark = TimeSource.Monotonic.markNow()
        assertEquals(PROCESS_TIMEOUT_EXIT_CODE, Proc.await(pid, timeoutMs = 100L)); assertTrue(mark.elapsedNow().inWholeMilliseconds < 500L)
        memScoped { val st = alloc<IntVar>(); assertEquals(-1, waitpid(pid, st.ptr, WNOHANG)); assertEquals(ECHILD, posix_errno()) }
        val tempDir = PlatformFileSystem.createTempDir("proc_test_private_")
        try {
            val privDir = "$tempDir/priv_dir"; val privFile = "$privDir/state.json"; val dirLink = "$tempDir/dir_link"; val fileLink = "$tempDir/file_link"
            assertTrue(CliRuntime.ensurePrivateDir(privDir)); assertTrue(CliRuntime.writePrivateFileAtomic(privFile, "secret".encodeToByteArray()))
            memScoped {
                val st = alloc<stat>(); assertEquals(0, lstat(privDir, st.ptr)); assertEquals(0x1c0, st.st_mode.toInt() and 0x1ff)
                assertEquals(0, lstat(privFile, st.ptr)); assertEquals(0x180, st.st_mode.toInt() and 0x1ff)
            }
            assertEquals(0, symlink(privDir, dirLink)); assertEquals(0, symlink(privFile, fileLink))
            assertFalse(CliRuntime.ensurePrivateDir(dirLink)); assertFalse(CliRuntime.ensurePrivateDir("$dirLink/"))
            assertFalse(CliRuntime.writePrivateFileAtomic(fileLink, "hijack".encodeToByteArray())); assertEquals("secret", PlatformFileSystem.readText(privFile))
        } finally { PlatformFileSystem.deleteRecursively(tempDir) }
    }
}
