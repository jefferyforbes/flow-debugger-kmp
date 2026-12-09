package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerAdbRunner

/**
 * CLI command dispatcher for autonomous UI crawling, combinatorial test variation, and state graph extraction.
 */
object CrawlCommand {

    fun run(
        commandArgs: List<String>,
        device: String?,
        targetPackage: String?
    ): Int = runWithRunner(commandArgs, device, targetPackage, Adb(device))

    @Suppress("UNUSED_PARAMETER")
    internal fun runWithRunner(
        commandArgs: List<String>,
        device: String?,
        targetPackage: String?,
        adb: AdbRunner
    ): Int {
        val (config, parseError) = parseCrawlArgs(commandArgs)
        if (parseError != null || config == null) {
            printError("[-] Error: ${parseError ?: "Invalid crawl options."}")
            return 1
        }
        val (baselineCrawl, baselineOk) = loadBaselineIfConfigured(config.baselinePath)
        if (!baselineOk) {
            return 1
        }
        val pkg = targetPackage?.takeIf { it.isNotBlank() } ?: run {
            printError("[-] Error: Could not detect target package for crawling. Please specify -p <package>.")
            return 1
        }

        if (config.format.lowercase() == "text") {
            printCrawlHeader(pkg, config)
        }
        val baseResult = try {
            AutonomousCrawlerEngine.crawl(pkg, config, adb)
        } catch (e: IllegalArgumentException) {
            printError("[-] Error: ${e.message}")
            return 1
        }
        val (withFaults, faultErr) = attachFaultMatrixResults(baseResult, config, device, pkg, adb)
        if (faultErr != null) {
            printError("[-] Error: $faultErr")
            return 1
        }
        val (result, cfgErr) = attachConfigMatrixResults(withFaults, config, device, pkg, adb)
        if (cfgErr != null) {
            printError("[-] Error: $cfgErr")
            return 1
        }
        val baselineDiff = baselineCrawl?.let { CrawlBaselineDiff.compare(it, result, config.minTouchTargetDp) }
        if (!emitCrawlOutput(result, config, baselineDiff)) {
            return 1
        }
        return evaluateExitCode(result, config, baselineDiff)
    }

    private fun attachFaultMatrixResults(
        baseResult: CrawlResult,
        config: CrawlCommandConfig,
        device: String?,
        pkg: String,
        adb: AdbRunner
    ): Pair<CrawlResult, String?> {
        val spec = config.faultMatrixSpec ?: return baseResult to null
        val (profiles, parseErr) = FaultMatrixProfile.resolveSpec(spec)
        if (parseErr != null || profiles == null) return baseResult to (parseErr ?: "Invalid fault matrix spec.")
        val endpoint = (adb as? DevServerAdbRunner)?.endpoint
            ?: CliDevServerBridge.tryResolveForSimctlOrDevServer("auto", device, pkg)
            ?: return baseResult to "Option '--fault-matrix' requires an active DevServer endpoint."
        val outcomes = FaultMatrixRunner.runMatrix(endpoint, profiles, config.minTouchTargetDp, config.bundleDir)
        val allPassed = outcomes.all { it.passed }
        val updated = baseResult.copy(
            isSuccess = baseResult.isSuccess && allPassed,
            errorMessage = baseResult.errorMessage ?: outcomes.firstOrNull { !it.passed }?.let {
                "Fault profile '${it.profile}' failed: ${it.failureReason}"
            },
            faultMatrixResults = outcomes
        )
        return updated to null
    }

    private fun attachConfigMatrixResults(
        baseResult: CrawlResult,
        config: CrawlCommandConfig,
        device: String?,
        pkg: String,
        adb: AdbRunner
    ): Pair<CrawlResult, String?> {
        val spec = config.configMatrixSpec ?: return baseResult to null
        val (cells, parseErr) = ConfigMatrixCell.resolveCsv(spec)
        if (parseErr != null || cells == null) return baseResult to (parseErr ?: "Invalid config matrix spec.")
        val endpoint = (adb as? DevServerAdbRunner)?.endpoint
            ?: CliDevServerBridge.tryResolveForSimctlOrDevServer("auto", device, pkg)
            ?: return baseResult to "Option '--config-matrix' requires an active DevServer endpoint."
        val outcomes = ConfigMatrixSweeper.sweep(endpoint, cells, config.minTouchTargetDp)
        val allPassed = outcomes.all { it.passed }
        val updated = baseResult.copy(
            isSuccess = baseResult.isSuccess && allPassed,
            errorMessage = baseResult.errorMessage ?: outcomes.firstOrNull { !it.passed }?.let {
                "Config cell '${it.cell}' failed: ${it.failureReason}"
            },
            configMatrixResults = outcomes
        )
        return updated to null
    }

