@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class, ExperimentalAtomicApi::class)

package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.platform.Proc
import com.jefferyforbes.flowdebugger.cli.platform.cinterop.fd_create_temp_dir
import com.jefferyforbes.flowdebugger.cli.platform.cinterop.fd_last_errno
import com.orion.nativeio.fs.PlatformFileSystem
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.EINTR
import platform.posix.X_OK
import platform.posix.access
import platform.posix.clearerr
import platform.posix.closedir
import platform.posix.fclose
import platform.posix.ferror
import platform.posix.fflush
import platform.posix.fgets
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.fread
import platform.posix.fwrite
import platform.posix.getenv as posixGetenv
import platform.posix.getpid
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.remove
import platform.posix.rename
import platform.posix.rmdir
import platform.posix.size_t
import platform.posix.stderr
import platform.posix.stdin
import platform.posix.stdout
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily

private object NativeProcessExecutor : ProcessExecutor {
    override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int =
        Proc.run(argv, stdoutFile, mergeStderr)

    override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> =
        Proc.capture(argv, mergeStderr)

    override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int =
        Proc.spawn(argv, stdoutFile, mergeStderr)

    override fun await(handle: Int): Int = Proc.await(handle)

    override fun killAndAwait(handle: Int): Int = Proc.killAndAwait(handle)
}

