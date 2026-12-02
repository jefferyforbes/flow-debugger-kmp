package com.jefferyforbes.flowdebugger.cli.codegen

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

    fun exportComposeUiTest(
        testName: String,
        steps: List<RecordedStep>
    ): String = buildString {
        appendLine("import androidx.compose.ui.test.ExperimentalTestApi")
        appendLine("import androidx.compose.ui.test.onNodeWithTag")
        appendLine("import androidx.compose.ui.test.onNodeWithText")
        appendLine("import androidx.compose.ui.test.performClick")
        appendLine("import androidx.compose.ui.test.performTextInput")
        appendLine("import androidx.compose.ui.test.runComposeUiTest")
        appendLine("import kotlin.test.Test")
        appendLine()
        appendLine("@OptIn(ExperimentalTestApi::class)")
        appendLine("class ${testName}Test {")
        appendLine("    @Test")
        appendLine("    fun verifyJourney() = runComposeUiTest {")
        for (step in steps) {
            val selector = when {
                !step.targetTag.isNullOrBlank() -> "onNodeWithTag(\"${step.targetTag}\")"
                !step.targetText.isNullOrBlank() -> "onNodeWithText(\"${step.targetText}\")"
                else -> continue
            }
            when (step.action.lowercase()) {
                "click", "tap" -> appendLine("        $selector.performClick()")
                "input", "type" -> {
                    val text = step.inputText.orEmpty()
                    appendLine("        $selector.performTextInput(\"$text\")")
                }
            }
            appendLine("        waitForIdle()")
        }
        appendLine("    }")
        appendLine("}")
    }
}
