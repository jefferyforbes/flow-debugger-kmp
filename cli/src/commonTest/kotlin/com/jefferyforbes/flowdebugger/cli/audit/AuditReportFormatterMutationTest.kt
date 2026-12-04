package com.jefferyforbes.flowdebugger.cli.audit

import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuditReportFormatterMutationTest {

    private fun sampleReport(
        activity: String = "CartActivity",
        smallW: Int = 20,
        smallH: Int = 24,
        defectSev: String = "error",
        defectType: String = "overlap"
    ): JsonObject = SafeJson.parseObjectOrNull(
        """
        {
          "activity": "$activity",
          "audit_source": "flow-debugger-sdk",
          "target_threshold_dp": 48,
          "touch_target_violations_count": 2,
          "layout_issues_count": 2,
          "interactive_elements": [
            {
              "id": "btn_small",
              "class": "Button",
              "width_dp": $smallW,
              "height_dp": $smallH,
              "passes_48dp": false,
              "target_threshold_dp": 48,
              "suggested_remediation": "Set minHeight=48dp"
            },
            {
              "id": "btn_dup",
              "class": "Button",
              "width_dp": 30,
              "height_dp": 30,
              "passes_48dp": false,
              "deficit_dp": {"width_deficit": 18, "height_deficit": 18}
            },
            {
              "id": "btn_dup",
              "class": "Button",
              "width_dp": 36,
              "height_dp": 36,
              "passes_48dp": false,
              "deficit_dp": {"width_deficit": 12, "height_deficit": 12}
            }
          ],
          "defects": [
            {
              "type": "$defectType",
              "severity": "$defectSev",
              "element_id": "lbl_price",
              "related_element_id": "img_thumb",
              "node_path": "root/row[0]",
              "message": "Price overlaps <thumbnail> & \"badge\"",
              "suggested_remediation": "Add spacing"
            },
            {
              "type": "clipping",
              "severity": "info",
              "element_id": "lbl_note",
              "message": "Clipped text"
            }
          ]
        }
        """.trimIndent()
    )!!

    @Test
    fun `AuditBaselineDiff compares worsened touch deficits severity ranks and collision-safe duplicate keys`() {
        val baseline = sampleReport(smallW = 32, smallH = 36, defectSev = "warning")
        val current = sampleReport(smallW = 16, smallH = 20, defectSev = "error")
        val diff = AuditBaselineDiff.compare(baseline, current)

        assertEquals(1, diff.worsenedTouchViolations.size)
        assertEquals("btn_small", SafeJson.strOrNull(diff.worsenedTouchViolations.single()["id"]))
        assertEquals(2, diff.unchangedTouchViolationCount)
        assertEquals(0, diff.newTouchViolations.size)
        assertEquals(0, diff.fixedTouchViolationCount)

        assertEquals(1, diff.worsenedDefects.size)
        assertEquals("lbl_price", SafeJson.strOrNull(diff.worsenedDefects.single()["element_id"]))
        assertEquals(1, diff.unchangedDefectCount)

        // Severity downgrade / fixed counts
        val downgraded = AuditBaselineDiff.compare(current, baseline)
        assertEquals(0, downgraded.worsenedDefects.size)
        assertEquals(2, downgraded.unchangedDefectCount)

        val emptyCurrent = SafeJson.parseObjectOrNull("""{"interactive_elements":[],"defects":[]}""")!!
        val allFixed = AuditBaselineDiff.compare(baseline, emptyCurrent)
        assertEquals(3, allFixed.fixedTouchViolationCount)
        assertEquals(2, allFixed.fixedDefectCount)
    }

    @Test
    fun `AuditReportFormatter formats json sarif junit and markdown with XML escaping and baseline deltas`() {
        val baseline = sampleReport(smallW = 32, smallH = 36, defectSev = "warning")
        val current = sampleReport(smallW = 16, smallH = 20, defectSev = "error")
        val diff = AuditBaselineDiff.compare(baseline, current)

        val deltaLines = AuditReportFormatter.formatBaselineDeltaLines(diff)
        assertTrue(deltaLines[0].contains("BASELINE REGRESSION DELTA"))
        assertTrue(deltaLines[1].contains("worsened=1"))
        assertTrue(deltaLines[2].contains("worsened=1"))

        val jsonWithDiff = AuditReportFormatter.format(current, "json", diff)
        assertTrue(jsonWithDiff.contains("\"baseline_diff\""))
        val plainText = AuditReportFormatter.format(current, "text", null)
        assertTrue(plainText.contains("\"activity\": \"CartActivity\""))

        // SARIF with and without baselineDiff
        val sarifFull = AuditReportFormatter.format(current, "sarif", null)
        val sarifRoot = SafeJson.parseObjectOrNull(sarifFull)!!
        assertEquals("2.1.0", SafeJson.strOrNull(sarifRoot["version"]))
        val sarifResults = sarifRoot["runs"]!!.jsonArray[0].jsonObject["results"]!!.jsonArray
        assertEquals(5, sarifResults.size)
        assertEquals("FD-TOUCH-TARGET", SafeJson.strOrNull(sarifResults[0].jsonObject["ruleId"]))
        assertTrue(SafeJson.strOrNull(sarifResults[0].jsonObject["message"]!!.jsonObject["text"])!!.contains("Set minHeight=48dp"))
        assertEquals("error", SafeJson.strOrNull(sarifResults[3].jsonObject["level"]))
        assertTrue(SafeJson.strOrNull(sarifResults[3].jsonObject["message"]!!.jsonObject["text"])!!.contains("Remediation: Add spacing"))
        assertEquals("note", SafeJson.strOrNull(sarifResults[4].jsonObject["level"]))

        val sarifDiff = SafeJson.parseObjectOrNull(AuditReportFormatter.format(current, "SARIF", diff))!!
        assertEquals(2, sarifDiff["runs"]!!.jsonArray[0].jsonObject["results"]!!.jsonArray.size)

        // JUnit XML with failures + XML special characters and clean empty pass
        val junit = AuditReportFormatter.format(current, "junit", null)
        assertTrue(junit.contains("""tests="5" failures="5" errors="0""""))
        assertTrue(junit.contains("&lt;thumbnail&gt; &amp; &quot;badge&quot;"))
        assertTrue(junit.contains("""name="CartActivity::btn_small""""))

        val emptyReport = SafeJson.parseObjectOrNull("""{"activity":"EmptyAct'&<>\"","interactive_elements":[],"defects":[]}""")!!
        val junitClean = AuditReportFormatter.format(emptyReport, "junit", null)
        assertTrue(junitClean.contains("""tests="1" failures="0" errors="0""""))
        assertTrue(junitClean.contains("&apos;&amp;&lt;&gt;&quot;"))

        // Markdown with and without baselineDiff
        val md = AuditReportFormatter.format(current, "markdown", diff)
        assertTrue(md.contains("## Flow Debugger Audit: `CartActivity` (`flow-debugger-sdk`)"))
        assertTrue(md.contains("| Touch Targets (< 48dp) | 2 | 1 |"))
        assertTrue(md.contains("| Layout & A11y Defects | 2 | 1 |"))
        assertTrue(md.contains("| Fixed Since Baseline | - | 0 |"))
        assertTrue(md.contains("### Touch Target Violations"))
        assertTrue(md.contains("Set minHeight=48dp"))
        assertTrue(md.contains("### Layout & Accessibility Defects"))
        assertTrue(md.contains("[ERROR / overlap]"))

        val mdEmpty = AuditReportFormatter.format(emptyReport, "markdown", null)
        assertFalse(mdEmpty.contains("### Touch Target Violations"))
        assertFalse(mdEmpty.contains("### Layout & Accessibility Defects"))
    }

    @Test
    fun `AuditBaselineDiff and AuditReportFormatter handle missing optional fields fallback deficits and fixed counts`() {
        val base = SafeJson.parseObjectOrNull(
            """
            {
              "activity": "SparseAct",
              "target_threshold_dp": 48,
              "interactive_elements": [
                { "id": "fallback_w", "class": "Btn", "passes_48dp": false, "width_dp": 40, "height_dp": 48 },
                { "id": "fixed_btn", "class": "Btn", "passes_48dp": false, "width_dp": 20, "height_dp": 20 }
              ],
              "defects": [
                { "type": "overlap", "element_id": "lbl_a", "severity": "info", "message": "info msg" },
                { "type": "clipping", "element_id": "lbl_fixed", "severity": "warning", "message": "fixed msg" }
              ]
            }
            """.trimIndent()
        )!!
        val curr = SafeJson.parseObjectOrNull(
            """
            {
              "interactive_elements": [
                { "id": "fallback_w", "class": "Btn", "passes_48dp": false, "width_dp": 30, "height_dp": 48 },
                { "passes_48dp": false }
              ],
              "defects": [
                { "type": "overlap", "element_id": "lbl_a", "severity": "warning", "message": "warn msg" },
                {}
              ]
            }
            """.trimIndent()
        )!!

        val diff = AuditBaselineDiff.compare(base, curr)
        assertEquals(1, diff.newTouchViolations.size)
        assertEquals(1, diff.worsenedTouchViolations.size)
        assertEquals(1, diff.fixedTouchViolationCount)
        assertEquals(1, diff.newDefects.size)
        assertEquals(1, diff.worsenedDefects.size)
        assertEquals(1, diff.fixedDefectCount)

        // Markdown shows fixed sum (1 + 1 = 2) and defaults for sparse elements
        val md = AuditReportFormatter.format(curr, "markdown", diff)
        assertTrue(md.contains("## Flow Debugger Audit: `UnknownScreen` (`flow-debugger`)"))
        assertTrue(md.contains("| Fixed Since Baseline | - | 2 |"))
        assertTrue(md.contains("**`unknown`**: `0x0dp`"))
        assertTrue(md.contains("**[WARNING / defect]** `unknown`: "))

        // SARIF and JUnit handle sparse elements & unknown defaults cleanly
        val sarif = AuditReportFormatter.format(curr, "sarif", null)
        assertTrue(sarif.contains("Touch target 'unknown' is 0x0dp (< 48dp)."))
        assertTrue(sarif.contains("FD-DEFECT-UNKNOWN"))

        val junit = AuditReportFormatter.format(curr, "junit", null)
        assertTrue(junit.contains("Touch target unknown is 0x0dp"))
        assertTrue(junit.contains("""classname="flow_debugger.defect.defect""""))
        assertTrue(junit.contains("""name="UnknownScreen::unknown""""))

        // Non-null diff with 0 regressions leaves SARIF results empty
        val cleanDiff = AuditBaselineDiff.compare(curr, curr)
        val cleanSarif = SafeJson.parseObjectOrNull(AuditReportFormatter.format(curr, "sarif", cleanDiff))!!
        assertEquals(0, cleanSarif["runs"]!!.jsonArray[0].jsonObject["results"]!!.jsonArray.size)
    }
}