internal actual object CliRuntime {
    actual val hostOs: HostOs
        get() = when (Platform.osFamily) {
            OsFamily.WINDOWS -> HostOs.WINDOWS
            OsFamily.MACOSX -> HostOs.MACOSX
            OsFamily.LINUX -> HostOs.LINUX
            else -> HostOs.OTHER
        }

    actual val defaultProcessExecutor: ProcessExecutor = NativeProcessExecutor

    @Volatile
    actual var processExecutorOverride: ProcessExecutor? = null

    @Volatile
    actual var sleeperOverride: ((Long) -> Unit)? = null

    @Volatile
    actual var stdinReaderOverride: (() -> String?)? = null

    @Volatile
    actual var stdinBytesReaderOverride: ((Int) -> ByteArray?)? = null

    @Volatile
    actual var stdoutWriterOverride: ((String) -> Unit)? = null

    private val nextBackupSeq = AtomicLong(0L)

    actual fun getenv(name: String): String? = posixGetenv(name)?.toKString()

    actual fun printStderr(message: String) {
        fputs("$message\n", stderr)
        fflush(stderr)
    }

    actual fun readStdinLine(): String? {
        val override = stdinReaderOverride
        if (override != null) return override()
        return memScoped {
            val chunk = allocArray<ByteVar>(4096)
            val bytes = ArrayList<Byte>(256)
            var readAny = false
            while (fgets(chunk, 4096, stdin) != null) {
                readAny = true
                var sawNewline = false
                for (i in 0 until 4095) {
                    val b = chunk[i]
                    if (b == 0.toByte()) break
                    if (b == '\n'.code.toByte()) {
                        sawNewline = true
                        break
                    }
                    bytes.add(b)
                }
                if (sawNewline) break
            }
            if (!readAny) return@memScoped null
            if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                bytes.removeAt(bytes.lastIndex)
            }
            bytes.toByteArray().decodeToString()
        }
    }

    actual fun readStdinBytes(byteCount: Int): ByteArray? {
        if (byteCount <= 0) return ByteArray(0)
        val override = stdinBytesReaderOverride
        if (override != null) return override(byteCount)
        val result = ByteArray(byteCount)
        var offset = 0
        result.usePinned { pinned ->
            while (offset < byteCount) {
                val read = fread(pinned.addressOf(offset), 1.convert(), (byteCount - offset).convert(), stdin).toInt()
                if (read > 0) {
                    offset += read
                    continue
                }
                if (ferror(stdin) != 0 && fd_last_errno() == EINTR) {
                    clearerr(stdin)
                    continue
                }
                break
            }
        }
        return when {
            offset == 0 -> null
            offset == byteCount -> result
            else -> result.copyOf(offset)
        }
    }

    actual fun writeStdoutLine(line: String) {
        val override = stdoutWriterOverride
        if (override != null) {
            override(line)
        } else {
            fputs("$line\n", stdout)
            fflush(stdout)
        }
    }

    actual fun writeStdoutRaw(text: String) {
        val override = stdoutWriterOverride
        if (override != null) {
            override(text)
        } else {
            fputs(text, stdout)
            fflush(stdout)
        }
    }

    actual fun listRegularFiles(dirPath: String): List<String> {
        val dir = opendir(dirPath) ?: return emptyList()
        val files = mutableListOf<String>()
        val prefix = dirPath.trimEnd('/')
        try {
            while (true) {
                val entry = readdir(dir) ?: break
                val name = entry.pointed.d_name.toKString()
                if (name == "." || name == "..") continue
                val fullPath = "$prefix/$name"
                if (PlatformFileSystem.isRegularFile(fullPath)) {
                    files.add(fullPath)
                }
            }
        } finally {
            closedir(dir)
        }
        return files.sorted()
    }

    actual fun isExecutable(path: String): Boolean =
        PlatformFileSystem.isRegularFile(path) && access(path, X_OK) == 0

    actual fun fileExists(path: String): Boolean = PlatformFileSystem.exists(path)

    actual fun readFileBytes(path: String): ByteArray? =
        if (PlatformFileSystem.isRegularFile(path)) Proc.readBytes(path) else null

    actual fun writeFileBytes(path: String, bytes: ByteArray): Boolean {
        val parent = parentDirOf(path)
        if (parent != null && !PlatformFileSystem.exists(parent) && !PlatformFileSystem.mkdirs(parent)) {
            return false
        }
        val file = fopen(path, "wb") ?: return false
        return try {
            if (bytes.isEmpty()) return true
            bytes.usePinned { pinned ->
                var written = 0
                while (written < bytes.size) {
                    val count = fwrite(
                        pinned.addressOf(written),
                        1.convert<size_t>(),
                        (bytes.size - written).convert<size_t>(),
                        file
                    ).toInt()
                    if (count <= 0) return false
                    written += count
                }
            }
            true
        } finally {
            fclose(file)
        }
    }

    private fun parentDirOf(path: String): String? {
        val normalized = path.replace('\\', '/')
        val idx = normalized.lastIndexOf('/')
        return if (idx > 0) normalized.substring(0, idx) else null
    }

    actual fun renameFile(sourcePath: String, targetPath: String): Boolean {
        if (hostOs != HostOs.WINDOWS) {
            return rename(sourcePath, targetPath) == 0
        }
        return CliPlatformUtils.replaceFileWithBackup(
            sourcePath = sourcePath,
            targetPath = targetPath,
            ops = CliPlatformUtils.BackupFileOps(
                exists = ::fileExists,
                rename = { from, to -> rename(from, to) == 0 },
                remove = ::removeFile
            ),
            processId = processId(),
            nextSeq = { nextBackupSeq.incrementAndFetch() }
        )
    }

    actual fun removeFile(path: String): Boolean = remove(path) == 0

    actual fun removeDir(path: String): Boolean = rmdir(path) == 0

    actual fun createTempDir(baseDir: String, prefix: String): String = memScoped {
        val cleanBase = if (baseDir == "/") "/" else "${baseDir.trimEnd('/')}/"
        val template = "$cleanBase${prefix}XXXXXX"
        val bytes = template.encodeToByteArray()
        val buf = allocArray<ByteVar>(bytes.size + 1)
        for (i in bytes.indices) buf[i] = bytes[i]
        buf[bytes.size] = 0
        check(fd_create_temp_dir(buf) == 0) { "Failed to create temporary directory under $baseDir" }
        buf.toKString()
    }

    actual fun processId(): Int = getpid()

    actual fun sleepMs(ms: Long) {
        val override = sleeperOverride
        if (override != null) {
            override(ms)
        } else {
            Proc.sleepMs(ms)
        }
    }

    private fun effectiveExecutor(): ProcessExecutor = processExecutorOverride ?: defaultProcessExecutor

    actual fun runProcess(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int =
        effectiveExecutor().run(argv, stdoutFile, mergeStderr)

    actual fun captureProcess(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> =
        effectiveExecutor().capture(argv, mergeStderr)

    actual fun spawnProcess(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int =
        effectiveExecutor().spawn(argv, stdoutFile, mergeStderr)

    actual fun awaitProcess(handle: Int): Int =
        effectiveExecutor().await(handle)
}
