package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.TargetConstraint
import kotlin.time.TimeSource
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Forces a cold restart on Android (`am force-stop` + relaunch), waits for the
 * embedded DevServer to come back online, and asserts active screen, HTTP events,
 * and runtime diagnostics health.
 */
internal object RestartCommand {

    private const val DEFAULT_TIMEOUT_MS = 15_000L
    private const val MIN_TIMEOUT_MS = 500L
    private const val MAX_TIMEOUT_MS = 300_000L
    private const val DEFAULT_SETTLE_MS = 1_500L
    private const val MAX_SETTLE_MS = 60_000L
    private const val POLL_INTERVAL_MS = 250L
    private const val DISCOVERY_FILE_REL_PATH = "files/flow_debugger_devserver.json"

    private val COMPONENT_REGEX =
        Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+/\\.?[a-zA-Z0-9_.$]+$")

    private data class ExpectedHttpEvent(
        val name: String,
        val statusCode: Int
    )

    private sealed interface FlagParseResult<out T> {
        data class Absent(val unit: Unit = Unit) : FlagParseResult<Nothing>
        data class Value<T>(val value: T) : FlagParseResult<T>
        data class Error(val message: String) : FlagParseResult<Nothing>
    }

    fun run(device: String?, targetPackage: String?, args: List<String>): Int {
        val resolvedDevice = device?.trim()?.takeIf { it.isNotEmpty() }
            ?: FlowDebuggerCli.resolveTargetDevice(null)
        val pkg = resolvePackage(resolvedDevice, targetPackage)
        if (pkg.isNullOrBlank()) {
            FlowDebuggerCli.printError("[-] Error: Unable to determine target Android package. Pass -p <package>.")
            return 1
        }
        if (!CliPlatformUtils.isValidPackageName(pkg)) {
            FlowDebuggerCli.printError("[-] Error: Invalid Android package name '$pkg'.")
            return 1
        }

        val explicitActivity = when (val parsed = singleFlagValue(args, "--activity")) {
            is FlagParseResult.Absent -> null
            is FlagParseResult.Error -> {
                FlowDebuggerCli.printError("[-] Error: ${parsed.message}")
                return 1
            }
            is FlagParseResult.Value -> {
                val component = parsed.value.trim()
                if (!COMPONENT_REGEX.matches(component)) {
                    FlowDebuggerCli.printError("[-] Error: Invalid --activity component '$component'.")
                    return 1
                }
                if (!component.startsWith("$pkg/")) {
                    FlowDebuggerCli.printError("[-] Error: --activity component '$component' does not belong to package '$pkg'.")
                    return 1
                }
                component
            }
        }
        val timeoutMs = when (val parsed = parseClampedLongFlag(args, "--timeout-ms", MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)) {
            is FlagParseResult.Absent -> DEFAULT_TIMEOUT_MS
            is FlagParseResult.Error -> {
                FlowDebuggerCli.printError("[-] Error: ${parsed.message}")
                return 1
            }
            is FlagParseResult.Value -> parsed.value
        }
        val settleMs = when (val parsed = parseClampedLongFlag(args, "--settle-ms", 0L, MAX_SETTLE_MS)) {
            is FlagParseResult.Absent -> DEFAULT_SETTLE_MS
            is FlagParseResult.Error -> {
                FlowDebuggerCli.printError("[-] Error: ${parsed.message}")
                return 1
            }
            is FlagParseResult.Value -> parsed.value
        }
        val assertScreen = when (val parsed = singleFlagValue(args, "--assert-screen")) {
            is FlagParseResult.Absent -> null
            is FlagParseResult.Error -> {
                FlowDebuggerCli.printError("[-] Error: ${parsed.message}")
                return 1
            }
            is FlagParseResult.Value -> {
                val value = parsed.value.trim()
                if (value.isEmpty()) {
                    FlowDebuggerCli.printError("[-] Error: --assert-screen requires a non-blank screen name.")
                    return 1
                }
                value
            }
        }
        val assertHttpSpecs = when (val parsed = collectRepeatedFlag(args, "--assert-http")) {
            is FlagParseResult.Error -> {
                FlowDebuggerCli.printError("[-] Error: ${parsed.message}")
                return 1
            }
            is FlagParseResult.Value -> parsed.value
            is FlagParseResult.Absent -> emptyList()
        }
        val expectedHttpEvents = assertHttpSpecs.mapNotNull(::parseExpectedHttpEvent)
        if (expectedHttpEvents.size != assertHttpSpecs.size) {
            FlowDebuggerCli.printError("[-] Error: Invalid --assert-http spec. Use 'METHOD /path:status' (e.g. 'POST /v1/auth/refresh:200').")
            return 1
        }
        val assertHealthy = args.contains("--assert-healthy")

        val activityComponent = explicitActivity ?: resolveLauncherComponent(resolvedDevice, pkg)
        val previousToken = DevServerClient.readDeviceDevServerMetadata(resolvedDevice, pkg)?.second?.takeIf { it.isNotBlank() }

        val (stopCode, stopOut) = DevServerClient.runAdbCommand(resolvedDevice, listOf("shell", "am", "force-stop", pkg))
        if (stopCode != 0) {
            FlowDebuggerCli.printError("[-] Error: am force-stop failed ($stopCode): $stopOut")
            return 1
        }

        // Delete stale discovery file left behind after SIGKILL/force-stop and evict stale host forward cache.
        DevServerClient.runAdbCommand(resolvedDevice, listOf("shell", "run-as", pkg, "rm", "-f", DISCOVERY_FILE_REL_PATH))
        DevServerClient.evictAndroidForwardFor(resolvedDevice, pkg)

        val (startCode, startOut) = launchApp(resolvedDevice, pkg, activityComponent)
        if (startCode != 0 || containsLaunchError(startOut)) {
            FlowDebuggerCli.printError("[-] Error: Launching '$pkg' failed ($startCode): $startOut")
            return 1
        }

        val endpoint = awaitDevServer(resolvedDevice, pkg, previousToken, timeoutMs)
        if (endpoint == null) {
            FlowDebuggerCli.printError("[-] Error: DevServer for '$pkg' did not become reachable within ${timeoutMs}ms after restart.")
            return 1
        }
        if (settleMs > 0L) {
            CliRuntime.sleepMs(settleMs)
        }

        val statusReply = DevServerClient.fetchStatusJson(endpoint)
        val statusRc = CliDevServerBridge.checkReply("restart status", statusReply)
        if (statusRc != 0) return statusRc

        val eventsReply = DevServerClient.fetchEventsJson(endpoint, limit = 256)
        val eventsRc = CliDevServerBridge.checkReply("restart events", eventsReply)
        if (eventsRc != 0) return eventsRc

        val diagnosticsReply = DevServerClient.fetchDiagnosticsJson(endpoint)
        val diagnosticsRc = CliDevServerBridge.checkReply("restart diagnostics", diagnosticsReply)
        if (diagnosticsRc != 0) return diagnosticsRc

        val activeScreen = SafeJson.parseObjectOrNull(statusReply.body)?.let { SafeJson.strOrNull(it["activeScreen"]) }.orEmpty()
        val eventsArray = SafeJson.parseObjectOrNull(eventsReply.body)?.let { SafeJson.arrayOrNull(it["events"]) } ?: JsonArray(emptyList())
        val diagnosticsObj = SafeJson.parseObjectOrNull(diagnosticsReply.body)
        val healthy = diagnosticsObj?.let { SafeJson.boolOrNull(it["healthy"]) } ?: false

        val failures = evaluateAssertions(
            assertScreen = assertScreen,
            activeScreen = activeScreen,
            expectedHttpEvents = expectedHttpEvents,
            eventsArray = eventsArray,
            assertHealthy = assertHealthy,
            healthy = healthy,
            diagnosticsObj = diagnosticsObj
        )

        val summary = buildJsonObject {
            put("package", pkg)
            put("restarted", true)
            put("active_screen", activeScreen)
            put("healthy", healthy)
            put("assertions_passed", failures.isEmpty())
            put("failures", buildJsonArray { failures.forEach { add(JsonPrimitive(it)) } })
            diagnosticsObj?.let { put("diagnostics", it) }
        }.toString()
        CliRuntime.writeStdoutLine(summary)
        return if (failures.isEmpty()) 0 else 1
    }

