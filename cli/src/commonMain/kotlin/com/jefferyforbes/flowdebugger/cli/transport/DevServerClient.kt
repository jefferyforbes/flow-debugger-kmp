package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.ios.IosSimctlClient
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal enum class TargetConstraint {
    ANDROID,
    IOS_SIM,
    DESKTOP,
    ANY
}

/**
 * Discovery and typed HTTP client for communicating with a running `FlowDebuggerDevServer`
 * instance on Desktop JVM, iOS Simulator, or ADB port-forwarded Android devices.
 */
internal object DevServerClient {

    data class EndpointConfig(
        val port: Int,
        val token: String,
        val platform: String = "unknown"
    )

    var requestOverride: ((Int, String, String, String?, String?) -> LoopbackHttpReply)? = null

    internal var adbCommandRunner: (List<String>) -> Pair<Int, String> = { args ->
        CliRuntime.captureProcess(args, mergeStderr = true)
    }

    internal var androidForwardCacheDirOverride: String? = null
    internal var desktopInstancesDirOverride: String? = null

    internal var foregroundPackageResolver: (String?) -> String? = { dev ->
        FlowDebuggerCli.getActivePackage(dev)
    }

    private val androidForwardCache = mutableMapOf<String, EndpointConfig>()
    private val lastAndroidPackageByDevice = mutableMapOf<String, String>()
    private val iosUdidRegex = Regex("^[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}$")

    internal fun lastAndroidPackageFor(device: String?): String? =
        lastAndroidPackageByDevice[device.orEmpty()]

    internal fun clearAndroidForwardCache() {
        androidForwardCache.clear()
        lastAndroidPackageByDevice.clear()
        val overrideDir = androidForwardCacheDirOverride
        if (!overrideDir.isNullOrBlank()) {
            for (file in CliRuntime.listRegularFiles(overrideDir)) {
                CliRuntime.removeFile(file)
            }
        }
    }

    internal fun evictAndroidForwardFor(device: String?, pkg: String) {
        val devKey = device.orEmpty()
        val cacheKey = "$devKey|$pkg"
        val portsToRemove = linkedSetOf<Int>()
        androidForwardCache.remove(cacheKey)?.port?.let(portsToRemove::add)
        readPersistedAndroidForward(device, pkg)?.port?.let(portsToRemove::add)
        if (lastAndroidPackageByDevice[devKey] == pkg) {
            lastAndroidPackageByDevice.remove(devKey)
        }
        deletePersistedAndroidForward(device, pkg)
        for (port in portsToRemove) {
            runAdbCommand(device, listOf("forward", "--remove", "tcp:$port"))
        }
    }

    internal fun isIosSimulatorDevice(device: String?): Boolean {
        val trimmed = device?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return trimmed.equals("booted", ignoreCase = true) || iosUdidRegex.matches(trimmed)
    }

    fun resolveEndpoint(
        device: String? = null,
        targetPackage: String? = null,
        constraint: TargetConstraint = TargetConstraint.ANY,
        skipEnvOverride: Boolean = false
    ): EndpointConfig? {
        if (!skipEnvOverride) {
            resolveFromEnvironment()?.let { return it }
        }
        return when (constraint) {
            TargetConstraint.ANDROID -> resolveFromAdbForward(device, targetPackage)
            TargetConstraint.IOS_SIM -> resolveFromSimctlContainer(device, targetPackage)
            TargetConstraint.DESKTOP -> resolveFromDesktopInstances()
            TargetConstraint.ANY -> resolveAnyEndpoint(device, targetPackage)
        }
    }

    private fun resolveAnyEndpoint(device: String?, targetPackage: String?): EndpointConfig? {
        resolveFromSimctlContainer(device, targetPackage)?.let { return it }
        resolveFromAdbForward(device, targetPackage)?.let { return it }
        if (!device.isNullOrBlank() && !isIosSimulatorDevice(device)) return null
        return resolveFromDesktopInstances()
    }

    fun resolveAutoEndpoint(
        device: String? = null,
        targetPackage: String? = null,
        hasAdbDevice: () -> Boolean = { false }
    ): EndpointConfig? {
        resolveFromEnvironment()?.let { return it }
        if (!isIosSimulatorDevice(device)) {
            lookupWarmAndroidForward(device, targetPackage)?.let { return it }
        }
        resolveFromSimctlContainer(device, targetPackage)?.let { return it }
        if (!device.isNullOrBlank() || hasAdbDevice()) {
            return resolveFromAdbForward(device, targetPackage)
        }
        return resolveFromDesktopInstances()
    }

