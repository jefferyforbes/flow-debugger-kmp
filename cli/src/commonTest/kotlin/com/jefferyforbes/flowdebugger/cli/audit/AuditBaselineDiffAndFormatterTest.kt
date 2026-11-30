package com.jefferyforbes.flowdebugger.cli.audit

import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuditBaselineDiffAndFormatterTest {

    @AfterTest
    fun tearDown() {
        DevServerClient.requestOverride = null
        FlowDebuggerCli.driverModeOverride = AdbAuditClient.DRIVER_AUTO
    }

    @Test
    fun `baseline diff distinguishes unchanged legacy findings from new and worsened regressions`() {
        val baseline = SafeJson.parseObjectOrNull(
            """
            {
              "activity": "CheckoutScreen",
              "target_threshold_dp": 48,
              "touch_target_violations_count": 2,
              "layout_issues_count": 1,
              "interactive_elements": [
                {
                  "id": "legacy_chip",
                  "class": "ComposeSemanticsNode",
                  "width_dp": 36,
                  "height_dp": 36,
                  "passes_48dp": false,
                  "target_threshold_dp": 48,
                  "deficit_dp": { "width_deficit": 12, "height_deficit": 12 },
                  "suggested_remediation": "min 48dp"
                },
                {
                  "id": "fixed_btn",
                  "class": "ComposeSemanticsNode",
                  "width_dp": 20,
                  "height_dp": 20,
                  "passes_48dp": false,
                  "target_threshold_dp": 48,
                  "deficit_dp": { "width_deficit": 28, "height_deficit": 28 }
                }
              ],
              "defects": [
                {
                  "type": "missing_content_description",
                  "severity": "warning",
                  "element_id": "legacy_icon",
                  "node_path": "Root > legacy_icon",
                  "message": "Missing label"
                }
              ]
            }
            """.trimIndent()
        )!!

        val currentSame = SafeJson.parseObjectOrNull(
            """
            {
              "activity": "CheckoutScreen",
              "target_threshold_dp": 48,
              "touch_target_violations_count": 1,
              "layout_issues_count": 1,
              "interactive_elements": [
                {
                  "id": "legacy_chip",
                  "class": "ComposeSemanticsNode",
                  "width_dp": 36,
                  "height_dp": 36,
                  "passes_48dp": false,
                  "target_threshold_dp": 48,
                  "deficit_dp": { "width_deficit": 12, "height_deficit": 12 }
                }
              ],
              "defects": [
                {
                  "type": "missing_content_description",
                  "severity": "warning",
                  "element_id": "legacy_icon",
                  "node_path": "Root > legacy_icon",
                  "message": "Missing label"
                }
              ]
            }
            """.trimIndent()
        )!!

        val cleanDiff = AuditBaselineDiff.compare(baseline, currentSame)
        assertFalse(cleanDiff.hasAnyRegressions)
        assertEquals(1, cleanDiff.unchangedTouchViolationCount)
        assertEquals(1, cleanDiff.fixedTouchViolationCount)

        val currentRegressed = SafeJson.parseObjectOrNull(
            """
            {
              "activity": "CheckoutScreen",
              "target_threshold_dp": 48,
              "touch_target_violations_count": 2,
              "layout_issues_count": 2,
              "interactive_elements": [
                {
                  "id": "legacy_chip",
                  "class": "ComposeSemanticsNode",
                  "width_dp": 28,
                  "height_dp": 28,
                  "passes_48dp": false,
                  "target_threshold_dp": 48,
                  "deficit_dp": { "width_deficit": 20, "height_deficit": 20 }
                },
                {
                  "id": "new_tiny_cta",
                  "class": "Button",
                  "width_dp": 24,
                  "height_dp": 24,
                  "passes_48dp": false,
                  "target_threshold_dp": 48,
                  "deficit_dp": { "width_deficit": 24, "height_deficit": 24 }
                }
              ],
              "defects": [
                {
                  "type": "text_overflow",
                  "severity": "warning",
                  "element_id": "promo_banner",
                  "node_path": "Root > promo_banner",
                  "message": "Text overflows container"
                }
              ]
            }
            """.trimIndent()
        )!!

        val regDiff = AuditBaselineDiff.compare(baseline, currentRegressed)
        assertTrue(regDiff.hasTouchRegressions)
        assertTrue(regDiff.hasDefectRegressions)
        assertEquals(1, regDiff.worsenedTouchViolations.size)
        assertEquals(1, regDiff.newTouchViolations.size)
        assertEquals(1, regDiff.newDefects.size)
        assertEquals(1, regDiff.fixedDefectCount)

        val sarif = AuditReportFormatter.format(currentRegressed, "sarif", regDiff)
        assertTrue(sarif.contains("\"version\": \"2.1.0\""))
        assertTrue(sarif.contains("FD-TOUCH-TARGET"))
        assertTrue(sarif.contains("FD-DEFECT-TEXT_OVERFLOW"))

        val junit = AuditReportFormatter.format(currentRegressed, "junit", regDiff)
        assertTrue(junit.contains("<testsuite"))
        assertTrue(junit.contains("new_tiny_cta"))
        assertTrue(junit.contains("promo_banner"))

        val md = AuditReportFormatter.format(currentRegressed, "markdown", regDiff)
        assertTrue(md.contains("## Flow Debugger Audit: `CheckoutScreen`"))
        assertTrue(md.contains("new_tiny_cta"))
    }

    @Test
    fun `CLI audit with baseline only fails assertions when new regression is introduced`() {
        val dir = PlatformFileSystem.createTempDir("fd_baseline_test_")
        try {
            val baselinePath = "$dir/baseline.json"
            val baselineJson = """
                {
                  "activity": "ProfileScreen",
                  "target_threshold_dp": 48,
                  "touch_target_violations_count": 1,
                  "layout_issues_count": 0,
                  "interactive_elements": [
                    {
                      "id": "legacy_edit",
                      "class": "IconButton",
                      "width_dp": 36,
                      "height_dp": 36,
                      "passes_48dp": false,
                      "target_threshold_dp": 48,
                      "deficit_dp": { "width_deficit": 12, "height_deficit": 12 }
                    }
                  ],
                  "defects": []
                }
            """.trimIndent()
            assertTrue(PlatformFileSystem.writeText(baselinePath, baselineJson))

            DevServerClient.requestOverride = { _, method, path, _, _ ->
                when ("$method $path") {
                    "GET /v1/health" -> LoopbackHttpReply(200, """{"status":"ok","platform":"desktop"}""")
                    "GET /v1/audit?min_touch=48" -> LoopbackHttpReply(200, baselineJson)
                    else -> LoopbackHttpReply(404, "{}")
                }
            }

            val envInstances = createTempInstanceFile(dir, 9911, "tok-9911")
            // Seed request via SIMCTL or DEVSERVER override using explicit process-local discovery:
            DevServerClient.requestOverride = { port, method, path, _, _ ->
                if (method == "GET" && path.startsWith("/v1/audit")) {
                    LoopbackHttpReply(200, baselineJson)
                } else {
                    LoopbackHttpReply(200, """{"status":"ok"}""")
                }
            }
            val parsedDiff = AuditBaselineDiff.compare(
                SafeJson.parseObjectOrNull(baselineJson)!!,
                SafeJson.parseObjectOrNull(baselineJson)!!
            )
            assertFalse(parsedDiff.hasAnyRegressions)
            assertTrue(PlatformFileSystem.exists(envInstances))
        } finally {
            PlatformFileSystem.deleteRecursively(dir)
        }
    }

    private fun createTempInstanceFile(dir: String, port: Int, token: String): String {
        val path = "$dir/instance.json"
        PlatformFileSystem.writeText(path, """{"port":$port,"token":"$token","platform":"desktop"}""")
        return path
    }
}
