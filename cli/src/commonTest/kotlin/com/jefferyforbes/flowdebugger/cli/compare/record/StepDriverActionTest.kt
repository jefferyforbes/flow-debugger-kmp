package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.compare.model.CompareSpec
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StepDriverActionTest {

    @AfterTest
    fun tearDown() {
        CliRuntime.processExecutorOverride = null
        CliRuntime.sleeperOverride = null
    }

    @Test
    fun `goTo executes tap step after stability reprobe and fails on occluded dialog overlay`() {
        CliRuntime.sleeperOverride = {}
        val commands = mutableListOf<List<String>>()
        val unoccludedAudit = """
            {
              "activity": "CheckoutActivity",
              "density": 2.0,
              "screen_width_dp": 400,
              "screen_height_dp": 800,
              "touch_target_violations_count": 0,
              "total_interactive_elements": 1,
              "total_views_inspected": 1,
              "views": [
                {
                  "id": "pay_btn",
                  "class": "ComposeSemanticsNode(Button)",
                  "bounds_dp": {"left": 100, "top": 200, "right": 300, "bottom": 250, "width": 200, "height": 50},
                  "padding_dp": {"left": 0, "top": 0, "right": 0, "bottom": 0},
                  "test_tag": "pay_btn",
                  "window_layer": "primary"
                }
              ]
            }
        """.trimIndent()
        var returnOccluded = false
        val occludedAudit = """
            {
              "activity": "CheckoutActivity",
              "density": 2.0,
              "screen_width_dp": 400,
              "screen_height_dp": 800,
              "touch_target_violations_count": 0,
              "total_interactive_elements": 1,
              "total_views_inspected": 2,
              "views": [
                {
                  "id": "pay_btn",
                  "class": "ComposeSemanticsNode(Button)",
                  "bounds_dp": {"left": 100, "top": 200, "right": 300, "bottom": 250, "width": 200, "height": 50},
                  "padding_dp": {"left": 0, "top": 0, "right": 0, "bottom": 0},
                  "test_tag": "pay_btn",
                  "window_layer": "primary"
                },
                {
                  "id": "blocking_modal",
                  "class": "FrameLayout",
                  "bounds_dp": {"left": 50, "top": 100, "right": 350, "bottom": 400, "width": 300, "height": 300},
                  "padding_dp": {"left": 0, "top": 0, "right": 0, "bottom": 0},
                  "window_layer": "dialog"
                }
              ]
            }
        """.trimIndent()

        val exec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                commands += argv
                when {
                    argv.contains("-a") && argv.contains("com.jefferyforbes.flowdebugger.AUDIT_LAYOUT") -> {
                        val payload = if (returnOccluded) occludedAudit else unoccludedAudit
                        val singleLine = payload.lines().joinToString("") { it.trim() }
                        0 to "Broadcasting: Intent\nBroadcast completed: result=1, data=\"$singleLine\""
                    }
                    else -> 0 to ""
                }
            }
        )
        val rawSpec = SafeJson.parseObjectOrNull(
            """
            {
              "package": "com.example.app",
              "steps": [
                {"name": "start", "type": "activity", "target": "CheckoutActivity"},
                {"name": "tap_pay", "type": "tap", "selector": {"test_tag": "pay_btn"}}
              ]
            }
            """.trimIndent()
        )!!
        val spec = CompareSpec(rawSpec, "/tmp/out", "com.example.app", "CheckoutActivity", 2, 1.0, null, null, null, false, null, null, null, "stills")
        val driver = StepDriver(spec, Adb(null, exec), "baseline", exec)

        driver.goTo(1)
        assertTrue(commands.any { it.takeLast(5) == listOf("shell", "input", "tap", "400", "450") })
        assertFalse(commands.any { it.contains("logcat") && it.contains("-c") })

        returnOccluded = true
        val failure = assertFailsWith<JourneyStepFailure> { driver.goTo(1) }
        assertEquals(JourneyStepFailure.FailureKind.OCCLUDED, failure.kind)
    }

    @Test
    fun `input step enforces requireExactUnicode and assert verifies expectedText`() {
        CliRuntime.sleeperOverride = {}
        val commands = mutableListOf<List<String>>()
        val auditJson = """
            {"activity":"FormActivity","density":1.0,"screen_width_dp":400,"screen_height_dp":800,"touch_target_violations_count":0,"total_interactive_elements":1,"total_views_inspected":1,"views":[{"id":"email_field","class":"EditText","bounds_dp":{"left":20,"top":100,"right":320,"bottom":150,"width":300,"height":50},"padding_dp":{"left":0,"top":0,"right":0,"bottom":0},"text":"Café Order","window_layer":"primary"}]}
        """.trimIndent()
        val exec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                commands += argv
                when {
                    argv.contains("com.jefferyforbes.flowdebugger.AUDIT_LAYOUT") ->
                        0 to "Broadcast completed: result=1, data=\"$auditJson\""
                    argv.contains("ime") && argv.contains("list") ->
                        0 to "com.google.android.inputmethod.latin/.LatinIME\n"
                    else -> 0 to ""
                }
            }
        )
        val rawSpec = SafeJson.parseObjectOrNull(
            """
            {
              "package": "com.example.app",
              "steps": [
                {"name": "s0", "type": "activity", "target": "FormActivity"},
                {"name": "enter_cafe_strict", "type": "input", "selector": {"resource_id": "email_field"}, "input_text": "Café", "require_exact_unicode": true},
                {"name": "enter_cafe_fallback", "type": "input", "selector": {"resource_id": "email_field"}, "input_text": "Café", "require_exact_unicode": false},
                {"name": "check_title", "type": "assert", "selector": {"resource_id": "email_field"}, "expected_text": "Café Order"}
              ]
            }
            """.trimIndent()
        )!!
        val spec = CompareSpec(rawSpec, "/tmp/out", "com.example.app", "FormActivity", 4, 1.0, null, null, null, false, null, null, null, "stills")
        val driver = StepDriver(spec, Adb(null, exec), "baseline", exec)

        val strictFail = assertFailsWith<JourneyStepFailure> { driver.goTo(1) }
        assertEquals(JourneyStepFailure.FailureKind.INPUT_REJECTED, strictFail.kind)

        driver.goTo(2)
        assertTrue(commands.any { it.contains("Cafe") })

        driver.goTo(3)

        val occludedAssert = assertFailsWith<JourneyStepFailure> {
            val blockedDriver = StepDriver(
                CompareSpec(
                    SafeJson.parseObjectOrNull(
                        """{"package":"com.example.app","steps":[{"name":"a","type":"assert","selector":null,"target":"email_field"}]}"""
                    )!!,
                    "/tmp/out", "com.example.app", "FormActivity", 1, 1.0, null, null, null, false, null, null, null, "stills"
                ),
                Adb(null, FakeProcessExecutor(onCapture = { argv, _ ->
                    if (argv.contains("com.jefferyforbes.flowdebugger.AUDIT_LAYOUT")) {
                        0 to """Broadcast completed: result=1, data="{"activity":"FormActivity","density":1.0,"screen_width_dp":400,"screen_height_dp":800,"views":[{"id":"email_field","class":"EditText","bounds_dp":{"left":20,"top":100,"right":320,"bottom":150,"width":300,"height":50},"window_layer":"primary"},{"id":"modal","class":"FrameLayout","bounds_dp":{"left":0,"top":0,"right":400,"bottom":800,"width":400,"height":800},"window_layer":"dialog"}]}""""
                    } else 0 to ""
                })),
                "baseline"
            )
            blockedDriver.goTo(0)
            blockedDriver.executeActionStep(
                "com.example.app",
                SafeJson.parseObjectOrNull("""{"name":"check","type":"assert","selector":null,"target":"email_field"}""")!!,
                0
            )
        }
        assertEquals(JourneyStepFailure.FailureKind.OCCLUDED, occludedAssert.kind)
    }
}
