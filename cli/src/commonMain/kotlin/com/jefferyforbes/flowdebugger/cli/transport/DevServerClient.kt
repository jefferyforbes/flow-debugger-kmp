package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.ios.IosSimctlClient
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import kotlinx.serialization.json.JsonObject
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

    fun resolveEndpoint(device: String? = null, targetPackage: String? = null): EndpointConfig? {
        resolveFromEnvironment()?.let { return it }
        resolveFromSimctlContainer(device, targetPackage)?.let { return it }
        return resolveFromDesktopInstances()
    }

    fun resolveAutoEndpoint(
        device: String? = null,
        targetPackage: String? = null,
        hasAdbDevice: () -> Boolean = { false }
    ): EndpointConfig? {
        resolveFromEnvironment()?.let { return it }
        resolveFromSimctlContainer(device, targetPackage)?.let { return it }
        if (!device.isNullOrBlank() || hasAdbDevice()) return null
        return resolveFromDesktopInstances()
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
        body: String?
    ): LoopbackHttpReply {
        val override = requestOverride
        return override?.invoke(port, method, path, token, body)
            ?: LoopbackSocketClient.request(port, method, path, token, body)
    }

    fun fetchAuditJson(endpoint: EndpointConfig, minTouchTargetDp: Int): LoopbackHttpReply =
        execute(endpoint.port, "GET", "/v1/audit?min_touch=${minTouchTargetDp.coerceAtLeast(1)}", endpoint.token, null)

    fun fetchScreenJson(endpoint: EndpointConfig, minTouchTargetDp: Int): LoopbackHttpReply =
        execute(endpoint.port, "GET", "/v1/screen?min_touch=${minTouchTargetDp.coerceAtLeast(1)}", endpoint.token, null)

    fun capturePng(
        endpoint: EndpointConfig,
        bounds: Boolean?,
        touch: Boolean?,
        keepOverlays: Boolean,
        minTouchTargetDp: Int,
        keepPullTab: Boolean
    ): LoopbackHttpReply {
        val params = buildList {
            bounds?.let { add("bounds=$it") }
            touch?.let { add("touch=$it") }
            add("keep_overlays=$keepOverlays")
            add("keep_pull_tab=$keepPullTab")
            if (minTouchTargetDp > 0) add("min_touch=$minTouchTargetDp")
        }.joinToString("&")
        return execute(endpoint.port, "GET", "/v1/capture?$params", endpoint.token, null)
    }

    fun dispatchActJson(
        endpoint: EndpointConfig,
        stepJson: String,
        timeoutMs: Long = 1_500L,
        minQuietFrames: Int = 2,
        minTouchTargetDp: Int? = null
    ): LoopbackHttpReply {
        val parsed = SafeJson.parseObjectOrNull(stepJson)
        val payload = if (parsed != null && "step" in parsed) {
            stepJson
        } else if (parsed != null) {
            buildJsonObject {
                put("step", parsed)
                put("timeout_ms", timeoutMs.coerceIn(50L, 3_500L))
                put("min_quiet_frames", minQuietFrames.coerceIn(1, 5))
                if (minTouchTargetDp != null && minTouchTargetDp > 0) {
                    put("min_touch", minTouchTargetDp)
                }
            }.toString()
        } else {
            stepJson
        }
        return execute(endpoint.port, "POST", "/v1/act", endpoint.token, payload)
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
}
