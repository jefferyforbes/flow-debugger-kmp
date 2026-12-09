package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.ios.IosSimctlClient
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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

    private val androidForwardCache = mutableMapOf<String, EndpointConfig>()

    internal fun clearAndroidForwardCache() {
        androidForwardCache.clear()
        val overrideDir = androidForwardCacheDirOverride
        if (!overrideDir.isNullOrBlank()) {
            for (file in CliRuntime.listRegularFiles(overrideDir)) {
                CliRuntime.removeFile(file)
            }
        }
    }

    fun resolveEndpoint(device: String? = null, targetPackage: String? = null): EndpointConfig? {
        resolveFromEnvironment()?.let { return it }
        resolveFromSimctlContainer(device, targetPackage)?.let { return it }
        resolveFromAdbForward(device, targetPackage)?.let { return it }
        return resolveFromDesktopInstances()
    }

    fun resolveAutoEndpoint(
        device: String? = null,
        targetPackage: String? = null,
        hasAdbDevice: () -> Boolean = { false }
    ): EndpointConfig? {
        resolveFromEnvironment()?.let { return it }
        resolveFromSimctlContainer(device, targetPackage)?.let { return it }
        if (!device.isNullOrBlank() || hasAdbDevice()) {
            return resolveFromAdbForward(device, targetPackage)
        }
        return resolveFromDesktopInstances()
    }

    internal fun resolveFromAdbForward(device: String?, targetPackage: String?): EndpointConfig? {
        val pkg = targetPackage?.takeIf { it.isNotBlank() } ?: return null
        val cacheKey = "${device.orEmpty()}|$pkg"
        androidForwardCache[cacheKey]?.let { cached ->
            if (isHealthy(cached)) return cached
            androidForwardCache.remove(cacheKey)
            deletePersistedAndroidForward(device, pkg)
            runAdbCommand(device, listOf("forward", "--remove", "tcp:${cached.port}"))
        }
        readPersistedAndroidForward(device, pkg)?.let { persisted ->
            if (isHealthy(persisted)) {
                androidForwardCache[cacheKey] = persisted
                return persisted
            }
            deletePersistedAndroidForward(device, pkg)
            runAdbCommand(device, listOf("forward", "--remove", "tcp:${persisted.port}"))
        }
        val (catCode, catOut) = runAdbCommand(
            device,
            listOf("shell", "run-as", pkg, "cat", "files/flow_debugger_devserver.json")
        )
        if (catCode != 0 || catOut.isBlank()) return null
        val obj = SafeJson.parseObjectOrNull(catOut.trim()) ?: return null
        val devicePort = SafeJson.intOrNull(obj["port"])?.takeIf { it > 0 } ?: return null
        val token = SafeJson.strOrNull(obj["token"]).orEmpty()
        val (fwdCode, fwdOut) = runAdbCommand(device, listOf("forward", "tcp:0", "tcp:$devicePort"))
        if (fwdCode != 0) return null
        val hostPort = fwdOut.trim().lineSequence().lastOrNull()?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val endpoint = EndpointConfig(port = hostPort, token = token, platform = "android")
        if (!isHealthy(endpoint)) {
            runAdbCommand(device, listOf("forward", "--remove", "tcp:$hostPort"))
            return null
        }
        androidForwardCache[cacheKey] = endpoint
        persistAndroidForward(device, pkg, endpoint)
        return endpoint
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
            CompareFiles.mkdirs(dir)
            val json = buildJsonObject {
                put("device", device.orEmpty())
                put("package", pkg)
                put("port", endpoint.port)
                put("token", endpoint.token)
                put("platform", endpoint.platform)
            }.toString()
            CompareFiles.write(path, json)
        }
    }

    private fun deletePersistedAndroidForward(device: String?, pkg: String) {
        val path = androidForwardCachePath(device, pkg) ?: return
        CliRuntime.removeFile(path)
    }

    private fun runAdbCommand(device: String?, args: List<String>): Pair<Int, String> {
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

    private fun resolveFromEnvironment(): EndpointConfig? {
        val envPort = CliRuntime.getenv("FLOW_DEBUGGER_DEVSERVER_PORT")?.trim()?.toIntOrNull() ?: return null
        if (envPort <= 0) return null
        val envToken = CliRuntime.getenv("FLOW_DEBUGGER_DEVSERVER_TOKEN")?.trim().orEmpty()
        return EndpointConfig(port = envPort, token = envToken)
    }

    private fun resolveFromSimctlContainer(device: String?, bundleId: String?): EndpointConfig? {
        if (bundleId.isNullOrBlank()) return null
        val container = IosSimctlClient.resolveDataContainer(device, bundleId) ?: return null
        val discoveryPath = "${container.trimEnd('/')}/Documents/flow_debugger_devserver.json"
        return parseEndpointFile(discoveryPath)
    }

    private fun resolveFromDesktopInstances(): EndpointConfig? {
        val home = CliRuntime.getenv("HOME")?.takeIf { it.isNotBlank() } ?: return null
        val dir = "${home.trimEnd('/')}/.flow-debugger/instances"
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
            null
        )
    }

    fun fetchScreenJson(
        endpoint: EndpointConfig,
        minTouchTargetDp: Int,
        interactiveOnly: Boolean = false,
        includeScreenshot: Boolean = false,
        scale: Float? = null,
        format: String? = null,
        quality: Int? = null
    ): LoopbackHttpReply {
        val query = buildList {
            add("min_touch=${minTouchTargetDp.coerceAtLeast(1)}")
            if (interactiveOnly) add("interactive_only=true")
            if (includeScreenshot) {
                add("include_screenshot=true")
                scale?.takeIf { it.isFinite() && it in 0.25f..1.0f }?.let { add("scale=$it") }
                format?.trim()?.lowercase()?.takeIf { it in setOf("png", "jpeg", "jpg", "webp") }?.let { add("format=$it") }
                quality?.takeIf { it in 10..100 }?.let { add("quality=$it") }
            }
        }.joinToString("&")
        return execute(endpoint.port, "GET", "/v1/screen?$query", endpoint.token, null)
    }

    fun waitForCondition(
        endpoint: EndpointConfig,
        text: String? = null,
        goneText: String? = null,
        testTag: String? = null,
        resourceId: String? = null,
        contentDesc: String? = null,
        activity: String? = null,
        exactText: Boolean = false,
        screenChanged: Boolean = false,
        sinceFingerprint: String? = null,
        settled: Boolean = false,
        timeoutMs: Long = 5_000L,
        pollIntervalMs: Long = 100L,
        minTouchTargetDp: Int = 48,
        interactiveOnly: Boolean = false,
        includeScreenshot: Boolean = false,
        scale: Float? = null,
        format: String? = null,
        quality: Int? = null
    ): LoopbackHttpReply {
        val clampedTimeout = timeoutMs.coerceIn(50L, 30_000L)
        val payload = buildJsonObject {
            text?.takeIf { it.isNotBlank() }?.let { put("text", it) }
            goneText?.takeIf { it.isNotBlank() }?.let { put("gone_text", it) }
            testTag?.takeIf { it.isNotBlank() }?.let { put("test_tag", it) }
            resourceId?.takeIf { it.isNotBlank() }?.let { put("resource_id", it) }
            contentDesc?.takeIf { it.isNotBlank() }?.let { put("content_desc", it) }
            activity?.takeIf { it.isNotBlank() }?.let { put("activity", it) }
            if (exactText) put("exact_text", true)
            if (screenChanged) put("screen_changed", true)
            sinceFingerprint?.takeIf { it.isNotBlank() }?.let { put("since_fingerprint", it) }
            if (settled) put("settled", true)
            put("timeout_ms", clampedTimeout)
            put("poll_interval_ms", pollIntervalMs.coerceIn(16L, 1_000L))
            put("min_touch", minTouchTargetDp.coerceAtLeast(1))
            if (interactiveOnly) put("interactive_only", true)
            if (includeScreenshot) {
                put("include_screenshot", true)
                scale?.takeIf { it.isFinite() && it in 0.25f..1.0f }?.let { put("scale", it) }
                format?.trim()?.lowercase()?.takeIf { it in setOf("png", "jpeg", "jpg", "webp") }?.let { put("format", it) }
                quality?.takeIf { it in 10..100 }?.let { put("quality", it) }
            }
        }.toString()
        val socketTimeout = (clampedTimeout + 3_000L).coerceIn(5_000L, 35_000L).toInt()
        return execute(endpoint.port, "POST", "/v1/wait", endpoint.token, payload, socketTimeoutMs = socketTimeout)
    }

    fun capturePng(
        endpoint: EndpointConfig,
        bounds: Boolean?,
        touch: Boolean?,
        keepOverlays: Boolean,
        minTouchTargetDp: Int,
        keepPullTab: Boolean,
        scale: Float? = null,
        format: String? = null,
        quality: Int? = null
    ): LoopbackHttpReply {
        val params = buildList {
            bounds?.let { add("bounds=$it") }
            touch?.let { add("touch=$it") }
            add("keep_overlays=$keepOverlays")
            add("keep_pull_tab=$keepPullTab")
            if (minTouchTargetDp > 0) add("min_touch=$minTouchTargetDp")
            scale?.takeIf { it.isFinite() && it in 0.25f..1.0f }?.let { add("scale=$it") }
            format?.trim()?.lowercase()?.takeIf { it in setOf("png", "jpeg", "jpg", "webp") }?.let { add("format=$it") }
            quality?.takeIf { it in 10..100 }?.let { add("quality=$it") }
        }.joinToString("&")
        return execute(endpoint.port, "GET", "/v1/capture?$params", endpoint.token, null)
    }

    fun dispatchActJson(
        endpoint: EndpointConfig,
        stepJson: String,
        timeoutMs: Long = 1_500L,
        minQuietFrames: Int = 2,
        minTouchTargetDp: Int? = null,
        diffOnly: Boolean = false,
        includeScreenshot: Boolean = false,
        scale: Float? = null,
        format: String? = null,
        quality: Int? = null,
        includeEvents: Boolean = false
    ): LoopbackHttpReply {
        val parsed = SafeJson.parseObjectOrNull(stepJson)
        val payload = when {
            parsed == null -> stepJson
            "step" in parsed || "element_id" in parsed || "ref" in parsed -> buildJsonObject {
                for ((k, v) in parsed) put(k, v)
                appendCommonActOptions(
                    existingKeys = parsed.keys,
                    timeoutMs = timeoutMs,
                    minQuietFrames = minQuietFrames,
                    minTouchTargetDp = minTouchTargetDp,
                    diffOnly = diffOnly,
                    includeScreenshot = includeScreenshot,
                    scale = scale,
                    format = format,
                    quality = quality,
                    includeEvents = includeEvents
                )
            }.toString()
            else -> buildJsonObject {
                put("step", parsed)
                appendCommonActOptions(
                    existingKeys = emptySet(),
                    timeoutMs = timeoutMs,
                    minQuietFrames = minQuietFrames,
                    minTouchTargetDp = minTouchTargetDp,
                    diffOnly = diffOnly,
                    includeScreenshot = includeScreenshot,
                    scale = scale,
                    format = format,
                    quality = quality,
                    includeEvents = includeEvents
                )
            }.toString()
        }
        return execute(endpoint.port, "POST", "/v1/act", endpoint.token, payload)
    }

    fun dispatchActBatchJson(
        endpoint: EndpointConfig,
        stepsJson: String,
        timeoutMs: Long = 1_500L,
        minQuietFrames: Int = 2,
        minTouchTargetDp: Int? = null,
        stopOnFailure: Boolean = true,
        settleBetweenSteps: Boolean = true,
        diffOnly: Boolean = false,
        includeScreenshot: Boolean = false,
        scale: Float? = null,
        format: String? = null,
        quality: Int? = null,
        includeEvents: Boolean = false
    ): LoopbackHttpReply {
        val parsedArray = SafeJson.parseArrayOrNull(stepsJson)
        val payload = if (parsedArray != null) {
            buildJsonObject {
                put("steps", parsedArray)
                put("stop_on_failure", stopOnFailure)
                put("settle_between_steps", settleBetweenSteps)
                appendCommonActOptions(
                    existingKeys = emptySet(),
                    timeoutMs = timeoutMs,
                    minQuietFrames = minQuietFrames,
                    minTouchTargetDp = minTouchTargetDp,
                    diffOnly = diffOnly,
                    includeScreenshot = includeScreenshot,
                    scale = scale,
                    format = format,
                    quality = quality,
                    includeEvents = includeEvents
                )
            }.toString()
        } else {
            stepsJson
        }
        val socketTimeout = (parsedArray?.size?.times(timeoutMs) ?: 5_000L).coerceIn(5_000L, 35_000L).toInt()
        return execute(endpoint.port, "POST", "/v1/act/batch", endpoint.token, payload, socketTimeoutMs = socketTimeout)
    }

    private fun JsonObjectBuilder.appendCommonActOptions(
        existingKeys: Set<String>,
        timeoutMs: Long,
        minQuietFrames: Int,
        minTouchTargetDp: Int?,
        diffOnly: Boolean,
        includeScreenshot: Boolean,
        scale: Float?,
        format: String?,
        quality: Int?,
        includeEvents: Boolean = false
    ) {
        if ("timeout_ms" !in existingKeys) put("timeout_ms", timeoutMs.coerceIn(50L, 3_500L))
        if ("min_quiet_frames" !in existingKeys) put("min_quiet_frames", minQuietFrames.coerceIn(1, 5))
        minTouchTargetDp?.takeIf { it > 0 }?.let { putIfMissingInt(existingKeys, "min_touch", it) }
        if (diffOnly) putIfMissingBool(existingKeys, "diff_only", true)
        if (includeScreenshot) putIfMissingBool(existingKeys, "include_screenshot", true)
        if (includeEvents) putIfMissingBool(existingKeys, "include_events", true)
        appendCaptureOptionsIfMissing(existingKeys, scale, format, quality)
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
        reset: Boolean = false
    ): LoopbackHttpReply {
        val payload = buildJsonObject {
            if (reset) put("reset", true)
            clockOffsetMs?.let { put("clock_offset_ms", it) }
            offlineMode?.let { put("offline_mode", it) }
            httpOverrides?.let { put("http_overrides", it) }
        }.toString()
        return execute(endpoint.port, "POST", "/v1/faults", endpoint.token, payload)
    }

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
        fontScale: Float? = null,
        darkMode: Boolean? = null,
        rtl: Boolean? = null,
        orientation: String? = null,
        recreate: Boolean = false,
        reset: Boolean = false
    ): LoopbackHttpReply {
        val payload = buildJsonObject {
            if (reset) put("reset", true)
            fontScale?.let { put("font_scale", it) }
            darkMode?.let { put("dark_mode", it) }
            rtl?.let { put("rtl", it) }
            orientation?.takeIf { it.isNotBlank() }?.let { put("orientation", it) }
            if (recreate) put("recreate", true)
        }.toString()
        return execute(endpoint.port, "POST", "/v1/env", endpoint.token, payload)
    }
}
