package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.crawl.CrawlElement
import com.jefferyforbes.flowdebugger.cli.crawl.SemanticCrawlActionRunner
import com.jefferyforbes.flowdebugger.cli.ios.IosSimctlClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Adapts [DevServerClient] loopback HTTP endpoints to [AdbRunner] and [SemanticCrawlActionRunner]
 * so [AutonomousCrawlerEngine] and compare drivers run uniformly against Desktop JVM and iOS Simulator DevServers.
 */
internal class DevServerAdbRunner(
    internal val endpoint: DevServerClient.EndpointConfig,
    private val simctlDevice: String? = null,
    private val useSimctlScreenshots: Boolean = false,
    private val hostAdbFallback: AdbRunner? = null
) : AdbRunner, SemanticCrawlActionRunner {

    @Volatile
    private var lastReply: LoopbackHttpReply? = null

    @Volatile
    private var lastPostActScreenJson: String? = null

    override fun run(args: List<String>): AdbResult {
        val cmd = args.firstOrNull() ?: return AdbResult(1, "Empty command")
        return when (cmd) {
            "shell" -> dispatchShell(args)
            "pull" -> dispatchPull(args)
            else -> AdbResult(0, "")
        }
    }

    private fun dispatchShell(args: List<String>): AdbResult {
        val sub = args.getOrNull(1) ?: return AdbResult(0, "")
        return when {
            sub == "am" && args.getOrNull(2) == "broadcast" && args.size >= 4 -> handleBroadcast(args)
            sub == "input" && args.size >= 3 && args[2].equals("swipe", ignoreCase = true) -> handleInput(args)
            hostAdbFallback != null && (sub in HOST_ADB_SUBCOMMANDS || sub == "input") -> hostAdbFallback.run(args)
            else -> AdbResult(0, "")
        }
    }

    private fun dispatchPull(args: List<String>): AdbResult {
        if (useSimctlScreenshots) {
            if (args.size < 3) return AdbResult(0, "")
            val (code, out) = IosSimctlClient.captureScreenshot(simctlDevice, args.last())
            return AdbResult(code, out)
        }
        return hostAdbFallback?.run(args) ?: AdbResult(0, "")
    }

    private fun handleBroadcast(args: List<String>): AdbResult {
        val action = readFlag(args, "-a")?.substringAfterLast('.')?.uppercase().orEmpty()
        return when (action) {
            "AUDIT", "AUDIT_LAYOUT" -> toBroadcastResult(
                DevServerClient.fetchAuditJson(endpoint, readFlag(args, "min_touch_target")?.toIntOrNull() ?: 48)
            )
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
        "STATE_TOGGLE" -> handleStateToggleBroadcast(args)
        "DISPATCH_STEP" ->
            toSimpleResult(DevServerClient.dispatchStepJson(endpoint, readFlag(args, "step") ?: ""))
        "ACTION" -> handleActionBroadcast(args)
        "SET_DELAY" ->
            toSimpleResult(DevServerClient.dispatchDelay(endpoint, readFlag(args, "delay")?.toIntOrNull() ?: 3))
        else -> AdbResult(0, "")
    }

    private fun handleStateToggleBroadcast(args: List<String>): AdbResult {
        val key = findFirstExtraKey(args)
        val value = key?.let { readFlag(args, it) }
        val reset = readFlag(args, "reset")?.lowercase() == "true"
        return toSimpleResult(DevServerClient.dispatchStateToggle(endpoint, key, value, reset))
    }

    private fun handleActionBroadcast(args: List<String>): AdbResult {
        val subAction = readFlag(args, "action")?.lowercase()
        if (subAction != "state_toggle") {
            val preset = readFlag(args, "preset") ?: return AdbResult(0, "")
            return toSimpleResult(DevServerClient.dispatchPreset(endpoint, preset, subAction == "play"))
        }
        val reset = readFlag(args, "reset")?.lowercase() == "true"
        val rawScenario = readFlag(args, "scenario") ?: return if (reset) {
            toSimpleResult(DevServerClient.dispatchStateToggle(endpoint, null, null, reset = true))
        } else {
            AdbResult(0, "")
        }
        val eqIdx = rawScenario.indexOf('=')
        return if (eqIdx <= 0) {
            toSimpleResult(DevServerClient.dispatchStateToggle(endpoint, rawScenario, null, reset = reset))
        } else {
            val toggleKey = rawScenario.substring(0, eqIdx)
            val toggleValue = rawScenario.substring(eqIdx + 1)
            toSimpleResult(DevServerClient.dispatchStateToggle(endpoint, toggleKey, toggleValue, reset = reset))
        }
    }

    private companion object {
        val HOST_ADB_SUBCOMMANDS = setOf("wm", "settings", "cmd", "monkey", "dumpsys", "logcat", "rm")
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

    override fun fetchAuditJson(minTouchTargetDp: Int): String? {
        lastPostActScreenJson = null
        val reply = DevServerClient.fetchAuditJson(endpoint, minTouchTargetDp)
        lastReply = reply
        return if (reply.statusCode in 200..299) reply.body else null
    }

    override fun executeCrawlAction(element: CrawlElement, inputValue: String?): AdbResult =
        executeCrawlActionInternal(element, inputValue, minTouchTargetDp = null)

    override fun executeCrawlAction(
        element: CrawlElement,
        inputValue: String?,
        minTouchTargetDp: Int
    ): AdbResult = executeCrawlActionInternal(element, inputValue, minTouchTargetDp)

    private fun executeCrawlActionInternal(
        element: CrawlElement,
        inputValue: String?,
        minTouchTargetDp: Int?
    ): AdbResult {
        lastPostActScreenJson = null
        val selector = buildSelectorForElement(element)
        val step = buildJsonObject {
            put("name", "Crawl_${element.id}")
            when {
                element.hasScrollBy -> {
                    put("type", "scroll")
                    put("direction", "down")
                }
                inputValue != null -> {
                    put("type", "input")
                    put("input_text", inputValue)
                }
                else -> put("type", "tap")
            }
            put("target", element.testTag ?: element.id)
            put("selector", selector)
        }.toString()
        val reply = DevServerClient.dispatchActJson(
            endpoint = endpoint,
            stepJson = step,
            options = DevServerClient.ActOptions(minTouchTargetDp = minTouchTargetDp)
        )
        lastReply = reply
        if (reply.statusCode in 200..299) {
            cachePostActionScreenIfSettled(reply.body, minTouchTargetDp)
        }
        return toSimpleResult(reply)
    }

    private fun cachePostActionScreenIfSettled(replyBody: String, expectedMinTouchTargetDp: Int?) {
        val obj = SafeJson.parseObjectOrNull(replyBody) ?: return
        if (SafeJson.boolOrNull(obj["dispatched"]) != true || SafeJson.boolOrNull(obj["settled"]) != true) return
        val screenObj = SafeJson.objOrNull(obj["screen"]) ?: return
        if (!matchesExpectedMinTouchTarget(screenObj, expectedMinTouchTargetDp)) return
        lastPostActScreenJson = screenObj.toString()
    }

    private fun matchesExpectedMinTouchTarget(screenObj: JsonObject, expectedMinTouchTargetDp: Int?): Boolean {
        if (expectedMinTouchTargetDp == null) return true
        val actualThreshold = SafeJson.intOrNull(screenObj["target_threshold_dp"])
        return if (actualThreshold != null) {
            actualThreshold == expectedMinTouchTargetDp
        } else {
            expectedMinTouchTargetDp == 48
        }
    }

    override fun consumePostActionSnapshotJson(): String? {
        val cached = lastPostActScreenJson
        lastPostActScreenJson = null
        return cached
    }

    override fun executeCrawlBacktrack(): AdbResult {
        lastPostActScreenJson = null
        val step = buildJsonObject {
            put("name", "CrawlBacktrack")
            put("type", "route")
            put("target", "__back__")
        }.toString()
        val reply = DevServerClient.dispatchActJson(endpoint, step)
        lastReply = reply
        return toSimpleResult(reply)
    }

    override fun lastHttpReply(): LoopbackHttpReply? = lastReply

    override fun fetchStatusJson(): String? {
        val reply = DevServerClient.fetchStatusJson(endpoint)
        return if (reply.statusCode in 200..299) reply.body else null
    }

    @OptIn(ExperimentalEncodingApi::class)
    override fun capturePngBytes(): ByteArray? {
        val reply = DevServerClient.capturePng(
            endpoint = endpoint,
            options = DevServerClient.CaptureOptions(
                bounds = null,
                touch = null,
                keepOverlays = false,
                minTouchTargetDp = 48,
                keepPullTab = false
            )
        )
        if (reply.statusCode !in 200..299) return null
        val obj = SafeJson.parseObjectOrNull(reply.body) ?: return null
        val base64 = SafeJson.strOrNull(obj["data"])?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { Base64.decode(base64) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun buildSelectorForElement(element: CrawlElement): JsonObject = buildJsonObject {
        val tag = element.testTag?.takeIf { it.isNotBlank() }
        val desc = element.contentDesc?.takeIf { it.isNotBlank() }
        val txt = element.text?.takeIf { it.isNotBlank() }
        when {
            tag != null -> put("test_tag", tag)
            desc != null -> put("content_desc", desc)
            txt != null -> put("text", txt)
            else -> put("test_tag", element.id)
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
