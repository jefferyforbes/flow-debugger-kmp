package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply

/**
 * Detects positive crash and ANR signals across Android ADB and DevServer targets while preserving
 * benign recovery flows, and extracts bounded diagnostic log excerpts for reproducer bundles.
 */
internal object CrawlFailureDetector {

    private const val LOGCAT_PROBE_LINES = 400
    private const val LOGCAT_TOUCH_LINES = 100
    private const val MAX_LOG_EXCERPT_LINES = 150
    private const val MAX_LOG_EXCERPT_BYTES = 16 * 1024

    private val ANR_DIALOG_MARKERS = listOf(
        "Application Not Responding",
        "AppNotRespondingDialog",
        "isn't responding"
    )

    private val CRASH_DIALOG_MARKERS = listOf(
        "Application Error",
        "AppErrorDialog",
        "has stopped",
        "keeps stopping"
    )

    private val TRANSPORT_FAILURE_MARKERS = listOf(
        "device offline",
        "device not found",
        "no devices",
        "error: closed",
        "connection refused",
        "protocol fault",
        "more than one device"
    )

    private val DOUBLE_QUOTED_LABEL_REGEX = Regex(""""[^"]*"""")
    private val SINGLE_QUOTED_LABEL_REGEX = Regex(
        """(^|[\s(:])'(?:[^'\n]|'[A-Za-z0-9])*'(?=$|[\s,.):;!?\]])"""
    )
    private val FATAL_SIGNAL_PID_REGEX = Regex("""Fatal signal\b.*\bpid\s+\d+\s+\(([^)]+)\)""")
    private val ANR_SYSTEM_LINE_MARKERS = listOf(
        "ActivityManager",
        "WindowManager",
        "InputDispatcher",
        "ANR in",
        "Reason:",
        "Parent:",
        "Window:"
    )
    private val EXCEPTION_TYPE_PREFIX_REGEX = Regex(
        """(?:^|[\s:(])(?:[A-Za-z0-9_.]+\.(?:Exception|Error|Throwable)|(?:[A-Za-z0-9_.]+\.)?[A-Z][A-Za-z0-9_]+(?:Exception|Error)|Exception|Throwable):"""
    )
    private val BENIGN_ACTION_FAILURE_MARKERS = listOf(
        "not found",
        "is disabled",
        "not clickable",
        "has no ",
        "returned false",
        "does not accept text input",
        "does not expose",
        "no view or compose host",
        "expected text",
        "not scrollable",
        "was not consumed",
        "no active compose semantics tree"
    )

    internal data class DetectedFailure(
        val reason: ReproducerReason,
        val errorMessage: String,
        val logsExcerpt: String
    )

    private data class AndroidLogContext(
        val reason: ReproducerReason,
        val pkg: String,
        val stateHash: String,
        val summary: String,
        val dialogLine: String? = null,
        val logcatExcerpt: String = "",
        val pidofNote: String? = null
    )

    private data class DevServerProbeContext(
        val pkg: String,
        val stateHash: String,
        val lastReply: LoopbackHttpReply?,
        val statusJson: String?,
        val statusError: String?,
        val hasNewStatusError: Boolean,
        val isHttp500: Boolean
    )

    fun extractStatusLastError(statusJson: String?): String? {
        val raw = statusJson?.takeIf { it.isNotBlank() } ?: return null
        val obj = SafeJson.parseObjectOrNull(raw) ?: return null
        return (SafeJson.strOrNull(obj["lastError"]) ?: SafeJson.strOrNull(obj["last_error"]))
            ?.takeIf { it.isNotBlank() }
    }

    fun detectDevServerFailure(
        runner: SemanticCrawlActionRunner,
        initialLastError: String?,
        pkg: String,
        stateHash: String,
        duringAction: Boolean = false,
        allowTransientHttp500: Boolean = false
    ): DetectedFailure? {
        val lastReply = runner.lastHttpReply()
        val statusJson = runner.fetchStatusJson()
        val statusError = extractStatusLastError(statusJson)
        if (lastReply != null && lastReply.statusCode <= 0 && statusJson == null) {
            val msg = "DevServer disconnected/crashed (${lastReply.error ?: "connection closed"})"
            return devServerCrash(pkg, stateHash, msg, lastReply, null)
        }
        val probe = DevServerProbeContext(
            pkg = pkg,
            stateHash = stateHash,
            lastReply = lastReply,
            statusJson = statusJson,
            statusError = statusError,
            hasNewStatusError = statusError != null && statusError != initialLastError,
            isHttp500 = lastReply?.statusCode == 500
        )
        return if (duringAction) {
            detectDevServerActionFailure(probe, allowTransientHttp500)
        } else {
            detectDevServerProbeFailure(probe, allowTransientHttp500)
        }
    }

    private fun detectDevServerActionFailure(
        probe: DevServerProbeContext,
        allowTransientHttp500: Boolean = false
    ): DetectedFailure? {
        val isFatalHttp500 = probe.isHttp500 &&
            (!allowTransientHttp500 || probe.hasNewStatusError || probe.statusJson == null)
        val is422Exception = probe.lastReply?.statusCode == 422 &&
            probe.hasNewStatusError &&
            isUnhandledExceptionError(probe.statusError.orEmpty())
        if (!isFatalHttp500 && !is422Exception) return null
        val msg = probe.statusError ?: extractReplyError(probe.lastReply) ?: "DevServer error (HTTP ${probe.lastReply?.statusCode ?: -1})"
        return devServerCrash(probe.pkg, probe.stateHash, "DevServer error: $msg", probe.lastReply, probe.statusJson)
    }

    private fun detectDevServerProbeFailure(
        probe: DevServerProbeContext,
        allowTransientHttp500: Boolean = false
    ): DetectedFailure? {
        val isFatalHttp500 = probe.isHttp500 &&
            (!allowTransientHttp500 || probe.hasNewStatusError || probe.statusJson == null)
        val hasUnhandledStatusError = probe.hasNewStatusError &&
            isUnhandledExceptionError(probe.statusError.orEmpty())
        if (isFatalHttp500 || hasUnhandledStatusError) {
            val msg = probe.statusError ?: extractReplyError(probe.lastReply) ?: "DevServer error (HTTP ${probe.lastReply?.statusCode ?: -1})"
            return devServerCrash(probe.pkg, probe.stateHash, "DevServer error: $msg", probe.lastReply, probe.statusJson)
        }
        if (probe.statusJson == null) {
            val msg = "DevServer unreachable (${probe.lastReply?.error ?: "status check failed"})"
            return devServerCrash(probe.pkg, probe.stateHash, msg, probe.lastReply, null)
        }
        return null
    }

    private fun devServerCrash(
        pkg: String,
        stateHash: String,
        errorMessage: String,
        lastReply: LoopbackHttpReply?,
        statusJson: String?
    ): DetectedFailure = DetectedFailure(
        reason = ReproducerReason.Crash,
        errorMessage = errorMessage,
        logsExcerpt = buildDevServerLogsExcerpt(ReproducerReason.Crash, pkg, stateHash, errorMessage, lastReply, statusJson)
    )

    fun detectAndroidFailure(
        adb: AdbRunner,
        pkg: String,
        startLogcatCursor: String?,
        stateHash: String,
        hasPriorActivity: Boolean
    ): DetectedFailure? {
        val windowDump = adb.run(listOf("shell", "dumpsys", "window"))
        val windowStdout = if (windowDump.exitCode == 0) windowDump.stdout else ""
        val dialogAnr = findFirstMarkerLine(windowStdout, ANR_DIALOG_MARKERS)
        val dialogCrash = if (dialogAnr == null) findFirstMarkerLine(windowStdout, CRASH_DIALOG_MARKERS) else null

        if (dialogAnr != null) {
            val logcat = readBoundedLogcat(adb, startLogcatCursor, LOGCAT_PROBE_LINES)
            val msg = "ANR dialog detected in dumpsys window for $pkg: $dialogAnr"
            return DetectedFailure(
                reason = ReproducerReason.Anr,
                errorMessage = msg,
                logsExcerpt = buildAndroidLogsExcerpt(AndroidLogContext(ReproducerReason.Anr, pkg, stateHash, msg, dialogAnr, logcat))
            )
        }
        if (dialogCrash != null) {
            val logcat = readBoundedLogcat(adb, startLogcatCursor, LOGCAT_PROBE_LINES)
            val msg = "Crash dialog detected in dumpsys window for $pkg: $dialogCrash"
            return DetectedFailure(
                reason = ReproducerReason.Crash,
                errorMessage = msg,
                logsExcerpt = buildAndroidLogsExcerpt(AndroidLogContext(ReproducerReason.Crash, pkg, stateHash, msg, dialogCrash, logcat))
            )
        }

        val logcat = readBoundedLogcat(adb, startLogcatCursor, LOGCAT_PROBE_LINES)
        extractLogcatAnrExcerpt(logcat, pkg)?.let { anrBlock ->
            val msg = "ANR detected in logcat for $pkg"
            return DetectedFailure(
                reason = ReproducerReason.Anr,
                errorMessage = msg,
                logsExcerpt = buildAndroidLogsExcerpt(AndroidLogContext(ReproducerReason.Anr, pkg, stateHash, msg, logcatExcerpt = anrBlock))
            )
        }
        extractLogcatCrashExcerpt(logcat, pkg)?.let { crashBlock ->
            val msg = "Fatal crash detected in logcat for $pkg"
            return DetectedFailure(
                reason = ReproducerReason.Crash,
                errorMessage = msg,
                logsExcerpt = buildAndroidLogsExcerpt(AndroidLogContext(ReproducerReason.Crash, pkg, stateHash, msg, logcatExcerpt = crashBlock))
            )
        }

        if (hasPriorActivity) {
            val pidRes = adb.run(listOf("shell", "pidof", pkg))
            if (pidRes.exitCode != 0 && !isAdbTransportFailure(pidRes.stdout)) {
                val msg = "Target process '$pkg' died (pidof exit=${pidRes.exitCode})"
                val pidNote = "pidof $pkg -> exit=${pidRes.exitCode} ${pidRes.stdout.trim()}".trim()
                return DetectedFailure(
                    reason = ReproducerReason.Crash,
                    errorMessage = msg,
                    logsExcerpt = buildAndroidLogsExcerpt(AndroidLogContext(ReproducerReason.Crash, pkg, stateHash, msg, logcatExcerpt = logcat, pidofNote = pidNote))
                )
            }
        }
        return null
    }

    fun buildTouchViolationLogsExcerpt(
        adb: AdbRunner,
        pkg: String,
        activity: String,
        stateHash: String,
        violationsCount: Int,
        startLogcatCursor: String?
    ): String {
        if (adb is SemanticCrawlActionRunner) {
            return buildDevServerLogsExcerpt(
                reason = ReproducerReason.TouchViolation,
                pkg = pkg,
                stateHash = stateHash,
                summary = "Found $violationsCount touch target violations on $activity",
                lastReply = adb.lastHttpReply(),
                statusJson = adb.fetchStatusJson()
            )
        }
        val rawLogcat = readBoundedLogcat(adb, startLogcatCursor, LOGCAT_TOUCH_LINES)
        val pkgRegex = packageBoundaryRegex(pkg)
        val filtered = rawLogcat.lines()
            .filter { line -> pkgRegex.containsMatchIn(line) || line.contains("AndroidRuntime") }
            .takeLast(60)
            .joinToString("\n")
        val header = buildString {
            appendLine("Reason: touch_violation")
            appendLine("Package: $pkg")
            appendLine("Activity: $activity")
            appendLine("State Hash: $stateHash")
            appendLine("Touch Target Violations: $violationsCount")
        }
        val body = if (filtered.isNotBlank()) filtered else "No crash/ANR logcat errors recorded."
        return truncateLogs("$header\n$body")
    }

    internal fun buildLogcatArgs(startCursor: String?, limitLines: Int, includeBuffers: Boolean): List<String> = buildList {
        add("logcat")
        add("-d")
        if (includeBuffers) {
            add("-b")
            add("crash")
            add("-b")
            add("main")
        }
        if (!startCursor.isNullOrBlank()) {
            add("-T")
            add(startCursor)
        } else {
            add("-t")
            add(limitLines.toString())
        }
    }

    private fun readBoundedLogcat(adb: AdbRunner, startCursor: String?, limitLines: Int): String {
        val primary = adb.run(buildLogcatArgs(startCursor, limitLines, includeBuffers = true))
        val raw = if (primary.exitCode == 0) {
            primary.stdout
        } else {
            val fallback = adb.run(buildLogcatArgs(startCursor, limitLines, includeBuffers = false))
            if (fallback.exitCode == 0) fallback.stdout else ""
        }
        return boundLogcatLines(raw, limitLines)
    }

    private fun boundLogcatLines(raw: String, limitLines: Int): String {
        if (raw.isEmpty() || limitLines <= 0) return ""
        val lines = raw.lineSequence().toList()
        return if (lines.size <= limitLines) raw else lines.takeLast(limitLines).joinToString("\n")
    }

    private fun findFirstMarkerLine(text: String, markers: List<String>): String? {
        if (text.isBlank()) return null
        return text.lineSequence()
            .map { it.trim() }
            .firstOrNull { line -> markers.any { marker -> line.contains(marker, ignoreCase = true) } }
    }

    private fun extractLogcatAnrExcerpt(logcat: String, pkg: String): String? {
        if (logcat.isBlank()) return null
        val pkgRegex = packageBoundaryRegex(pkg)
        val lines = logcat.lines()
        for (i in lines.indices) {
            if (anrLineMatchesPackage(lines, i, pkgRegex)) {
                val start = (i - 2).coerceAtLeast(0)
                val end = (i + 35).coerceAtMost(lines.size)
                return lines.subList(start, end).joinToString("\n")
            }
        }
        return null
    }

    private fun anrLineMatchesPackage(lines: List<String>, index: Int, pkgRegex: Regex): Boolean {
        val line = lines[index]
        if (line.contains("ANR in ")) return pkgRegex.containsMatchIn(line)
        return line.contains("Input dispatching timed out") && inputTimeoutMatchesPackage(lines, index, pkgRegex)
    }

    private fun extractLogcatCrashExcerpt(logcat: String, pkg: String): String? {
        if (logcat.isBlank()) return null
        val pkgRegex = packageBoundaryRegex(pkg)
        val stackRegex = stackFramePackageRegex(pkg)
        val lines = logcat.lines()
        for (i in lines.indices) {
            matchLogcatCrashAt(lines, i, pkgRegex, stackRegex)?.let { return it }
        }
        return null
    }

    private fun matchLogcatCrashAt(
        lines: List<String>,
        index: Int,
        pkgRegex: Regex,
        stackRegex: Regex
    ): String? {
        val line = lines[index]
        if (line.contains("Force finishing activity ") && pkgRegex.containsMatchIn(line)) {
            val start = (index - 5).coerceAtLeast(0)
            val end = (index + 25).coerceAtMost(lines.size)
            return lines.subList(start, end).joinToString("\n")
        }
        if (!isFatalMarkerLine(line)) return null
        val block = collectBoundedCrashBlock(lines, index)
        return block.joinToString("\n").takeIf { crashBlockMatchesPackage(block, pkgRegex, stackRegex) }
    }

    private fun isFatalMarkerLine(line: String): Boolean =
        line.contains("FATAL EXCEPTION") || line.contains("Fatal signal")

    private fun isProcessMarkerLine(line: String): Boolean =
        line.contains("Process: ") || line.contains(">>> ")

    private fun collectBoundedCrashBlock(lines: List<String>, startIdx: Int): List<String> {
        val maxEnd = (startIdx + 40).coerceAtMost(lines.size)
        var sawProcessHeader = isProcessMarkerLine(lines[startIdx])
        var end = startIdx + 1
        while (end < maxEnd) {
            val candidate = lines[end]
            val isProcessHeader = isProcessMarkerLine(candidate)
            if (isFatalMarkerLine(candidate) || (isProcessHeader && sawProcessHeader)) break
            if (isProcessHeader) sawProcessHeader = true
            end++
        }
        return lines.subList(startIdx, end)
    }

    private fun isCrashProcessHeaderLine(line: String): Boolean =
        line.contains("Process: ") ||
            line.contains(">>> ") ||
            FATAL_SIGNAL_PID_REGEX.containsMatchIn(line)

    private fun crashBlockMatchesPackage(
        block: List<String>,
        pkgRegex: Regex,
        stackRegex: Regex
    ): Boolean {
        val processLines = block.filter(::isCrashProcessHeaderLine)
        if (processLines.isNotEmpty()) {
            return processLines.any { pkgRegex.containsMatchIn(it) }
        }
        if (pkgRegex.containsMatchIn(block.first())) return true
        return block.any { line ->
            (line.contains("Force finishing activity ") && pkgRegex.containsMatchIn(line)) ||
                stackRegex.containsMatchIn(line)
        }
    }

    private fun inputTimeoutMatchesPackage(lines: List<String>, centerIdx: Int, pkgRegex: Regex): Boolean {
        val start = (centerIdx - 4).coerceAtLeast(0)
        val end = (centerIdx + 5).coerceAtMost(lines.size)
        val hasForeignAnrIn = (start until end).any {
            lines[it].contains("ANR in ") && !pkgRegex.containsMatchIn(lines[it])
        }
        if (hasForeignAnrIn) return false
        return (start until end).any { idx ->
            isAnrAttributionLine(lines[idx], idx == centerIdx) && pkgRegex.containsMatchIn(lines[idx])
        }
    }

    private fun isAnrAttributionLine(line: String, isCenterLine: Boolean): Boolean =
        isCenterLine || ANR_SYSTEM_LINE_MARKERS.any { line.contains(it) }

    private fun packageBoundaryRegex(pkg: String): Regex =
        Regex("""(?:^|[^A-Za-z0-9_.])${Regex.escape(pkg)}(?:$|[^A-Za-z0-9_.])""")

    private fun stackFramePackageRegex(pkg: String): Regex =
        Regex("""(?:^|\s)at\s+${Regex.escape(pkg)}(?:\.|[^A-Za-z0-9_.]|$)""")

    private fun isAdbTransportFailure(stdout: String): Boolean {
        val lower = stdout.lowercase()
        return TRANSPORT_FAILURE_MARKERS.any { lower.contains(it) }
    }

    internal fun isUnhandledExceptionError(error: String): Boolean {
        if (error.isBlank()) return false
        if (error.contains("\n\tat ") || error.contains("\tat ")) return true
        val unquoted = error
            .replace(DOUBLE_QUOTED_LABEL_REGEX, "")
            .replace(SINGLE_QUOTED_LABEL_REGEX, "$1")
        val lowerUnquoted = unquoted.lowercase()
        if (BENIGN_ACTION_FAILURE_MARKERS.any { lowerUnquoted.contains(it) }) return false
        return EXCEPTION_TYPE_PREFIX_REGEX.containsMatchIn(unquoted)
    }

    private fun extractReplyError(reply: LoopbackHttpReply?): String? {
        if (reply == null) return null
        val obj = SafeJson.parseObjectOrNull(reply.body)
        val bodyErr = SafeJson.strOrNull(obj?.get("error"))?.takeIf { it.isNotBlank() }
        return bodyErr ?: reply.error?.takeIf { it.isNotBlank() }
    }

    private fun buildDevServerLogsExcerpt(
        reason: ReproducerReason,
        pkg: String,
        stateHash: String,
        summary: String,
        lastReply: LoopbackHttpReply?,
        statusJson: String?
    ): String {
        val sb = StringBuilder()
        sb.appendLine("Reason: ${reason.wireName()}")
        sb.appendLine("Package: $pkg")
        sb.appendLine("State Hash: $stateHash")
        sb.appendLine("Summary: $summary")
        if (lastReply != null) appendDevServerReplyExcerpt(sb, lastReply)
        if (!statusJson.isNullOrBlank()) appendDevServerStatusExcerpt(sb, statusJson)
        return truncateLogs(sb.toString())
    }

    private fun appendDevServerReplyExcerpt(sb: StringBuilder, lastReply: LoopbackHttpReply) {
        sb.appendLine("Last HTTP Reply: status=${lastReply.statusCode} error=${lastReply.error ?: "none"}")
        val replyObj = SafeJson.parseObjectOrNull(lastReply.body)
        val stackTrace = SafeJson.strOrNull(replyObj?.get("stack_trace"))
        if (!stackTrace.isNullOrBlank()) {
            sb.appendLine("\n--- Reply Stack Trace ---")
            sb.appendLine(stackTrace)
        } else if (lastReply.body.isNotBlank()) {
            sb.appendLine("Reply Body: ${lastReply.body.take(1024)}")
        }
    }

    private fun appendDevServerStatusExcerpt(sb: StringBuilder, statusJson: String) {
        val statusObj = SafeJson.parseObjectOrNull(statusJson)
        val activeScreen = SafeJson.strOrNull(statusObj?.get("activeScreen"))
        val playbackState = SafeJson.strOrNull(statusObj?.get("playbackState"))
        val lastErr = extractStatusLastError(statusJson)
        sb.appendLine("\n--- DevServer /v1/status ---")
        if (activeScreen != null) sb.appendLine("activeScreen: $activeScreen")
        if (playbackState != null) sb.appendLine("playbackState: $playbackState")
        if (lastErr != null) {
            sb.appendLine("lastError:")
            sb.appendLine(lastErr)
        }
    }

    private fun buildAndroidLogsExcerpt(ctx: AndroidLogContext): String {
        val sb = StringBuilder()
        sb.appendLine("Reason: ${ctx.reason.wireName()}")
        sb.appendLine("Package: ${ctx.pkg}")
        sb.appendLine("State Hash: ${ctx.stateHash}")
        sb.appendLine("Summary: ${ctx.summary}")
        if (!ctx.dialogLine.isNullOrBlank()) sb.appendLine("Window Dialog: ${ctx.dialogLine}")
        if (!ctx.pidofNote.isNullOrBlank()) sb.appendLine("Process Check: ${ctx.pidofNote}")
        if (ctx.logcatExcerpt.isNotBlank()) {
            sb.appendLine("\n--- Logcat Excerpt ---")
            sb.appendLine(ctx.logcatExcerpt.trim())
        }
        return truncateLogs(sb.toString())
    }

    private fun truncateLogs(raw: String): String {
        val lines = raw.trimEnd().lines()
        val lineBounded = if (lines.size > MAX_LOG_EXCERPT_LINES) {
            lines.take(MAX_LOG_EXCERPT_LINES).joinToString("\n") + "\n... [truncated]"
        } else {
            lines.joinToString("\n")
        }
        return if (lineBounded.length > MAX_LOG_EXCERPT_BYTES) {
            lineBounded.take(MAX_LOG_EXCERPT_BYTES) + "\n... [truncated]"
        } else {
            lineBounded
        }
    }
}
