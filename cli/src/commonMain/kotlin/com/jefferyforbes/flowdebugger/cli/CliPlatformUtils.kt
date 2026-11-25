package com.jefferyforbes.flowdebugger.cli

internal object CliPlatformUtils {

    private val PACKAGE_NAME_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$""")
    private val LOG_HEADER_REGEX = Regex("""^([0-9]{2}-[0-9]{2}\s|[VDIWEAF]/).*""")

    data class ParsedGlobalCliArgs(
        val device: String?,
        val targetPackage: String?,
        val command: String?,
        val commandArgs: List<String>,
        val error: String? = null
    )

    fun isValidPackageName(pkg: String): Boolean {
        return pkg.isNotBlank() && PACKAGE_NAME_REGEX.matches(pkg)
    }

    fun formatStepProgressLabel(currentStepZeroBased: Int, totalSteps: Int): String {
        return if (totalSteps <= 0) {
            "No steps loaded"
        } else {
            "Step ${currentStepZeroBased + 1} of $totalSteps"
        }
    }

    fun parseGlobalCliArgs(rawArgs: List<String>): ParsedGlobalCliArgs {
        val state = GlobalArgScanState()
        var idx = 0
        while (idx < rawArgs.size) {
            val nextIdx = consumeGlobalCliArg(rawArgs, idx, state)
            if (state.error != null) {
                return ParsedGlobalCliArgs(null, null, null, emptyList(), state.error)
            }
            idx = nextIdx
        }
        return ParsedGlobalCliArgs(state.device, state.targetPackage, state.command, state.commandArgs)
    }

    private fun consumeGlobalCliArg(rawArgs: List<String>, idx: Int, state: GlobalArgScanState): Int {
        if (state.command == null) {
            consumePreCommandToken(rawArgs, idx, state)?.let { return it }
        }
        state.commandArgs.add(rawArgs[idx])
        return idx + 1
    }

    private fun consumePreCommandToken(rawArgs: List<String>, idx: Int, state: GlobalArgScanState): Int? {
        val arg = rawArgs[idx]
        return when {
            arg == "-s" || arg == "--device" -> consumeDeviceFlag(rawArgs, idx, arg, state)
            arg.startsWith("--device=") -> consumeEqualsDeviceFlag(arg, idx, state)
            arg == "-p" || arg == "--package" -> consumePackageFlag(rawArgs, idx, arg, state)
            arg.startsWith("--package=") -> consumeEqualsPackageFlag(arg, idx, state)
            !arg.startsWith("-") -> {
                state.command = arg
                idx + 1
            }
            else -> null
        }
    }

    private fun consumeDeviceFlag(rawArgs: List<String>, idx: Int, arg: String, state: GlobalArgScanState): Int {
        if (state.device != null) {
            state.error = "Duplicate device option '$arg'."
        } else {
            val value = readNextFlagValue(rawArgs, idx)
            if (value == null || value.isBlank()) {
                state.error = "Missing device serial after '$arg'."
            } else {
                state.device = value
            }
        }
        return idx + 2
    }

    private fun consumeEqualsDeviceFlag(arg: String, idx: Int, state: GlobalArgScanState): Int {
        val value = arg.substringAfter('=')
        if (value.isBlank() || value.startsWith("-")) {
            state.error = "Missing or invalid device serial in '$arg'."
        } else if (state.device != null) {
            state.error = "Duplicate device option '$arg'."
        } else {
            state.device = value
        }
        return idx + 1
    }

    private fun consumePackageFlag(rawArgs: List<String>, idx: Int, arg: String, state: GlobalArgScanState): Int {
        if (state.targetPackage != null) {
            state.error = "Duplicate package option '$arg'."
        } else {
            val value = readNextFlagValue(rawArgs, idx)
            if (value == null || value.isBlank()) {
                state.error = "Missing package name after '$arg'."
            } else {
                state.targetPackage = value
            }
        }
        return idx + 2
    }

    private fun consumeEqualsPackageFlag(arg: String, idx: Int, state: GlobalArgScanState): Int {
        val value = arg.substringAfter('=')
        if (value.isBlank() || value.startsWith("-")) {
            state.error = "Missing or invalid package name in '$arg'."
        } else if (state.targetPackage != null) {
            state.error = "Duplicate package option '$arg'."
        } else {
            state.targetPackage = value
        }
        return idx + 1
    }

    fun readNextFlagValue(args: List<String>, currentIdx: Int): String? {
        val nextIdx = currentIdx + 1
        if (nextIdx >= args.size) return null
        val candidate = args[nextIdx]
        return if (candidate.startsWith("-")) null else candidate
    }

    fun computeExitCode(status: Int, osFamily: HostOs = CliRuntime.hostOs): Int {
        return if (status >= 0) {
            if (osFamily == HostOs.WINDOWS) status else (status shr 8) and 0xFF
        } else -1
    }

    fun escapeShellArg(arg: String, osFamily: HostOs = CliRuntime.hostOs): String {
        return if (osFamily == HostOs.WINDOWS) {
            "\"" + arg.replace("\"", "\\\"") + "\""
        } else {
            "'" + arg.replace("'", "'\\''") + "'"
        }
    }

    private fun isSafeAdbShellArgChar(ch: Char): Boolean =
        ch in 'A'..'Z' ||
            ch in 'a'..'z' ||
            ch in '0'..'9' ||
            ch == '_' || ch == '.' || ch == '/' || ch == ':' ||
            ch == '=' || ch == ',' || ch == '@' || ch == '+' || ch == '-'

    /**
     * Escapes an argument for Android `adb shell ...` execution under `mksh`,
     * regardless of host OS. Rejects NUL bytes and POSIX-single-quotes anything
     * empty or containing shell metacharacters/whitespace.
     */
    fun escapeAdbShellArg(arg: String): String {
        require('\u0000' !in arg) { "ADB shell argument must not contain NUL character." }
        if (arg.isNotEmpty() && arg.all(::isSafeAdbShellArgChar)) {
            return arg
        }
        return "'" + arg.replace("'", "'\\''") + "'"
    }

    fun extractBalancedJsonObjects(text: String): List<String> {
        return extractBalancedJsonObjectsFrom(text, 0).first
    }

    fun extractBalancedJsonObjectsRecoveringPrefix(text: String, maxRestarts: Int = 32): List<String> {
        val allObjects = mutableListOf<String>()
        var cursor = 0
        var restarts = 0
        while (cursor < text.length && restarts <= maxRestarts) {
            val (objects, unclosedStart) = extractBalancedJsonObjectsFrom(text, cursor)
            allObjects.addAll(objects)
            if (unclosedStart < 0) break
            val nextNewline = text.indexOf('\n', unclosedStart)
            cursor = if (nextNewline >= 0) {
                nextNewline + 1
            } else if (!isLikelyTruncatedJsonObject(text, unclosedStart)) {
                unclosedStart + 1
            } else {
                break
            }
            restarts++
        }
        return allObjects
    }

    private fun isLikelyTruncatedJsonObject(text: String, openBraceIdx: Int): Boolean {
        var i = openBraceIdx + 1
        while (i < text.length && text[i].isWhitespace()) i++
        return i < text.length && text[i] == '"'
    }

    private fun extractBalancedJsonObjectsFrom(text: String, startIndex: Int): Pair<List<String>, Int> {
        val objects = mutableListOf<String>()
        val state = BraceScanState()
        for (i in startIndex until text.length) {
            val completed = stepBraceScanner(text, i, state)
            if (completed != null) {
                objects.add(completed)
                state.currentStart = -1
            }
        }
        val unclosedStart = if (state.depth > 0 && state.currentStart >= 0) state.currentStart else -1
        return objects to unclosedStart
    }

    private fun stepBraceScanner(text: String, index: Int, state: BraceScanState): String? {
        val c = text[index]
        if (state.inString) {
            advanceInString(c, state)
            return null
        }
        return advanceOutsideString(text, index, c, state)
    }

    private fun advanceInString(c: Char, state: BraceScanState) {
        if (state.isEscaped) {
            state.isEscaped = false
        } else if (c == '\\') {
            state.isEscaped = true
        } else if (c == '"') {
            state.inString = false
        }
    }

    private fun advanceOutsideString(text: String, index: Int, c: Char, state: BraceScanState): String? {
        if (c == '"') {
            state.inString = true
            return null
        }
        if (c == '{') {
            if (state.depth == 0) state.currentStart = index
            state.depth++
            return null
        }
        if (c == '}' && state.depth > 0) {
            state.depth--
            if (state.depth == 0 && state.currentStart != -1) {
                return text.substring(state.currentStart, index + 1).trim()
            }
        }
        return null
    }

    fun extractLastJsonPayload(text: String): String? {
        return extractBalancedJsonObjects(text).lastOrNull()
    }

    fun parseLogcatAuditOutput(logcatOutput: String): String? {
        val candidateBlocks = collectAuditCandidateBlocks(logcatOutput)
        for (i in candidateBlocks.indices.reversed()) {
            val extracted = extractLastJsonPayload(candidateBlocks[i])
            if (extracted != null) return extracted
        }
        return null
    }

    private fun collectAuditCandidateBlocks(logcatOutput: String): List<String> {
        val state = AuditBlockCollectorState()
        for (line in logcatOutput.lines()) {
            processLogcatAuditLine(line, state)
        }
        state.flushCurrentBlock()
        return state.blocks
    }

    private fun processLogcatAuditLine(line: String, state: AuditBlockCollectorState) {
        if (line.startsWith("---------")) return
        if (line.contains("FLOW_DEBUGGER_AUDIT:")) {
            appendTaggedAuditLine(line, state)
            return
        }
        if (state.inAuditBlock && line.isNotBlank()) {
            appendUntaggedAuditLine(line, state)
        }
    }

    private fun appendTaggedAuditLine(line: String, state: AuditBlockCollectorState) {
        val content = line.substringAfter("FLOW_DEBUGGER_AUDIT:").removePrefix(" ")
        if (content.trimStart().startsWith("{")) {
            state.flushCurrentBlock()
        }
        state.inAuditBlock = true
        state.currentLines.add(content)
    }

    private fun appendUntaggedAuditLine(line: String, state: AuditBlockCollectorState) {
        if (isUnindentedLogHeader(line)) {
            state.flushCurrentBlock()
            state.inAuditBlock = false
        } else {
            state.currentLines.add(line)
        }
    }

    private fun isUnindentedLogHeader(line: String): Boolean {
        return !line.startsWith(" ") && LOG_HEADER_REGEX.matches(line)
    }

    fun parseDeviceSerials(adbDevicesOutput: String): List<String> {
        val lines = adbDevicesOutput.lines().drop(1).map { it.trim() }.filter { it.endsWith("device") }
        return lines.map { it.substringBefore("\t").trim() }.filter { it.isNotBlank() }
    }

    fun selectPreferredDevice(devices: List<String>): String? {
        if (devices.isEmpty()) return null
        if (devices.size == 1) return devices.first()
        val emulator = devices.firstOrNull { it.startsWith("emulator-") }
        return emulator ?: devices.first()
    }

    fun resolveParentDir(path: String, hostOs: HostOs = CliRuntime.hostOs): String {
        if (path.isEmpty()) return "."
        val sepIdx = if (hostOs == HostOs.WINDOWS) {
            maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
        } else {
            path.lastIndexOf('/')
        }
        if (sepIdx < 0) return "."
        if (sepIdx == 0) return path.substring(0, 1)
        val prefix = path.substring(0, sepIdx)
        val normalized = prefix.trimEnd { ch -> ch == '/' || (hostOs == HostOs.WINDOWS && ch == '\\') }
        if (hostOs == HostOs.WINDOWS && normalized.length == 2 && normalized[1] == ':') {
            return "$normalized${path[sepIdx]}"
        }
        return normalized.ifEmpty { path.substring(0, 1) }
    }

    fun resolveTempDir(
        hostOs: HostOs = CliRuntime.hostOs,
        getenv: (String) -> String? = CliRuntime::getenv
    ): String {
        val keys = if (hostOs == HostOs.WINDOWS) {
            listOf("TMPDIR", "TEMP", "TMP")
        } else {
            listOf("TMPDIR", "TMP", "TEMP")
        }
        for (key in keys) {
            val raw = getenv(key)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (raw == "/") return "/"
            val stripped = raw.trimEnd { ch -> ch == '/' || (hostOs == HostOs.WINDOWS && ch == '\\') }
            if (stripped.isEmpty()) return "/"
            if (hostOs == HostOs.WINDOWS && stripped.length == 2 && stripped[1] == ':') {
                return "$stripped\\"
            }
            return stripped
        }
        return if (hostOs == HostOs.WINDOWS) "." else "/tmp"
    }

    internal fun replaceFileWithBackup(
        sourcePath: String,
        targetPath: String,
        exists: (String) -> Boolean,
        rename: (String, String) -> Boolean,
        remove: (String) -> Boolean,
        processId: Int,
        nextSeq: () -> Long
    ): Boolean {
        if (!exists(sourcePath)) return false
        if (sourcePath == targetPath) return true
        if (rename(sourcePath, targetPath)) return true
        if (!exists(targetPath)) return false
        val backupPath = "$targetPath.bak.${processId}_${nextSeq()}"
        if (!rename(targetPath, backupPath)) return false
        if (rename(sourcePath, targetPath)) {
            remove(backupPath)
            return true
        }
        rename(backupPath, targetPath)
        return false
    }

    fun splitCommandLine(command: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inToken = false
        var mode = QuoteState.Unquoted
        var i = 0
        while (i < command.length) {
            val c = command[i]
            when (mode) {
                QuoteState.Unquoted -> {
                    when {
                        c.isWhitespace() -> {
                            if (inToken) {
                                tokens.add(current.toString())
                                current.clear()
                                inToken = false
                            }
                        }
                        c == '\\' -> {
                            if (i + 1 >= command.length) {
                                throw IllegalArgumentException("Trailing backslash escape in command")
                            }
                            current.append(command[++i])
                            inToken = true
                        }
                        c == '\'' -> {
                            mode = QuoteState.SingleQuoted
                            inToken = true
                        }
                        c == '"' -> {
                            mode = QuoteState.DoubleQuoted
                            inToken = true
                        }
                        else -> {
                            current.append(c)
                            inToken = true
                        }
                    }
                }
                QuoteState.SingleQuoted -> {
                    if (c == '\'') {
                        mode = QuoteState.Unquoted
                    } else {
                        current.append(c)
                    }
                }
                QuoteState.DoubleQuoted -> {
                    when (c) {
                        '"' -> mode = QuoteState.Unquoted
                        '\\' -> {
                            if (i + 1 >= command.length) {
                                throw IllegalArgumentException("Trailing backslash escape in command")
                            }
                            val next = command[++i]
                            if (next == '"' || next == '\\' || next == '$' || next == '`') {
                                current.append(next)
                            } else {
                                current.append('\\').append(next)
                            }
                        }
                        else -> current.append(c)
                    }
                }
            }
            i++
        }
        when (mode) {
            QuoteState.SingleQuoted -> throw IllegalArgumentException("Unclosed single quote in command")
            QuoteState.DoubleQuoted -> throw IllegalArgumentException("Unclosed double quote in command")
            QuoteState.Unquoted -> if (inToken) tokens.add(current.toString())
        }
        return tokens
    }

    private enum class QuoteState {
        Unquoted,
        SingleQuoted,
        DoubleQuoted
    }

    private class GlobalArgScanState {
        var device: String? = null
        var targetPackage: String? = null
        var command: String? = null
        val commandArgs = mutableListOf<String>()
        var error: String? = null
    }

    private class AuditBlockCollectorState {
        val blocks = mutableListOf<String>()
        val currentLines = mutableListOf<String>()
        var inAuditBlock: Boolean = false

        fun flushCurrentBlock() {
            if (currentLines.isNotEmpty()) {
                blocks.add(currentLines.joinToString("\n"))
                currentLines.clear()
            }
        }
    }

    private class BraceScanState {
        var inString: Boolean = false
        var isEscaped: Boolean = false
        var depth: Int = 0
        var currentStart: Int = -1
    }
}
