package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli.intField
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli.strField
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.AdbTransportError
import com.jefferyforbes.flowdebugger.cli.audit.AuditBaselineDiff
import com.jefferyforbes.flowdebugger.cli.audit.AuditReportFormatter
import com.jefferyforbes.flowdebugger.cli.ios.IosSimctlClient
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlinx.serialization.json.JsonObject

/**
 * Audit command dispatch, transport routing, baseline diff evaluation, and report formatting
 * extracted from [FlowDebuggerCli].
 */
internal object CliAuditHandler {

    fun cmdAudit(
        device: String?,
        explicitPackage: String?,
        config: FlowDebuggerCli.AuditCommandConfig
    ): Int {
        if (FlowDebuggerCli.driverModeOverride == "devserver") return cmdAuditDevServer(device, explicitPackage, config)
        if (FlowDebuggerCli.driverModeOverride == "simctl") return cmdAuditSimctl(device, explicitPackage, config)
        if (FlowDebuggerCli.driverModeOverride == AdbAuditClient.DRIVER_AUTO) {
            CliDevServerBridge.tryResolveForSimctlOrDevServer(
                FlowDebuggerCli.driverModeOverride,
                device,
                explicitPackage
            )?.let { endpoint ->
                val reply = DevServerClient.fetchAuditJson(endpoint, config.minTouchTargetDp)
                if (CliDevServerBridge.checkReply("audit", reply) != 0) return 1
                return processAuditJson(reply.body, config)
            }
        }
        val pkg = FlowDebuggerCli.resolveValidatedPackage(explicitPackage, device) ?: return 1

        val client = FlowDebuggerCli.auditClientFor(device)
        val rawJson = client.captureAuditJson(pkg, config.minTouchTargetDp)
        if (rawJson.isNullOrBlank()) {
            val err = client.lastTransportError
            if (err is AdbTransportError.FlagSecureBlocked) {
                FlowDebuggerCli.printError("[-] Blocked: ${err.message}")
                return 2
            }
            FlowDebuggerCli.printError("[-] Error: Failed to retrieve layout audit JSON from device.")
            return 1
        }
        return processAuditJson(rawJson, config)
    }

    private fun cmdAuditDevServer(
        device: String?,
        explicitPackage: String?,
        config: FlowDebuggerCli.AuditCommandConfig
    ): Int {
        val endpoint = CliDevServerBridge.requireEndpoint(device, explicitPackage) ?: return 1
        val reply = DevServerClient.fetchAuditJson(endpoint, config.minTouchTargetDp)
        if (CliDevServerBridge.checkReply("audit", reply) != 0) return 1
        return processAuditJson(reply.body, config)
    }

    private fun cmdAuditSimctl(
        device: String?,
        explicitPackage: String?,
        config: FlowDebuggerCli.AuditCommandConfig
    ): Int {
        val bundleId = explicitPackage?.takeIf { it.isNotBlank() }
        if (bundleId == null || !CliPlatformUtils.isValidPackageName(bundleId)) {
            FlowDebuggerCli.printError("[-] Error: iOS Simulator audit requires a valid bundle ID via '-p <bundle_id>'.")
            return 1
        }
        val endpoint = DevServerClient.resolveEndpoint(device, bundleId)
        if (endpoint != null) {
            val reply = DevServerClient.fetchAuditJson(endpoint, config.minTouchTargetDp)
            if (CliDevServerBridge.checkReply("audit", reply) != 0) return 1
            return processAuditJson(reply.body, config)
        }
        val rawJson = IosSimctlClient.fetchAuditJson(device, bundleId, config.minTouchTargetDp)
        if (rawJson.isNullOrBlank()) {
            FlowDebuggerCli.printError("[-] Error: Failed to retrieve layout audit JSON from iOS simulator app '$bundleId'.")
            return 1
        }
        return processAuditJson(rawJson, config)
    }

    fun processAuditJson(rawJson: String, config: FlowDebuggerCli.AuditCommandConfig): Int {
        val obj = SafeJson.parseObjectOrNull(rawJson) ?: run {
            FlowDebuggerCli.printError("[-] Error: Malformed audit JSON received.")
            return 1
        }
        val baselineDiff = if (config.baselinePath != null) {
            computeBaselineDiffIfRequested(obj, config.baselinePath) ?: return 1
        } else {
            null
        }
        val effectiveFormat = resolveEffectiveAuditFormat(config)
        val formattedOutput = AuditReportFormatter.format(obj, effectiveFormat, baselineDiff)
        emitAuditOutput(obj, baselineDiff, effectiveFormat, formattedOutput)

        if (!saveAuditOutputIfRequested(config.outputPath, formattedOutput, config.asJson || effectiveFormat != "text")) {
            return 1
        }
        return evaluateAuditAssertions(obj, baselineDiff, config)
    }

