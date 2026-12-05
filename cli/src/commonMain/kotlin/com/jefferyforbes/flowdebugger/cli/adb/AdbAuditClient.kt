@file:OptIn(ExperimentalEncodingApi::class)

package com.jefferyforbes.flowdebugger.cli.adb

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlinx.serialization.json.JsonObject
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Shared ADB client for Flow Debugger layout audits, status queries, display baseline snapshots,
 * package resolution, and shell-safe text input injection.
 */
internal class AdbAuditClient(
    private val adb: AdbRunner,
    private val sleepFn: (Long) -> Unit = { CliRuntime.sleepMs(it) },
    internal var driverMode: String = DRIVER_AUTO,
    internal var allowLogcatFallback: Boolean = true
) {
    /** Snapshot of device display settings captured before test environment mutations. */
    internal data class DisplayBaseline(
        val fontScale: Float = DEFAULT_FONT_SCALE,
        val nightMode: String = DEFAULT_NIGHT_MODE
    )

    internal var warningLogger: (String) -> Unit = { message ->
        CliRuntime.printStderr("[!] Warning: $message")
    }

    internal var lastTransportError: AdbTransportError? = null
        private set

    internal var lastAuditSource: String? = null
        private set

    internal var lastInputSkippedByCapability: Boolean = false
        private set

    private val sdkMissCountByPkg = LinkedHashMap<String, Int>()
    private var reqCounter = 0L

    private fun nextReqId(): String = "req_${CliRuntime.processId()}_${++reqCounter}"

    internal fun nextCaptureToken(ttlMs: Long): String = "cap_${CliRuntime.processId()}_${++reqCounter}_$ttlMs"

    /** Resolves the foreground non-system package via `dumpsys window` or `dumpsys activity activities`. */
    fun resolveActivePackage(): String? =
        findWindowFocusPackage() ?: findResumedActivityPackage()

    /** Removes stale on-device audit files before triggering a fresh audit without clearing logcat. */
    fun clearAuditArtifacts(pkg: String): Boolean {
        requireValidPackage(pkg)
        adb.run(listOf("shell", "run-as", pkg, "rm", "-f", "files/layout_audit.json"))
        adb.run(listOf("shell", "rm", "-f", "/sdcard/Android/data/$pkg/files/layout_audit.json", "/data/local/tmp/layout_audit.json"))
        return true
    }

    /** Sends the `AUDIT_LAYOUT` broadcast targeting [pkg] with an optional [minTouchTargetDp] threshold. */
    fun triggerAudit(
        pkg: String,
        minTouchTargetDp: Int = DEFAULT_MIN_TOUCH_TARGET_DP,
        reqId: String? = null,
        ordered: Boolean = false
    ): AdbResult {
        requireValidPackage(pkg)
        val extra = buildList {
            if (minTouchTargetDp != DEFAULT_MIN_TOUCH_TARGET_DP) {
                add("--ei"); add("min_touch_target"); add(minTouchTargetDp.toString())
            }
            if (reqId != null) {
                add("--es"); add("req_id"); add(reqId)
            }
        }
        return adb.run(Adb.buildBroadcastArgs(AUDIT_LAYOUT_ACTION, pkg, extra, ordered = ordered))
    }

    /** Pulls layout audit JSON across `run-as`, `/sdcard`, `/data/local/tmp`, then non-destructive `logcat`. */
    fun pullAuditJsonOnce(pkg: String, deviceCursor: String? = null): String? {
        requireValidPackage(pkg)
        val fileCmds = listOf(
            listOf("shell", "run-as", pkg, "cat", "files/layout_audit.json"),
            listOf("shell", "cat", "/sdcard/Android/data/$pkg/files/layout_audit.json"),
            listOf("shell", "cat", "/data/local/tmp/layout_audit.json")
        )
        for (cmd in fileCmds) readValidJsonFromCommand(cmd)?.let { return it }
        return if (allowLogcatFallback) readAuditFromLogcat(deviceCursor) else null
    }

    /**
     * Captures layout audit JSON via ordered SDK broadcast -> file pull -> zero-SDK `uiautomator dump`
     * fallback (without calling `logcat -c`).
     */
    fun captureAuditJson(
        pkg: String,
        minTouchTargetDp: Int = DEFAULT_MIN_TOUCH_TARGET_DP,
        maxAttempts: Int = DEFAULT_AUDIT_MAX_ATTEMPTS,
        intervalMs: Long = DEFAULT_AUDIT_INTERVAL_MS
    ): String? {
        requireValidPackage(pkg)
        lastTransportError = null
        if (maxAttempts <= 0) return null
        val normalizedDriver = driverMode.trim().lowercase()
        if (shouldUseUiAutomatorDirectly(pkg, normalizedDriver)) {
            return captureViaUiAutomator(pkg, minTouchTargetDp)
        }
        return captureViaSdkWithFallback(pkg, minTouchTargetDp, maxAttempts, intervalMs, normalizedDriver)
    }

    private fun shouldUseUiAutomatorDirectly(pkg: String, normalizedDriver: String): Boolean =
        normalizedDriver == DRIVER_UIAUTOMATOR ||
            (normalizedDriver == DRIVER_AUTO && (sdkMissCountByPkg[pkg] ?: 0) >= 2)

    private fun captureViaSdkWithFallback(
        pkg: String,
        minTouchTargetDp: Int,
        maxAttempts: Int,
        intervalMs: Long,
        normalizedDriver: String
    ): String? {
        clearAuditArtifacts(pkg)
        val broadcastRes = triggerAudit(pkg, minTouchTargetDp, reqId = nextReqId(), ordered = true)
        warnIfFailed("AUDIT_LAYOUT broadcast ($pkg)", broadcastRes)

        resolveOrderedAuditReply(pkg, broadcastRes)?.let {
            return markSdkSuccess(it, pkg)
        }
        val explicitUnhandled = OrderedBroadcastResult.isExplicitUnhandledResultZero(broadcastRes.stdout)
        if (normalizedDriver == DRIVER_AUTO && explicitUnhandled) {
            sdkMissCountByPkg[pkg] = (sdkMissCountByPkg[pkg] ?: 0) + 1
            return captureViaUiAutomator(pkg, minTouchTargetDp)
        }
        val cursor = if (allowLogcatFallback) captureLogcatCursor() else null
        pollUntil(maxAttempts, intervalMs) { pullAuditJsonOnce(pkg, cursor) }?.let {
            return markSdkSuccess(it, pkg)
        }
        if (normalizedDriver != DRIVER_AUTO) return null
        return captureViaUiAutomator(pkg, minTouchTargetDp)?.also {
            if (explicitUnhandled) {
                sdkMissCountByPkg[pkg] = (sdkMissCountByPkg[pkg] ?: 0) + 1
            }
        }
    }

    private fun markSdkSuccess(json: String, pkg: String): String {
        sdkMissCountByPkg[pkg] = 0
        lastAuditSource = "flow-debugger-sdk"
        return json
    }

    private fun resolveOrderedAuditReply(pkg: String, broadcastRes: AdbResult): String? {
        if (broadcastRes.exitCode != 0) return null
        return when (val reply = OrderedBroadcastResult.parse(broadcastRes.stdout)) {
            is OrderedBroadcastResult.Reply.InlineAuditOrStatus -> {
                val obj = SafeJson.parseObjectOrNull(reply.json)
                if (obj != null && isAuditRootObject(obj)) reply.json else null
            }
            is OrderedBroadcastResult.Reply.FilePointer -> {
                if (!SAFE_SPILL_PATH_REGEX.matches(reply.path)) {
                    lastTransportError = AdbTransportError.MalformedPayload("Rejected unsafe audit spill path")
                    return null
                }
                val pulled = readValidJsonFromCommand(listOf("shell", "run-as", pkg, "cat", reply.path))
                adb.run(listOf("shell", "run-as", pkg, "rm", "-f", reply.path))
                pulled
            }
            is OrderedBroadcastResult.Reply.UnhandledOrEmpty -> null
        }
    }

    private data class CachedDisplayMetrics(
        val density: Float,
        val screenWidthDp: Int,
        val screenHeightDp: Int
    )

    private var cachedDisplayMetrics: CachedDisplayMetrics? = null

    internal fun invalidateDisplayCache() {
        cachedDisplayMetrics = null
    }

    internal fun captureViaUiAutomator(pkg: String, minTouchTargetDp: Int = DEFAULT_MIN_TOUCH_TARGET_DP): String? {
        val rawDump = fetchUiAutomatorXml() ?: return null
        val metrics = resolveDisplayMetrics()
        return when (
            val parsed = UiAutomatorDumpParser.parseToAuditJson(
                rawOutput = rawDump,
                activityName = pkg,
                density = metrics.density,
                screenWidthDp = metrics.screenWidthDp,
                screenHeightDp = metrics.screenHeightDp,
                minTouchTargetDp = minTouchTargetDp
            )
        ) {
            is UiAutomatorDumpParser.ParseResult.Success -> {
                lastAuditSource = "uiautomator"
                parsed.json
            }
            is UiAutomatorDumpParser.ParseResult.Failure -> {
                lastTransportError = parsed.error
                warningLogger(parsed.error.message)
                null
            }
        }
    }

    private fun resolveDisplayMetrics(): CachedDisplayMetrics {
        cachedDisplayMetrics?.let { return it }
        val combined = adb.run(listOf("shell", "wm density && wm size"))
        if (combined.exitCode == 0) {
            val densityMatch = Regex("""density:\s*(\d+)""", RegexOption.IGNORE_CASE).find(combined.stdout)
            val sizeMatch = Regex("""size:\s*(\d+)x(\d+)""", RegexOption.IGNORE_CASE).find(combined.stdout)
            val dpi = densityMatch?.groupValues?.get(1)?.toFloatOrNull()
            val wPx = sizeMatch?.groupValues?.get(1)?.toIntOrNull()
            val hPx = sizeMatch?.groupValues?.get(2)?.toIntOrNull()
            if (dpi != null && dpi > 0f && wPx != null && hPx != null) {
                val density = dpi / 160f
                return CachedDisplayMetrics(density, (wPx / density).toInt(), (hPx / density).toInt())
                    .also { cachedDisplayMetrics = it }
            }
        }
        val density = queryDisplayDensity()
        val (screenW, screenH) = queryScreenSizeDp(density)
        return CachedDisplayMetrics(density, screenW, screenH).also { cachedDisplayMetrics = it }
    }

    private fun fetchUiAutomatorXml(): String? {
        val ttyAttempt = adb.run(listOf("exec-out", "uiautomator", "dump", "/dev/tty"))
        if (ttyAttempt.exitCode == 0 && ttyAttempt.stdout.contains("<hierarchy")) {
            return ttyAttempt.stdout
        }
        val dumpPath = "/data/local/tmp/fd_uidump_${nextReqId()}.xml"
        return try {
            val dumpRes = runUiAutomatorFileDump(dumpPath)
            if (dumpRes.exitCode != 0 || dumpRes.stdout.contains("ERROR:", ignoreCase = true)) {
                recordUiAutomatorDumpFailure(dumpRes)
                return null
            }
            val xmlRes = adb.run(listOf("exec-out", "cat", dumpPath))
            if (xmlRes.exitCode == 0 && xmlRes.stdout.contains("<hierarchy")) xmlRes.stdout else null
        } finally {
            adb.run(listOf("shell", "rm", "-f", dumpPath))
        }
    }

    private fun runUiAutomatorFileDump(dumpPath: String): AdbResult {
        val dumpRes = adb.run(listOf("shell", "uiautomator", "dump", dumpPath))
        val dumpError = dumpRes.stdout.contains("could not get idle state", ignoreCase = true) ||
            dumpRes.stdout.contains("ERROR:", ignoreCase = true)
        return if (dumpRes.exitCode != 0 || dumpError) {
            adb.run(listOf("shell", "uiautomator", "dump", "--compressed", dumpPath))
        } else {
            dumpRes
        }
    }

    private fun recordUiAutomatorDumpFailure(dumpRes: AdbResult) {
        val msg = dumpRes.stdout.trim()
        lastTransportError = if (msg.contains("FLAG_SECURE", ignoreCase = true)) {
            AdbTransportError.FlagSecureBlocked(msg)
        } else {
            AdbTransportError.DumpTimeout(msg.ifEmpty { "uiautomator dump failed (exit=${dumpRes.exitCode})" })
        }
        warningLogger(lastTransportError!!.message)
    }

    private fun queryDisplayDensity(): Float {
        val res = adb.run(listOf("shell", "wm", "density"))
        if (res.exitCode == 0) {
            val match = Regex("""(\d+)""").find(res.stdout)
            val dpi = match?.groupValues?.get(1)?.toFloatOrNull()
            if (dpi != null && dpi > 0f) return dpi / 160f
        }
        return 1.0f
    }

    private fun queryScreenSizeDp(density: Float): Pair<Int, Int> {
        val res = adb.run(listOf("shell", "wm", "size"))
        if (res.exitCode == 0) {
            val match = Regex("""(\d+)x(\d+)""").find(res.stdout)
            val wPx = match?.groupValues?.get(1)?.toIntOrNull()
            val hPx = match?.groupValues?.get(2)?.toIntOrNull()
            if (wPx != null && hPx != null && density > 0f) {
                return (wPx / density).toInt() to (hPx / density).toInt()
            }
        }
        return 0 to 0
    }

    /** Broadcasts `STATUS` via ordered reply (no `logcat -c`) and falls back to cursor-bounded logcat. */
    fun fetchStatusJson(
        pkg: String,
        maxAttempts: Int = DEFAULT_STATUS_MAX_ATTEMPTS,
        intervalMs: Long = DEFAULT_STATUS_INTERVAL_MS
    ): String? {
        requireValidPackage(pkg)
        if (maxAttempts <= 0) return null
        val reqId = nextReqId()
        val cursor = captureLogcatCursor()
        val res = adb.run(Adb.buildBroadcastArgs(STATUS_ACTION, pkg, listOf("--es", "req_id", reqId), ordered = true))
        warnIfFailed("STATUS broadcast ($pkg)", res)
        if (res.exitCode == 0) {
            when (val reply = OrderedBroadcastResult.parse(res.stdout)) {
                is OrderedBroadcastResult.Reply.InlineAuditOrStatus -> return reply.json
                else -> Unit
            }
        }
        if (!allowLogcatFallback) return null
        return pollUntil(maxAttempts, intervalMs) { pullStatusJsonOnce(cursor) }
    }

    fun sendOrderedSuppressUi(pkg: String, token: String, ttlMs: Long = 10_000L): Boolean {
        requireValidPackage(pkg)
        val extra = listOf("--es", "token", token, "--el", "ttl_ms", ttlMs.toString())
        val res = adb.run(Adb.buildBroadcastArgs(SUPPRESS_UI_ACTION, pkg, extra, ordered = true))
        return res.exitCode == 0 && !OrderedBroadcastResult.isExplicitUnhandledResultZero(res.stdout)
    }

    fun sendRestoreUi(pkg: String, token: String): Boolean {
        requireValidPackage(pkg)
        val extra = listOf("--es", "token", token)
        return adb.run(Adb.buildBroadcastArgs(RESTORE_UI_ACTION, pkg, extra, ordered = false)).exitCode == 0
    }

    internal fun captureLogcatCursor(): String? {
        val res = adb.run(listOf("shell", "date", "+%m-%d %H:%M:%S.000"))
        val trimmed = res.stdout.trim()
        return if (res.exitCode == 0 && LOGCAT_CURSOR_REGEX.matches(trimmed)) trimmed else null
    }

    /** Sends an `am broadcast` targeting validated [pkg] with [action] and optional [extraArgs]. */
    fun sendActionBroadcast(pkg: String, action: String, extraArgs: List<String> = emptyList()): AdbResult {
        requireValidPackage(pkg)
        require(action.isNotBlank()) { "Broadcast action must not be blank." }
        val resolvedAction = if (action.contains('.')) action else "$ACTION_PREFIX$action"
        return adb.run(Adb.buildBroadcastArgs(resolvedAction, pkg, extraArgs))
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

    /** Injects [text] safely over ADB (escaped ASCII chunks or Base64 `ADBKeyboard` for Unicode/special inputs). */
    fun sendInputText(
        text: String,
        clearFirst: Boolean = true,
        autoSwitchIme: Boolean = false,
        allowAsciiFallback: Boolean = false
    ): Boolean {
        lastInputSkippedByCapability = false
        if (text.any { it > '\u007F' } || text.startsWith("-") || text.contains('%')) {
            return sendUnicodeText(text, clearFirst, autoSwitchIme, allowAsciiFallback)
        }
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
        val obj = parseValidJsonObject(trimmed, requireAuditRoot = false) ?: return null
        if ("error" in obj) return null
        return trimmed
    }

    private fun readAuditFromLogcat(deviceCursor: String? = null): String? {
        val args = if (deviceCursor != null) {
            listOf("logcat", "-d", "-T", deviceCursor, "-s", "FLOW_DEBUGGER_AUDIT:I")
        } else {
            listOf("logcat", "-d", "-s", "FLOW_DEBUGGER_AUDIT:I")
        }
        val logcat = adb.run(args)
        if (logcat.exitCode != 0 || logcat.stdout.isBlank()) return null
        val lines = collectTaggedLines(logcat.stdout, "FLOW_DEBUGGER_AUDIT")
        return extractLastValidJsonObject(lines, requireAuditRoot = true)
    }

    private fun pullStatusJsonOnce(deviceCursor: String? = null): String? {
        val args = if (deviceCursor != null) {
            listOf("logcat", "-d", "-T", deviceCursor, "-s", "FLOW_DEBUGGER_STATUS:I")
        } else {
            listOf("logcat", "-d", "-s", "FLOW_DEBUGGER_STATUS:I")
        }
        val logcat = adb.run(args)
        if (logcat.exitCode != 0 || logcat.stdout.isBlank()) return null
        return parseStatusJsonFromLogcat(logcat.stdout)
    }

    internal fun extractLastValidJsonObject(lines: List<String>, requireAuditRoot: Boolean): String? =
        Companion.extractLastValidJsonObject(lines, requireAuditRoot)

    internal fun extractFirstBalancedJsonObject(text: String): String? =
        CliPlatformUtils.extractBalancedJsonObjects(text).firstOrNull()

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

    private fun sendUnicodeText(
        text: String,
        clearFirst: Boolean,
        autoSwitchIme: Boolean = false,
        allowAsciiFallback: Boolean = false
    ): Boolean {
        val result = tryInjectViaAdbKeyboard(text, clearFirst, autoSwitchIme)
        if (result == true) return true
        if (result == false && allowAsciiFallback) {
            lastInputSkippedByCapability = false
            return sendAsciiTransliterated(text, clearFirst)
        }
        return false
    }

    private fun tryInjectViaAdbKeyboard(
        text: String,
        clearFirst: Boolean,
        autoSwitchIme: Boolean
    ): Boolean? {
        val adbImeId = findAdbKeyboardImeId() ?: run {
            lastInputSkippedByCapability = true
            return false
        }
        val activeIme = queryActiveIme() ?: return null
        val isAdbImeActive = activeIme.isEmpty() || activeIme.contains(ADB_KEYBOARD_IME, ignoreCase = true)
        if (!isAdbImeActive && !autoSwitchIme) {
            warningLogger("ADBKeyboard is enabled but inactive (active IME: $activeIme); skipping non-ASCII input.")
            lastInputSkippedByCapability = true
            return false
        }
        return injectBase64WithOptionalImeSwitch(text, clearFirst, adbImeId, activeIme, switchNeeded = !isAdbImeActive)
    }

    private fun findAdbKeyboardImeId(): String? {
        val imeList = adb.run(listOf("shell", "ime", "list", "-s"))
        if (imeList.exitCode != 0) {
            warningLogger("Unable to query enabled IMEs (exit=${imeList.exitCode}); skipping non-ASCII input.")
            return null
        }
        val adbImeId = imeList.stdout.lines().map { it.trim() }.firstOrNull { it.contains(ADB_KEYBOARD_IME, ignoreCase = true) }
        if (adbImeId == null) {
            warningLogger("ADBKeyboard IME not enabled; skipping non-ASCII input injection on stock IME.")
        }
        return adbImeId
    }

    private fun queryActiveIme(): String? {
        val activeIme = adb.run(listOf("shell", "settings", "get", "secure", "default_input_method"))
        if (activeIme.exitCode != 0) {
            warningLogger("Unable to query active IME (exit=${activeIme.exitCode}); skipping non-ASCII input.")
            return null
        }
        return activeIme.stdout.trim()
    }

    private fun injectBase64WithOptionalImeSwitch(
        text: String,
        clearFirst: Boolean,
        adbImeId: String,
        previousIme: String,
        switchNeeded: Boolean
    ): Boolean {
        if (switchNeeded && adb.run(listOf("shell", "ime", "set", adbImeId)).exitCode != 0) return false
        return try {
            if (clearFirst && !clearActiveField()) return false
            val encoded = Base64.encode(text.encodeToByteArray())
            warnIfFailed(
                "ADB_INPUT_B64 broadcast",
                adb.run(Adb.buildBroadcastArgs("ADB_INPUT_B64", pkg = null, extraArgs = listOf("--es", "msg", encoded)))
            )
        } finally {
            if (switchNeeded && previousIme.isNotBlank() && previousIme != "null") {
                adb.run(listOf("shell", "ime", "set", previousIme))
            }
        }
    }

    private fun sendAsciiTransliterated(text: String, clearFirst: Boolean): Boolean {
        val ascii = AsciiInputTransliterator.transliterate(text)
        if (ascii.isEmpty() && text.isNotEmpty()) return false
        if ((clearFirst || ascii.isEmpty()) && !clearActiveField()) return false
        return if (ascii.isEmpty()) true else sendAsciiText(ascii)
    }

    private fun sendAsciiText(text: String): Boolean {
        val chunk = StringBuilder()
        for (ch in text) if (!processAsciiChar(ch, chunk)) return false
        return flushAsciiChunk(chunk)
    }

    private fun processAsciiChar(ch: Char, chunk: StringBuilder): Boolean = when {
        ch == '\n' -> sendAsciiControlKey("KEYCODE_ENTER", chunk)
        ch == '\t' -> sendAsciiControlKey("KEYCODE_TAB", chunk)
        ch == '\r' || ch < ' ' || ch == '\u007F' -> true
        else -> appendAsciiToken(ch, chunk)
    }

    private fun sendAsciiControlKey(keyCode: String, chunk: StringBuilder): Boolean =
        flushAsciiChunk(chunk) && adb.run(listOf("shell", "input", "keyevent", keyCode)).exitCode == 0

    private fun appendAsciiToken(ch: Char, chunk: StringBuilder): Boolean {
        val token = encodeAsciiChar(ch)
        if (chunk.length + token.length > MAX_ASCII_CHUNK_LEN && !flushAsciiChunk(chunk)) return false
        chunk.append(token)
        return true
    }

    private fun encodeAsciiChar(ch: Char): String = when {
        ch == ' ' -> "%s"
        ch in MKSH_META_CHARS -> "\\$ch"
        else -> ch.toString()
    }

    private fun flushAsciiChunk(chunk: StringBuilder): Boolean {
        if (chunk.isEmpty()) return true
        val payload = chunk.toString().also { chunk.clear() }
        return adb.run(listOf("shell", "input", "text", payload)).exitCode == 0
    }

    companion object {
        internal fun parseStatusJsonFromLogcat(logcatOutput: String): String? {
            if (logcatOutput.isBlank()) return null
            val lines = collectTaggedLines(logcatOutput, "FLOW_DEBUGGER_STATUS")
            return extractLastValidJsonObject(lines, requireAuditRoot = false)
        }

        private fun collectTaggedLines(logcatOutput: String, tag: String): List<String> {
            val lines = mutableListOf<String>()
            val marker = "$tag:"
            var inTaggedBlock = false
            for (rawLine in logcatOutput.lines()) {
                inTaggedBlock = processLogcatLine(rawLine, marker, inTaggedBlock, lines)
            }
            return lines
        }

        private fun processLogcatLine(
            rawLine: String,
            marker: String,
            inTaggedBlock: Boolean,
            lines: MutableList<String>
        ): Boolean {
            if (rawLine.startsWith("---------")) return false
            val markerIdx = rawLine.indexOf(marker)
            if (markerIdx >= 0) {
                val after = rawLine.substring(markerIdx + marker.length)
                lines.add(after.removePrefix(" "))
                return true
            }
            if (inTaggedBlock && LOGCAT_HEADER_REGEX.matches(rawLine)) return false
            if (inTaggedBlock && rawLine.isNotBlank()) lines.add(rawLine)
            return inTaggedBlock
        }

        internal fun extractLastValidJsonObject(lines: List<String>, requireAuditRoot: Boolean): String? {
            if (lines.isEmpty()) return null
            val joinedWithNewlines = joinLogcatLines(lines)
            findLastValidCandidate(joinedWithNewlines, requireAuditRoot)?.let { return it }
            if (lines.size > 1) {
                val joinedCompact = lines.joinToString("") { stripOptionalLogcatHeader(it) }
                findLastValidCandidate(joinedCompact, requireAuditRoot)?.let { return it }
            }
            return null
        }

        private fun findLastValidCandidate(text: String, requireAuditRoot: Boolean): String? {
            for (candidate in CliPlatformUtils.extractBalancedJsonObjectsRecoveringPrefix(text).asReversed()) {
                if (parseValidJsonObject(candidate, requireAuditRoot) != null) return candidate
            }
            return null
        }

        private fun stripOptionalLogcatHeader(line: String): String {
            val headerMatch = LOGCAT_HEADER_REGEX.find(line) ?: return line
            val colonIdx = line.indexOf(':', startIndex = headerMatch.range.first)
            if (colonIdx < 0) return line
            val after = line.substring(colonIdx + 1)
            return if (after.startsWith(" ")) after.substring(1) else after
        }

        private fun joinLogcatLines(lines: List<String>): String {
            val sb = StringBuilder()
            var prevLen = -1
            for (rawPart in lines) {
                val part = stripOptionalLogcatHeader(rawPart)
                if (prevLen in 0 until LOGCAT_CHUNK_LEN) {
                    sb.append('\n')
                }
                sb.append(part)
                prevLen = part.length
            }
            return sb.toString()
        }

        private fun parseValidJsonObject(candidate: String, requireAuditRoot: Boolean): JsonObject? {
            val trimmed = candidate.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            val obj = SafeJson.parseObjectOrNull(trimmed) ?: return null
            if (requireAuditRoot && !isAuditRootObject(obj)) return null
            return obj
        }

        private fun isAuditRootObject(obj: JsonObject): Boolean =
            "activity" in obj || "touch_target_violations_count" in obj ||
                "interactive_elements" in obj || "views" in obj

        private const val ACTION_PREFIX = "com.jefferyforbes.flowdebugger."
        const val AUDIT_LAYOUT_ACTION = "${ACTION_PREFIX}AUDIT_LAYOUT"
        const val STATUS_ACTION = "${ACTION_PREFIX}STATUS"
        const val COMPOSITE_ACTION = "${ACTION_PREFIX}ACTION"
        const val SUPPRESS_UI_ACTION = "${ACTION_PREFIX}SUPPRESS_UI"
        const val RESTORE_UI_ACTION = "${ACTION_PREFIX}RESTORE_UI"
        const val DRIVER_AUTO = "auto"
        const val DRIVER_SDK = "sdk"
        const val DRIVER_UIAUTOMATOR = "uiautomator"
        val LOGCAT_CURSOR_REGEX = Regex("""^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3}$""")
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
        val SAFE_SPILL_PATH_REGEX = Regex("""^files/fd_audit_[A-Za-z0-9_-]{1,64}\.json$""")
        val COMPONENT_PACKAGE_REGEX = Regex("""([a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+)/[a-zA-Z0-9_.]+""")
        val LOGCAT_HEADER_REGEX = Regex("""^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3}\s+.*""")
        val MKSH_META_CHARS = setOf(
            '\\', '"', '\'', '`', '$', ';', '&', '|', '<', '>',
            '(', ')', '*', '?', '~', '#', '{', '}', '[', ']', '!'
        )
    }
}
