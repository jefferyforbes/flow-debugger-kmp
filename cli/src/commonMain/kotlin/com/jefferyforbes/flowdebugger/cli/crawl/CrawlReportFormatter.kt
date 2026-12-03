package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CLI_VERSION
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Formats [CrawlResult] and optional [CrawlBaselineDiffResult] into CI and human-readable outputs
 * (`text`, `json`, `sarif`, `junit`, and `markdown`).
 */
internal object CrawlReportFormatter {

    val VALID_FORMATS = setOf("text", "json", "sarif", "junit", "markdown")

    private const val MAX_MARKDOWN_ITEMS = 20

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    fun format(
        result: CrawlResult,
        format: String,
        baselineDiff: CrawlBaselineDiffResult? = null
    ): String = when (format.lowercase()) {
        "json" -> formatJson(result, baselineDiff)
        "sarif" -> formatSarif(result, baselineDiff)
        "junit" -> formatJunitXml(result, baselineDiff)
        "markdown" -> formatMarkdown(result, baselineDiff)
        else -> formatText(result, baselineDiff)
    }

    fun formatJson(
        result: CrawlResult,
        baselineDiff: CrawlBaselineDiffResult? = null
    ): String {
        if (baselineDiff == null) {
            return prettyJson.encodeToString(result)
        }
        val combined = buildJsonObject {
            put("crawl", prettyJson.encodeToJsonElement(CrawlResult.serializer(), result))
            put("baseline_diff", prettyJson.encodeToJsonElement(CrawlBaselineDiffResult.serializer(), baselineDiff))
        }
        return prettyJson.encodeToString(JsonObject.serializer(), combined)
    }

    fun formatText(
        result: CrawlResult,
        baselineDiff: CrawlBaselineDiffResult? = null
    ): String = buildString {
        appendLine("States Discovered:       ${result.totalStatesDiscovered}")
        appendLine("Total Actions Executed:  ${result.totalStepsExecuted}")
        appendLine("Touch Target Violations: ${result.totalViolationsCount}")
        if (result.retriedTransitionsCount > 0 || result.quarantinedFlakes.isNotEmpty()) {
            appendLine("Retried Transitions:     ${result.retriedTransitionsCount}")
            appendLine("Quarantined Flakes:      ${result.quarantinedFlakes.size}")
        }
        if (!result.isSuccess && !result.errorMessage.isNullOrBlank()) {
            appendLine("Error:                   ${result.errorMessage}")
        }
        if (baselineDiff != null) {
            for (line in formatBaselineDeltaLines(baselineDiff)) {
                appendLine(line)
            }
        }
        append(result.graph.toMermaidDiagram().trimEnd())
    }

    fun formatBaselineDeltaLines(diff: CrawlBaselineDiffResult): List<String> = buildList {
        add("BASELINE STATE-GRAPH DIFF:")
        add(
            " Unreachable Screens: ${diff.unreachableScreens.size} | " +
                "Dead-End Transitions: ${diff.deadEndTransitions.size} | " +
                "New Violations: ${diff.newViolations.size}"
        )
        add(
            " Fixed Violations: ${diff.fixedViolations.size} | " +
                "New Screens: ${diff.newScreens.size} | " +
                "Unchanged: ${diff.unchangedScreensCount} | " +
                "Structurally Matched: ${diff.structurallyMatchedScreensCount}"
        )
        for (screen in diff.unreachableScreens.take(5)) {
            add("  [unreachable/${screen.reason}] ${screen.activity} (${screen.hash.take(8)})")
        }
        for (edge in diff.deadEndTransitions.take(5)) {
            add("  [dead_end/${edge.reason}] ${edge.fromActivity} ${edge.actionType} -> ${edge.targetElementId}")
        }
        for (viol in diff.newViolations.take(5)) {
            val target = viol.elementId ?: viol.stateHash.take(8)
            add("  [violation/${viol.kind}] ${viol.activity} ($target): ${viol.detail ?: viol.kind}")
        }
        add("--------------------------------------------------------------------------------")
    }

