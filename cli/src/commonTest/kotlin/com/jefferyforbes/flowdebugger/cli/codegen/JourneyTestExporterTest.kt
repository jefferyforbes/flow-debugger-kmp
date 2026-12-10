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

    @Test
    fun `exports scroll assert and manifest JSON into compilable ComposeUiTest`() {
        val manifest = """
            {
              "version": 1,
              "app_id": "com.example.shop",
              "flows": [{
                "id": "repro_1",
                "name": "Repro",
                "steps": [
                  {"name":"s1","type":"scroll","target":"list_root","selector":{"test_tag":"list_root"},"direction":"down"},
                  {"name":"s2","type":"tap","target":"btn_buy","selector":{"test_tag":"btn_buy"}},
                  {"name":"s3","type":"assert","target":"Done","selector":{"text":"Order \"Confirmed\""}}
                ]
              }]
            }
        """.trimIndent()
        val code = JourneyTestExporter.exportFromFlowManifest("repro_1", manifest)
        assertTrue(code.contains("class repro_1Test"))
        assertTrue(code.contains("""onNodeWithTag("list_root").performScrollTo()"""))
        assertTrue(code.contains("""onNodeWithTag("btn_buy").performClick()"""))
        assertTrue(code.contains("""onNodeWithText("Order \"Confirmed\"").assertIsDisplayed()"""))
    }

    @Test
    fun `escapes newlines carriage returns and tabs in exported Kotlin string literals`() {
        val code = JourneyTestExporter.exportComposeUiTest(
            testName = "MultilineInput",
            steps = listOf(
                JourneyTestExporter.RecordedStep(
                    action = "input",
                    targetTag = "notes_field",
                    inputText = "Line 1\nLine 2\r\tTabbed"
                )
            )
        )
        assertTrue(code.contains("""performTextInput("Line 1\nLine 2\r\tTabbed")"""))
    }
}
