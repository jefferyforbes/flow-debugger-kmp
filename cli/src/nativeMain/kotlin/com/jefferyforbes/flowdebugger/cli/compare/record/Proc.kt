package com.jefferyforbes.flowdebugger.cli.compare.record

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
import platform.posix.F_SETFD
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_TRUNC
import platform.posix.O_WRONLY
import platform.posix.SIGKILL
import platform.posix.STDERR_FILENO
import platform.posix.STDOUT_FILENO
import platform.posix._SC_OPEN_MAX
import platform.posix._exit
import platform.posix.close
import platform.posix.dup2
import platform.posix.execvp
import platform.posix.fcntl
import platform.posix.fork
import platform.posix.getpid
import platform.posix.kill
import platform.posix.open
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
            val arr = allocArray<CPointerVar<ByteVar>>(argv.size + 1)
            argv.forEachIndexed { i, s -> arr[i] = s.cstr.ptr }
            arr[argv.size] = null

            val pid = fork()
            if (pid != 0) return@memScoped pid

            val outFd = openOutputFd(stdoutFile)
            redirectFdTo(outFd, STDOUT_FILENO)
            val errFd = redirectStderr(mergeStderr, outFd)

            if (outFd > STDERR_FILENO) close(outFd)
            if (errFd > STDERR_FILENO) close(errFd)
            for (fd in (STDERR_FILENO + 1) until maxFd) {
                close(fd)
            }

            execvp(argv[0], arr)
            _exit(127)
            -1
        }
    }

    private fun openOutputFd(stdoutFile: String?): Int {
        val fd = if (stdoutFile != null) {
            open(stdoutFile, O_WRONLY or O_CREAT or O_TRUNC or O_CLOEXEC, 0b110_100_100)
        } else {
            open("/dev/null", O_WRONLY or O_CLOEXEC)
        }
        if (fd < 0) _exit(126)
        return fd
    }

    private fun redirectStderr(mergeStderr: Boolean, outFd: Int): Int {
        if (mergeStderr) {
            redirectFdTo(outFd, STDERR_FILENO)
            return -1
        }
        val errFd = open("/dev/null", O_WRONLY or O_CLOEXEC)
        if (errFd < 0) _exit(126)
        redirectFdTo(errFd, STDERR_FILENO)
        return errFd
    }

    private fun redirectFdTo(fd: Int, targetFd: Int) {
        if (fd == targetFd) {
            if (fcntl(fd, F_SETFD, 0) < 0) _exit(126)
        } else if (dup2(fd, targetFd) < 0) {
            _exit(126)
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