    private fun resolvePackage(device: String?, targetPackage: String?): String? {
        val explicit = targetPackage?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) return explicit
        return DevServerClient.foregroundPackageResolver(device)
            ?: DevServerClient.lastAndroidPackageFor(device)
    }

    private fun resolveLauncherComponent(device: String?, pkg: String): String? {
        val (code, out) = DevServerClient.runAdbCommand(
            device,
            listOf("shell", "cmd", "package", "resolve-activity", "--brief", "-c", "android.intent.category.LAUNCHER", pkg)
        )
        if (code != 0 || out.isBlank()) return null
        return out.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.startsWith("$pkg/") && COMPONENT_REGEX.matches(it) }
    }

    private fun launchApp(device: String?, pkg: String, component: String?): Pair<Int, String> {
        return if (!component.isNullOrBlank()) {
            // Single-quote component so device /system/bin/sh does not expand '$' in inner-class names.
            DevServerClient.runAdbCommand(
                device,
                listOf("shell", "am", "start", "-W", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n", "'$component'")
            )
        } else {
            DevServerClient.runAdbCommand(
                device,
                listOf("shell", "monkey", "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1")
            )
        }
    }

    private fun containsLaunchError(output: String): Boolean {
        if (output.isBlank()) return false
        val lower = output.lowercase()
        return lower.contains("error:") ||
            lower.contains("exception:") ||
            lower.contains("java.") ||
            lower.contains("does not exist") ||
            lower.contains("monkey aborted")
    }

    private fun awaitDevServer(
        device: String?,
        pkg: String,
        previousToken: String?,
        timeoutMs: Long
    ): DevServerClient.EndpointConfig? {
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            val endpoint = DevServerClient.resolveEndpoint(
                device = device,
                targetPackage = pkg,
                constraint = TargetConstraint.ANDROID,
                skipEnvOverride = true
            )
            if (endpoint != null) {
                if (previousToken != null && endpoint.token == previousToken) {
                    DevServerClient.evictAndroidForwardFor(device, pkg)
                } else {
                    return endpoint
                }
            }
            if (start.elapsedNow().inWholeMilliseconds >= timeoutMs) return null
            CliRuntime.sleepMs(POLL_INTERVAL_MS)
        }
    }

    private fun evaluateAssertions(
        assertScreen: String?,
        activeScreen: String,
        expectedHttpEvents: List<ExpectedHttpEvent>,
        eventsArray: JsonArray,
        assertHealthy: Boolean,
        healthy: Boolean,
        diagnosticsObj: JsonObject?
    ): List<String> {
        val failures = mutableListOf<String>()
        if (!assertScreen.isNullOrBlank() && !activeScreen.equals(assertScreen.trim(), ignoreCase = true)) {
            failures += "Expected active_screen='$assertScreen' but got '$activeScreen'"
        }
        for (expected in expectedHttpEvents) {
            val matched = eventsArray.any { item ->
                val obj = SafeJson.objOrNull(item) ?: return@any false
                val kind = SafeJson.strOrNull(obj["kind"])?.lowercase()
                val name = SafeJson.strOrNull(obj["name"])
                val status = SafeJson.intOrNull(obj["status_code"]) ?: 0
                kind == "http" && name.equals(expected.name, ignoreCase = true) && status == expected.statusCode
            }
            if (!matched) {
                failures += "Expected HTTP event '${expected.name}:${expected.statusCode}' was not recorded"
            }
        }
        if (assertHealthy && !healthy) {
            val failedErrors = diagnosticsObj?.let { SafeJson.intOrNull(it["failed_errors"]) } ?: -1
            failures += "Runtime diagnostics unhealthy (failed_errors=$failedErrors)"
        }
        return failures
    }

    private fun parseExpectedHttpEvent(raw: String): ExpectedHttpEvent? {
        val colonIdx = raw.lastIndexOf(':')
        if (colonIdx <= 0) return null
        val name = raw.substring(0, colonIdx).trim()
        val status = raw.substring(colonIdx + 1).trim().toIntOrNull() ?: return null
        if (name.isEmpty() || status !in 0..599) return null
        return ExpectedHttpEvent(name = name, statusCode = status)
    }

    private fun singleFlagValue(args: List<String>, flag: String): FlagParseResult<String> {
        val prefix = "$flag="
        var idx = 0
        while (idx < args.size) {
            val arg = args[idx]
            if (arg == flag) {
                if (idx + 1 >= args.size) return FlagParseResult.Error("Missing value for $flag.")
                return FlagParseResult.Value(args[idx + 1])
            }
            if (arg.startsWith(prefix)) {
                return FlagParseResult.Value(arg.substring(prefix.length))
            }
            idx++
        }
        return FlagParseResult.Absent()
    }

    private fun parseClampedLongFlag(args: List<String>, flag: String, min: Long, max: Long): FlagParseResult<Long> {
        return when (val raw = singleFlagValue(args, flag)) {
            is FlagParseResult.Absent -> raw
            is FlagParseResult.Error -> raw
            is FlagParseResult.Value -> {
                val parsed = raw.value.trim().toLongOrNull()
                    ?: return FlagParseResult.Error("Invalid integer value '${raw.value}' for $flag.")
                FlagParseResult.Value(parsed.coerceIn(min, max))
            }
        }
    }

    private fun collectRepeatedFlag(args: List<String>, flag: String): FlagParseResult<List<String>> {
        val values = mutableListOf<String>()
        val prefix = "$flag="
        var idx = 0
        while (idx < args.size) {
            val arg = args[idx]
            if (arg == flag) {
                if (idx + 1 >= args.size) return FlagParseResult.Error("Missing value for $flag.")
                values += args[idx + 1]
                idx += 2
            } else if (arg.startsWith(prefix)) {
                values += arg.substring(prefix.length)
                idx++
            } else {
                idx++
            }
        }
        return FlagParseResult.Value(values)
    }
}
