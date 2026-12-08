package com.jefferyforbes.flowdebugger.cli.codegen

import com.jefferyforbes.flowdebugger.cli.SafeJson

/**
 * Exports recorded autonomous journey steps into compilable `commonTest`
 * `ComposeUiTest` Kotlin regression tests.
 */
object JourneyTestExporter {

    data class RecordedStep(
        val action: String,
        val targetTag: String? = null,
        val targetText: String? = null,
        val inputText: String? = null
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
            val text = selector?.let { SafeJson.strOrNull(it["text"]) ?: SafeJson.strOrNull(it["content_desc"]) }
            val tag = selectorTag ?: if (text == null) {
                SafeJson.strOrNull(obj["target"])?.takeIf { it != "__back__" }
            } else {
                null
            }
            val input = SafeJson.strOrNull(obj["input_text"])
            RecordedStep(action = type, targetTag = tag, targetText = text, inputText = input)
        }
    }

    fun exportFromFlowManifest(testName: String, manifestJson: String): String =
        exportComposeUiTest(testName, fromManifestJson(manifestJson))

    fun exportComposeUiTest(
        testName: String,
        steps: List<RecordedStep>
    ): String = buildString {
        appendLine("import androidx.compose.ui.test.ExperimentalTestApi")
        appendLine("import androidx.compose.ui.test.assertIsDisplayed")
        appendLine("import androidx.compose.ui.test.onNodeWithTag")
        appendLine("import androidx.compose.ui.test.onNodeWithText")
        appendLine("import androidx.compose.ui.test.performClick")
        appendLine("import androidx.compose.ui.test.performScrollTo")
        appendLine("import androidx.compose.ui.test.performTextInput")
        appendLine("import androidx.compose.ui.test.runComposeUiTest")
        appendLine("import kotlin.test.Test")
        appendLine()
        appendLine("@OptIn(ExperimentalTestApi::class)")
        appendLine("class ${sanitizeClassName(testName)}Test {")
        appendLine("    @Test")
        appendLine("    fun verifyJourney() = runComposeUiTest {")
        for (step in steps) {
            val selector = when {
                !step.targetTag.isNullOrBlank() -> "onNodeWithTag(\"${escapeKotlinString(step.targetTag)}\")"
                !step.targetText.isNullOrBlank() -> "onNodeWithText(\"${escapeKotlinString(step.targetText)}\")"
                else -> continue
            }
            when (step.action.lowercase()) {
                "click", "tap" -> appendLine("        $selector.performClick()")
                "input", "type" -> {
                    val text = escapeKotlinString(step.inputText.orEmpty())
                    appendLine("        $selector.performTextInput(\"$text\")")
                }
                "scroll" -> appendLine("        $selector.performScrollTo()")
                "assert", "wait_for" -> appendLine("        $selector.assertIsDisplayed()")
            }
            appendLine("        waitForIdle()")
        }
        appendLine("    }")
        appendLine("}")
    }

    private fun sanitizeClassName(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9_]"), "_").trim('_')
        return if (cleaned.isEmpty() || cleaned.first().isDigit()) "Journey$cleaned" else cleaned
    }

    private fun escapeKotlinString(raw: String): String =
        raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
}
