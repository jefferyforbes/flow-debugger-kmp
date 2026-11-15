@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.record.Adb
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import platform.posix.fflush
import platform.posix.fputs
import platform.posix.stderr

/**
 * CLI command dispatcher for autonomous UI crawling, combinatorial test variation, and state graph extraction.
 */
object CrawlCommand {

    private val prettyJson = Json { prettyPrint = true; encodeDefaults = true }

    fun run(
        commandArgs: List<String>,
        device: String?,
        targetPackage: String?
    ): Int {
        val config = parseCrawlArgs(commandArgs)
        val pkg = targetPackage?.takeIf { it.isNotBlank() } ?: run {
            printError("[-] Error: Could not detect target package for crawling. Please specify -p <package>.")
            return 1
        }

        printCrawlHeader(pkg, config)
        val result = try {
            AutonomousCrawlerEngine.crawl(pkg, config, Adb(device))
        } catch (e: IllegalArgumentException) {
            printError("[-] Error: ${e.message}")
            return 1
        }
        printCrawlSummary(result)

        if (!config.outputPath.isNullOrBlank()) {
            saveCrawlOutput(result, config.outputPath)
        }

        if (config.assertTouch && result.totalViolationsCount > 0) {
            printError("[-] Assertion Failed: Found ${result.totalViolationsCount} touch target violations across crawled states.")
            return 1
        }
        return 0
    }

    private fun printCrawlHeader(pkg: String, config: CrawlCommandConfig) {
        println("================================================================================")
        println(" AUTONOMOUS UI SEMANTICS CRAWLER: $pkg")
        println("================================================================================")
        println("Max States: ${config.maxStates} | Strength: ${config.strength}-way | Delay: ${config.delayMs}ms")
        if (config.matrixPath != null) {
            println("Variation Matrix: ${config.matrixPath}")
        }
        println("--------------------------------------------------------------------------------")
        println("[*] Beginning autonomous exploration...")
    }

    private fun printCrawlSummary(result: CrawlResult) {
        println("[+] Exploration completed.")
        println("States Discovered:       ${result.totalStatesDiscovered}")
        println("Total Actions Executed:  ${result.totalStepsExecuted}")
        val violationColor = if (result.totalViolationsCount == 0) "\u001B[92m" else "\u001B[91m"
        println("Touch Target Violations: $violationColor${result.totalViolationsCount}\u001B[0m")
        println("--------------------------------------------------------------------------------")
        println("DISCOVERED STATE DIAGRAM:")
        println(result.graph.toMermaidDiagram())
    }

    private fun saveCrawlOutput(result: CrawlResult, outputPath: String) {
        val parent = outputPath.substringBeforeLast('/', "")
        if (parent.isNotEmpty() && !CompareFiles.fileExists(parent)) {
            runCatching { CompareFiles.mkdirs(parent) }
        }
        val jsonPayload = prettyJson.encodeToString(result)
        if (CompareFiles.write(outputPath, jsonPayload)) {
            println("[+] Crawl state graph saved to: $outputPath")
        } else {
            printError("[-] Error: Failed to write crawl graph to: $outputPath")
        }
    }

    private fun parseCrawlArgs(args: List<String>): CrawlCommandConfig {
        val platform = extractOption(args, "-P", "--platform")?.lowercase()
        val platformDefault = when (platform) {
            "ios" -> 44
            "desktop", "web" -> 24
            else -> 48
        }
        val minTarget = extractOption(args, "--min-touch-target", "--target-dp")?.toIntOrNull()
            ?: (if (platform != null) platformDefault else 48)

        return CrawlCommandConfig(
            maxDepth = extractOption(args, "--max-depth")?.toIntOrNull() ?: 10,
            maxStates = extractOption(args, "--max-states")?.toIntOrNull() ?: 30,
            strength = extractOption(args, "--t-way", "--strength")?.toIntOrNull() ?: 3,
            delayMs = extractOption(args, "--delay", "--delay-ms")?.toLongOrNull() ?: 250L,
            assertTouch = args.contains("--assert-touch"),
            minTouchTargetDp = minTarget,
            outputPath = extractOption(args, "-o", "--output"),
            matrixPath = extractOption(args, "--matrix")
        )
    }

    private fun extractOption(args: List<String>, flag: String, alias: String? = null): String? {
        val idx = args.indexOfFirst { it == flag || (alias != null && it == alias) }
        return if (idx >= 0 && idx + 1 < args.size) args[idx + 1] else null
    }

    private fun printError(message: String) {
        fputs("$message\n", stderr)
        fflush(stderr)
    }
}
