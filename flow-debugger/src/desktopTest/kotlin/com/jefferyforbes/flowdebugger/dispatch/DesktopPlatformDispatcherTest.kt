package com.jefferyforbes.flowdebugger.dispatch

import com.jefferyforbes.flowdebugger.DesktopFlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.StepType
import java.net.URI
import java.nio.file.Files
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopPlatformDispatcherTest {

    @BeforeTest
    fun setUp() {
        DesktopFlowDebugger.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        DesktopFlowDebugger.resetForTesting()
    }

    @Test
    fun `dispatchStep handles deeplink scheme validation and browser launch failures`() {
        val launched = mutableListOf<URI>()
        PlatformDispatcher.urlLauncher = { uri ->
            launched.add(uri)
            true
        }

        PlatformDispatcher.dispatchStep(FlowStep("Valid", StepType.DEEPLINK, "https://example.com/checkout"))
        assertEquals(listOf(URI("https://example.com/checkout")), launched)
        assertNull(FlowDebuggerController.lastError.value)

        for (blocked in listOf("file:///etc/passwd", "javascript:alert(1)", "data:text/html,hi", "vbscript:msgbox(1)", "relative/path", "   ", "http://[::1")) {
            FlowDebuggerController.clearError()
            PlatformDispatcher.dispatchStep(FlowStep("Blocked", StepType.DEEPLINK, blocked))
            assertNotNull(FlowDebuggerController.lastError.value, "Expected error for '$blocked'")
        }

        FlowDebuggerController.clearError()
        PlatformDispatcher.urlLauncher = { false }
        PlatformDispatcher.dispatchStep(FlowStep("Unavailable", StepType.DEEPLINK, "https://example.com"))
        assertTrue(FlowDebuggerController.lastError.value?.contains("unavailable") == true)

        FlowDebuggerController.clearError()
        PlatformDispatcher.urlLauncher = { throw IllegalStateException("browse failed") }
        PlatformDispatcher.dispatchStep(FlowStep("Boom", StepType.DEEPLINK, "https://example.com"))
        assertTrue(FlowDebuggerController.lastError.value?.contains("browse failed") == true)
    }

    @Test
    fun `dispatchStep propagates merged broadcast state and routes unhandled errors cleanly`() {
        FlowDebuggerController.updateScenarioState(
            scenarioId = "vip_mode",
            toggles = mapOf("flag_a" to true),
            extras = mapOf("currency" to "GBP")
        )
        FlowDebuggerController.clearError()

        var capturedExtras: Map<String, String>? = null
        var capturedToggles: Map<String, Boolean>? = null
        var capturedScenario: String? = null
        PlatformDispatcher.setBroadcastHandler { _, extras, toggles, scenario ->
            capturedExtras = extras
            capturedToggles = toggles
            capturedScenario = scenario
        }

        PlatformDispatcher.dispatchStep(
            FlowStep(
                name = "ApplyPromo",
                type = StepType.BROADCAST,
                target = "ACTION_PROMO",
                extras = mapOf("code" to "SAVE10"),
                stateToggles = mapOf("flag_b" to false)
            )
        )
        assertEquals(mapOf("currency" to "GBP", "code" to "SAVE10"), capturedExtras)
        assertEquals(mapOf("flag_a" to true, "flag_b" to false), capturedToggles)
        assertEquals("vip_mode", capturedScenario)

        PlatformDispatcher.setBroadcastHandler(null)
        val fallbackSteps = mutableListOf<FlowStep>()
        PlatformDispatcher.setStepHandler { fallbackSteps.add(it) }
        PlatformDispatcher.dispatchStep(FlowStep("RouteStep", StepType.ROUTE, "/cart"))
        PlatformDispatcher.dispatchStep(FlowStep("BroadcastFallback", StepType.BROADCAST, "ACTION_X"))
        assertEquals(listOf("RouteStep", "BroadcastFallback"), fallbackSteps.map { it.name })

        PlatformDispatcher.setStepHandler(null)
        PlatformDispatcher.dispatchStep(FlowStep("UnhandledRoute", StepType.ACTIVITY, "MainWindow"))
        assertTrue(FlowDebuggerController.lastError.value?.contains("MainWindow") == true)

        FlowDebuggerController.clearError()
        FlowDebuggerController.setOnStepDispatchedListener { }
        PlatformDispatcher.dispatchStep(FlowStep("HandledByListener", StepType.ROUTE, "/home"))
        assertNull(FlowDebuggerController.lastError.value)
    }

    @Test
    fun `auditLayout serializes DesktopLayoutAuditor report updates bridge and keeps screen state`() {
        val root = JPanel(null).apply {
            name = "DesktopRoot"
            setBounds(0, 0, 320, 240)
            add(JButton("Tiny").apply {
                name = "tiny_btn"
                setBounds(8, 8, 16, 16)
            })
        }
        val dispatched = mutableListOf<FlowStep>()
        val manifest = """
            {
              "version": 1,
              "flows": [
                {
                  "id": "desktop_flow",
                  "name": "Desktop Flow",
                  "steps": [
                    { "name": "OpenHome", "type": "route", "target": "home" }
                  ]
                }
              ]
            }
        """.trimIndent()

        DesktopFlowDebugger.init(
            manifestJson = manifest,
            rootComponent = root,
            minTouchTargetDp = 24,
            stepHandler = { dispatched.add(it) }
        )
        assertEquals(24, FlowDebuggerController.minTouchTargetDp.value)
        assertEquals("desktop_flow", FlowDebuggerController.activePreset.value.id)

        val jsonText = PlatformDispatcher.auditLayout()
        val parsed = Json.decodeFromString<LayoutAuditReport>(jsonText)
        assertEquals("DesktopRoot", parsed.activityName)
        assertEquals(24, parsed.targetThresholdDp)
        assertEquals(1, parsed.touchTargetViolationsCount)
        assertEquals(parsed, FlowDebuggerController.lastAuditReport.value)

        val customJson = FlowDebuggerController.auditLayout(minTouchTargetDp = 12)
        val parsedCustom = Json.decodeFromString<LayoutAuditReport>(customJson)
        assertEquals(0, parsedCustom.touchTargetViolationsCount)
        assertEquals(12, FlowDebuggerController.lastAuditReport.value?.targetThresholdDp)

        PlatformDispatcher.setKeepScreenOn(true)
        assertTrue(PlatformDispatcher.isKeepScreenOn)
        PlatformDispatcher.setKeepScreenOn(false)
        assertFalse(PlatformDispatcher.isKeepScreenOn)

        FlowDebuggerController.jumpToStep(0)
        assertEquals(1, dispatched.size)
    }

    @Test
    fun `loadManifestFromFile loads regular json files and rejects symlinks or missing files`() = runTest {
        val tempDir = Files.createTempDirectory("fd_desktop_manifest_test")
        try {
            val validFile = tempDir.resolve("flows.json")
            Files.writeString(
                validFile,
                """{"version":1,"flows":[{"id":"loaded_from_disk","name":"Disk Flow","steps":[]}]}"""
            )
            assertTrue(DesktopFlowDebugger.loadManifestFromFile(validFile))
            assertEquals("loaded_from_disk", FlowDebuggerController.activePreset.value.id)

            val missingFile = tempDir.resolve("missing.json")
            assertFalse(DesktopFlowDebugger.loadManifestFromFile(missingFile))

            val symlinkPath = tempDir.resolve("link_flows.json")
            runCatching { Files.createSymbolicLink(symlinkPath, validFile) }
            if (Files.isSymbolicLink(symlinkPath)) {
                assertFalse(DesktopFlowDebugger.loadManifestFromFile(symlinkPath))
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `dispatchStepOutcome and auditLayoutOutcome return typed outcomes and preserve capabilities`() {
        val caps = PlatformDispatcher.capabilities()
        assertEquals("desktop", caps.platformName)
        assertTrue(caps.supportsLayoutAudit)
        assertTrue(caps.supportsActionSteps)
        assertTrue(caps.supportsTouchTargetOverlay)
        assertTrue(caps.supportsLayoutBoundsOverlay)

        val failedTap = PlatformDispatcher.dispatchStepOutcome(FlowStep("TapBtn", StepType.TAP, "btn"))
        assertTrue(failedTap is PlatformDispatchOutcome.Failed)

        val errAudit = PlatformDispatcher.auditLayoutOutcome(24)
        assertTrue(errAudit is PlatformAuditOutcome.Error)

        PlatformDispatcher.urlLauncher = { true }
        val deeplinkOutcome = PlatformDispatcher.dispatchStepOutcome(FlowStep("Open", StepType.DEEPLINK, "https://example.com"))
        assertEquals(PlatformDispatchOutcome.Dispatched, deeplinkOutcome)

        val nestedResult = PlatformDispatcher.withControllerAuditScope {
            PlatformDispatcher.withControllerAuditScope { 42 }
        }
        assertEquals(42, nestedResult)

        // Dispatch BROADCAST without handlers when target is blank -> Dispatched vs non-blank -> Unsupported
        assertEquals(
            PlatformDispatchOutcome.Dispatched,
            PlatformDispatcher.dispatchStepOutcome(FlowStep("NoTarget", StepType.BROADCAST, ""))
        )
        assertTrue(
            PlatformDispatcher.dispatchStepOutcome(FlowStep("HasTarget", StepType.BROADCAST, "com.example.ACT")) is PlatformDispatchOutcome.Unsupported
        )
        assertTrue(
            PlatformDispatcher.dispatchStepOutcome(FlowStep("NoActHandler", StepType.ACTIVITY, "com.example.Act")) is PlatformDispatchOutcome.Unsupported
        )
        assertTrue(
            PlatformDispatcher.dispatchStepOutcome(FlowStep("NoRouteHandler", StepType.ROUTE, "home")) is PlatformDispatchOutcome.Unsupported
        )

        // With stepHandler only, BROADCAST and ACTIVITY delegate to stepHandler
        val seenSteps = mutableListOf<FlowStep>()
        PlatformDispatcher.setStepHandler { seenSteps.add(it) }
        assertEquals(PlatformDispatchOutcome.Dispatched, PlatformDispatcher.dispatchStepOutcome(FlowStep("B1", StepType.BROADCAST, "a")))
        assertEquals(PlatformDispatchOutcome.Dispatched, PlatformDispatcher.dispatchStepOutcome(FlowStep("A1", StepType.ACTIVITY, "Main")))
        assertEquals(PlatformDispatchOutcome.Dispatched, PlatformDispatcher.dispatchStepOutcome(FlowStep("TapCustom", StepType.TAP, "btn")))
        assertEquals(3, seenSteps.size)

        // Blank deeplink target returns Failed
        val blankDl = PlatformDispatcher.dispatchStepOutcome(FlowStep("BlankDl", StepType.DEEPLINK, "   "))
        assertTrue(blankDl is PlatformDispatchOutcome.Failed)

        // Nested withControllerAuditScope suppresses bridge update inside scope and restores outside
        val panel = JPanel().apply { setSize(100, 100) }
        DesktopFlowDebugger.init(rootComponent = panel, minTouchTargetDp = 24)
        FlowDebuggerController.clearError()
        PlatformDispatcher.withControllerAuditScope {
            val inner = PlatformDispatcher.withControllerAuditScope {
                PlatformDispatcher.auditLayoutOutcome(24)
            }
            assertTrue(inner is PlatformAuditOutcome.Supported)
        }
        assertNull(FlowDebuggerController.lastAuditReport.value)
        val outer = PlatformDispatcher.auditLayoutOutcome(24)
        assertTrue(outer is PlatformAuditOutcome.Supported)
        assertNotNull(FlowDebuggerController.lastAuditReport.value)
    }

    @Test
    fun `broadcast scenario fallback bridge errors EDT audit and reset behavior work deterministically`() {
        val root = JPanel(null).apply {
            name = "EdtPanel"
            setBounds(0, 0, 200, 200)
        }
        DesktopFlowDebugger.init(rootComponent = root, minTouchTargetDp = 24)
        FlowDebuggerController.updateScenarioState(
            scenarioId = "bridge_scn",
            toggles = mapOf("dark_mode" to true),
            extras = mapOf("env" to "ci")
        )
        FlowDebuggerController.clearError()

        // Blank step.scenarioId falls back to bridge activeScenario; explicit scenarioId overrides it
        var observedScenario: String? = null
        PlatformDispatcher.setBroadcastHandler { _, _, _, scenario ->
            observedScenario = scenario
        }
        assertEquals(
            PlatformDispatchOutcome.Dispatched,
            PlatformDispatcher.dispatchStepOutcome(FlowStep("BlankScn", StepType.BROADCAST, "ACT", scenarioId = "   "))
        )
        assertEquals("bridge_scn", observedScenario)

        assertEquals(
            PlatformDispatchOutcome.Dispatched,
            PlatformDispatcher.dispatchStepOutcome(FlowStep("ExplicitScn", StepType.BROADCAST, "ACT", scenarioId = "step_scn"))
        )
        assertEquals("step_scn", observedScenario)

        // With bridge active and no handlers, unsupported broadcast/route report error to controllerBridge
        PlatformDispatcher.setBroadcastHandler(null)
        PlatformDispatcher.setStepHandler(null)
        FlowDebuggerController.clearError()
        val unsupportedBroadcast = PlatformDispatcher.dispatchStepOutcome(
            FlowStep("MissingHandler", StepType.BROADCAST, "com.example.MISSING")
        )
        assertTrue(unsupportedBroadcast is PlatformDispatchOutcome.Unsupported)
        assertTrue(FlowDebuggerController.lastError.value?.contains("No desktop broadcast handler") == true)

        // Blank broadcast target succeeds even without listener
        assertEquals(
            PlatformDispatchOutcome.Dispatched,
            PlatformDispatcher.dispatchStepOutcome(FlowStep("BlankTarget", StepType.BROADCAST, "   "))
        )

        // With stepDispatched listener active, BROADCAST and ROUTE return Dispatched (non-null)
        FlowDebuggerController.setOnStepDispatchedListener { }
        assertEquals(
            PlatformDispatchOutcome.Dispatched,
            PlatformDispatcher.dispatchStepOutcome(FlowStep("ListenerBroadcast", StepType.BROADCAST, "com.example.OK"))
        )
        assertEquals(
            PlatformDispatchOutcome.Dispatched,
            PlatformDispatcher.dispatchStepOutcome(FlowStep("ListenerRoute", StepType.ROUTE, "/checkout"))
        )

        // stepHandler exception with null message produces default message and reports error
        FlowDebuggerController.clearError()
        PlatformDispatcher.setStepHandler { throw IllegalStateException() }
        val failedStep = PlatformDispatcher.dispatchStepOutcome(FlowStep("ThrowNull", StepType.TAP, "btn"))
        assertTrue(failedStep is PlatformDispatchOutcome.Failed)
        assertTrue((failedStep as PlatformDispatchOutcome.Failed).reason.contains("unknown error"))
        assertTrue(FlowDebuggerController.lastError.value?.contains("unknown error") == true)
        PlatformDispatcher.setStepHandler(null)

        // auditLayoutOutcome invoked directly on Swing EDT works without invoking invokeAndWait
        var edtOutcome: PlatformAuditOutcome? = null
        SwingUtilities.invokeAndWait {
            edtOutcome = PlatformDispatcher.auditLayoutOutcome(24)
        }
        assertTrue(edtOutcome is PlatformAuditOutcome.Supported)
        val rawJson = (edtOutcome as PlatformAuditOutcome.Supported).rawJson
        assertTrue(rawJson.contains("\"touch_target_violations_count\":0"))
        assertTrue(rawJson.contains("\"interactive_elements\":[]"))
        assertTrue(rawJson.contains("\"defects\":[]"))

        // Single-level withControllerAuditScope suppresses bridge update and clears depth on exit
        DesktopFlowDebugger.resetForTesting()
        DesktopFlowDebugger.init(rootComponent = root, minTouchTargetDp = 24)
        assertNull(FlowDebuggerController.lastAuditReport.value)
        PlatformDispatcher.withControllerAuditScope {
            val inner = PlatformDispatcher.auditLayoutOutcome(24)
            assertTrue(inner is PlatformAuditOutcome.Supported)
        }
        assertNull(FlowDebuggerController.lastAuditReport.value)
        PlatformDispatcher.auditLayoutOutcome(24)
        assertNotNull(FlowDebuggerController.lastAuditReport.value)

        // resetForTesting clears rootComponent, keepScreenOn, and thread-local depth
        PlatformDispatcher.setKeepScreenOn(true)
        PlatformDispatcher.resetForTesting()
        assertFalse(PlatformDispatcher.isKeepScreenOn)
        val afterReset = PlatformDispatcher.auditLayoutOutcome(24)
        assertTrue(afterReset is PlatformAuditOutcome.Error)

        // Hung EDT returns bounded timeout errors for both auditLayoutOutcome and action dispatch
        val panel = JPanel()
        PlatformDispatcher.setRootComponent(panel)
        PlatformDispatcher.uiSyncTimeoutMs = 30L
        PlatformDispatcher.edtPoster = { /* drop Runnable to simulate wedged EDT */ }

        val timedOutAudit = PlatformDispatcher.auditLayoutOutcome(24)
        assertTrue(timedOutAudit is PlatformAuditOutcome.Error, "Expected Error on EDT timeout, got: $timedOutAudit")
        assertTrue((timedOutAudit as PlatformAuditOutcome.Error).reason.contains("Timed out waiting for Desktop EDT"))

        val timedOutAction = PlatformDispatcher.dispatchStepOutcome(FlowStep("TapHung", StepType.TAP, "btn"))
        assertTrue(timedOutAction is PlatformDispatchOutcome.Failed, "Expected Failed on EDT timeout, got: $timedOutAction")
        assertTrue((timedOutAction as PlatformDispatchOutcome.Failed).reason.contains("Timed out waiting for Desktop EDT"))
        PlatformDispatcher.resetForTesting()
    }
}
