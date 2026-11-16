@file:OptIn(ExperimentalForeignApi::class, ExperimentalEncodingApi::class)

package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import platform.posix.fflush
import platform.posix.fputs
import platform.posix.stderr
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Shared ADB client for Flow Debugger layout audits, status queries, display baseline snapshots,
 * package resolution, and shell-safe text input injection.
 */
internal class AdbAuditClient(
    private val adb: AdbRunner,
    private val sleepFn: (Long) -> Unit = { Proc.sleepMs(it) }
) {
    /** Snapshot of device display settings captured before test environment mutations. */
    internal data class DisplayBaseline(
        val fontScale: Float = DEFAULT_FONT_SCALE,
        val nightMode: String = DEFAULT_NIGHT_MODE
    )

    internal var warningLogger: (String) -> Unit = { message ->
        fputs("[!] Warning: $message\n", stderr)
        fflush(stderr)
    }

    /** Resolves the foreground non-system package via `dumpsys window` or `dumpsys activity activities`. */
    fun resolveActivePackage(): String? =
        findWindowFocusPackage() ?: findResumedActivityPackage()

    /** Clears logcat ring buffer and stale on-device audit files before triggering a fresh audit. */
    fun clearAuditArtifacts(pkg: String): Boolean {
        requireValidPackage(pkg)
        val logcatCleared = warnIfFailed("logcat -c", adb.run(listOf("logcat", "-c")))
        adb.run(listOf("shell", "run-as", pkg, "rm", "-f", "files/layout_audit.json"))
        adb.run(listOf("shell", "rm", "-f", "/sdcard/Android/data/$pkg/files/layout_audit.json", "/data/local/tmp/layout_audit.json"))
        return logcatCleared
    }

    /** Sends the `AUDIT_LAYOUT` broadcast targeting [pkg] with an optional [minTouchTargetDp] threshold. */
    fun triggerAudit(pkg: String, minTouchTargetDp: Int = DEFAULT_MIN_TOUCH_TARGET_DP): AdbResult {
        requireValidPackage(pkg)
        val extra = if (minTouchTargetDp != DEFAULT_MIN_TOUCH_TARGET_DP) listOf("--ei", "min_touch_target", minTouchTargetDp.toString()) else emptyList()
        return adb.run(listOf("shell", "am", "broadcast", "-a", AUDIT_LAYOUT_ACTION, "-p", pkg) + extra)
    }

    /** Pulls layout audit JSON across `run-as`, `/sdcard`, `/data/local/tmp`, then `logcat`. */
    fun pullAuditJsonOnce(pkg: String): String? {
        requireValidPackage(pkg)
        val fileCmds = listOf(
            listOf("shell", "run-as", pkg, "cat", "files/layout_audit.json"),
            listOf("shell", "cat", "/sdcard/Android/data/$pkg/files/layout_audit.json"),
            listOf("shell", "cat", "/data/local/tmp/layout_audit.json")
        )
        for (cmd in fileCmds) readValidJsonFromCommand(cmd)?.let { return it }
        return readAuditFromLogcat()
    }

    /** Clears stale artifacts, triggers an audit broadcast, and polls until valid JSON arrives or attempts exhaust. */
    fun captureAuditJson(
        pkg: String,
        minTouchTargetDp: Int = DEFAULT_MIN_TOUCH_TARGET_DP,
        maxAttempts: Int = DEFAULT_AUDIT_MAX_ATTEMPTS,
        intervalMs: Long = DEFAULT_AUDIT_INTERVAL_MS
    ): String? {
        requireValidPackage(pkg)
        if (maxAttempts <= 0) return null
        clearAuditArtifacts(pkg)
        warnIfFailed("AUDIT_LAYOUT broadcast ($pkg)", triggerAudit(pkg, minTouchTargetDp))
        return pollUntil(maxAttempts, intervalMs) { pullAuditJsonOnce(pkg) }
    }

    /** Clears logcat, broadcasts `STATUS` to [pkg], and polls for a complete status JSON payload. */
    fun fetchStatusJson(
        pkg: String,
        maxAttempts: Int = DEFAULT_STATUS_MAX_ATTEMPTS,
        intervalMs: Long = DEFAULT_STATUS_INTERVAL_MS
    ): String? {
        requireValidPackage(pkg)
        if (maxAttempts <= 0) return null
        warnIfFailed("logcat -c", adb.run(listOf("logcat", "-c")))
        warnIfFailed("STATUS broadcast ($pkg)", adb.run(listOf("shell", "am", "broadcast", "-a", STATUS_ACTION, "-p", pkg)))
        return pollUntil(maxAttempts, intervalMs) { pullStatusJsonOnce() }
    }

    /** Sends an `am broadcast` targeting validated [pkg] with [action] and optional [extraArgs]. */
    fun sendActionBroadcast(pkg: String, action: String, extraArgs: List<String> = emptyList()): AdbResult {
        requireValidPackage(pkg)
        require(action.isNotBlank()) { "Broadcast action must not be blank." }
        val resolvedAction = if (action.contains('.')) action else "$ACTION_PREFIX$action"
        return adb.run(listOf("shell", "am", "broadcast", "-a", resolvedAction, "-p", pkg) + extraArgs)
    }

    /** Captures current `font_scale` and `cmd uimode night` values for later restoration. */
    fun captureDisplayBaseline(): DisplayBaseline {
        val fontResult = adb.run(listOf("shell", "settings", "get", "system", "font_scale"))
        warnIfFailed("capture font_scale", fontResult)
        val nightResult = adb.run(listOf("shell", "cmd", "uimode", "night"))
        warnIfFailed("capture night mode", nightResult)
        return DisplayBaseline(parseFontScale(fontResult), parseNightMode(nightResult))
    }

    /** Applies validated [scale] clamped to `[0.5f, 2.0f]`. Returns `false` if ADB command fails. */
    fun applyFontScale(scale: Float): Boolean {
        val clamped = clampFontScale(scale)
        return warnIfFailed("set font_scale=$clamped", adb.run(listOf("shell", "settings", "put", "system", "font_scale", clamped.toString())))
    }

    /** Applies validated [nightMode] (`yes`, `no`, `auto`, `custom_schedule`, `custom_bedtime`). */
    fun applyNightMode(nightMode: String): Boolean {
        val normalized = normalizeNightMode(nightMode)
        return warnIfFailed("set night mode=$normalized", adb.run(listOf("shell", "cmd", "uimode", "night", normalized)))
    }

    /** Applies [baseline] (`font_scale` + `cmd uimode night`) independently without resetting app toggles. */
    fun applyDisplayBaseline(baseline: DisplayBaseline): Boolean {
        val fontOk = applyFontScale(baseline.fontScale)
        val nightOk = applyNightMode(baseline.nightMode)
        return fontOk && nightOk
    }

    /** Clears all dynamic controller state toggles on [pkg]. */
    fun clearStateToggles(pkg: String): Boolean {
        requireValidPackage(pkg)
        return warnIfFailed("clear_toggles broadcast ($pkg)", sendActionBroadcast(pkg, COMPOSITE_ACTION, listOf("--es", "action", "clear_toggles")))
    }

    /** Restores clamped `font_scale`, `cmd uimode night`, and clears controller state toggles on [pkg]. */
    fun restoreDisplayBaseline(pkg: String, baseline: DisplayBaseline): Boolean {
        requireValidPackage(pkg)
        val displayOk = applyDisplayBaseline(baseline)
        val togglesOk = clearStateToggles(pkg)
        return displayOk && togglesOk
    }

    /** Injects [text] safely over ADB (escaped ASCII chunks or Base64 `ADBKeyboard` for Unicode). */
    fun sendInputText(text: String, clearFirst: Boolean = true): Boolean {
        if (text.any { it > '\u007F' }) return sendUnicodeText(text, clearFirst)
        if ((clearFirst || text.isEmpty()) && !clearActiveField()) return false
        return if (text.isEmpty()) true else sendAsciiText(text)
    }

    private fun requireValidPackage(pkg: String) {
        require(CliPlatformUtils.isValidPackageName(pkg)) {
            "Invalid Android package name: '$pkg'"
        }
    }

    private fun findWindowFocusPackage(): String? {
        val res = adb.run(listOf("shell", "dumpsys", "window"))
        if (res.exitCode != 0 || res.stdout.isBlank()) return null
        for (line in res.stdout.lines()) {
            if (!line.contains("mCurrentFocus") && !line.contains("mFocusedApp")) continue
            val pkg = extractPackageFromLine(line, ignoreSystem = true)
            if (pkg != null) return pkg
        }
        return null
    }

    private fun findResumedActivityPackage(): String? {
        val res = adb.run(listOf("shell", "dumpsys", "activity", "activities"))
        if (res.exitCode != 0 || res.stdout.isBlank()) return null
        for (line in res.stdout.lines()) {
            if (!line.contains("ResumedActivity")) continue
            val pkg = extractPackageFromLine(line, ignoreSystem = false)
            if (pkg != null) return pkg
        }
        return null
    }

    private fun extractPackageFromLine(line: String, ignoreSystem: Boolean): String? {
        val pkg = COMPONENT_PACKAGE_REGEX.find(line)?.groupValues?.get(1) ?: return null
        if (!CliPlatformUtils.isValidPackageName(pkg)) return null
        if (ignoreSystem && (pkg.startsWith("com.android.") || pkg.startsWith("com.google.android."))) {
            return null
        }
        return pkg
    }

    private fun warnIfFailed(label: String, result: AdbResult): Boolean {
        if (result.exitCode == 0) return true
        warningLogger("$label failed (exit=${result.exitCode}): ${result.stdout.trim()}")
        return false
    }

    private fun pollUntil(maxAttempts: Int, intervalMs: Long, probe: () -> String?): String? {
        for (attempt in 0 until maxAttempts) {
            probe()?.let { return it }
            if (attempt < maxAttempts - 1) sleepFn(intervalMs)
        }
        return null
    }

    private fun readValidJsonFromCommand(args: List<String>): String? {
        val res = adb.run(args)
        if (res.exitCode != 0) return null
        val trimmed = res.stdout.trim()
        return if (parseValidJsonObject(trimmed, requireAuditRoot = false) != null) trimmed else null
    }

    private fun readAuditFromLogcat(): String? {
        val logcat = adb.run(listOf("logcat", "-d", "-s", "FLOW_DEBUGGER_AUDIT:I"))
        if (logcat.exitCode != 0 || logcat.stdout.isBlank()) return null
        val lines = collectTaggedLines(logcat.stdout, "FLOW_DEBUGGER_AUDIT")
        return extractLastValidJsonObject(lines, requireAuditRoot = true)
    }

    private fun pullStatusJsonOnce(): String? {
        val logcat = adb.run(listOf("logcat", "-d", "-s", "FLOW_DEBUGGER_STATUS:I"))
        if (logcat.exitCode != 0 || logcat.stdout.isBlank()) return null
        val lines = collectTaggedLines(logcat.stdout, "FLOW_DEBUGGER_STATUS")
        return extractLastValidJsonObject(lines, requireAuditRoot = false)
    }

    private fun collectTaggedLines(logcatOutput: String, tag: String): List<String> {
        val lines = mutableListOf<String>()
        val marker = "$tag:"
        var inTaggedBlock = false
        for (rawLine in logcatOutput.lines()) {
            if (rawLine.startsWith("---------")) {
                inTaggedBlock = false
                continue
            }
            val markerIdx = rawLine.indexOf(marker)
            if (markerIdx >= 0) {
                val after = rawLine.substring(markerIdx + marker.length)
                lines.add(if (after.startsWith(" ")) after.substring(1) else after)
                inTaggedBlock = true
            } else if (inTaggedBlock && LOGCAT_HEADER_REGEX.matches(rawLine)) {
                inTaggedBlock = false
            } else if (inTaggedBlock && rawLine.isNotBlank()) {
                lines.add(rawLine)
            }
        }
        return lines
    }

    internal fun extractLastValidJsonObject(lines: List<String>, requireAuditRoot: Boolean): String? {
        if (lines.isEmpty()) return null
        val candidateStarts = lines.indices.filter { lines[it].indexOf('{') >= 0 }
        for (startIdx in candidateStarts.reversed()) {
            val joined = joinLogcatLines(lines, startIdx)
            val balanced = extractFirstBalancedJsonObject(joined) ?: continue
            if (parseValidJsonObject(balanced, requireAuditRoot) != null) return balanced
        }
        val allJoined = joinLogcatLines(lines, 0)
        for (candidate in CliPlatformUtils.extractBalancedJsonObjects(allJoined).asReversed()) {
            if (parseValidJsonObject(candidate, requireAuditRoot) != null) return candidate
        }
        return null
    }

    private fun joinLogcatLines(lines: List<String>, startIdx: Int): String {
        val sb = StringBuilder()
        var prevLen = -1
        for (i in startIdx until lines.size) {
            val part = lines[i]
            if (prevLen in 0 until LOGCAT_CHUNK_LEN) {
                sb.append('\n')
            }
            sb.append(part)
            prevLen = part.length
        }
        return sb.toString()
    }

    internal fun extractFirstBalancedJsonObject(text: String): String? {
        var inString = false
        var escaped = false
        var depth = 0
        var startIdx = -1
        for (i in text.indices) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) startIdx = i
                    depth++
                }
                '}' -> {
                    if (depth > 0) {
                        depth--
                        if (depth == 0 && startIdx != -1) return text.substring(startIdx, i + 1).trim()
                    }
                }
            }
        }
        return null
    }

    private fun parseValidJsonObject(candidate: String, requireAuditRoot: Boolean): JsonObject? {
        val trimmed = candidate.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
        val obj = try {
            json.parseToJsonElement(trimmed).jsonObject
        } catch (_: SerializationException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (requireAuditRoot && !isAuditRootObject(obj)) return null
        return obj
    }

    private fun isAuditRootObject(obj: JsonObject): Boolean =
        "activity" in obj || "touch_target_violations_count" in obj ||
            "interactive_elements" in obj || "views" in obj

    private fun parseFontScale(result: AdbResult): Float =
        if (result.exitCode != 0 || result.stdout.isBlank()) DEFAULT_FONT_SCALE
        else clampFontScale(result.stdout.trim().toFloatOrNull() ?: DEFAULT_FONT_SCALE)

    private fun clampFontScale(scale: Float): Float =
        if (scale.isFinite()) scale.coerceIn(MIN_FONT_SCALE, MAX_FONT_SCALE) else DEFAULT_FONT_SCALE

    private fun parseNightMode(result: AdbResult): String {
        if (result.exitCode != 0 || result.stdout.isBlank()) return DEFAULT_NIGHT_MODE
        val raw = result.stdout.trim().substringAfter(":", result.stdout.trim()).trim().lowercase()
        val mapped = when {
            raw.startsWith("custom") && raw.contains("schedule") -> "custom_schedule"
            raw.startsWith("custom") && raw.contains("bedtime") -> "custom_bedtime"
            else -> raw
        }
        return normalizeNightMode(mapped)
    }

    private fun normalizeNightMode(raw: String): String =
        raw.trim().lowercase().takeIf { it in VALID_NIGHT_MODES } ?: DEFAULT_NIGHT_MODE

    private fun clearActiveField(): Boolean {
        if (adb.run(listOf("shell", "input", "keyevent", "KEYCODE_MOVE_END")).exitCode != 0) return false
        val delArgs = listOf("shell", "input", "keyevent") + List(CLEAR_DEL_PRESSES) { "KEYCODE_DEL" }
        return adb.run(delArgs).exitCode == 0
    }

    private fun sendUnicodeText(text: String, clearFirst: Boolean): Boolean {
        val imeList = adb.run(listOf("shell", "ime", "list", "-s"))
        if (imeList.exitCode != 0) {
            warningLogger("Unable to query enabled IMEs (exit=${imeList.exitCode}); skipping non-ASCII input.")
            return false
        }
        if (!imeList.stdout.contains(ADB_KEYBOARD_IME, ignoreCase = true)) {
            warningLogger("ADBKeyboard IME not enabled; skipping non-ASCII input injection on stock IME (length=${text.length}).")
            return false
        }
        val activeIme = adb.run(listOf("shell", "settings", "get", "secure", "default_input_method"))
        if (activeIme.exitCode != 0) {
            warningLogger("Unable to query active IME (exit=${activeIme.exitCode}); skipping non-ASCII input.")
            return false
        }
        val activeTrimmed = activeIme.stdout.trim()
        if (activeTrimmed.isNotEmpty() && activeTrimmed != "null" && !activeTrimmed.contains(ADB_KEYBOARD_IME, ignoreCase = true)) {
            warningLogger("ADBKeyboard is enabled but inactive (active IME: $activeTrimmed); skipping non-ASCII input.")
            return false
        }
        if (clearFirst && !clearActiveField()) return false
        val encoded = Base64.encode(text.encodeToByteArray())
        return warnIfFailed("ADB_INPUT_B64 broadcast", adb.run(listOf("shell", "am", "broadcast", "-a", "ADB_INPUT_B64", "--es", "msg", encoded)))
    }

    private fun sendAsciiText(text: String): Boolean {
        val chunk = StringBuilder()
        for (ch in text) if (!processAsciiChar(ch, chunk)) return false
        return flushAsciiChunk(chunk)
    }

    private fun processAsciiChar(ch: Char, chunk: StringBuilder): Boolean = when {
        ch == '\n' -> flushAsciiChunk(chunk) && adb.run(listOf("shell", "input", "keyevent", "KEYCODE_ENTER")).exitCode == 0
        ch == '\t' -> flushAsciiChunk(chunk) && adb.run(listOf("shell", "input", "keyevent", "KEYCODE_TAB")).exitCode == 0
        ch == '\r' || ch < ' ' || ch == '\u007F' -> true
        else -> {
            val token = if (ch == ' ') "%s" else if (ch in MKSH_META_CHARS) "\\$ch" else ch.toString()
            if (chunk.length + token.length > MAX_ASCII_CHUNK_LEN && !flushAsciiChunk(chunk)) false
            else { chunk.append(token); true }
        }
    }

    private fun flushAsciiChunk(chunk: StringBuilder): Boolean {
        if (chunk.isEmpty()) return true
        val payload = chunk.toString().also { chunk.clear() }
        return adb.run(listOf("shell", "input", "text", payload)).exitCode == 0
    }

    private companion object {
        const val ACTION_PREFIX = "com.jefferyforbes.flowdebugger."
        const val AUDIT_LAYOUT_ACTION = "${ACTION_PREFIX}AUDIT_LAYOUT"
        const val STATUS_ACTION = "${ACTION_PREFIX}STATUS"
        const val COMPOSITE_ACTION = "${ACTION_PREFIX}ACTION"
        const val DEFAULT_MIN_TOUCH_TARGET_DP = 48
        const val DEFAULT_AUDIT_MAX_ATTEMPTS = 10
        const val DEFAULT_AUDIT_INTERVAL_MS = 200L
        const val DEFAULT_STATUS_MAX_ATTEMPTS = 10
        const val DEFAULT_STATUS_INTERVAL_MS = 50L
        const val DEFAULT_FONT_SCALE = 1.0f
        const val MIN_FONT_SCALE = 0.5f
        const val MAX_FONT_SCALE = 2.0f
        const val DEFAULT_NIGHT_MODE = "no"
        const val CLEAR_DEL_PRESSES = 64
        const val MAX_ASCII_CHUNK_LEN = 64
        const val LOGCAT_CHUNK_LEN = 3500
        const val ADB_KEYBOARD_IME = "adbkeyboard"

        val VALID_NIGHT_MODES = setOf("yes", "no", "auto", "custom_schedule", "custom_bedtime")
        val COMPONENT_PACKAGE_REGEX = Regex("""([a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+)/[a-zA-Z0-9_.]+""")
        val LOGCAT_HEADER_REGEX = Regex("""^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3}\s+.*""")
        val MKSH_META_CHARS = setOf(
            '\\', '"', '\'', '`', '$', ';', '&', '|', '<', '>',
            '(', ')', '*', '?', '~', '#', '{', '}', '[', ']', '!'
        )
        val json = Json { ignoreUnknownKeys = true; isLenient = true }
    }
}