    internal fun lookupWarmAndroidForward(device: String?, targetPackage: String?): EndpointConfig? {
        val devKey = device.orEmpty()
        val pkg = targetPackage?.takeIf { it.isNotBlank() } ?: lastAndroidPackageByDevice[devKey]
        val cacheKey = if (pkg != null) "$devKey|$pkg" else androidForwardCache.keys.firstOrNull { it.startsWith("$devKey|") }
        val cached = cacheKey?.let { androidForwardCache[it] } ?: return null
        if (isHealthy(cached)) return cached
        evictAndroidForward(device, cacheKey.substringAfter('|'), cacheKey, cached.port)
        return null
    }

    private fun evictAndroidForward(device: String?, pkg: String, cacheKey: String, port: Int) {
        androidForwardCache.remove(cacheKey)
        val devKey = device.orEmpty()
        if (lastAndroidPackageByDevice[devKey] == pkg) lastAndroidPackageByDevice.remove(devKey)
        deletePersistedAndroidForward(device, pkg)
        runAdbCommand(device, listOf("forward", "--remove", "tcp:$port"))
    }

    internal fun resolveFromAdbForward(device: String?, targetPackage: String?): EndpointConfig? {
        val pkg = resolveTargetPackage(device, targetPackage) ?: return null
        val cacheKey = "${device.orEmpty()}|$pkg"
        lookupCachedAndroidForward(device, pkg, cacheKey)?.let { return it }
        val (devicePort, token) = readDeviceDevServerMetadata(device, pkg) ?: return null
        val endpoint = reconcileOrCreateHostForward(device, devicePort, token) ?: return null
        recordHealthyAndroidForward(device, pkg, cacheKey, endpoint)
        return endpoint
    }

    private fun resolveTargetPackage(device: String?, targetPackage: String?): String? =
        targetPackage?.takeIf { it.isNotBlank() } ?: foregroundPackageResolver(device)?.takeIf { it.isNotBlank() }

    private fun lookupCachedAndroidForward(device: String?, pkg: String, cacheKey: String): EndpointConfig? {
        androidForwardCache[cacheKey]?.let { cached ->
            if (isHealthy(cached)) return cached
            evictAndroidForward(device, pkg, cacheKey, cached.port)
        }
        readPersistedAndroidForward(device, pkg)?.let { persisted ->
            if (isHealthy(persisted)) {
                recordMemoryForward(device, pkg, cacheKey, persisted)
                return persisted
            }
            evictAndroidForward(device, pkg, cacheKey, persisted.port)
        }
        return null
    }

    internal fun readDeviceDevServerMetadata(device: String?, pkg: String): Pair<Int, String>? {
        val (catCode, catOut) = runAdbCommand(device, listOf("shell", "run-as", pkg, "cat", "files/flow_debugger_devserver.json"))
        if (catCode != 0 || catOut.isBlank()) return null
        val obj = SafeJson.parseObjectOrNull(catOut.trim()) ?: return null
        val devicePort = SafeJson.intOrNull(obj["port"])?.takeIf { it > 0 } ?: return null
        return devicePort to SafeJson.strOrNull(obj["token"]).orEmpty()
    }

    private fun reconcileOrCreateHostForward(device: String?, devicePort: Int, token: String): EndpointConfig? {
        findExistingForwardPort(device, devicePort)?.let { existingPort ->
            val reused = EndpointConfig(port = existingPort, token = token, platform = "android")
            if (isHealthy(reused)) return reused
            runAdbCommand(device, listOf("forward", "--remove", "tcp:$existingPort"))
        }
        return allocateNewForwardPort(device, devicePort, token)
    }

    private fun findExistingForwardPort(device: String?, devicePort: Int): Int? {
        val (code, out) = runAdbCommand(device, listOf("forward", "--list"))
        if (code != 0 || out.isBlank()) return null
        val targetRemote = "tcp:$devicePort"
        return out.lineSequence().firstNotNullOfOrNull { parseForwardLinePort(it, device, targetRemote) }
    }