    private fun resolveEffectiveAuditFormat(config: FlowDebuggerCli.AuditCommandConfig): String =
        if (config.asJson && config.format == "text") "json" else config.format.lowercase()

    private fun emitAuditOutput(
        obj: JsonObject,
        baselineDiff: AuditBaselineDiff.DiffSummary?,
        effectiveFormat: String,
        formattedOutput: String
    ) {
        if (effectiveFormat != "text") {
            CliRuntime.writeStdoutLine(formattedOutput)
            return
        }
        printHumanAuditReport(obj)
        baselineDiff?.let { diff ->
            AuditReportFormatter.formatBaselineDeltaLines(diff).forEach { CliRuntime.writeStdoutLine(it) }
        }
    }

    private fun computeBaselineDiffIfRequested(
        current: JsonObject,
        baselinePath: String?
    ): AuditBaselineDiff.DiffSummary? {
        if (baselinePath.isNullOrBlank()) return null
        val baselineRaw = CompareFiles.read(baselinePath)
        if (baselineRaw == null) {
            FlowDebuggerCli.printError("[-] Error: Unable to read baseline audit JSON at '$baselinePath'.")
            return null
        }
        val baselineObj = SafeJson.parseObjectOrNull(baselineRaw)
        if (baselineObj == null) {
            FlowDebuggerCli.printError("[-] Error: Malformed baseline JSON at '$baselinePath'.")
            return null
        }
        return AuditBaselineDiff.compare(baselineObj, current)
    }

    private fun evaluateAuditAssertions(
        obj: JsonObject,
        baselineDiff: AuditBaselineDiff.DiffSummary?,
        config: FlowDebuggerCli.AuditCommandConfig
    ): Int {
        if (baselineDiff != null) {
            return if (hasBaselineRegressionFailure(baselineDiff, config)) 1 else 0
        }
        return if (hasDirectAuditFailure(obj, config)) 1 else 0
    }

    private fun hasBaselineRegressionFailure(
        diff: AuditBaselineDiff.DiffSummary,
        config: FlowDebuggerCli.AuditCommandConfig
    ): Boolean = (config.assertTouch && diff.hasTouchRegressions) ||
        (config.assertDefects && diff.hasDefectRegressions)

    private fun hasDirectAuditFailure(obj: JsonObject, config: FlowDebuggerCli.AuditCommandConfig): Boolean {
        val touchFail = config.assertTouch && obj.intField("touch_target_violations_count", 0) > 0
        val defectFail = config.assertDefects && obj.intField("layout_issues_count", 0) > 0
        return touchFail || defectFail
    }

    fun formatHumanAuditLines(obj: JsonObject): List<String> = buildList {
        val activity = obj.strField("activity", "Unknown Activity")
        val density = SafeJson.doubleOrNull(obj["density"]) ?: 1.0
        val screenWidth = obj.intField("screen_width_dp", 0)
        val screenHeight = obj.intField("screen_height_dp", 0)
        val totalViews = obj.intField("total_views_inspected", 0)
        val totalInteractive = obj.intField("total_interactive_elements", 0)
        val targetThreshold = obj.intField("target_threshold_dp", 48)
        val violations = obj.intField("touch_target_violations_count", 0)
        val auditSource = obj.strField("audit_source", "flow-debugger-sdk")
        val defectCount = obj.intField("layout_issues_count", 0)

        add("================================================================================")
        add(" SCREEN LAYOUT AUDIT: $activity")
        add("================================================================================")
        add("Density: ${density}x | Screen: ${screenWidth}x${screenHeight} dp | Target: ${targetThreshold}x${targetThreshold} dp | Source: $auditSource")
        add("Total Views Inspected:       $totalViews")
        add("Interactive Elements Found:  $totalInteractive")
        val statusColor = if (violations == 0) "\u001B[92m" else "\u001B[91m"
        add("Touch Target (<${targetThreshold}dp) Issues: $statusColor$violations\u001B[0m")
        add("Layout & Accessibility Defects: $defectCount")
        add("--------------------------------------------------------------------------------")

        SafeJson.arrayOrNull(obj["defects"])?.takeIf { it.isNotEmpty() }?.let { defects ->
            add("LAYOUT & ACCESSIBILITY DEFECTS:")
            for (item in defects) {
                val d = SafeJson.objOrNull(item) ?: continue
                add(" [DEFECT:${d.strField("type", "defect")}] ${d.strField("element_id", "unknown")}: ${d.strField("message", "")}")
            }
            add("--------------------------------------------------------------------------------")
        }
    }