    fun formatSarif(
        result: CrawlResult,
        baselineDiff: CrawlBaselineDiffResult? = null
    ): String {
        val sarifResults = buildJsonArray {
            if (!result.isSuccess) {
                add(
                    buildSarifEntry(
                        ruleId = "FD-CRAWL-FAILURE",
                        level = "error",
                        message = result.errorMessage ?: "Crawl execution failed.",
                        fqn = "crawl/execution"
                    )
                )
            }
            if (baselineDiff != null) {
                appendBaselineSarifResults(baselineDiff)
            } else {
                appendDirectCrawlSarifResults(result)
            }
            appendQuarantinedFlakeSarifResults(result.quarantinedFlakes)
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
                            put("results", sarifResults)
                        }
                    )
                }
            )
        }
        return prettyJson.encodeToString(JsonObject.serializer(), root)
    }

    private fun JsonArrayBuilder.appendBaselineSarifResults(diff: CrawlBaselineDiffResult) {
        for (screen in diff.unreachableScreens) {
            add(
                buildSarifEntry(
                    ruleId = "FD-CRAWL-UNREACHABLE-SCREEN",
                    level = "error",
                    message = "Screen '${screen.activity}' (${screen.hash.take(8)}) became unreachable (${screen.reason}).",
                    fqn = "${screen.activity}/${screen.hash}"
                )
            )
        }
        for (edge in diff.deadEndTransitions) {
            val act = edge.fromActivity.ifBlank { "UnknownScreen" }
            add(
                buildSarifEntry(
                    ruleId = "FD-CRAWL-DEAD-END-TRANSITION",
                    level = "error",
                    message = "Transition '${edge.actionType}' on '${edge.targetElementId}' from ${edge.fromHash.take(8)} failed (${edge.reason}).",
                    fqn = "$act/${edge.targetElementId}"
                )
            )
        }
        for (viol in diff.newViolations) {
            val ruleId = if (viol.kind.startsWith("layout_defect")) "FD-CRAWL-LAYOUT-DEFECT" else "FD-TOUCH-TARGET"
            val target = viol.elementId ?: viol.stateHash.take(8)
            add(
                buildSarifEntry(
                    ruleId = ruleId,
                    level = "error",
                    message = "${viol.detail ?: viol.kind} (${viol.activity})",
                    fqn = "${viol.activity}/$target"
                )
            )
        }
    }

    private fun JsonArrayBuilder.appendDirectCrawlSarifResults(result: CrawlResult) {
        for (node in result.graph.nodes.values) {
            for (elem in node.interactiveElements) {
                if (!elem.passes48dp) {
                    add(
                        buildSarifEntry(
                            ruleId = "FD-TOUCH-TARGET",
                            level = "error",
                            message = "Touch target '${elem.id}' on '${node.activityName}' is ${elem.widthDp}x${elem.heightDp}dp.",
                            fqn = "${node.activityName}/${elem.id}"
                        )
                    )
                }
            }
            if (node.layoutDefectsCount > 0) {
                add(
                    buildSarifEntry(
                        ruleId = "FD-CRAWL-LAYOUT-DEFECT",
                        level = "warning",
                        message = "Screen '${node.activityName}' has ${node.layoutDefectsCount} layout defects.",
                        fqn = "${node.activityName}/${node.hash}"
                    )
                )
            }
        }
    }

    private fun JsonArrayBuilder.appendQuarantinedFlakeSarifResults(flakes: List<CrawlFlakeRecord>) {
        for (flake in flakes) {
            val act = flake.activity.ifBlank { "UnknownScreen" }
            add(
                buildSarifEntry(
                    ruleId = "FD-CRAWL-FLAKE-QUARANTINED",
                    level = "note",
                    message = "Quarantined transient ${flake.actionType} flake on '${flake.targetElementId}' (${flake.failureReason}, attempts=${flake.attemptCount}, recovered=${flake.recovered}).",
                    fqn = "$act/${flake.targetElementId}"
                )
            )
        }
    }

    private fun buildSarifEntry(
        ruleId: String,
        level: String,
        message: String,
        fqn: String
    ): JsonObject = buildJsonObject {
        put("ruleId", ruleId)
        put("level", level)
        put("message", buildJsonObject { put("text", message) })
        put("locations", buildLocations(fqn))
    }

    private fun buildLocations(fqn: String): JsonArray = buildJsonArray {
        val artifactUri = sanitizeSarifArtifactUri(fqn)
        add(
            buildJsonObject {
                put(
                    "physicalLocation",
                    buildJsonObject {
                        put(
                            "artifactLocation",
                            buildJsonObject {
                                put("uri", artifactUri)
                            }
                        )
                        put(
                            "region",
                            buildJsonObject {
                                put("startLine", 1)
                            }
                        )
                    }
                )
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

    private fun sanitizeSarifArtifactUri(fqn: String): String {
        val cleaned = fqn
            .replace('\\', '/')
            .split('/')
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .joinToString("/") { segment ->
                segment.map { ch ->
                    if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-' || ch == ':') ch else '_'
                }.joinToString("").trim('.')
            }
            .trim('/')
        return if (cleaned.isBlank()) "flow-debugger/crawl/crawl-report.json" else "flow-debugger/crawl/$cleaned"
    }

    fun formatJunitXml(
        result: CrawlResult,
        baselineDiff: CrawlBaselineDiffResult? = null
    ): String {
        val failures = collectJunitFailures(result, baselineDiff)
        val failureCount = failures.size
        val testCount = maxOf(1, failureCount)

        return buildString {
            append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
            append("""<testsuite name="flow_debugger.crawl" tests="$testCount" failures="$failureCount" errors="0">""").append('\n')
            if (failureCount == 0) {
                append("""  <testcase classname="flow_debugger.crawl" name="crawl_passed"/>""").append('\n')
            } else {
                for ((cls, name, failureTuple) in failures) {
                    val (type, msg) = failureTuple
                    append("""  <testcase classname="${escapeXml(cls)}" name="${escapeXml(name)}">""").append('\n')
                    append("""    <failure type="${escapeXml(type)}" message="${escapeXml(msg)}"/>""").append('\n')
                    append("""  </testcase>""").append('\n')
                }
            }
            append("</testsuite>")
        }
    }

    private data class JunitFailureCase(
        val className: String,
        val testName: String,
        val typeAndMessage: Pair<String, String>
    )

    private fun collectJunitFailures(
        result: CrawlResult,
        baselineDiff: CrawlBaselineDiffResult?
    ): List<JunitFailureCase> = buildList {
        if (!result.isSuccess) {
            add(
                JunitFailureCase(
                    className = "flow_debugger.crawl.execution",
                    testName = "crawl_execution",
                    typeAndMessage = "CrawlExecutionFailure" to (result.errorMessage ?: "Crawl execution failed.")
                )
            )
        }
        if (baselineDiff != null) {
            appendBaselineJunitFailures(baselineDiff)
        } else {
            appendDirectJunitFailures(result)
        }
    }

    private fun MutableList<JunitFailureCase>.appendBaselineJunitFailures(diff: CrawlBaselineDiffResult) {
        for (screen in diff.unreachableScreens) {
            add(
                JunitFailureCase(
                    className = "flow_debugger.crawl.unreachable",
                    testName = "${screen.activity}::${screen.hash.take(8)}",
                    typeAndMessage = screen.reason to "Screen '${screen.activity}' is unreachable (${screen.reason})"
                )
            )
        }
        for (edge in diff.deadEndTransitions) {
            val act = edge.fromActivity.ifBlank { "UnknownScreen" }
            add(
                JunitFailureCase(
                    className = "flow_debugger.crawl.transition",
                    testName = "$act::${edge.actionType}::${edge.targetElementId}",
                    typeAndMessage = edge.reason to "Dead-end transition ${edge.actionType} on ${edge.targetElementId} (${edge.reason})"
                )
            )
        }
        for (viol in diff.newViolations) {
            val target = viol.elementId ?: viol.stateHash.take(8)
            add(
                JunitFailureCase(
                    className = "flow_debugger.crawl.violation",
                    testName = "${viol.activity}::$target",
                    typeAndMessage = viol.kind to (viol.detail ?: viol.kind)
                )
            )
        }
    }

    private fun MutableList<JunitFailureCase>.appendDirectJunitFailures(result: CrawlResult) {
        for (node in result.graph.nodes.values) {
            for (elem in node.interactiveElements) {
                if (!elem.passes48dp) {
                    add(
                        JunitFailureCase(
                            className = "flow_debugger.touch",
                            testName = "${node.activityName}::${elem.id}",
                            typeAndMessage = "TouchTargetViolation" to "Touch target ${elem.id} is ${elem.widthDp}x${elem.heightDp}dp"
                        )
                    )
                }
            }
            if (node.layoutDefectsCount > 0) {
                add(
                    JunitFailureCase(
                        className = "flow_debugger.layout",
                        testName = "${node.activityName}::${node.hash.take(8)}",
                        typeAndMessage = "LayoutDefect" to "Screen ${node.activityName} has ${node.layoutDefectsCount} layout defects"
                    )
                )
            }
        }
    }

    fun formatMarkdown(
        result: CrawlResult,
        baselineDiff: CrawlBaselineDiffResult? = null
    ): String = buildString {
        appendLine("## Flow Debugger Crawl")
        appendLine()
        appendLine("| Metric | Value |")
        appendLine("| --- | ---: |")
        appendLine("| Status | ${if (result.isSuccess) "PASS" else "FAIL"} |")
        appendLine("| States Discovered | ${result.totalStatesDiscovered} |")
        appendLine("| Actions Executed | ${result.totalStepsExecuted} |")
        appendLine("| Touch Target Violations | ${result.totalViolationsCount} |")
        appendLine("| Reproducer Bundles | ${result.reproducerBundles.size} |")
        appendLine("| Retried Transitions | ${result.retriedTransitionsCount} |")
        appendLine("| Quarantined Flakes | ${result.quarantinedFlakes.size} |")
        baselineDiff?.let { diff ->
            appendLine("| Unreachable Screens | ${diff.unreachableScreens.size} |")
            appendLine("| Dead-End Transitions | ${diff.deadEndTransitions.size} |")
            appendLine("| New Violations | ${diff.newViolations.size} |")
            appendLine("| Fixed Violations | ${diff.fixedViolations.size} |")
            appendLine("| New Screens | ${diff.newScreens.size} |")
            appendLine("| Unchanged Screens | ${diff.unchangedScreensCount} |")
            appendLine("| Structurally Matched Screens | ${diff.structurallyMatchedScreensCount} |")
            appendLine("| Has Regressions | ${diff.hasRegressions} |")
        }
        if (baselineDiff != null) {
            appendMarkdownDiffSections(baselineDiff)
        } else {
            appendMarkdownDirectViolations(result)
        }
        appendMarkdownBundlesSection(result.reproducerBundles)
        appendMarkdownFlakesSection(result.quarantinedFlakes)
    }.trimEnd()

    private fun StringBuilder.appendMarkdownDiffSections(diff: CrawlBaselineDiffResult) {
        if (diff.unreachableScreens.isNotEmpty()) {
            appendLine()
            appendLine("### Unreachable Screens (${diff.unreachableScreens.size})")
            diff.unreachableScreens.take(MAX_MARKDOWN_ITEMS).forEach { s ->
                appendLine("- **`${escapeMarkdownInline(s.activity)}`** (`${escapeMarkdownInline(s.hash.take(8))}`) — `${escapeMarkdownInline(s.reason)}`")
            }
        }
        if (diff.deadEndTransitions.isNotEmpty()) {
            appendLine()
            appendLine("### Dead-End Transitions (${diff.deadEndTransitions.size})")
            diff.deadEndTransitions.take(MAX_MARKDOWN_ITEMS).forEach { t ->
                val act = escapeMarkdownInline(t.fromActivity.ifBlank { t.fromHash.take(8) })
                appendLine("- **`$act`** `${escapeMarkdownInline(t.actionType)}` on `${escapeMarkdownInline(t.targetElementId)}` — `${escapeMarkdownInline(t.reason)}`")
            }
        }
        if (diff.newViolations.isNotEmpty()) {
            appendLine()
            appendLine("### New Violations (${diff.newViolations.size})")
            diff.newViolations.take(MAX_MARKDOWN_ITEMS).forEach { v ->
                val target = escapeMarkdownInline(v.elementId ?: v.stateHash.take(8))
                val detailText = escapeMarkdownInline(v.detail ?: v.kind)
                appendLine("- **[${escapeMarkdownInline(v.kind)}]** `${escapeMarkdownInline(v.activity)}` / `$target`: $detailText")
            }
        }
        if (diff.newScreens.isNotEmpty()) {
            appendLine()
            appendLine("### New Screens (${diff.newScreens.size})")
            diff.newScreens.take(MAX_MARKDOWN_ITEMS).forEach { s ->
                appendLine("- **`${escapeMarkdownInline(s.activity)}`** (`${escapeMarkdownInline(s.hash.take(8))}`)")
            }
        }
    }

    private fun StringBuilder.appendMarkdownDirectViolations(result: CrawlResult) {
        val directViolations = buildList {
            for (node in result.graph.nodes.values) {
                for (elem in node.interactiveElements) {
                    if (!elem.passes48dp) {
                        add("`${escapeMarkdownInline(node.activityName)}` / `${escapeMarkdownInline(elem.id)}`: `${elem.widthDp}x${elem.heightDp}dp`")
                    }
                }
            }
        }
        if (directViolations.isEmpty()) return
        appendLine()
        appendLine("### Touch Target Violations (${directViolations.size})")
        directViolations.take(MAX_MARKDOWN_ITEMS).forEach { line ->
            appendLine("- $line")
        }
    }

    private fun StringBuilder.appendMarkdownBundlesSection(bundles: List<ReproducerBundleInfo>) {
        if (bundles.isEmpty()) return
        appendLine()
        appendLine("### Reproducer Bundles (${bundles.size})")
        bundles.take(MAX_MARKDOWN_ITEMS).forEach { b ->
            appendLine("- **[${escapeMarkdownInline(b.reason.wireName())}]** `${escapeMarkdownInline(b.bundleDir)}` (steps=${b.stepCount}, manifest=`${escapeMarkdownInline(b.manifestPath)}`)")
        }
    }

    private fun StringBuilder.appendMarkdownFlakesSection(flakes: List<CrawlFlakeRecord>) {
        if (flakes.isEmpty()) return
        appendLine()
        appendLine("### Quarantined Flakes (${flakes.size})")
        flakes.take(MAX_MARKDOWN_ITEMS).forEach { f ->
            val screen = escapeMarkdownInline(f.activity.ifBlank { f.fromHash.take(8) })
            appendLine("- **`$screen`** `${escapeMarkdownInline(f.actionType)}` on `${escapeMarkdownInline(f.targetElementId)}` (`${escapeMarkdownInline(f.failureReason)}`, attempts=${f.attemptCount}, recovered=${f.recovered})")
        }
    }

    private fun escapeMarkdownInline(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            val code = ch.code
            when {
                ch == '\r' || ch == '\n' || ch == '\t' -> append(' ')
                code < 0x20 || code == 0x7F -> Unit
                ch == '`' -> append('\'')
                else -> append(ch)
            }
        }
    }.trim()

    private fun escapeXml(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            val code = ch.code
            val isIllegalXml10 = (code < 0x20 && ch != '\t' && ch != '\n' && ch != '\r') ||
                code == 0x7F ||
                code == 0xFFFE ||
                code == 0xFFFF
            if (isIllegalXml10) continue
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
