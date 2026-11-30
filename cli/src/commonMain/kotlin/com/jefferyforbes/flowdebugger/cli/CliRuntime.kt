package com.jefferyforbes.flowdebugger.cli

internal enum class HostOs {
    WINDOWS,
    MACOSX,
    LINUX,
    OTHER
}

internal fun hostOsFromName(osName: String): HostOs {
    val normalized = osName.lowercase()
    return when {
        normalized.contains("mac") || normalized.contains("darwin") -> HostOs.MACOSX
        normalized.contains("win") -> HostOs.WINDOWS
        normalized.contains("nux") || normalized.contains("nix") -> HostOs.LINUX
        else -> HostOs.OTHER
    }
}

internal interface ProcessExecutor {
    fun run(argv: List<String>, stdoutFile: String? = null, mergeStderr: Boolean = false): Int
    fun capture(argv: List<String>, mergeStderr: Boolean = false): Pair<Int, String>
    fun spawn(argv: List<String>, stdoutFile: String? = null, mergeStderr: Boolean = false): Int
    fun await(handle: Int): Int
    fun killAndAwait(handle: Int): Int = await(handle)
}

internal expect object CliRuntime {
    val hostOs: HostOs
    val defaultProcessExecutor: ProcessExecutor
    var processExecutorOverride: ProcessExecutor?
    var sleeperOverride: ((Long) -> Unit)?
    var stdinReaderOverride: (() -> String?)?
    var stdinBytesReaderOverride: ((Int) -> ByteArray?)?
    var stdoutWriterOverride: ((String) -> Unit)?

    fun getenv(name: String): String?
    fun printStderr(message: String)
    fun readStdinLine(): String?
    fun readStdinBytes(byteCount: Int): ByteArray?
    fun writeStdoutLine(line: String)
    fun writeStdoutRaw(text: String)
    fun listRegularFiles(dirPath: String): List<String>
    fun isExecutable(path: String): Boolean
    fun fileExists(path: String): Boolean
    fun readFileBytes(path: String): ByteArray?
    fun writeFileBytes(path: String, bytes: ByteArray): Boolean
    fun renameFile(sourcePath: String, targetPath: String): Boolean
    fun removeFile(path: String): Boolean
    fun removeDir(path: String): Boolean
    fun createTempDir(baseDir: String, prefix: String): String
    fun processId(): Int
    fun sleepMs(ms: Long)

    fun runProcess(argv: List<String>, stdoutFile: String? = null, mergeStderr: Boolean = false): Int
    fun captureProcess(argv: List<String>, mergeStderr: Boolean = false): Pair<Int, String>
    fun spawnProcess(argv: List<String>, stdoutFile: String? = null, mergeStderr: Boolean = false): Int
    fun awaitProcess(handle: Int): Int
}
