package com.jefferyforbes.flowdebugger.cli

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.Volatile

private object DefaultJvmProcessExecutor : ProcessExecutor {
    private val nextHandle = AtomicInteger(1)
    private val activeProcesses = ConcurrentHashMap<Int, Process>()

    private fun build(
        argv: List<String>,
        stdoutFile: String?,
        mergeStderr: Boolean,
        captureStdout: Boolean
    ): ProcessBuilder {
        require(argv.isNotEmpty()) { "argv must not be empty" }
        return ProcessBuilder(argv).apply {
            when {
                captureStdout -> redirectOutput(ProcessBuilder.Redirect.PIPE)
                stdoutFile != null -> {
                    val outPath = Path.of(stdoutFile)
                    require(!Files.isSymbolicLink(outPath)) {
                        "Refusing symlink stdout redirection: $stdoutFile"
                    }
                    redirectOutput(ProcessBuilder.Redirect.to(outPath.toFile()))
                }
                else -> redirectOutput(ProcessBuilder.Redirect.DISCARD)
            }
            if (mergeStderr) {
                redirectErrorStream(true)
            } else {
                redirectErrorStream(false)
                redirectError(ProcessBuilder.Redirect.DISCARD)
            }
        }
    }

    override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
        val pb = build(argv, stdoutFile, mergeStderr, captureStdout = false)
        var process: Process? = null
        return try {
            process = pb.start()
            runCatching { process.outputStream.close() }
            process.waitFor()
        } catch (_: InterruptedException) {
            process?.destroyForcibly()
            runCatching { process?.waitFor() }
            Thread.currentThread().interrupt()
            130
        } catch (_: IOException) {
            process?.destroyForcibly()
            runCatching { process?.waitFor() }
            127
        }
    }

    override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
        val pb = build(argv, stdoutFile = null, mergeStderr = mergeStderr, captureStdout = true)
        var process: Process? = null
        return try {
            process = pb.start()
            runCatching { process.outputStream.close() }
            val out = process.inputStream.use { it.readBytes() }.decodeToString().trim()
            val code = process.waitFor()
            code to out
        } catch (_: InterruptedException) {
            process?.destroyForcibly()
            runCatching { process?.waitFor() }
            Thread.currentThread().interrupt()
            130 to ""
        } catch (_: IOException) {
            process?.destroyForcibly()
            runCatching { process?.waitFor() }
            127 to ""
        } finally {
            runCatching { process?.inputStream?.close() }
            runCatching { process?.errorStream?.close() }
        }
    }

    override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
        val pb = build(argv, stdoutFile, mergeStderr, captureStdout = false)
        return try {
            val process = pb.start()
            runCatching { process.outputStream.close() }
            val handle = nextHandle.getAndIncrement()
            activeProcesses[handle] = process
            handle
        } catch (_: IOException) {
            -1
        }
    }

    override fun await(handle: Int): Int {
        if (handle < 0) return -1
        val process = activeProcesses.remove(handle) ?: return -1
        return try {
            process.waitFor()
        } catch (_: InterruptedException) {
            process.destroyForcibly()
            runCatching { process.waitFor() }
            Thread.currentThread().interrupt()
            -1
        }
    }

    override fun killAndAwait(handle: Int): Int {
        if (handle < 0) return -1
        val process = activeProcesses.remove(handle) ?: return -1
        process.destroyForcibly()
        return try {
            process.waitFor()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            -1
        }
    }
}

internal actual object CliRuntime {
    actual val hostOs: HostOs
        get() = hostOsFromName(System.getProperty("os.name").orEmpty())

    actual val defaultProcessExecutor: ProcessExecutor = DefaultJvmProcessExecutor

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

    actual fun getenv(name: String): String? = System.getenv(name)

    actual fun printStderr(message: String) {
        System.err.println(message)
        System.err.flush()
    }

    actual fun readStdinLine(): String? {
        val override = stdinReaderOverride
        if (override != null) return override()
        val buf = ByteArrayOutputStream()
        while (true) {
            val next = System.`in`.read()
            if (next < 0) {
                if (buf.size() == 0) return null
                break
            }
            if (next == '\n'.code) break
            buf.write(next)
        }
        val raw = buf.toString(StandardCharsets.UTF_8)
        return if (raw.endsWith("\r")) raw.dropLast(1) else raw
    }

    actual fun readStdinBytes(byteCount: Int): ByteArray? {
        if (byteCount <= 0) return ByteArray(0)
        val override = stdinBytesReaderOverride
        if (override != null) return override(byteCount)
        val result = ByteArray(byteCount)
        var offset = 0
        while (offset < byteCount) {
            val read = System.`in`.read(result, offset, byteCount - offset)
            if (read < 0) {
                return if (offset == 0) null else result.copyOf(offset)
            }
            offset += read
        }
        return result
    }

    actual fun writeStdoutLine(line: String) {
        val override = stdoutWriterOverride
        if (override != null) {
            override(line)
        } else {
            println(line)
            System.out.flush()
        }
    }

    actual fun writeStdoutRaw(text: String) {
        val override = stdoutWriterOverride
        if (override != null) {
            override(text)
        } else {
            System.out.print(text)
            System.out.flush()
        }
    }

    actual fun listRegularFiles(dirPath: String): List<String> {
        val dir = File(dirPath)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()?.filter { it.isFile }?.map { it.absolutePath }?.sorted().orEmpty()
    }

    actual fun isExecutable(path: String): Boolean {
        val file = File(path)
        return file.isFile && file.canExecute()
    }

    actual fun fileExists(path: String): Boolean = File(path).exists()

    actual fun readFileBytes(path: String): ByteArray? {
        val file = File(path)
        return if (file.isFile) file.readBytes() else null
    }

    actual fun writeFileBytes(path: String, bytes: ByteArray): Boolean = try {
        val target = Path.of(path)
        target.parent?.let { Files.createDirectories(it) }
        Files.write(target, bytes)
        true
    } catch (_: IOException) {
        false
    }

    actual fun renameFile(sourcePath: String, targetPath: String): Boolean {
        val src = Path.of(sourcePath)
        val dst = Path.of(targetPath)
        return try {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            true
        } catch (_: AtomicMoveNotSupportedException) {
            try {
                Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING)
                true
            } catch (_: IOException) {
                false
            }
        } catch (_: IOException) {
            false
        }
    }

    actual fun removeFile(path: String): Boolean = try {
        Files.deleteIfExists(Path.of(path))
    } catch (_: IOException) {
        false
    }

    actual fun removeDir(path: String): Boolean {
        val target = Path.of(path)
        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) return false
        return try {
            Files.deleteIfExists(target)
        } catch (_: IOException) {
            false
        }
    }

    actual fun createTempDir(baseDir: String, prefix: String): String {
        return Files.createTempDirectory(Path.of(baseDir), prefix).toString()
    }

    actual fun processId(): Int = ProcessHandle.current().pid().toInt()

    actual fun sleepMs(ms: Long) {
        val override = sleeperOverride
        if (override != null) {
            override(ms)
        } else if (ms > 0L) {
            try {
                Thread.sleep(ms)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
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