    private fun loadBaselineIfConfigured(baselinePath: String?): Pair<CrawlResult?, Boolean> {
        if (baselinePath == null) return null to true
        val (loaded, err) = CrawlBaselineDiff.loadBaseline(baselinePath)
        if (loaded == null) {
            printError("[-] Error: ${err ?: "Unable to load baseline crawl JSON."}")
            return null to false
        }
        return loaded to true
    }

    private fun emitCrawlOutput(
        result: CrawlResult,
        config: CrawlCommandConfig,
        baselineDiff: CrawlBaselineDiffResult?
    ): Boolean = emitPrimaryOutput(result, config, baselineDiff) &&
        emitSidecarReport(config.summaryOutPath) { CrawlReportFormatter.formatMarkdown(result, baselineDiff) } &&
        emitSidecarReport(config.sarifOutPath) { CrawlReportFormatter.formatSarif(result, baselineDiff) }

    private fun emitPrimaryOutput(
        result: CrawlResult,
        config: CrawlCommandConfig,
        baselineDiff: CrawlBaselineDiffResult?
    ): Boolean {
        val effectiveFormat = config.format.lowercase()
        val outPath = config.outputPath
        if (effectiveFormat != "text") {
            val formatted = CrawlReportFormatter.format(result, effectiveFormat, baselineDiff)
            CliRuntime.writeStdoutLine(formatted)
            return outPath.isNullOrBlank() || writeOutputFile(outPath, formatted, announce = false)
        }
        printCrawlSummary(result, baselineDiff)
        if (outPath.isNullOrBlank()) return true
        return writeOutputFile(outPath, CrawlReportFormatter.formatJson(result, baselineDiff), announce = true)
    }

    private fun emitSidecarReport(path: String?, render: () -> String): Boolean =
        path.isNullOrBlank() || writeOutputFile(path, render(), announce = false)

    private fun evaluateExitCode(
        result: CrawlResult,
        config: CrawlCommandConfig,
        baselineDiff: CrawlBaselineDiffResult?
    ): Int {
        if (!result.isSuccess) {
            printError("[-] Crawl Failed: ${result.errorMessage ?: "Application crash or ANR detected."}")
            return 1
        }
        if (baselineDiff != null) return evaluateBaselineExitCode(config, baselineDiff)
        if (config.assertTouch && result.totalViolationsCount > 0) {
            printError("[-] Assertion Failed: Found ${result.totalViolationsCount} touch target violations across crawled states.")
            return 1
        }
        return 0
    }

    private fun evaluateBaselineExitCode(
        config: CrawlCommandConfig,
        baselineDiff: CrawlBaselineDiffResult
    ): Int {
        if (config.assertRegressions && baselineDiff.hasRegressions) {
            printError(
                "[-] Regression Assertion Failed: unreachable=${baselineDiff.unreachableScreens.size}, " +
                    "dead_end=${baselineDiff.deadEndTransitions.size}, new_violations=${baselineDiff.newViolations.size}."
            )
            return 1
        }
        if (config.assertTouch && baselineDiff.newViolations.isNotEmpty()) {
            printError("[-] Assertion Failed: Found ${baselineDiff.newViolations.size} new violations compared to baseline.")
            return 1
        }
        return 0
    }

    private fun printCrawlHeader(pkg: String, config: CrawlCommandConfig) {
        CliRuntime.writeStdoutLine("================================================================================")
        CliRuntime.writeStdoutLine(" AUTONOMOUS UI SEMANTICS CRAWLER: $pkg")
        CliRuntime.writeStdoutLine("================================================================================")
        CliRuntime.writeStdoutLine("Max States: ${config.maxStates} | Strength: ${config.strength}-way | Delay: ${config.delayMs}ms | Retries: ${config.transitionRetries}")
        if (config.matrixPath != null) {
            CliRuntime.writeStdoutLine("Variation Matrix: ${config.matrixPath}")
        }
        if (config.bundleDir != null) {
            CliRuntime.writeStdoutLine("Bundle Dir: ${config.bundleDir}")
        }
        if (config.baselinePath != null) {
            CliRuntime.writeStdoutLine("Baseline: ${config.baselinePath}")
        }
        CliRuntime.writeStdoutLine("--------------------------------------------------------------------------------")
        CliRuntime.writeStdoutLine("[*] Beginning autonomous exploration...")
    }

