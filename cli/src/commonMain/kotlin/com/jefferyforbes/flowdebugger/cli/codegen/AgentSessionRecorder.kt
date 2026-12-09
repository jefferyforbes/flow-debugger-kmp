package com.jefferyforbes.flowdebugger.cli.codegen

import com.jefferyforbes.flowdebugger.cli.SafeJson

/**
 * In-memory recorder capturing autonomous MCP `fd_act` steps during an exploratory session
 * so verified flows can be graduated into Compose UI tests or hot-reloadable `flows.json`.
 */
object AgentSessionRecorder {

    private var recording: Boolean = false
    private val steps = mutableListOf<JourneyTestExporter.RecordedStep>()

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
    }

    fun recordStepJson(stepJson: String) {
        if (!recording) return
        val obj = SafeJson.parseObjectOrNull(stepJson) ?: return
        val stepObj = SafeJson.objOrNull(obj["step"]) ?: obj
        val action = (SafeJson.strOrNull(stepObj["type"]) ?: SafeJson.strOrNull(stepObj["action"]) ?: "tap").lowercase()
        val selector = SafeJson.objOrNull(stepObj["selector"])
        val tag = selector?.let { SafeJson.strOrNull(it["test_tag"]) }
            ?: SafeJson.strOrNull(stepObj["element_id"])
            ?: SafeJson.strOrNull(stepObj["target"])?.takeIf { it.isNotBlank() && it != "__back__" }
        val text = selector?.let { SafeJson.strOrNull(it["text"]) }
        val contentDesc = selector?.let { SafeJson.strOrNull(it["content_desc"]) }
        val inputText = SafeJson.strOrNull(stepObj["input_text"])
        val direction = SafeJson.strOrNull(stepObj["direction"])
        val expectedText = SafeJson.strOrNull(stepObj["expected_text"])
        steps += JourneyTestExporter.RecordedStep(
            action = action,
            targetTag = tag,
            targetText = text,
            targetContentDesc = contentDesc,
            inputText = inputText,
            direction = direction,
            expectedText = expectedText
        )
    }
}