    fun printHumanAuditReport(obj: JsonObject) {
        val targetThreshold = obj.intField("target_threshold_dp", 48)
        val violations = obj.intField("touch_target_violations_count", 0)
        formatHumanAuditLines(obj).forEach { CliRuntime.writeStdoutLine(it) }
        if (violations > 0) {
            printAuditViolationsList(obj, targetThreshold)
        } else {
            CliRuntime.writeStdoutLine("All interactive components satisfy the ${targetThreshold}x${targetThreshold}dp minimum touch target boundary!")
            CliRuntime.writeStdoutLine("--------------------------------------------------------------------------------")
        }
    }

    fun printAuditViolationsList(obj: JsonObject, targetThreshold: Int = 48) {
        CliRuntime.writeStdoutLine("VIOLATING TOUCH TARGETS (<${targetThreshold}dp):")
        val elements = SafeJson.arrayOrNull(obj["interactive_elements"])
        elements?.forEach { item ->
            SafeJson.objOrNull(item)?.let { printSingleViolationElement(it) }
        }
        CliRuntime.writeStdoutLine("--------------------------------------------------------------------------------")
    }

    fun printSingleViolationElement(elem: JsonObject) {
        val passes = SafeJson.boolOrNull(elem["passes_48dp"]) ?: true
        if (passes) return
        val id = elem.strField("id", "unknown")
        val className = elem.strField("class", "unknown")
        val w = elem.intField("width_dp", 0)
        val h = elem.intField("height_dp", 0)
        val deficit = SafeJson.objOrNull(elem["deficit_dp"])
        val wDef = deficit?.intField("width_deficit", 0) ?: 0
        val hDef = deficit?.intField("height_deficit", 0) ?: 0
        CliRuntime.writeStdoutLine(" [FAIL] ID: $id ($className)")
        CliRuntime.writeStdoutLine("        Dimensions: ${w}x${h} dp  |  Deficit: W=${wDef}dp, H=${hDef}dp")
        val remediation = SafeJson.strOrNull(elem["suggested_remediation"])
        if (!remediation.isNullOrBlank()) {
            CliRuntime.writeStdoutLine("        Remediation: $remediation")
        }
    }

    fun saveAuditOutputIfRequested(outputPath: String?, formattedJson: String, asJson: Boolean): Boolean {
        if (outputPath.isNullOrBlank()) return true
        return if (CompareFiles.write(outputPath, formattedJson)) {
            if (!asJson) {
                CliRuntime.writeStdoutLine("[+] Audit JSON saved to: $outputPath")
            }
            true
        } else {
            FlowDebuggerCli.printError("[-] Error: Failed to write audit JSON to: $outputPath")
            false
        }
    }

    fun dispatchAuditCommand(device: String?, targetPackage: String?, commandArgs: List<String>): Int {
        val outputRes = FlowDebuggerCli.extractOptionFlagValue(commandArgs, "-o", "--output", "Missing output file path")
        if (outputRes.second != null) {
            FlowDebuggerCli.printError("[-] Error: ${outputRes.second}")
            return 1
        }
        val baselineRes = FlowDebuggerCli.extractOptionFlagValue(commandArgs, "--baseline", "--baseline", "Missing baseline file path")
        if (baselineRes.second != null) {
            FlowDebuggerCli.printError("[-] Error: ${baselineRes.second}")
            return 1
        }
        val formatRes = FlowDebuggerCli.extractOptionFlagValue(commandArgs, "--format", "--format", "Missing report format")
        if (formatRes.second != null) {
            FlowDebuggerCli.printError("[-] Error: ${formatRes.second}")
            return 1
        }
        val rawFormat = (formatRes.first ?: if (commandArgs.contains("--json")) "json" else "text").lowercase()
        if (rawFormat !in AuditReportFormatter.VALID_FORMATS) {
            FlowDebuggerCli.printError("[-] Error: Invalid format '$rawFormat' (expected: text, json, sarif, junit, markdown).")
            return 1
        }

        val (minTouchTarget, touchErr) = FlowDebuggerCli.resolveMinTouchTarget(commandArgs)
        if (touchErr != null) {
            FlowDebuggerCli.printError("[-] Error: $touchErr")
            return 1
        }

        return cmdAudit(
            device = device,
            explicitPackage = targetPackage,
            config = FlowDebuggerCli.AuditCommandConfig(
                asJson = commandArgs.contains("--json") || rawFormat == "json",
                outputPath = outputRes.first,
                assertTouch = commandArgs.contains("--assert-touch"),
                minTouchTargetDp = minTouchTarget ?: 48,
                assertDefects = commandArgs.contains("--assert-defects"),
                baselinePath = baselineRes.first,
                format = rawFormat
            )
        )
    }
}
