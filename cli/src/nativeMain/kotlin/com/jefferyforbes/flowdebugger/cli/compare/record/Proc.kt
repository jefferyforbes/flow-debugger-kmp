package com.jefferyforbes.flowdebugger.cli.compare.record

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.usePinned
import platform.posix.SIGKILL
import platform.posix.X_OK
import platform.posix.access
import platform.posix.dup2
import platform.posix.execvp
import platform.posix.fclose
import platform.posix.fileno
import platform.posix.fopen
import platform.posix.fork
import platform.posix.fread
import platform.posix.getpid
import platform.posix.getenv
import platform.posix._exit
import platform.posix.kill
import platform.posix.remove
import platform.posix.usleep
import platform.posix.waitpid
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value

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
        val pid = fork()
        if (pid != 0) return pid
        val out = fopen(stdoutFile ?: "/dev/null", "wb")
        if (out != null) {
            val outFd = fileno(out)
            dup2(outFd, 1)
            if (mergeStderr) {
                dup2(outFd, 2)
            }
        }
        if (!mergeStderr) {
            val err = fopen("/dev/null", "wb")
            if (err != null) dup2(fileno(err), 2)
        }
        memScoped {
            val arr = allocArray<CPointerVar<ByteVar>>(argv.size + 1)
            argv.forEachIndexed { i, s -> arr[i] = s.cstr.ptr }
            arr[argv.size] = null
            execvp(argv[0], arr)
        }
        _exit(127)
        return -1
    }

    fun await(pid: Int): Int {
        if (pid < 0) return -1
        return memScoped {
            val st = alloc<IntVar>()
            waitpid(pid, st.ptr, 0)
            val v = st.value
            if (v and 0x7f == 0) (v shr 8) and 0xff else 128 + (v and 0x7f)
        }
    }

    fun kill(pid: Int) { kill(pid, SIGKILL) }

    fun run(argv: List<String>, stdoutFile: String? = null, mergeStderr: Boolean = false): Int =
        await(spawn(argv, stdoutFile, mergeStderr))

    fun capture(argv: List<String>, mergeStderr: Boolean = false): Pair<Int, String> {
        val tmp = "/tmp/fdcmp_${getpid()}_${counter++}.txt"
        val code = run(argv, tmp, mergeStderr)
        val text = readBytes(tmp)?.decodeToString().orEmpty()
        remove(tmp)
        return code to text.trim()
    }

    fun readBytes(path: String): ByteArray? {
        val fp = fopen(path, "rb") ?: return null
        try {
            val chunks = ArrayList<ByteArray>()
            var total = 0
            val buf = ByteArray(65536)
            while (true) {
                val n = buf.usePinned { fread(it.addressOf(0), 1.toULong(), buf.size.toULong(), fp) }.toInt()
                if (n <= 0) break
                chunks.add(buf.copyOf(n)); total += n
            }
            val all = ByteArray(total)
            var off = 0
            for (c in chunks) { c.copyInto(all, off); off += c.size }
            return all
        } finally {
            fclose(fp)
        }
    }

    fun resolveBinary(name: String): String {
        val path = getenv("PATH")?.toKString().orEmpty()
        for (dir in path.split(":")) {
            if (dir.isEmpty()) continue
            val cand = "$dir/$name"
            if (access(cand, X_OK) == 0) return cand
        }
        return "/opt/homebrew/bin/$name"
    }
}
