package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.SelectorResolver
import com.jefferyforbes.flowdebugger.cli.compare.model.CompareSpec
import com.jefferyforbes.flowdebugger.cli.compare.model.FlowSpec
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
                {"name": "check_title", "type": "assert", "selector": {"resource_id": "email_field"}, "expected_text": "Café Order"},
                {"name": "scroll_feed", "type": "scroll", "selector": {"resource_id": "email_field"}, "direction": "down"},
                {"name": "assert_bad_text", "type": "assert", "selector": {"resource_id": "email_field"}, "expected_text": "WrongText"},
                {"name": "assert_gone", "type": "assert", "selector": {"resource_id": "does_not_exist"}, "expected_visible": false},
                {"name": "assert_present_fail_hidden", "type": "assert", "selector": {"resource_id": "email_field"}, "expected_visible": false}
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
        driver.goTo(4)
        assertTrue(commands.any { it.joinToString(" ").contains("input swipe") })
        val assertMismatch = assertFailsWith<JourneyStepFailure> { driver.goTo(5) }
        assertEquals(JourneyStepFailure.FailureKind.ASSERTION_FAILED, assertMismatch.kind)
        driver.goTo(6)
        val goneFail = assertFailsWith<JourneyStepFailure> { driver.goTo(7) }
        assertEquals(JourneyStepFailure.FailureKind.ASSERTION_FAILED, goneFail.kind)
        val unsupportedFail = assertFailsWith<JourneyStepFailure> {
            driver.executeActionStep(
                "com.example.app",
                SafeJson.parseObjectOrNull("""{"name":"bad_step_type","type":"bogus_op"}""")!!,
                8
            )
        }
        assertEquals(JourneyStepFailure.FailureKind.ASSERTION_FAILED, unsupportedFail.kind)

        // prepare / goTo(0) skip / scroll fallback directions without selector / wait_for timeout + STEP_NEXT flow fallback
        val tmpFlows = PlatformFileSystem.createTempDir("fd_step_driver_")
        try {
            val flowsFile = "$tmpFlows/flows.json"
            CompareFiles.write(
                flowsFile,
                """{"flows":[{"id":"f1","steps":[{"name":"s0","type":"activity"},{"name":"wf","type":"wait_for","target":"missing","timeout_ms":100},{"name":"sc_u","type":"scroll","direction":"up"},{"name":"sc_l","type":"scroll","direction":"left"},{"name":"sc_r","type":"scroll","direction":"right"},{"name":"route_non_action","type":"route","target":"/home"}]}]}"""
            )
            val flowRaw = SafeJson.parseObjectOrNull("""{"package":"com.example.app","activity":"MainActivity"}""")!!
            val flowSpec = CompareSpec(
                raw = flowRaw,
                outputDir = tmpFlows,
                packageName = "com.example.app",
                activity = "MainActivity",
                stepsCount = 6,
                stepDuration = 1.0,
                stepCommands = null,
                serial = null,
                startBroadcast = null,
                setupDevice = false,
                screenSize = null,
                screenDensity = null,
                flow = FlowSpec("f1", flowsFile),
                captureMode = "stills"
            )
            val flowDriver = StepDriver(flowSpec, Adb(null, exec), "after", exec)
            flowDriver.prepare()
            flowDriver.goTo(0)
            flowDriver.goTo(0)
            assertFailsWith<JourneyStepFailure> { flowDriver.goTo(1) }
            flowDriver.goTo(2)
            flowDriver.goTo(3)
            flowDriver.goTo(4)
            flowDriver.goTo(5)
            assertTrue(exec.calls.any { it.joinToString(" ").contains("STEP_NEXT") })
            assertTrue(exec.calls.any { it.joinToString(" ").contains("swipe 540 960 540 1460") })
            assertTrue(exec.calls.any { it.joinToString(" ").contains("swipe 540 960 940 960") })
            assertTrue(exec.calls.any { it.joinToString(" ").contains("swipe 540 960 140 960") })
        } finally {
            PlatformFileSystem.deleteRecursively(tmpFlows)
        }
    }

    @Test
    fun `SelectorResolver covers substring matching window z-order ranking index selection and interactive fallback`() {
        val interactiveOnlyAudit = """
            {
              "density": 2.0,
              "interactive_elements": [
                {"id": "item_0", "class": "ActionButton", "bounds_dp": {"left": 10, "top": 10, "right": 60, "bottom": 60}, "text": "Buy First", "window_layer": "primary"},
                {"id": "item_1", "class": "ActionButton", "bounds_dp": {"left": 10, "top": 70, "right": 60, "bottom": 120}, "text": "Buy Second", "window_layer": "primary"},
                {"id": "overlay_blocker", "class": "FrameLayout", "bounds_dp": {"left": 0, "top": 60, "right": 100, "bottom": 140}, "window_layer": "system_overlay"}
              ]
            }
        """.trimIndent()

        val firstRes = SelectorResolver.resolve(
            interactiveOnlyAudit,
            SelectorResolver.SelectorQuery(className = "Button", text = "Buy", exactText = false, index = 0)
        )
        val found = assertIs<SelectorResolver.Outcome.Found>(firstRes)
        assertEquals("item_0", found.match.id)
        assertEquals(70, found.match.centerPxX)
        assertEquals(70, found.match.centerPxY)
        assertTrue(found.match.boundsDp.containsDp(10, 10))
        assertTrue(found.match.boundsDp.containsDp(60, 60))
        assertFalse(found.match.boundsDp.containsDp(61, 60))
        assertFalse(found.match.boundsDp.containsDp(9, 10))

        // matchAnyFallbackField matches by text exactly and exactText=true rejects substring
        assertIs<SelectorResolver.Outcome.NotFound>(
            SelectorResolver.resolve(interactiveOnlyAudit, SelectorResolver.SelectorQuery(text = "Buy"), matchAnyFallbackField = true)
        )
        assertIs<SelectorResolver.Outcome.Found>(
            SelectorResolver.resolve(interactiveOnlyAudit, SelectorResolver.SelectorQuery(text = "Buy First"), matchAnyFallbackField = true)
        )

        // ime > popup > dialog occlusion ordering
        val layeredAudit = """
            {
              "density": 1.0,
              "views": [
                {"id": "base", "bounds_dp": {"left": 0, "top": 0, "right": 100, "bottom": 100}, "window_layer": "dialog"},
                {"id": "popup_blocker", "bounds_dp": {"left": 0, "top": 0, "right": 100, "bottom": 100}, "window_layer": "popup"},
                {"id": "ime_blocker", "bounds_dp": {"left": 200, "top": 0, "right": 300, "bottom": 100}, "window_layer": "ime"}
              ]
            }
        """.trimIndent()
        val occ = assertIs<SelectorResolver.Outcome.Occluded>(
            SelectorResolver.resolve(layeredAudit, SelectorResolver.SelectorQuery(resourceId = "base"))
        )
        assertEquals("popup_blocker", occ.blockerId)
        assertIs<SelectorResolver.Outcome.Found>(
            SelectorResolver.resolve(layeredAudit, SelectorResolver.SelectorQuery(resourceId = "ime_blocker"))
        )

        val occludedRes = SelectorResolver.resolve(
            interactiveOnlyAudit,
            SelectorResolver.SelectorQuery(className = "Button", text = "Buy", exactText = false, index = 1)
        )
        val occluded = assertIs<SelectorResolver.Outcome.Occluded>(occludedRes)
        assertEquals("overlay_blocker", occluded.blockerId)
        assertEquals("system_overlay", occluded.blockerLayer)

        val oob = SelectorResolver.resolve(interactiveOnlyAudit, SelectorResolver.SelectorQuery(index = 5))
        assertIs<SelectorResolver.Outcome.NotFound>(oob)
    }

    @Test
    fun `SettlementPoller enforces 2dp stability tolerance occluded early-exit and step timeout`() {
        CliRuntime.sleeperOverride = {}
        var callCount = 0
        fun makeAuditJson(left: Int): String =
            """{"activity":"A","density":1.0,"views":[{"id":"btn","bounds_dp":{"left":$left,"top":10,"right":${left + 50},"bottom":60}}]}"""

        val exec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                if (argv.any { it.contains("AUDIT_LAYOUT") }) {
                    callCount++
                    val payload = when (callCount) {
                        1 -> makeAuditJson(10)
                        2 -> makeAuditJson(15) // > 2dp shift -> must re-probe
                        else -> makeAuditJson(17) // == 2dp shift -> settled
                    }
                    0 to "Broadcast completed: result=1, data=\"$payload\""
                } else {
                    0 to ""
                }
            }
        )
        val client = AdbAuditClient(Adb(null, exec), sleepFn = {})
        val outcome = SettlementPoller.awaitStableTarget(
            client, "com.example.app", SelectorResolver.SelectorQuery(resourceId = "btn"),
            matchAnyFallbackField = false, timeoutMs = 1_000L, pollIntervalMs = 50L
        )
        val found = assertIs<SelectorResolver.Outcome.Found>(outcome)
        assertEquals(17, found.match.boundsDp.left)
        assertEquals(3, callCount)

        assertFalse(SettlementPoller.awaitHotReloadAck(client, "com.example.app"))
        assertFalse(SettlementPoller.awaitStepReady(client, "com.example.app", expectedStep = 5, maxAttempts = 2))
    }

    @Test
    fun `scroll with selector computes centered swipe and waitFor polls until ready or timeout`() {
        val sleeps = mutableListOf<Long>()
        CliRuntime.sleeperOverride = { ms -> sleeps += ms }
        var attempts = 0
        val exec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                if (argv.contains("com.jefferyforbes.flowdebugger.AUDIT_LAYOUT")) {
                    attempts++
                    val payload = if (attempts >= 2) {
                        """{"activity":"A","density":1.0,"views":[{"id":"scroll_box","bounds_dp":{"left":100,"top":200,"right":300,"bottom":400}}]}"""
                    } else {
                        """{"activity":"A","density":1.0,"views":[]}"""
                    }
                    0 to "Broadcast completed: result=1, data=\"$payload\""
                } else 0 to ""
            }
        )
        val raw = SafeJson.parseObjectOrNull(
            """
            {
              "package": "com.example.app",
              "steps": [
                {"name": "s0", "type": "activity", "target": "MainActivity"},
                {"name": "wf_ok", "type": "wait_for", "selector": {"resource_id": "scroll_box"}, "timeout_ms": 250},
                {"name": "sc_sel", "type": "scroll", "selector": {"resource_id": "scroll_box"}, "direction": "up"}
              ]
            }
            """.trimIndent()
        )!!
        val spec = CompareSpec(raw, "/tmp/out", "com.example.app", "MainActivity", 3, 1.0, null, null, null, false, null, null, null, "stills")
        val driver = StepDriver(spec, Adb(null, exec), "baseline", exec)

        driver.goTo(1)
        assertEquals(listOf(100L), sleeps)
        assertEquals(2, attempts)

        driver.goTo(2)
        assertTrue(exec.calls.any { it.takeLast(5) == listOf("200", "300", "200", "800", "250") })

        sleeps.clear()
        val missingExec = FakeProcessExecutor(defaultCapture = 1 to "")
        val failDriver = StepDriver(spec, Adb(null, missingExec), "baseline", missingExec)
        val timeoutErr = assertFailsWith<JourneyStepFailure> {
            failDriver.executeActionStep(
                "com.example.app",
                SafeJson.parseObjectOrNull("""{"name":"wf_fail","type":"wait_for","selector":{"resource_id":"missing"},"timeout_ms":250}""")!!,
                1
            )
        }
        assertEquals(JourneyStepFailure.FailureKind.TIMEOUT, timeoutErr.kind)
        assertEquals(listOf(100L), sleeps)
    }

    @Test
    fun `assert rejects occluded element when selector is explicitly null`() {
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
