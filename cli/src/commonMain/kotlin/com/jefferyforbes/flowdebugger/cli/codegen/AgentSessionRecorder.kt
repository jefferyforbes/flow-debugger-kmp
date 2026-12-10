package com.jefferyforbes.flowdebugger.cli.codegen

import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlinx.serialization.json.JsonObject

/**
 * In-memory recorder capturing autonomous MCP `fd_act` steps during an exploratory session
 * so verified flows can be graduated into Compose UI tests or hot-reloadable `flows.json`.
 */
object AgentSessionRecorder {

    private data class ResolvedRef(
        val tag: String?,
        val text: String?,
        val contentDesc: String?
    )

    private var recording: Boolean = false
    private val steps = mutableListOf<JourneyTestExporter.RecordedStep>()
    private val refIndex = mutableMapOf<String, ResolvedRef>()

    fun isRecording(): Boolean = recording

    fun start(clearExisting: Boolean = true) {
        if (clearExisting) steps.clear()
        recording = true
    }

    fun stop(): List<JourneyTestExporter.RecordedStep> {
        recording = false
        return steps.toList()
    }

    fun snapshot(): List<JourneyTestExporter.RecordedStep> = steps.toList()

    fun clear() {
        recording = false
        steps.clear()
        refIndex.clear()
    }

    /**
     * Indexes `ref -> durable selector` metadata from `/v1/screen` or `/v1/act` JSON payloads
     * so `fd_act(ref="e1")` calls graduate into valid test selectors.
     */
    fun indexScreenRefs(responseJson: String) {
        val root = SafeJson.parseObjectOrNull(responseJson) ?: return
        val screenObj = SafeJson.objOrNull(root["screen"]) ?: root
        val nodes = SafeJson.arrayOrNull(screenObj["elements"])
            ?: SafeJson.arrayOrNull(screenObj["nodes"])
            ?: return
        for (el in nodes) {
            val node = SafeJson.objOrNull(el) ?: continue
            parseNodeRef(node)?.let { (ref, resolved) -> refIndex[ref] = resolved }
        }
    }

    private fun parseNodeRef(node: JsonObject): Pair<String, ResolvedRef>? {
        val ref = nonBlankStr(node, "ref") ?: return null
        val selector = SafeJson.objOrNull(node["selector"])
        val tag = nonBlankStr(node, "test_tag")
            ?: nonBlankStr(selector, "test_tag")
            ?: nonBlankStr(node, "id")
        val text = nonBlankStr(node, "text") ?: nonBlankStr(selector, "text")
        val contentDesc = nonBlankStr(node, "content_desc") ?: nonBlankStr(selector, "content_desc")
        if (tag == null && text == null && contentDesc == null) return null
        return ref to ResolvedRef(tag = tag, text = text, contentDesc = contentDesc)
    }

    private fun nonBlankStr(obj: JsonObject?, key: String): String? =
        obj?.let { SafeJson.strOrNull(it[key]) }?.takeIf { it.isNotBlank() }

    fun recordBatchJson(stepsJson: String) {
        if (!recording) return
        val array = SafeJson.parseArrayOrNull(stepsJson)
            ?: SafeJson.arrayOrNull(SafeJson.parseObjectOrNull(stepsJson)?.get("steps"))
            ?: return
        for (el in array) {
            recordStepJson(el.toString())
        }
    }

    fun recordStepJson(stepJson: String) {
        if (!recording) return
        val obj = SafeJson.parseObjectOrNull(stepJson) ?: return
        val stepObj = SafeJson.objOrNull(obj["step"]) ?: obj
        val action = (SafeJson.strOrNull(stepObj["type"]) ?: SafeJson.strOrNull(stepObj["action"]) ?: "tap").lowercase()
        val selector = SafeJson.objOrNull(stepObj["selector"])
        val resolvedRef = nonBlankStr(stepObj, "ref")?.let { refIndex[it] }
        steps += JourneyTestExporter.RecordedStep(
            action = action,
            targetTag = resolveTag(stepObj, selector, resolvedRef),
            targetText = nonBlankStr(selector, "text") ?: resolvedRef?.text,
            targetContentDesc = nonBlankStr(selector, "content_desc") ?: resolvedRef?.contentDesc,
            inputText = SafeJson.strOrNull(stepObj["input_text"]),
            direction = SafeJson.strOrNull(stepObj["direction"]),
            expectedText = SafeJson.strOrNull(stepObj["expected_text"])
        )
    }

    private fun resolveTag(
        stepObj: JsonObject,
        selector: JsonObject?,
        resolvedRef: ResolvedRef?
    ): String? {
        val rawTarget = nonBlankStr(stepObj, "target")?.takeIf { it != "__back__" }
        return nonBlankStr(selector, "test_tag")
            ?: nonBlankStr(stepObj, "element_id")
            ?: rawTarget
            ?: resolvedRef?.tag
    }
}