    private fun printCrawlSummary(result: CrawlResult, baselineDiff: CrawlBaselineDiffResult?) {
        val statusLabel = if (result.isSuccess) "[+] Exploration completed." else "[-] Exploration halted due to failure."
        CliRuntime.writeStdoutLine(statusLabel)
        CliRuntime.writeStdoutLine("States Discovered:       ${result.totalStatesDiscovered}")
        CliRuntime.writeStdoutLine("Total Actions Executed:  ${result.totalStepsExecuted}")
        val violationColor = if (result.totalViolationsCount == 0) "\u001B[92m" else "\u001B[91m"
        CliRuntime.writeStdoutLine("Touch Target Violations: $violationColor${result.totalViolationsCount}\u001B[0m")
        if (result.retriedTransitionsCount > 0 || result.quarantinedFlakes.isNotEmpty()) {
            CliRuntime.writeStdoutLine("Retried Transitions:     ${result.retriedTransitionsCount}")
            CliRuntime.writeStdoutLine("Quarantined Flakes:      ${result.quarantinedFlakes.size}")
        }
        if (result.reproducerBundles.isNotEmpty()) {
            CliRuntime.writeStdoutLine("Reproducer Bundles:      ${result.reproducerBundles.size}")
            for (bundle in result.reproducerBundles) {
                CliRuntime.writeStdoutLine("  - [${bundle.reason.wireName()}] ${bundle.bundleDir} (steps=${bundle.stepCount}, manifest=${bundle.manifestPath})")
            }
        }
        printFaultMatrixSummary(result.faultMatrixResults)
        CliRuntime.writeStdoutLine("--------------------------------------------------------------------------------")
        baselineDiff?.let { diff ->
            CrawlReportFormatter.formatBaselineDeltaLines(diff).forEach { CliRuntime.writeStdoutLine(it) }
        }
        CliRuntime.writeStdoutLine("DISCOVERED STATE DIAGRAM:")
        CliRuntime.writeStdoutLine(result.graph.toMermaidDiagram())
    }

    private fun printFaultMatrixSummary(results: List<FaultMatrixOutcome>) {
        if (results.isEmpty()) return
        val passedCount = results.count { it.passed }
        CliRuntime.writeStdoutLine("Fault Matrix Profiles:   $passedCount/${results.size} passed")
        for (outcome in results) {
            val mark = if (outcome.passed) "PASS" else "FAIL"
            val detail = outcome.failureReason?.let { " ($it)" }.orEmpty()
            CliRuntime.writeStdoutLine("  - [$mark] ${outcome.profile}$detail")
        }
    }

    private fun writeOutputFile(outputPath: String, content: String, announce: Boolean): Boolean {
        val parent = CliPlatformUtils.resolveParentDir(outputPath)
        if (parent != "." && parent != "/" && !CompareFiles.fileExists(parent)) {
            val mkdirResult = runCatching { CompareFiles.mkdirs(parent) }
            if (mkdirResult.isFailure) {
                val err = mkdirResult.exceptionOrNull()
                printError("[-] Error: Failed to create output directory '$parent': ${err?.message ?: err}")
                return false
            }
        }
        return if (CompareFiles.write(outputPath, content)) {
            if (announce) {
                CliRuntime.writeStdoutLine("[+] Crawl state graph saved to: $outputPath")
            }
            true
        } else {
            printError("[-] Error: Failed to write crawl graph to: $outputPath")
            false
        }
    }

    internal fun parseCrawlArgs(args: List<String>): Pair<CrawlCommandConfig?, String?> {
        val state = CrawlArgParseState()
        var idx = 0
        while (idx < args.size) {
            val (nextIdx, err) = consumeCrawlArg(args, idx, state)
            if (err != null) return null to err
            idx = nextIdx
        }
        if (state.assertRegressions && state.baselinePath == null) {
            return null to "Option '--assert-regressions' requires '--baseline <path>'."
        }
        return state.toConfig() to null
    }

