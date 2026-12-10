package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CliHandlerDelegationTest {

    @AfterTest
    fun tearDown() {
        FlowDebuggerCli.driverModeOverride = "auto"
        CliRuntime.processExecutorOverride = null
        CliRuntime.stdoutWriterOverride = null
        DevServerClient.requestOverride = null
    }

    @Test
    fun `CliAuditHandler processes JSON reports and evaluates assertions directly`() {
        val out = mutableListOf<String>()
        CliRuntime.stdoutWriterOverride = { out += it }
        val json = """{"activity":"Settings","density":2.0,"screen_width_dp":412,"screen_height_dp":892,"target_threshold_dp":48,"touch_target_violations_count":1,"layout_issues_count":0,"total_views_inspected":3,"total_interactive_elements":1,"interactive_elements":[{"id":"tiny","class":"Button","width_dp":24,"height_dp":24,"passes_48dp":false}]}"""

        val passRc = CliAuditHandler.processAuditJson(
            json,
            FlowDebuggerCli.AuditCommandConfig(asJson = false, outputPath = null, assertTouch = false)
        )
        assertEquals(0, passRc)
        assertTrue(out.joinToString("\n").contains("SCREEN LAYOUT AUDIT: Settings"))

        val failRc = CliAuditHandler.processAuditJson(
            json,
            FlowDebuggerCli.AuditCommandConfig(asJson = true, outputPath = null, assertTouch = true)
        )
        assertEquals(1, failRc)
    }

    @Test
    fun `CliOverlayCaptureHandler determines restoration actions and validates dispatch flags`() {
        assertEquals(
            "LAYOUT_BOUNDS_ON" to "TOUCH_BOUNDS_OFF",
            CliOverlayCaptureHandler.determineOverlayRestorationActions(true to false)
        )
        assertEquals(1, CliOverlayCaptureHandler.dispatchOverlayCommand(null, null, listOf("invalid_state")))
        assertEquals(1, CliOverlayCaptureHandler.dispatchOverlayCommand(null, null, listOf("on", "--type", "invalid_type")))
    }

    @Test
    fun `CliPlaybackCommandHandler validates delay and preset arguments and prints fallback status`() {
        val out = mutableListOf<String>()
        CliRuntime.stdoutWriterOverride = { out += it }
        CliRuntime.processExecutorOverride = FakeProcessExecutor(onCapture = { _, _ -> 1 to "" })
        DevServerClient.requestOverride = { _, _, _, _, _ -> LoopbackHttpReply(500, "{}") }

        assertEquals(1, CliPlaybackCommandHandler.dispatchDelayCommand(null, "com.example.app", listOf("0")))
        assertEquals(1, CliPlaybackCommandHandler.dispatchPresetCommand(null, "com.example.app", emptyList()))

        CliPlaybackCommandHandler.printFallbackStatus("com.example.app", asJson = true)
        assertTrue(out.single().contains("\"package\": \"com.example.app\""))
    }
}
