package com.jefferyforbes.flowdebugger.cli.audit

import com.jefferyforbes.flowdebugger.cli.CLI_VERSION
import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Renders Flow Debugger audit reports and optional baseline diffs in CI-friendly formats
 * (`json`, `sarif`, `junit`, `markdown`, and human `text` deltas).
 */
internal object AuditReportFormatter {

    val VALID_FORMATS = setOf("text", "json", "sarif", "junit", "markdown")

    private val prettyJson = Json { prettyPrint = true; encodeDefaults = true }

    fun format(
        report: JsonObject,
        format: String,
        baselineDiff: AuditBaselineDiff.DiffSummary? = null
    ): String = when (format.lowercase()) {
        "sarif" -> formatSarif(report, baselineDiff)
        "junit" -> formatJunitXml(report, baselineDiff)
        "markdown" -> formatMarkdown(report, baselineDiff)
        "json" -> formatJsonWithOptionalDiff(report, baselineDiff)
        else -> formatJsonWithOptionalDiff(report, baselineDiff)
    }

    private fun formatJsonWithOptionalDiff(
        report: JsonObject,
        baselineDiff: AuditBaselineDiff.DiffSummary?
    ): String {
        if (baselineDiff == null) {
            return prettyJson.encodeToString(JsonObject.serializer(), report)
        }
        val combined = buildJsonObject {
            put("report", report)
            put("baseline_diff", baselineDiff.toJsonObject())
        }
        return prettyJson.encodeToString(JsonObject.serializer(), combined)
    }

    fun formatBaselineDeltaLines(diff: AuditBaselineDiff.DiffSummary): List<String> = buildList {
        add("BASELINE REGRESSION DELTA:")
        add(" Touch Regressions: new=${diff.newTouchViolations.size}, worsened=${diff.worsenedTouchViolations.size}, fixed=${diff.fixedTouchViolationCount}, unchanged=${diff.unchangedTouchViolationCount}")
        add(" Defect Regressions: new=${diff.newDefects.size}, worsened=${diff.worsenedDefects.size}, fixed=${diff.fixedDefectCount}, unchanged=${diff.unchangedDefectCount}")
        add("--------------------------------------------------------------------------------")
    }