    private fun consumeCrawlArg(args: List<String>, idx: Int, state: CrawlArgParseState): Pair<Int, String?> {
        val arg = args[idx]
        when (arg) {
            "--assert-touch" -> {
                state.assertTouch = true
                return (idx + 1) to null
            }
            "--assert-regressions" -> {
                state.assertRegressions = true
                return (idx + 1) to null
            }
            "--json" -> {
                state.asJson = true
                return (idx + 1) to null
            }
        }
        if (arg in GLOBAL_FLAGS) {
            return idx to "Global option '$arg' must be placed before 'crawl' (e.g., flow_debugger $arg <value> crawl ...)."
        }
        return consumeValuedCrawlArg(args, idx, arg, state)
    }

    private fun consumeValuedCrawlArg(
        args: List<String>,
        idx: Int,
        arg: String,
        state: CrawlArgParseState
    ): Pair<Int, String?> =
        consumeLimitCrawlArg(args, idx, arg, state)
            ?: consumeOutputCrawlArg(args, idx, arg, state)
            ?: run {
                val kind = if (arg.startsWith("-")) "Unknown option" else "Unexpected argument"
                idx to "$kind '$arg' for crawl."
            }

    private fun consumeLimitCrawlArg(
        args: List<String>,
        idx: Int,
        arg: String,
        state: CrawlArgParseState
    ): Pair<Int, String?>? = when (arg) {
        "--max-depth" -> parseIntOption(args, idx, 0..Int.MAX_VALUE, "an integer >= 0") { state.maxDepth = it }
        "--max-states" -> parseIntOption(args, idx, 1..Int.MAX_VALUE, "an integer >= 1") { state.maxStates = it }
        "--t-way", "--strength" -> parseIntOption(args, idx, 1..3, "1, 2, or 3") { state.strength = it }
        "--min-touch-target", "--target-dp" -> parseIntOption(args, idx, 1..Int.MAX_VALUE, "a positive integer") { state.explicitMinTouchTarget = it }
        "--delay", "--delay-ms" -> parseNonNegativeLongOption(args, idx, arg) { state.delayMs = it }
        "--transition-retries" -> parseIntOption(args, idx, 0..Int.MAX_VALUE, "an integer >= 0") { state.transitionRetries = it }
        "-P", "--platform" -> parsePlatformOption(args, idx, arg, state)
        else -> null
    }

    private fun consumeOutputCrawlArg(
        args: List<String>,
        idx: Int,
        arg: String,
        state: CrawlArgParseState
    ): Pair<Int, String?>? = when (arg) {
        "-o", "--output" -> parseNonBlankStringOption(args, idx, arg, "Output path") { state.outputPath = it }
        "--matrix" -> parseNonBlankStringOption(args, idx, arg, "Matrix path") { state.matrixPath = it }
        "--bundle-dir" -> parseSafePathOption(args, idx, arg, "Bundle directory") { state.bundleDir = it }
        "--baseline" -> parseNonBlankStringOption(args, idx, arg, "Baseline path") { state.baselinePath = it }
        "--format" -> parseFormatOption(args, idx, arg, state)
        "--summary-out" -> parseSafePathOption(args, idx, arg, "Summary output path") { state.summaryOutPath = it }
        "--sarif-out" -> parseSafePathOption(args, idx, arg, "SARIF output path") { state.sarifOutPath = it }
        "--fault-matrix" -> parseNonBlankStringOption(args, idx, arg, "Fault matrix spec") { state.faultMatrixSpec = it }
        "--config-matrix" -> parseNonBlankStringOption(args, idx, arg, "Config matrix spec") { state.configMatrixSpec = it }
        else -> null
    }

    private fun parseIntOption(
        args: List<String>,
        idx: Int,
        range: IntRange,
        expectation: String,
        assign: (Int) -> Unit
    ): Pair<Int, String?> {
        val flag = args[idx]
        val value = readFlagValue(args, idx) ?: return idx to "Missing value after '$flag'."
        val parsed = value.toIntOrNull()
        if (parsed == null || parsed !in range) {
            return idx to "Invalid $flag '$value': must be $expectation."
        }
        assign(parsed)
        return (idx + 2) to null
    }

    private fun parseNonNegativeLongOption(
        args: List<String>,
        idx: Int,
        flag: String,
        assign: (Long) -> Unit
    ): Pair<Int, String?> {
        val value = readFlagValue(args, idx) ?: return idx to "Missing value after '$flag'."
        val parsed = value.toLongOrNull()
        if (parsed == null || parsed < 0L) {
            return idx to "Invalid $flag '$value': must be an integer >= 0."
        }
        assign(parsed)
        return (idx + 2) to null
    }