    private fun parseForwardLinePort(line: String, device: String?, targetRemote: String): Int? {
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 3 || parts[2] != targetRemote) return null
        if (!device.isNullOrBlank() && parts[0] != device) return null
        return parts[1].removePrefix("tcp:").toIntOrNull()?.takeIf { it > 0 }
    }

    private fun allocateNewForwardPort(device: String?, devicePort: Int, token: String): EndpointConfig? {
        val (fwdCode, fwdOut) = runAdbCommand(device, listOf("forward", "tcp:0", "tcp:$devicePort"))
        if (fwdCode != 0) return null
        val hostPort = fwdOut.trim().lineSequence().lastOrNull()?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val endpoint = EndpointConfig(port = hostPort, token = token, platform = "android")
        if (!isHealthy(endpoint)) {
            runAdbCommand(device, listOf("forward", "--remove", "tcp:$hostPort"))
            return null
        }
        return endpoint
    }

    private fun recordMemoryForward(device: String?, pkg: String, cacheKey: String, endpoint: EndpointConfig) {
        androidForwardCache[cacheKey] = endpoint
        lastAndroidPackageByDevice[device.orEmpty()] = pkg
    }

    private fun recordHealthyAndroidForward(device: String?, pkg: String, cacheKey: String, endpoint: EndpointConfig) {
        recordMemoryForward(device, pkg, cacheKey, endpoint)
        persistAndroidForward(device, pkg, endpoint)
    }

    private fun resolveAndroidForwardCacheDir(): String? {
        androidForwardCacheDirOverride?.takeIf { it.isNotBlank() }?.let { return it.trimEnd('/') }
        val home = CliRuntime.getenv("HOME")?.takeIf { it.isNotBlank() } ?: return null
        return "${home.trimEnd('/')}/.flow-debugger/android-forwards"
    }

    private fun androidForwardCachePath(device: String?, pkg: String): String? {
        val dir = resolveAndroidForwardCacheDir() ?: return null
        val rawKey = "${device.orEmpty()}|$pkg"
        var hash = -3750763034362895579L
        for (ch in rawKey) {
            hash = (hash xor ch.code.toLong()) * 1099511628211L
        }
        val hexHash = hash.toULong().toString(16).padStart(16, '0')
        val safePkg = pkg.replace(Regex("[^A-Za-z0-9._-]"), "_").take(48)
        return "$dir/${safePkg}_$hexHash.json"
    }

    private fun readPersistedAndroidForward(device: String?, pkg: String): EndpointConfig? {
        val path = androidForwardCachePath(device, pkg) ?: return null
        val text = CompareFiles.read(path) ?: return null
        val obj = SafeJson.parseObjectOrNull(text) ?: return null
        val cachedPkg = SafeJson.strOrNull(obj["package"])
        val cachedDevice = SafeJson.strOrNull(obj["device"]).orEmpty()
        if (cachedPkg != pkg || cachedDevice != device.orEmpty()) return null
        val port = SafeJson.intOrNull(obj["port"])?.takeIf { it > 0 } ?: return null
        val token = SafeJson.strOrNull(obj["token"]).orEmpty()
        val platform = SafeJson.strOrNull(obj["platform"]) ?: "android"
        return EndpointConfig(port = port, token = token, platform = platform)
    }

    private fun persistAndroidForward(device: String?, pkg: String, endpoint: EndpointConfig) {
        val dir = resolveAndroidForwardCacheDir() ?: return
        val path = androidForwardCachePath(device, pkg) ?: return
        runCatching {
            if (!CliRuntime.ensurePrivateDir(dir)) return@runCatching
            val json = buildJsonObject {
                put("device", device.orEmpty())
                put("package", pkg)
                put("port", endpoint.port)
                put("token", endpoint.token)
                put("platform", endpoint.platform)
            }.toString()
            CliRuntime.writePrivateFileAtomic(path, json.encodeToByteArray())
        }
    }

    private fun deletePersistedAndroidForward(device: String?, pkg: String) {
        val path = androidForwardCachePath(device, pkg) ?: return
        CliRuntime.removeFile(path)
    }

    internal fun runAdbCommand(device: String?, args: List<String>): Pair<Int, String> {
        val fullArgs = buildList {
            add("adb")
            if (!device.isNullOrBlank()) {
                add("-s")
                add(device)
            }
            addAll(args)
        }
        return adbCommandRunner(fullArgs)
    }

    internal fun resolveFromEnvironment(): EndpointConfig? {
        val envPort = CliRuntime.getenv("FLOW_DEBUGGER_DEVSERVER_PORT")?.trim()?.toIntOrNull() ?: return null
        if (envPort <= 0) return null
        val envToken = CliRuntime.getenv("FLOW_DEBUGGER_DEVSERVER_TOKEN")?.trim().orEmpty()
        return EndpointConfig(port = envPort, token = envToken)
    }

    internal fun resolveFromSimctlContainer(device: String?, bundleId: String?): EndpointConfig? {
        if (bundleId.isNullOrBlank()) return null
        val container = IosSimctlClient.resolveDataContainer(device, bundleId) ?: return null
        val discoveryPath = "${container.trimEnd('/')}/Documents/flow_debugger_devserver.json"
        return parseEndpointFile(discoveryPath)?.takeIf { isHealthy(it) }
    }

    private fun resolveFromDesktopInstances(): EndpointConfig? {
        val dir = desktopInstancesDirOverride?.takeIf { it.isNotBlank() }?.trimEnd('/') ?: run {
            val home = CliRuntime.getenv("HOME")?.takeIf { it.isNotBlank() } ?: return null
            "${home.trimEnd('/')}/.flow-debugger/instances"
        }
        val files = CliRuntime.listRegularFiles(dir)
        for (file in files.asReversed()) {
            val parsed = parseEndpointFile(file)
            if (parsed != null && isHealthy(parsed)) {
                return parsed
            }
        }
        return null
    }

    internal fun parseEndpointFile(path: String): EndpointConfig? {
        val text = CompareFiles.read(path) ?: return null
        val obj = SafeJson.parseObjectOrNull(text) ?: return null
        val port = SafeJson.intOrNull(obj["port"])?.takeIf { it > 0 } ?: return null
        val token = SafeJson.strOrNull(obj["token"]).orEmpty()
        val platform = SafeJson.strOrNull(obj["platform"]) ?: "unknown"
        return EndpointConfig(port = port, token = token, platform = platform)
    }

    private fun isHealthy(endpoint: EndpointConfig): Boolean {
        val reply = execute(endpoint.port, "GET", "/v1/status", endpoint.token, null)
        return reply.statusCode == 200
    }

    fun execute(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String?,
        socketTimeoutMs: Int = 5000
    ): LoopbackHttpReply {
        val override = requestOverride
        return override?.invoke(port, method, path, token, body)
            ?: LoopbackSocketClient.request(port, method, path, token, body, socketTimeoutMs)
    }

    fun fetchAuditJson(endpoint: EndpointConfig, minTouchTargetDp: Int): LoopbackHttpReply =
        execute(endpoint.port, "GET", "/v1/audit?min_touch=${minTouchTargetDp.coerceAtLeast(1)}", endpoint.token, null)

    internal fun computeWaitForIdleSocketTimeoutMs(timeoutMs: Long): Int =
        (timeoutMs.coerceIn(50L, 30_000L) + 3_000L).coerceIn(5_000L, 35_000L).toInt()

    fun waitForIdle(
        endpoint: EndpointConfig,
        timeoutMs: Long = 5_000L,
        minQuietFrames: Int = 2
    ): LoopbackHttpReply {
        val clampedTimeout = timeoutMs.coerceIn(50L, 30_000L)
        val clampedQuiet = minQuietFrames.coerceIn(1, 10)
        return execute(
            endpoint.port,
            "GET",
            "/v1/waitForIdle?timeoutMs=$clampedTimeout&minQuietFrames=$clampedQuiet",
            endpoint.token,
            null,
            socketTimeoutMs = computeWaitForIdleSocketTimeoutMs(clampedTimeout)
        )
    }

    data class ScreenOptions(
        val interactiveOnly: Boolean = false,
        val includeScreenshot: Boolean = false,
        val scale: Float? = null,
        val format: String? = null,
        val quality: Int? = null
    )

    data class WaitConditionRequest(
        val text: String? = null,
        val goneText: String? = null,
        val testTag: String? = null,
        val resourceId: String? = null,
        val contentDesc: String? = null,
        val activity: String? = null,
        val exactText: Boolean = false,
        val screenChanged: Boolean = false,
        val sinceFingerprint: String? = null,
        val settled: Boolean = false,
        val timeoutMs: Long = 5_000L,
        val pollIntervalMs: Long = 100L,
        val minTouchTargetDp: Int = 48,
        val interactiveOnly: Boolean = false,
        val includeScreenshot: Boolean = false,
        val scale: Float? = null,
        val format: String? = null,
        val quality: Int? = null
    )

    data class CaptureOptions(
        val bounds: Boolean? = null,
        val touch: Boolean? = null,
        val keepOverlays: Boolean = false,
        val minTouchTargetDp: Int = 48,
        val keepPullTab: Boolean = false,
        val scale: Float? = null,
        val format: String? = null,
        val quality: Int? = null
    )

    data class ActOptions(
        val timeoutMs: Long = 1_500L,
        val minQuietFrames: Int = 2,
        val minTouchTargetDp: Int? = null,
        val diffOnly: Boolean = false,
        val includeScreenshot: Boolean = false,
        val scale: Float? = null,
        val format: String? = null,
        val quality: Int? = null,
        val includeEvents: Boolean = false
    )

    data class ActBatchOptions(
        val stopOnFailure: Boolean = true,
        val settleBetweenSteps: Boolean = true,
        val act: ActOptions = ActOptions()
    )

    data class EnvConfigRequest(
        val fontScale: Float? = null,
        val darkMode: Boolean? = null,
        val rtl: Boolean? = null,
        val orientation: String? = null,
        val recreate: Boolean = false,
        val reset: Boolean = false
    )

    fun fetchScreenJson(
        endpoint: EndpointConfig,
        minTouchTargetDp: Int,
        options: ScreenOptions = ScreenOptions()
    ): LoopbackHttpReply {
        val query = buildList {
            add("min_touch=${minTouchTargetDp.coerceAtLeast(1)}")
            if (options.interactiveOnly) add("interactive_only=true")
            if (options.includeScreenshot) {
                add("include_screenshot=true")
                options.scale?.takeIf { it.isFinite() && it in 0.25f..1.0f }?.let { add("scale=$it") }
                options.format?.trim()?.lowercase()?.takeIf { it in setOf("png", "jpeg", "jpg", "webp") }?.let { add("format=$it") }
                options.quality?.takeIf { it in 10..100 }?.let { add("quality=$it") }
            }
        }.joinToString("&")
        return execute(endpoint.port, "GET", "/v1/screen?$query", endpoint.token, null)
    }

    fun waitForCondition(
        endpoint: EndpointConfig,
        request: WaitConditionRequest = WaitConditionRequest()
    ): LoopbackHttpReply {
        val clampedTimeout = request.timeoutMs.coerceIn(50L, 30_000L)
        val payload = buildJsonObject {
            request.text?.takeIf { it.isNotBlank() }?.let { put("text", it) }
            request.goneText?.takeIf { it.isNotBlank() }?.let { put("gone_text", it) }
            request.testTag?.takeIf { it.isNotBlank() }?.let { put("test_tag", it) }
            request.resourceId?.takeIf { it.isNotBlank() }?.let { put("resource_id", it) }
            request.contentDesc?.takeIf { it.isNotBlank() }?.let { put("content_desc", it) }
            request.activity?.takeIf { it.isNotBlank() }?.let { put("activity", it) }
            if (request.exactText) put("exact_text", true)
            if (request.screenChanged) put("screen_changed", true)
            request.sinceFingerprint?.takeIf { it.isNotBlank() }?.let { put("since_fingerprint", it) }
            if (request.settled) put("settled", true)
            put("timeout_ms", clampedTimeout)
            put("poll_interval_ms", request.pollIntervalMs.coerceIn(16L, 1_000L))
            put("min_touch", request.minTouchTargetDp.coerceAtLeast(1))
            if (request.interactiveOnly) put("interactive_only", true)
            if (request.includeScreenshot) {
                put("include_screenshot", true)
                request.scale?.takeIf { it.isFinite() && it in 0.25f..1.0f }?.let { put("scale", it) }
                request.format?.trim()?.lowercase()?.takeIf { it in setOf("png", "jpeg", "jpg", "webp") }?.let { put("format", it) }
                request.quality?.takeIf { it in 10..100 }?.let { put("quality", it) }
            }
        }.toString()
        val socketTimeout = (clampedTimeout + 3_000L).coerceIn(5_000L, 35_000L).toInt()
        return execute(endpoint.port, "POST", "/v1/wait", endpoint.token, payload, socketTimeoutMs = socketTimeout)
    }

    fun capturePng(
        endpoint: EndpointConfig,
        options: CaptureOptions = CaptureOptions()
    ): LoopbackHttpReply {
        val params = buildList {
            options.bounds?.let { add("bounds=$it") }
            options.touch?.let { add("touch=$it") }
            add("keep_overlays=${options.keepOverlays}")
            add("keep_pull_tab=${options.keepPullTab}")
            if (options.minTouchTargetDp > 0) add("min_touch=${options.minTouchTargetDp}")
            options.scale?.takeIf { it.isFinite() && it in 0.25f..1.0f }?.let { add("scale=$it") }
            options.format?.trim()?.lowercase()?.takeIf { it in setOf("png", "jpeg", "jpg", "webp") }?.let { add("format=$it") }
            options.quality?.takeIf { it in 10..100 }?.let { add("quality=$it") }
        }.joinToString("&")
        return execute(endpoint.port, "GET", "/v1/capture?$params", endpoint.token, null)
    }

    internal fun computeActSocketTimeoutMs(stepJson: String, options: ActOptions = ActOptions()): Int {
        val parsed = SafeJson.parseObjectOrNull(stepJson)
        val payloadTimeoutMs = parsed?.let { obj ->
            val topTimeout = SafeJson.longOrNull(obj["timeout_ms"]) ?: 0L
            val stepTimeout = SafeJson.objOrNull(obj["step"])?.let { SafeJson.longOrNull(it["timeout_ms"]) } ?: 0L
            maxOf(topTimeout, stepTimeout)
        } ?: 0L
        val effectiveMs = maxOf(options.timeoutMs, payloadTimeoutMs)
        return (effectiveMs + 3_000L).coerceIn(5_000L, 45_000L).toInt()
    }

    fun dispatchActJson(
        endpoint: EndpointConfig,
        stepJson: String,
        options: ActOptions = ActOptions()
    ): LoopbackHttpReply {
        val parsed = SafeJson.parseObjectOrNull(stepJson)
        val payload = when {
            parsed == null -> stepJson
            "step" in parsed || "element_id" in parsed || "ref" in parsed -> buildJsonObject {
                for ((k, v) in parsed) put(k, v)
                appendCommonActOptions(parsed.keys, options)
            }.toString()
            else -> buildJsonObject {
                put("step", parsed)
                appendCommonActOptions(emptySet(), options)
            }.toString()
        }
        val socketTimeout = computeActSocketTimeoutMs(stepJson, options)
        return execute(endpoint.port, "POST", "/v1/act", endpoint.token, payload, socketTimeoutMs = socketTimeout)
    }

    internal fun computeBatchSocketTimeoutMs(stepsJson: String, stepTimeoutMs: Long): Int {
        val count = SafeJson.parseArrayOrNull(stepsJson)?.size
            ?: SafeJson.arrayOrNull(SafeJson.parseObjectOrNull(stepsJson)?.get("steps"))?.size
        val baseMs = count?.times(stepTimeoutMs) ?: 5_000L
        return (baseMs + 3_000L).coerceIn(5_000L, 75_000L).toInt()
    }

    fun dispatchActBatchJson(
        endpoint: EndpointConfig,
        stepsJson: String,
        options: ActBatchOptions = ActBatchOptions()
    ): LoopbackHttpReply {
        val parsedArray = SafeJson.parseArrayOrNull(stepsJson)
        val parsedObj = if (parsedArray == null) SafeJson.parseObjectOrNull(stepsJson) else null
        val payload = when {
            parsedArray != null -> buildJsonObject {
                put("steps", parsedArray)
                put("stop_on_failure", options.stopOnFailure)
                put("settle_between_steps", options.settleBetweenSteps)
                appendCommonActOptions(emptySet(), options.act)
            }.toString()
            parsedObj != null -> buildJsonObject {
                for ((k, v) in parsedObj) put(k, v)
                putIfMissingBool(parsedObj.keys, "stop_on_failure", options.stopOnFailure)
                putIfMissingBool(parsedObj.keys, "settle_between_steps", options.settleBetweenSteps)
                appendCommonActOptions(parsedObj.keys, options.act)
            }.toString()
            else -> stepsJson
        }
        val socketTimeout = computeBatchSocketTimeoutMs(stepsJson, options.act.timeoutMs)
        return execute(endpoint.port, "POST", "/v1/act/batch", endpoint.token, payload, socketTimeoutMs = socketTimeout)
    }

    private fun JsonObjectBuilder.appendCommonActOptions(
        existingKeys: Set<String>,
        options: ActOptions
    ) {
        if ("timeout_ms" !in existingKeys) put("timeout_ms", options.timeoutMs.coerceIn(50L, 3_500L))
        if ("min_quiet_frames" !in existingKeys) put("min_quiet_frames", options.minQuietFrames.coerceIn(1, 5))
        options.minTouchTargetDp?.takeIf { it > 0 }?.let { putIfMissingInt(existingKeys, "min_touch", it) }
        if (options.diffOnly) putIfMissingBool(existingKeys, "diff_only", true)
        if (options.includeScreenshot) putIfMissingBool(existingKeys, "include_screenshot", true)
        if (options.includeEvents) putIfMissingBool(existingKeys, "include_events", true)
        appendCaptureOptionsIfMissing(existingKeys, options.scale, options.format, options.quality)
    }

    private fun JsonObjectBuilder.appendCaptureOptionsIfMissing(
        existingKeys: Set<String>,
        scale: Float?,
        format: String?,
        quality: Int?
    ) {
        scale?.takeIf { it.isFinite() && it in 0.25f..1.0f }?.let {
            if ("scale" !in existingKeys) put("scale", it)
        }
        format?.trim()?.lowercase()?.takeIf { it in setOf("png", "jpeg", "jpg", "webp") }?.let {
            if ("format" !in existingKeys) put("format", it)
        }
        quality?.takeIf { it in 10..100 }?.let { putIfMissingInt(existingKeys, "quality", it) }
    }

    private fun JsonObjectBuilder.putIfMissingInt(existingKeys: Set<String>, key: String, value: Int) {
        if (key !in existingKeys) put(key, value)
    }

    private fun JsonObjectBuilder.putIfMissingBool(existingKeys: Set<String>, key: String, value: Boolean) {
        if (key !in existingKeys) put(key, value)
    }

    fun fetchStatusJson(endpoint: EndpointConfig): LoopbackHttpReply =
        execute(endpoint.port, "GET", "/v1/status", endpoint.token, null)

    fun pushManifest(endpoint: EndpointConfig, manifestJson: String): LoopbackHttpReply =
        execute(endpoint.port, "POST", "/v1/manifest", endpoint.token, manifestJson)

    fun dispatchStepJson(endpoint: EndpointConfig, stepJson: String): LoopbackHttpReply =
        execute(endpoint.port, "POST", "/v1/step", endpoint.token, stepJson)

    fun dispatchSimplePlayback(endpoint: EndpointConfig, command: String): LoopbackHttpReply {
        val route = when (command.lowercase()) {
            "play", "pause", "stop", "next", "prev", "toggle" -> "/v1/playback/${command.lowercase()}"
            "clear-toggles", "clear_toggles" -> "/v1/clear-toggles"
            else -> return LoopbackHttpReply(400, "", "Unsupported command '$command'")
        }
        return execute(endpoint.port, "POST", route, endpoint.token, "")
    }

    fun dispatchOverlay(
        endpoint: EndpointConfig,
        type: String,
        enabled: Boolean,
        minTouchTargetDp: Int
    ): LoopbackHttpReply {
        val payload = buildJsonObject {
            when (type.lowercase()) {
                "bounds" -> put("bounds", enabled)
                "touch" -> put("touch", enabled)
                else -> {
                    put("bounds", enabled)
                    put("touch", enabled)
                }
            }
            if (minTouchTargetDp > 0) put("min_touch", minTouchTargetDp)
        }.toString()
        return execute(endpoint.port, "POST", "/v1/overlay", endpoint.token, payload)
    }

    fun dispatchPreset(endpoint: EndpointConfig, presetId: String, autoPlay: Boolean): LoopbackHttpReply {
        val payload = buildJsonObject {
            put("id", presetId)
            put("play", autoPlay)
        }.toString()
        return execute(endpoint.port, "POST", "/v1/preset", endpoint.token, payload)
    }

    fun dispatchDelay(endpoint: EndpointConfig, seconds: Int): LoopbackHttpReply {
        val payload = buildJsonObject { put("seconds", seconds) }.toString()
        return execute(endpoint.port, "POST", "/v1/delay", endpoint.token, payload)
    }

    fun dispatchScenario(endpoint: EndpointConfig, scenario: String?, reset: Boolean): LoopbackHttpReply {
        val payload = buildJsonObject {
            if (!scenario.isNullOrBlank()) put("scenario", scenario)
            put("reset", reset)
        }.toString()
        return execute(endpoint.port, "POST", "/v1/scenario", endpoint.token, payload)
    }

    fun dispatchStateToggle(
        endpoint: EndpointConfig,
        key: String?,
        value: String?,
        reset: Boolean
    ): LoopbackHttpReply {
        val payload = buildJsonObject {
            if (!key.isNullOrBlank()) put("key", key)
            if (value != null) put("value", value)
            put("reset", reset)
        }.toString()
        return execute(endpoint.port, "POST", "/v1/state-toggle", endpoint.token, payload)
    }

    fun fetchFaultsJson(endpoint: EndpointConfig): LoopbackHttpReply =
        execute(endpoint.port, "GET", "/v1/faults", endpoint.token, null)

    fun configureFaults(
        endpoint: EndpointConfig,
        clockOffsetMs: Long? = null,
        offlineMode: Boolean? = null,
        httpOverrides: JsonObject? = null,
        reset: Boolean = false,
        persist: Boolean? = null,
        consumeOnce: Boolean? = null
    ): LoopbackHttpReply {
        val payload = buildJsonObject {
            if (reset) put("reset", true)
            persist?.let { put("persist", it) }
            consumeOnce?.let { put("consume_once", it) }
            clockOffsetMs?.let { put("clock_offset_ms", it) }
            offlineMode?.let { put("offline_mode", it) }
            httpOverrides?.let { put("http_overrides", it) }
        }.toString()
        return execute(endpoint.port, "POST", "/v1/faults", endpoint.token, payload)
    }

    fun fetchDiagnosticsJson(endpoint: EndpointConfig): LoopbackHttpReply =
        execute(endpoint.port, "GET", "/v1/diagnostics", endpoint.token, null)

    fun fetchEventsJson(
        endpoint: EndpointConfig,
        sinceSeq: Long? = null,
        kind: String? = null,
        limit: Int? = null
    ): LoopbackHttpReply {
        val query = buildList {
            sinceSeq?.takeIf { it > 0L }?.let { add("since_seq=$it") }
            kind?.trim()?.takeIf { it.isNotEmpty() }?.let { add("kind=${it.lowercase()}") }
            limit?.takeIf { it > 0 }?.let { add("limit=$it") }
        }.joinToString("&")
        val path = if (query.isEmpty()) "/v1/events" else "/v1/events?$query"
        return execute(endpoint.port, "GET", path, endpoint.token, null)
    }

    fun clearEvents(endpoint: EndpointConfig): LoopbackHttpReply =
        execute(endpoint.port, "POST", "/v1/events/clear", endpoint.token, "")

    fun fetchEnvJson(endpoint: EndpointConfig): LoopbackHttpReply =
        execute(endpoint.port, "GET", "/v1/env", endpoint.token, null)

    fun configureEnv(
        endpoint: EndpointConfig,
        request: EnvConfigRequest = EnvConfigRequest()
    ): LoopbackHttpReply {
        val payload = buildJsonObject {
            if (request.reset) put("reset", true)
            request.fontScale?.let { put("font_scale", it) }
            request.darkMode?.let { put("dark_mode", it) }
            request.rtl?.let { put("rtl", it) }
            request.orientation?.takeIf { it.isNotBlank() }?.let { put("orientation", it) }
            if (request.recreate) put("recreate", true)
        }.toString()
        return execute(endpoint.port, "POST", "/v1/env", endpoint.token, payload)
    }
}
