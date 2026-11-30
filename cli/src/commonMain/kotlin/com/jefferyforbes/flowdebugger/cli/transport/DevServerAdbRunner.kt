package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.ios.IosSimctlClient
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Adapts [DevServerClient] loopback HTTP endpoints to [AdbRunner] so [AutonomousCrawlerEngine]
 * and compare drivers run uniformly against Desktop JVM and iOS Simulator DevServers.
 */
internal class DevServerAdbRunner(
    private val endpoint: DevServerClient.EndpointConfig,
    private val simctlDevice: String? = null,
    private val useSimctlScreenshots: Boolean = false
) : AdbRunner {

    override fun run(args: List<String>): AdbResult {
        if (args.isEmpty()) return AdbResult(1, "Empty command")
        if (args.size >= 4 && args[0] == "shell" && args[1] == "am" && args[2] == "broadcast") {
            return handleBroadcast(args)
        }
        if (args.size >= 3 && args[0] == "shell" && args[1] == "input") {
            return handleInput(args)
        }
        if (args.size >= 3 && args[0] == "shell" && args[1] == "screencap" && useSimctlScreenshots) {
            return AdbResult(0, "")
        }
        if (args.size >= 3 && args[0] == "pull" && useSimctlScreenshots) {
            val outPath = args.last()
            val (code, out) = IosSimctlClient.captureScreenshot(simctlDevice, outPath)
            return AdbResult(code, out)
        }
        return AdbResult(0, "")
    }

    private fun handleBroadcast(args: List<String>): AdbResult {
        val action = readFlag(args, "-a")?.substringAfterLast('.')?.uppercase().orEmpty()
        return when (action) {
            "AUDIT" -> toBroadcastResult(DevServerClient.fetchAuditJson(endpoint, readFlag(args, "min_touch_target")?.toIntOrNull() ?: 48))
            "STATUS" -> toBroadcastResult(DevServerClient.fetchStatusJson(endpoint))
            in PLAYBACK_ACTION_SLUGS -> toSimpleResult(
                DevServerClient.dispatchSimplePlayback(endpoint, PLAYBACK_ACTION_SLUGS.getValue(action))
            )
            else -> handleConfigBroadcast(action, args)
        }
    }

    private fun handleConfigBroadcast(action: String, args: List<String>): AdbResult = when (action) {
        "LAYOUT_BOUNDS_ON", "LAYOUT_BOUNDS_OFF" ->
            toSimpleResult(DevServerClient.dispatchOverlay(endpoint, "bounds", action.endsWith("_ON"), 0))
        "TOUCH_BOUNDS_ON", "TOUCH_BOUNDS_OFF" ->
            toSimpleResult(DevServerClient.dispatchOverlay(endpoint, "touch", action.endsWith("_ON"), readFlag(args, "min_touch_target")?.toIntOrNull() ?: 0))
        "SCENARIO" ->
            toSimpleResult(DevServerClient.dispatchScenario(endpoint, readFlag(args, "scenario"), readFlag(args, "reset")?.lowercase() == "true"))
        "STATE_TOGGLE" -> {
            val key = findFirstExtraKey(args)
            toSimpleResult(DevServerClient.dispatchStateToggle(endpoint, key, key?.let { readFlag(args, it) }, readFlag(args, "reset")?.lowercase() == "true"))
        }
        "DISPATCH_STEP" ->
            toSimpleResult(DevServerClient.dispatchStepJson(endpoint, readFlag(args, "step") ?: ""))
        "ACTION" -> {
            val preset = readFlag(args, "preset") ?: return AdbResult(0, "")
            toSimpleResult(DevServerClient.dispatchPreset(endpoint, preset, readFlag(args, "action")?.lowercase() == "play"))
        }
        "SET_DELAY" ->
            toSimpleResult(DevServerClient.dispatchDelay(endpoint, readFlag(args, "delay")?.toIntOrNull() ?: 3))
        else -> AdbResult(0, "")
    }

    private companion object {
        val PLAYBACK_ACTION_SLUGS = mapOf(
            "PLAY" to "play",
            "PAUSE" to "pause",
            "STOP" to "stop",
            "STEP_NEXT" to "next",
            "STEP_PREV" to "prev",
            "TOGGLE" to "toggle",
            "CLEAR_TOGGLES" to "clear_toggles"
        )
    }

    private fun handleInput(args: List<String>): AdbResult {
        val kind = args.getOrNull(2)?.lowercase().orEmpty()
        return when (kind) {
            "swipe" -> {
                val y1 = args.getOrNull(4)?.toIntOrNull() ?: 0
                val y2 = args.getOrNull(6)?.toIntOrNull() ?: 0
                val dir = if (y2 > y1) "up" else "down"
                val step = buildJsonObject {
                    put("name", "CrawlScroll")
                    put("type", "scroll")
                    put("direction", dir)
                }.toString()
                toSimpleResult(DevServerClient.dispatchStepJson(endpoint, step))
            }
            "tap" -> AdbResult(0, "")
            "keyevent" -> AdbResult(0, "")
            else -> AdbResult(0, "")
        }
    }

    private fun toBroadcastResult(reply: LoopbackHttpReply): AdbResult {
        if (reply.statusCode !in 200..299) {
            return AdbResult(1, reply.error ?: reply.body)
        }
        val cleanObj = SafeJson.parseObjectOrNull(reply.body)
        val payload = cleanObj?.toString() ?: reply.body.trim()
        return AdbResult(0, "Broadcasting: Intent {}\nBroadcast completed: result=-1, data=\"$payload\"")
    }

    private fun toSimpleResult(reply: LoopbackHttpReply): AdbResult =
        if (reply.statusCode in 200..299) AdbResult(0, reply.body) else AdbResult(1, reply.error ?: reply.body)

    private fun readFlag(args: List<String>, name: String): String? {
        for (i in 0 until args.size - 1) {
            if (args[i] == name) return args[i + 1]
        }
        return null
    }

    private fun findFirstExtraKey(args: List<String>): String? {
        for (i in 0 until args.size - 2) {
            val flag = args[i]
            if ((flag == "--es" || flag == "--ez" || flag == "--ei") && args[i + 1] != "reset") {
                return args[i + 1]
            }
        }
        return null
    }
}