    private fun parsePlatformOption(
        args: List<String>,
        idx: Int,
        flag: String,
        state: CrawlArgParseState
    ): Pair<Int, String?> {
        val value = readFlagValue(args, idx) ?: return idx to "Missing value after '$flag'."
        val target = when (value.trim().lowercase()) {
            "android" -> 48
            "ios" -> 44
            "desktop", "macos", "web" -> 24
            else -> return idx to "Unknown platform '$value'. Valid platforms are: android (48dp), ios (44dp), desktop/macos/web (24dp)."
        }
        state.platformDefault = target
        return (idx + 2) to null
    }

    private fun parseNonBlankStringOption(
        args: List<String>,
        idx: Int,
        flag: String,
        label: String,
        assign: (String) -> Unit
    ): Pair<Int, String?> {
        val value = readFlagValue(args, idx) ?: return idx to "Missing value after '$flag'."
        if (value.isBlank()) {
            return idx to "$label after '$flag' must not be blank."
        }
        assign(value)
        return (idx + 2) to null
    }

    private fun parseSafePathOption(
        args: List<String>,
        idx: Int,
        flag: String,
        label: String,
        assign: (String) -> Unit
    ): Pair<Int, String?> {
        val value = readFlagValue(args, idx) ?: return idx to "Missing value after '$flag'."
        val trimmedNonSlash = value.trim().trimEnd('/', '\\')
        if (trimmedNonSlash.isEmpty()) {
            return idx to "$label after '$flag' must not be blank or root-only."
        }
        assign(value)
        return (idx + 2) to null
    }

    private fun parseFormatOption(
        args: List<String>,
        idx: Int,
        flag: String,
        state: CrawlArgParseState
    ): Pair<Int, String?> {
        val value = readFlagValue(args, idx) ?: return idx to "Missing value after '$flag'."
        val normalized = value.trim().lowercase()
        if (normalized !in CrawlReportFormatter.VALID_FORMATS) {
            return idx to "Invalid $flag '$value': expected one of text, json, sarif, junit, markdown."
        }
        state.explicitFormat = normalized
        return (idx + 2) to null
    }

    private fun readFlagValue(args: List<String>, idx: Int): String? {
        val nextIdx = idx + 1
        if (nextIdx >= args.size) return null
        val candidate = args[nextIdx]
        if (candidate.startsWith("-") && candidate.toDoubleOrNull() == null) return null
        return candidate
    }

    private val GLOBAL_FLAGS = setOf("-s", "-p", "--device", "--package")

    private class CrawlArgParseState {
        var maxDepth: Int = 10
        var maxStates: Int = 30
        var strength: Int = 3
        var delayMs: Long = 250L
        var assertTouch: Boolean = false
        var assertRegressions: Boolean = false
        var explicitMinTouchTarget: Int? = null
        var platformDefault: Int? = null
        var outputPath: String? = null
        var matrixPath: String? = null
        var bundleDir: String? = null
        var baselinePath: String? = null
        var explicitFormat: String? = null
        var asJson: Boolean = false
        var transitionRetries: Int = CrawlCommandConfig.DEFAULT_TRANSITION_RETRIES
        var summaryOutPath: String? = null
        var sarifOutPath: String? = null
        var faultMatrixSpec: String? = null
        var configMatrixSpec: String? = null

        fun toConfig(): CrawlCommandConfig = CrawlCommandConfig(
            maxDepth = maxDepth,
            maxStates = maxStates,
            strength = strength,
            delayMs = delayMs,
            assertTouch = assertTouch,
            minTouchTargetDp = explicitMinTouchTarget ?: platformDefault ?: 48,
            outputPath = outputPath,
            matrixPath = matrixPath,
            bundleDir = bundleDir,
            baselinePath = baselinePath,
            format = explicitFormat ?: if (asJson) "json" else "text",
            assertRegressions = assertRegressions,
            transitionRetries = transitionRetries,
            summaryOutPath = summaryOutPath,
            sarifOutPath = sarifOutPath,
            faultMatrixSpec = faultMatrixSpec,
            configMatrixSpec = configMatrixSpec
        )
    }

    private fun printError(message: String) {
        CliRuntime.printStderr(message)
    }
}
