package com.jefferyforbes.flowdebugger.cli.codegen

import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Exports recorded autonomous journey steps into compilable `commonTest`
 * `ComposeUiTest` Kotlin regression tests or hot-reloadable `FlowManifest` JSON.
 */
object JourneyTestExporter {

    data class RecordedStep(
        val action: String,
        val targetTag: String? = null,
        val targetText: String? = null,
        val inputText: String? = null,
        val targetContentDesc: String? = null,
        val direction: String? = null,
        val expectedText: String? = null
    )

    fun fromManifestJson(manifestJson: String): List<RecordedStep> {
        val root = SafeJson.parseObjectOrNull(manifestJson) ?: return emptyList()
        val firstFlow = SafeJson.arrayOrNull(root["flows"])?.firstOrNull()?.let { SafeJson.objOrNull(it) }
            ?: return emptyList()
        val steps = SafeJson.arrayOrNull(firstFlow["steps"]) ?: return emptyList()
        return steps.mapNotNull { stepEl ->
            val obj = SafeJson.objOrNull(stepEl) ?: return@mapNotNull null
            val type = SafeJson.strOrNull(obj["type"])?.lowercase() ?: "tap"
            val selector = SafeJson.objOrNull(obj["selector"])
            val selectorTag = selector?.let { SafeJson.strOrNull(it["test_tag"]) }
            val text = selector?.let { SafeJson.strOrNull(it["text"]) }
            val contentDesc = selector?.let { SafeJson.strOrNull(it["content_desc"]) }
            val tag = selectorTag ?: if (text == null && contentDesc == null) {
                SafeJson.strOrNull(obj["target"])?.takeIf { it != "__back__" }
            } else {
                null
            }
            RecordedStep(
                action = type,
                targetTag = tag,
                targetText = text,
                inputText = SafeJson.strOrNull(obj["input_text"]),
                targetContentDesc = contentDesc,
                direction = SafeJson.strOrNull(obj["direction"]),
                expectedText = SafeJson.strOrNull(obj["expected_text"])
            )
        }
    }

    fun exportFromFlowManifest(testName: String, manifestJson: String): String =
        exportComposeUiTest(testName, fromManifestJson(manifestJson))

    fun exportFlowManifest(flowId: String, steps: List<RecordedStep>, appId: String = "com.example.app"): String =
        buildJsonObject {
            put("version", 2)
            put("app_id", appId)
            put("flows", buildJsonArray {
                add(buildJsonObject {
                    put("id", flowId)
                    put("name", flowId)
                    put("steps", buildJsonArray {
                        steps.forEachIndexed { idx, step ->
                            add(buildJsonObject {
                                put("name", "${step.action}_$idx")
                                put("type", step.action.lowercase())
                                step.targetTag?.let { put("target", it) }
                                val hasSel = step.targetTag != null || step.targetText != null || step.targetContentDesc != null
                                if (hasSel) {
                                    put("selector", buildJsonObject {
                                        step.targetTag?.let { put("test_tag", it) }
                                        step.targetText?.let { put("text", it) }
                                        step.targetContentDesc?.let { put("content_desc", it) }
                                    })
                                }
                                step.inputText?.let { put("input_text", it) }
                                step.direction?.let { put("direction", it) }
                                step.expectedText?.let { put("expected_text", it) }
                            })
                        }
                    })
                })
            })
        }.toString()

    fun exportComposeUiTest(
        testName: String,
        steps: List<RecordedStep>
    ): String = buildString {
        appendLine("import androidx.compose.ui.test.ExperimentalTestApi")
        appendLine("import androidx.compose.ui.test.assertIsDisplayed")
        appendLine("import androidx.compose.ui.test.assertTextContains")
        appendLine("import androidx.compose.ui.test.longClick")
        appendLine("import androidx.compose.ui.test.onNodeWithContentDescription")
        appendLine("import androidx.compose.ui.test.onNodeWithTag")
        appendLine("import androidx.compose.ui.test.onNodeWithText")
        appendLine("import androidx.compose.ui.test.performClick")
        appendLine("import androidx.compose.ui.test.performScrollTo")
        appendLine("import androidx.compose.ui.test.performTextInput")
        appendLine("import androidx.compose.ui.test.performTouchInput")
        appendLine("import androidx.compose.ui.test.runComposeUiTest")
        appendLine("import androidx.compose.ui.test.swipeDown")
        appendLine("import androidx.compose.ui.test.swipeLeft")
        appendLine("import androidx.compose.ui.test.swipeRight")
        appendLine("import androidx.compose.ui.test.swipeUp")
        appendLine("import kotlin.test.Test")
        appendLine()
        appendLine("@OptIn(ExperimentalTestApi::class)")
        appendLine("class ${sanitizeClassName(testName)}Test {")
        appendLine("    @Test")
        appendLine("    fun verifyJourney() = runComposeUiTest {")
        for (step in steps) {
            appendStepStatement(step)
        }
        appendLine("    }")
        appendLine("}")
    }

    private fun StringBuilder.appendStepStatement(step: RecordedStep) {
        val action = step.action.lowercase()
        if (action == "back") {
            appendLine("        // System back navigation")
            appendLine("        waitForIdle()")
            return
        }
        val selector = resolveSelectorExpr(step) ?: return
        when (action) {
            "click", "tap" -> appendLine("        $selector.performClick()")
            "long_press", "long-press" -> appendLine("        $selector.performTouchInput { longClick() }")
            "input", "type" -> appendLine("        $selector.performTextInput(\"${escapeKotlinString(step.inputText.orEmpty())}\")")
            "scroll" -> appendLine("        $selector.performScrollTo()")
            "swipe" -> appendLine("        $selector.performTouchInput { ${swipeHelperFor(step.direction)} }")
            "assert", "wait_for" -> {
                appendLine("        $selector.assertIsDisplayed()")
                step.expectedText?.takeIf { it.isNotBlank() }?.let { expected ->
                    appendLine("        $selector.assertTextContains(\"${escapeKotlinString(expected)}\", substring = true)")
                }
            }
            else -> return
        }
        appendLine("        waitForIdle()")
    }

    private fun resolveSelectorExpr(step: RecordedStep): String? = when {
        !step.targetTag.isNullOrBlank() -> "onNodeWithTag(\"${escapeKotlinString(step.targetTag)}\")"
        !step.targetContentDesc.isNullOrBlank() -> "onNodeWithContentDescription(\"${escapeKotlinString(step.targetContentDesc)}\")"
        !step.targetText.isNullOrBlank() -> "onNodeWithText(\"${escapeKotlinString(step.targetText)}\")"
        else -> null
    }

    private fun swipeHelperFor(direction: String?): String = when (direction?.trim()?.lowercase()) {
        "left" -> "swipeLeft()"
        "right" -> "swipeRight()"
        "down" -> "swipeDown()"
        else -> "swipeUp()"
    }

    private fun sanitizeClassName(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9_]"), "_").trim('_')
        return if (cleaned.isEmpty() || cleaned.first().isDigit()) "Journey$cleaned" else cleaned
    }

    private fun escapeKotlinString(raw: String): String = raw
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("$", "\\$")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
}
