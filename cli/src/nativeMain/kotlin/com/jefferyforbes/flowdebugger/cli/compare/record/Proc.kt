package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.compare.record.cinterop.fd_proc_spawn
import com.orion.nativeio.fs.PlatformFileSystem
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import platform.posix.EINTR
import platform.posix.SIGKILL
import platform.posix._SC_OPEN_MAX
import platform.posix.getpid
import platform.posix.kill
import platform.posix.posix_errno
import platform.posix.remove
import platform.posix.sysconf
import platform.posix.usleep
import platform.posix.waitpid

/** Argv-only process runner (fork/execvp). Never invokes a shell. */
@OptIn(ExperimentalForeignApi::class)
internal object Proc {
    private var counter = 0

    /** Replaceable in tests to skip real delays. */
    var sleeper: (Long) -> Unit = { ms -> if (ms > 0) usleep((ms * 1000).toUInt()) }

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

    fun await(pid: Int): Int {
        if (pid <= 0) return -1
        return memScoped {
            val st = alloc<IntVar>()
            var rc: Int
            do {
                rc = waitpid(pid, st.ptr, 0)
            } while (rc < 0 && posix_errno() == EINTR)
            if (rc <= 0) return@memScoped -1
            val v = st.value
            if (v and 0x7f == 0) (v shr 8) and 0xff else 128 + (v and 0x7f)
        }
    }

    fun kill(pid: Int) {
        if (pid > 0) kill(pid, SIGKILL)
    }

    fun run(argv: List<String>, stdoutFile: String? = null, mergeStderr: Boolean = false): Int =
        await(spawn(argv, stdoutFile, mergeStderr))

    fun capture(argv: List<String>, mergeStderr: Boolean = false): Pair<Int, String> {
        val tmp = "/tmp/fdcmp_${getpid()}_${counter++}.txt"
        val code = run(argv, tmp, mergeStderr)
        val text = readBytes(tmp)?.decodeToString().orEmpty()
        remove(tmp)
        return code to text.trim()
    }

    fun readBytes(path: String): ByteArray? =
        if (PlatformFileSystem.exists(path)) {
            PlatformFileSystem.readBytes(path)
        } else {
            null
        }
}