    fun formatSarif(
        report: JsonObject,
        baselineDiff: AuditBaselineDiff.DiffSummary? = null
    ): String {
        val activity = SafeJson.strOrNull(report["activity"]) ?: "UnknownScreen"
        val touchItems = selectReportedTouchViolations(report, baselineDiff)
        val defectItems = selectReportedDefects(report, baselineDiff)

        val results = buildJsonArray {
            touchItems.forEach { elem -> add(buildTouchSarifResult(activity, elem)) }
            defectItems.forEach { defect -> add(buildDefectSarifResult(activity, defect)) }
        }
        val root = buildJsonObject {
            put("\$schema", "https://json.schemastore.org/sarif-2.1.0.json")
            put("version", "2.1.0")
            put(
                "runs",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put(
                                "tool",
                                buildJsonObject {
                                    put(
                                        "driver",
                                        buildJsonObject {
                                            put("name", "flow_debugger")
                                            put("version", CLI_VERSION)
                                        }
                                    )
                                }
                            )
                            put("results", results)
                        }
                    )
                }
            )
        }
        return prettyJson.encodeToString(JsonObject.serializer(), root)
    }

    private fun buildTouchSarifResult(activity: String, elem: JsonObject): JsonObject {
        val id = SafeJson.strOrNull(elem["id"]) ?: "unknown"
        val w = SafeJson.intOrNull(elem["width_dp"]) ?: 0
        val h = SafeJson.intOrNull(elem["height_dp"]) ?: 0
        val target = SafeJson.intOrNull(elem["target_threshold_dp"]) ?: 48
        val remediation = SafeJson.strOrNull(elem["suggested_remediation"]).orEmpty()
        val msg = "Touch target '$id' is ${w}x${h}dp (< ${target}dp). $remediation".trim()
        return buildJsonObject {
            put("ruleId", "FD-TOUCH-TARGET")
            put("level", "error")
            put("message", buildJsonObject { put("text", msg) })
            put("locations", buildLogicalLocations("$activity/$id"))
        }
    }

    private fun buildDefectSarifResult(activity: String, defect: JsonObject): JsonObject {
        val type = SafeJson.strOrNull(defect["type"]) ?: "unknown"
        val id = SafeJson.strOrNull(defect["element_id"]) ?: "unknown"
        val message = SafeJson.strOrNull(defect["message"]) ?: type
        val remediation = SafeJson.strOrNull(defect["suggested_remediation"])
        val fullMsg = if (remediation.isNullOrBlank()) message else "$message Remediation: $remediation"
        val sarifLevel = when (SafeJson.strOrNull(defect["severity"])?.lowercase()) {
            "error" -> "error"
            "info" -> "note"
            else -> "warning"
        }
        return buildJsonObject {
            put("ruleId", "FD-DEFECT-${type.uppercase()}")
            put("level", sarifLevel)
            put("message", buildJsonObject { put("text", fullMsg) })
            put("locations", buildLogicalLocations("$activity/$id"))
        }
    }

    private fun buildLogicalLocations(fqn: String): JsonArray = buildJsonArray {
        add(
            buildJsonObject {
                put(
                    "logicalLocations",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("fullyQualifiedName", fqn)
                                put("kind", "ui-component")
                            }
                        )
                    }
                )
            }
        )
    }

    fun formatJunitXml(
        report: JsonObject,
        baselineDiff: AuditBaselineDiff.DiffSummary? = null
    ): String {
        val activity = SafeJson.strOrNull(report["activity"]) ?: "UnknownScreen"
        val touchItems = selectReportedTouchViolations(report, baselineDiff)
        val defectItems = selectReportedDefects(report, baselineDiff)
        val failureCount = touchItems.size + defectItems.size
        val testCount = maxOf(1, failureCount)

        return buildString {
            append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
            append("""<testsuite name="flow_debugger.audit.${escapeXml(activity)}" tests="$testCount" failures="$failureCount" errors="0">""").append('\n')
            if (failureCount == 0) {
                append("""  <testcase classname="flow_debugger.audit" name="${escapeXml(activity)}"/>""").append('\n')
            } else {
                touchItems.forEach { elem ->
                    val id = SafeJson.strOrNull(elem["id"]) ?: "unknown"
                    val w = SafeJson.intOrNull(elem["width_dp"]) ?: 0
                    val h = SafeJson.intOrNull(elem["height_dp"]) ?: 0
                    val msg = "Touch target $id is ${w}x${h}dp"
                    append("""  <testcase classname="flow_debugger.touch" name="${escapeXml("$activity::$id")}">""").append('\n')
                    append("""    <failure type="TouchTargetViolation" message="${escapeXml(msg)}"/>""").append('\n')
                    append("""  </testcase>""").append('\n')
                }
                defectItems.forEach { defect ->
                    val type = SafeJson.strOrNull(defect["type"]) ?: "defect"
                    val id = SafeJson.strOrNull(defect["element_id"]) ?: "unknown"
                    val msg = SafeJson.strOrNull(defect["message"]) ?: type
                    append("""  <testcase classname="flow_debugger.defect.${escapeXml(type)}" name="${escapeXml("$activity::$id")}">""").append('\n')
                    append("""    <failure type="${escapeXml(type)}" message="${escapeXml(msg)}"/>""").append('\n')
                    append("""  </testcase>""").append('\n')
                }
            }
            append("</testsuite>")
        }
    }

    fun formatMarkdown(
        report: JsonObject,
        baselineDiff: AuditBaselineDiff.DiffSummary? = null
    ): String {
        val activity = SafeJson.strOrNull(report["activity"]) ?: "UnknownScreen"
        val source = SafeJson.strOrNull(report["audit_source"]) ?: "flow-debugger"
        val threshold = SafeJson.intOrNull(report["target_threshold_dp"]) ?: 48
        val totalViolations = SafeJson.intOrNull(report["touch_target_violations_count"]) ?: 0
        val totalDefects = SafeJson.intOrNull(report["layout_issues_count"]) ?: 0
        val touchItems = selectReportedTouchViolations(report, baselineDiff)
        val defectItems = selectReportedDefects(report, baselineDiff)

        return buildString {
            appendLine("## Flow Debugger Audit: `$activity` (`$source`)")
            appendLine()
            appendLine("| Metric | Total | Reported Regressions |")
            appendLine("| --- | ---: | ---: |")
            appendLine("| Touch Targets (< ${threshold}dp) | $totalViolations | ${touchItems.size} |")
            appendLine("| Layout & A11y Defects | $totalDefects | ${defectItems.size} |")
            baselineDiff?.let {
                appendLine("| Fixed Since Baseline | - | ${it.fixedTouchViolationCount + it.fixedDefectCount} |")
            }
            appendMarkdownTouchSection(touchItems)
            appendMarkdownDefectSection(defectItems)
        }.trimEnd()
    }

    private fun StringBuilder.appendMarkdownTouchSection(touchItems: List<JsonObject>) {
        if (touchItems.isEmpty()) return
        appendLine()
        appendLine("### Touch Target Violations")
        touchItems.take(20).forEach { elem ->
            val id = SafeJson.strOrNull(elem["id"]) ?: "unknown"
            val w = SafeJson.intOrNull(elem["width_dp"]) ?: 0
            val h = SafeJson.intOrNull(elem["height_dp"]) ?: 0
            val fix = SafeJson.strOrNull(elem["suggested_remediation"])?.let { " — `$it`" }.orEmpty()
            appendLine("- **`$id`**: `${w}x${h}dp`$fix")
        }
    }

    private fun StringBuilder.appendMarkdownDefectSection(defectItems: List<JsonObject>) {
        if (defectItems.isEmpty()) return
        appendLine()
        appendLine("### Layout & Accessibility Defects")
        defectItems.take(20).forEach { defect ->
            val sev = SafeJson.strOrNull(defect["severity"])?.uppercase() ?: "WARNING"
            val type = SafeJson.strOrNull(defect["type"]) ?: "defect"
            val id = SafeJson.strOrNull(defect["element_id"]) ?: "unknown"
            val msg = SafeJson.strOrNull(defect["message"]) ?: ""
            appendLine("- **[$sev / $type]** `$id`: $msg")
        }
    }

    private fun selectReportedTouchViolations(
        report: JsonObject,
        baselineDiff: AuditBaselineDiff.DiffSummary?
    ): List<JsonObject> {
        if (baselineDiff != null) {
            return baselineDiff.newTouchViolations + baselineDiff.worsenedTouchViolations
        }
        return SafeJson.arrayOrNull(report["interactive_elements"])
            ?.mapNotNull { SafeJson.objOrNull(it) }
            ?.filter { SafeJson.boolOrNull(it["passes_48dp"]) == false }
            .orEmpty()
    }

    private fun selectReportedDefects(
        report: JsonObject,
        baselineDiff: AuditBaselineDiff.DiffSummary?
    ): List<JsonObject> {
        if (baselineDiff != null) {
            return baselineDiff.newDefects + baselineDiff.worsenedDefects
        }
        return SafeJson.arrayOrNull(report["defects"])
            ?.mapNotNull { SafeJson.objOrNull(it) }
            .orEmpty()
    }

    private fun escapeXml(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }
}
