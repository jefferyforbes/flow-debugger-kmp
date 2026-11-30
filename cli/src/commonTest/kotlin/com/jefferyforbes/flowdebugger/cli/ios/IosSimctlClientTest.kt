package com.jefferyforbes.flowdebugger.cli.ios

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IosSimctlClientTest {

    @BeforeTest
    @AfterTest
    fun cleanUp() {
        CliRuntime.processExecutorOverride = null
        CliRuntime.sleeperOverride = null
        FlowDebuggerCli.driverModeOverride = "auto"
    }

    @Test
    fun `simctl driver routes audit capture overlay and playback commands to xcrun simctl`() {
        val tempRoot = PlatformFileSystem.createTempDir("fd_simctl_test_")
        val docsDir = "$tempRoot/Documents"
        CompareFiles.mkdirs(docsDir)
        val auditJson = """
            {
              "activity": "CheckoutVC",
              "density": 3.0,
              "screen_width_dp": 390,
              "screen_height_dp": 844,
              "target_threshold_dp": 44,
              "touch_target_violations_count": 1,
              "total_interactive_elements": 3,
              "total_views_inspected": 12,
              "layout_issues_count": 0,
              "interactive_elements": [
                {
                  "id": "close_btn",
                  "class": "UIButton",
                  "width_dp": 32,
                  "height_dp": 32,
                  "passes_48dp": false,
                  "target_threshold_dp": 44
                }
              ]
            }
        """.trimIndent()
        CompareFiles.write("$docsDir/${IosSimctlClient.AUDIT_REPORT_RELATIVE_PATH.substringAfter('/')}", auditJson)

        val shotPath = "$tempRoot/ios_shot.png"
        val fakeExec = FakeProcessExecutor(
            onCapture = { argv, _ ->
                val joined = argv.joinToString(" ")
                when {
                    joined.contains("get_app_container") -> 0 to "$tempRoot\n"
                    joined.contains("io ") && joined.contains("screenshot") -> {
                        CompareFiles.write(shotPath, "png-bytes")
                        0 to ""
                    }
                    else -> 0 to ""
                }
            }
        )
        CliRuntime.processExecutorOverride = fakeExec
        CliRuntime.sleeperOverride = {}

        try {
            val parsedAudit = CliPlatformUtils.parseGlobalCliArgs(
                listOf("--driver", "simctl", "-s", "BOOTED-UDID", "-p", "com.example.IosApp", "audit", "-P", "ios", "--assert-touch")
            )
            assertEquals("simctl", parsedAudit.driver)
            FlowDebuggerCli.driverModeOverride = parsedAudit.driver ?: "auto"
            val auditCode = FlowDebuggerCli.dispatchCommand(
                parsedAudit.command!!,
                parsedAudit.device,
                parsedAudit.targetPackage,
                parsedAudit.commandArgs
            )
            assertEquals(1, auditCode)
            val invocations = fakeExec.captureCalls.map { it.joinToString(" ") }
            assertTrue(invocations.any { it.contains("xcrun simctl openurl BOOTED-UDID flowdebugger://audit?min_touch=44") })
            assertTrue(invocations.any { it.contains("xcrun simctl get_app_container BOOTED-UDID com.example.IosApp data") })

            val overlayCode = FlowDebuggerCli.dispatchCommand("overlay", null, "com.example.IosApp", listOf("on", "-t", "all"))
            assertEquals(0, overlayCode)
            val afterOverlay = fakeExec.captureCalls.map { it.joinToString(" ") }
            assertTrue(afterOverlay.any { it.contains("xcrun simctl openurl booted flowdebugger://overlay?bounds=true&touch=true") })

            val playCode = FlowDebuggerCli.dispatchCommand("play", null, null, emptyList())
            assertEquals(0, playCode)
            val afterPlay = fakeExec.captureCalls.map { it.joinToString(" ") }
            assertTrue(afterPlay.any { it.contains("xcrun simctl openurl booted flowdebugger://play") })

            val capCode = FlowDebuggerCli.dispatchCommand("capture", "SIM-1", "com.example.IosApp", listOf("-o", shotPath))
            assertEquals(0, capCode)
            val afterCap = fakeExec.captureCalls.map { it.joinToString(" ") }
            assertTrue(afterCap.any { it.contains("xcrun simctl io SIM-1 screenshot $shotPath") })
            assertTrue(afterCap.any { it.contains("xcrun simctl openurl SIM-1 flowdebugger://overlay?bounds=false&touch=false") })
        } finally {
            PlatformFileSystem.deleteRecursively(tempRoot)
        }
    }
}
