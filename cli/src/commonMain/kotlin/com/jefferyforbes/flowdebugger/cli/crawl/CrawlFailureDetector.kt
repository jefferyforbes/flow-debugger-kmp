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
        duringAction: Boolean = false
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
        return if (duringAction) detectDevServerActionFailure(probe) else detectDevServerProbeFailure(probe)
    }

    private fun detectDevServerActionFailure(probe: DevServerProbeContext): DetectedFailure? {
        val is422Exception = probe.lastReply?.statusCode == 422 &&
            probe.hasNewStatusError &&
            isUnhandledExceptionError(probe.statusError.orEmpty())
        if (!probe.isHttp500 && !is422Exception) return null
        val msg = probe.statusError ?: extractReplyError(probe.lastReply) ?: "DevServer error (HTTP ${probe.lastReply?.statusCode ?: -1})"
        return devServerCrash(probe.pkg, probe.stateHash, "DevServer error: $msg", probe.lastReply, probe.statusJson)
    }

    private fun detectDevServerProbeFailure(probe: DevServerProbeContext): DetectedFailure? {
        if (probe.isHttp500 || probe.hasNewStatusError) {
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
        val filtered = rawLogcat.lines()
            .filter { line -> line.contains(pkg) || line.contains("AndroidRuntime") }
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
        if (!startCursor.isNullOrBlank()) {
            add("-T")
            add(startCursor)
        }
        if (includeBuffers) {
            add("-b")
            add("crash")
            add("-b")
            add("main")
        }
        add("-t")
        add(limitLines.toString())
    }

    private fun readBoundedLogcat(adb: AdbRunner, startCursor: String?, limitLines: Int): String {
        val primary = adb.run(buildLogcatArgs(startCursor, limitLines, includeBuffers = true))
        if (primary.exitCode == 0) return primary.stdout
        val fallback = adb.run(buildLogcatArgs(startCursor, limitLines, includeBuffers = false))
        return if (fallback.exitCode == 0) fallback.stdout else ""
    }

    private fun findFirstMarkerLine(text: String, markers: List<String>): String? {
        if (text.isBlank()) return null
        return text.lineSequence()
            .map { it.trim() }
            .firstOrNull { line -> markers.any { marker -> line.contains(marker, ignoreCase = true) } }
    }

    private fun extractLogcatAnrExcerpt(logcat: String, pkg: String): String? {
        if (logcat.isBlank()) return null
        val lines = logcat.lines()
        for (i in lines.indices) {
            val line = lines[i]
            val matchesAnrIn = line.contains("ANR in $pkg")
            val matchesInputTimeout = line.contains("Input dispatching timed out") &&
                windowContainsPackage(lines, i, pkg)
            if (matchesAnrIn || matchesInputTimeout) {
                val start = (i - 2).coerceAtLeast(0)
                val end = (i + 35).coerceAtMost(lines.size)
                return lines.subList(start, end).joinToString("\n")
            }
        }
        return null
    }

    private fun extractLogcatCrashExcerpt(logcat: String, pkg: String): String? {
        if (logcat.isBlank()) return null
        val lines = logcat.lines()
        for (i in lines.indices) {
            val line = lines[i]
            if (line.contains("Force finishing activity $pkg/")) {
                val start = (i - 5).coerceAtLeast(0)
                val end = (i + 25).coerceAtMost(lines.size)
                return lines.subList(start, end).joinToString("\n")
            }
            if (line.contains("FATAL EXCEPTION") || line.contains("Fatal signal")) {
                val end = (i + 40).coerceAtMost(lines.size)
                val block = lines.subList(i, end)
                if (crashBlockMatchesPackage(block, pkg)) {
                    return block.joinToString("\n")
                }
            }
        }
        return null
    }

    private fun crashBlockMatchesPackage(block: List<String>, pkg: String): Boolean {
        if (block.any { it.contains(pkg) }) return true
        val hasForeignProcess = block.any { line ->
            (line.contains("Process: ") || line.contains(">>> ")) && !line.contains(pkg)
        }
        return !hasForeignProcess
    }

    private fun windowContainsPackage(lines: List<String>, centerIdx: Int, pkg: String): Boolean {
        val start = (centerIdx - 4).coerceAtLeast(0)
        val end = (centerIdx + 5).coerceAtMost(lines.size)
        return (start until end).any { lines[it].contains(pkg) }
    }

    private fun isAdbTransportFailure(stdout: String): Boolean {
        val lower = stdout.lowercase()
        return TRANSPORT_FAILURE_MARKERS.any { lower.contains(it) }
    }

    private fun isUnhandledExceptionError(error: String): Boolean =
        error.contains("\n\tat ") ||
            error.contains("Exception:") ||
            error.contains("Error:") ||
            error.contains("Throwable:")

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
        if (lastReply != null) {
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
        if (!statusJson.isNullOrBlank()) {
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
        return truncateLogs(sb.toString())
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
