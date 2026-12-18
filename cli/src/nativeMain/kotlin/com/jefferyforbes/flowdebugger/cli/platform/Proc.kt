@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.cli.platform

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.DEFAULT_PROCESS_TIMEOUT_MS
import com.jefferyforbes.flowdebugger.cli.PROCESS_TIMEOUT_EXIT_CODE
import com.jefferyforbes.flowdebugger.cli.platform.cinterop.fd_create_temp_file
import com.jefferyforbes.flowdebugger.cli.platform.cinterop.fd_proc_spawn
import com.jefferyforbes.flowdebugger.cli.platform.cinterop.fd_sleep_ms
import com.orion.nativeio.fs.PlatformFileSystem
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix.EINTR
import platform.posix.SIGKILL
import platform.posix.WNOHANG
import platform.posix._SC_OPEN_MAX
import platform.posix.getpid
import platform.posix.kill
import platform.posix.posix_errno
import platform.posix.remove
import platform.posix.sysconf
import platform.posix.waitpid
import kotlin.time.TimeSource

/** Argv-only process runner (fork/execvp). Never invokes a shell. */
internal object Proc {

    /** Replaceable in tests to skip real delays. */
    var sleeper: (Long) -> Unit = { ms -> fd_sleep_ms(ms) }

    fun sleepMs(ms: Long) = sleeper(ms)

    /** Spawns argv; stdout goes to [stdoutFile] (or /dev/null), stderr to /dev/null (or merged into stdout). Returns pid or -1. */
    fun spawn(argv: List<String>, stdoutFile: String? = null, mergeStderr: Boolean = false): Int {
        require(argv.isNotEmpty())
        val maxFd = (sysconf(_SC_OPEN_MAX).takeIf { it > 0L } ?: 1024L).coerceAtMost(65536L).toInt()
        return memScoped {
            val argv0 = argv[0].cstr.ptr
            val arr = allocArray<CPointerVar<ByteVar>>(argv.size + 1)
            arr[0] = argv0
            for (i in 1 until argv.size) {
                arr[i] = argv[i].cstr.ptr
            }
            arr[argv.size] = null
            val stdoutPtr = stdoutFile?.cstr?.ptr
            fd_proc_spawn(argv0, arr, stdoutPtr, if (mergeStderr) 1 else 0, maxFd)
        }
    }

    fun await(pid: Int, timeoutMs: Long = DEFAULT_PROCESS_TIMEOUT_MS): Int {
        if (pid <= 0) return -1
        return memScoped {
            val st = alloc<IntVar>()
            pollWaitpid(pid, st.ptr, st, timeoutMs.coerceAtLeast(1L))
        }
    }

    private fun pollWaitpid(pid: Int, stPtr: CPointer<IntVar>, st: IntVar, timeoutMs: Long): Int {
        val startMark = TimeSource.Monotonic.markNow(); var backoffMs = 1L
        while (true) {
            val rc = waitpidFlags(pid, stPtr, WNOHANG)
            if (rc > 0) return decodeStatus(st.value)
            if (rc < 0) return -1
            val rem = timeoutMs - startMark.elapsedNow().inWholeMilliseconds
            if (rem <= 0L) { kill(pid, SIGKILL); waitpidFlags(pid, stPtr, 0); return PROCESS_TIMEOUT_EXIT_CODE }
            sleepMs(minOf(backoffMs, rem))
            backoffMs = when { backoffMs < 2L -> 2L; backoffMs < 5L -> 5L; else -> 10L }
        }
    }

    private fun waitpidFlags(pid: Int, stPtr: CPointer<IntVar>, flags: Int): Int {
        var rc: Int
        do { rc = waitpid(pid, stPtr, flags) } while (rc < 0 && posix_errno() == EINTR)
        return rc
    }

    private fun decodeStatus(v: Int): Int = if (v and 0x7f == 0) (v shr 8) and 0xff else 128 + (v and 0x7f)

    /** Sends SIGKILL to [pid]. Callers must follow with [await] or use [killAndAwait] to avoid zombies. */
    fun kill(pid: Int) {
        if (pid > 0) kill(pid, SIGKILL)
    }

    fun killAndAwait(pid: Int): Int {
        if (pid <= 0) return -1
        kill(pid, SIGKILL)
        return await(pid)
    }

    fun run(argv: List<String>, stdoutFile: String? = null, mergeStderr: Boolean = false, timeoutMs: Long = DEFAULT_PROCESS_TIMEOUT_MS): Int =
        await(spawn(argv, stdoutFile, mergeStderr), timeoutMs)

    fun capture(argv: List<String>, mergeStderr: Boolean = false, timeoutMs: Long = DEFAULT_PROCESS_TIMEOUT_MS): Pair<Int, String> {
        val tmp = createSecureTempCapturePath()
        return try {
            val code = run(argv, tmp, mergeStderr, timeoutMs)
            val text = if (code == PROCESS_TIMEOUT_EXIT_CODE) "" else readBytes(tmp)?.decodeToString().orEmpty()
            code to text.trim()
        } finally {
            remove(tmp)
        }
    }

    private fun createSecureTempCapturePath(): String {
        val tempRoot = CliPlatformUtils.resolveTempDir()
        val roots = if (tempRoot == "/tmp") listOf("/tmp") else listOf(tempRoot, "/tmp")
        for (root in roots) {
            val prefix = if (root == "/") "/" else "$root/"
            val template = "${prefix}fdcmp_${getpid()}_XXXXXX"
            val created = tryCreateExclusiveTemp(template)
            if (created != null) return created
        }
        throw IllegalStateException("Unable to create secure temporary capture file via mkstemp")
    }

    private fun tryCreateExclusiveTemp(template: String): String? = memScoped {
        val bytes = template.encodeToByteArray()
        val buf = allocArray<ByteVar>(bytes.size + 1)
        for (i in bytes.indices) buf[i] = bytes[i]
        buf[bytes.size] = 0
        if (fd_create_temp_file(buf) == 0) buf.toKString() else null
    }

    fun readBytes(path: String): ByteArray? =
        if (PlatformFileSystem.exists(path)) {
            PlatformFileSystem.readBytes(path)
        } else {
            null
        }
}
