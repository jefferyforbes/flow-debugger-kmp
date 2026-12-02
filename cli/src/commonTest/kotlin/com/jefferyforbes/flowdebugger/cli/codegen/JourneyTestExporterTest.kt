package com.jefferyforbes.flowdebugger.cli.codegen

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JourneyTestExporterTest {

    @Test
    fun `exports click tap input and type steps with waitForIdle`() {
        val code = JourneyTestExporter.exportComposeUiTest(
            testName = "CheckoutFlow",
            steps = listOf(
                JourneyTestExporter.RecordedStep(action = "click", targetTag = "cart_button"),
                JourneyTestExporter.RecordedStep(action = "tap", targetText = "Proceed"),
                JourneyTestExporter.RecordedStep(action = "input", targetTag = "promo_field", inputText = "SAVE10"),
                JourneyTestExporter.RecordedStep(action = "type", targetText = "Email", inputText = "a@b.com"),
                JourneyTestExporter.RecordedStep(action = "click", targetTag = null, targetText = null)
            )
        )

        assertTrue(code.contains("class CheckoutFlowTest"))
        assertTrue(code.contains("""onNodeWithTag("cart_button").performClick()"""))
        assertTrue(code.contains("""onNodeWithText("Proceed").performClick()"""))
        assertTrue(code.contains("""onNodeWithTag("promo_field").performTextInput("SAVE10")"""))
        assertTrue(code.contains("""onNodeWithText("Email").performTextInput("a@b.com")"""))
        assertTrue(code.contains("waitForIdle()"))
    }

    @Test
    fun `handles empty step list cleanly`() {
        val code = JourneyTestExporter.exportComposeUiTest("Empty", emptyList())
        assertTrue(code.contains("class EmptyTest"))
        assertFalse(code.contains("performClick()"))
    }
}
