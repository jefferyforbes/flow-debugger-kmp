@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class, ExperimentalAtomicApi::class)

package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.platform.Proc
import com.jefferyforbes.flowdebugger.cli.platform.cinterop.fd_create_temp_dir
import com.jefferyforbes.flowdebugger.cli.platform.cinterop.fd_last_errno
import com.orion.nativeio.fs.PlatformFileSystem
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.EEXIST
import platform.posix.EINTR
import platform.posix.EOF
import platform.posix.O_CREAT
import platform.posix.O_EXCL
import platform.posix.O_NOFOLLOW
import platform.posix.O_WRONLY
import platform.posix.S_IFDIR
import platform.posix.S_IFLNK
import platform.posix.S_IFMT
import platform.posix.X_OK
import platform.posix.access
import platform.posix.chmod
import platform.posix.clearerr
import platform.posix.close
import platform.posix.closedir
import platform.posix.fclose
import platform.posix.fchmod
import platform.posix.ferror
import platform.posix.fflush
import platform.posix.fgetc
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.fread
import platform.posix.fwrite
import platform.posix.getenv as posixGetenv
import platform.posix.getpid
import platform.posix.lstat
import platform.posix.mkdir
import platform.posix.open
import platform.posix.opendir
import platform.posix.posix_errno
import platform.posix.readdir
import platform.posix.remove
import platform.posix.rename
import platform.posix.rmdir
import platform.posix.size_t
import platform.posix.stat
import platform.posix.stderr
import platform.posix.stdin
import platform.posix.stdout
import platform.posix.write
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily

private object NativeProcessExecutor : ProcessExecutor {
    override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int =
        Proc.run(argv, stdoutFile, mergeStderr)

    override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean, timeoutMs: Long): Int = Proc.run(argv, stdoutFile, mergeStderr, timeoutMs)

    override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> =
        Proc.capture(argv, mergeStderr)

    override fun capture(argv: List<String>, mergeStderr: Boolean, timeoutMs: Long): Pair<Int, String> = Proc.capture(argv, mergeStderr, timeoutMs)

    override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int =
        Proc.spawn(argv, stdoutFile, mergeStderr)

    override fun await(handle: Int): Int = Proc.await(handle)
    override fun await(handle: Int, timeoutMs: Long): Int = Proc.await(handle, timeoutMs)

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
        val rawBytes = readRawStdinBytesUntilNewline() ?: return null
        return rawBytes.decodeToString()
    }

    private fun readRawStdinBytesUntilNewline(): ByteArray? {
        val bytes = ArrayList<Byte>(256)
        var readAny = false
        while (true) {
            val ch = fgetc(stdin)
            if (ch == EOF) break
            readAny = true
            if (ch == '\n'.code) break
            if (ch != 0) {
                bytes.add(ch.toByte())
            }
        }
        if (!readAny) return null
        if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
            bytes.removeAt(bytes.lastIndex)
        }
        return bytes.toByteArray()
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

    private fun lstatMode(path: String): Int = memScoped { val st = alloc<stat>(); if (lstat(path, st.ptr) == 0) st.st_mode.toInt() else 0 }
    private fun ensureParent(p: String?) = p == null || PlatformFileSystem.exists(p) || PlatformFileSystem.mkdirs(p)
    actual fun ensurePrivateDir(dirPath: String): Boolean {
        if (dirPath.isBlank()) return false
        val normalized = dirPath.trimEnd('/').ifEmpty { "/" }; val mode = lstatMode(normalized)
        if (mode > 0) return (mode and S_IFMT) == S_IFDIR && chmod(normalized, 0x1c0.convert()) == 0
        if (!ensureParent(parentDirOf(normalized)) || (mkdir(normalized, 0x1c0.convert()) != 0 && !(posix_errno() == EEXIST && (lstatMode(normalized) and S_IFMT) == S_IFDIR))) return false
        return chmod(normalized, 0x1c0.convert()) == 0
    }
    actual fun writePrivateFileAtomic(path: String, bytes: ByteArray): Boolean {
        if (path.isBlank() || path.endsWith("/")) return false
        val ft = lstatMode(path) and S_IFMT; if (ft == S_IFLNK || ft == S_IFDIR) return false
        val parent = parentDirOf(path); if (!ensureParent(parent)) return false
        val tmpPath = "${if (parent == null) "" else "$parent/"}.fd_tmp_${getpid()}_${nextBackupSeq.incrementAndFetch()}"
        val fd = open(tmpPath, O_CREAT or O_EXCL or O_WRONLY or O_NOFOLLOW, 0x180); if (fd < 0) return false
        val ok = writeAllFd(fd, bytes) && fchmod(fd, 0x180.convert()) == 0
        if (close(fd) != 0 || !ok || !renameFile(tmpPath, path)) { remove(tmpPath); return false }; return true
    }
    private fun writeAllFd(fd: Int, bytes: ByteArray): Boolean = bytes.isEmpty() || bytes.usePinned { pinned ->
        var off = 0
        while (off < bytes.size) {
            val n = write(fd, pinned.addressOf(off), (bytes.size - off).convert()).toInt()
            if (n > 0) off += n else if (n < 0 && posix_errno() == EINTR) continue else return@usePinned false
        }; true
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

    actual fun runProcess(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean, timeoutMs: Long): Int =
        effectiveExecutor().run(argv, stdoutFile, mergeStderr, timeoutMs)

    actual fun captureProcess(argv: List<String>, mergeStderr: Boolean, timeoutMs: Long): Pair<Int, String> =
        effectiveExecutor().capture(argv, mergeStderr, timeoutMs)

    actual fun spawnProcess(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int =
        effectiveExecutor().spawn(argv, stdoutFile, mergeStderr)

    actual fun awaitProcess(handle: Int, timeoutMs: Long): Int =
        effectiveExecutor().await(handle, timeoutMs)
}
