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

        val pkg = targetPackage?.takeIf { it.isNotBlank() }
        if (pkg == null) {
            printError("[-] Error: Could not detect target package for crawling. Please specify -p <package>.")
            return 1
        }

        println("================================================================================")
        println(" AUTONOMOUS UI SEMANTICS CRAWLER: $pkg")
        println("================================================================================")
        println("Max States: ${config.maxStates} | Strength: ${config.strength}-way | Delay: ${config.delayMs}ms")
        if (config.matrixPath != null) {
            println("Variation Matrix: ${config.matrixPath}")
        }
        println("--------------------------------------------------------------------------------")
        println("[*] Beginning autonomous exploration...")

        val adb = Adb(device)
        val result = AutonomousCrawlerEngine.crawl(pkg, config, adb)

        println("[+] Exploration completed.")
        println("States Discovered:       ${result.totalStatesDiscovered}")
        println("Total Actions Executed:  ${result.totalStepsExecuted}")
        val violationColor = if (result.totalViolationsCount == 0) "\u001B[92m" else "\u001B[91m"
        println("Touch Target Violations: $violationColor${result.totalViolationsCount}\u001B[0m")
        println("--------------------------------------------------------------------------------")
        println("DISCOVERED STATE DIAGRAM:")
        println(result.graph.toMermaidDiagram())

        if (!config.outputPath.isNullOrBlank()) {
            val jsonPayload = prettyJson.encodeToString(result)
            if (CompareFiles.write(config.outputPath, jsonPayload)) {
                println("[+] Crawl state graph saved to: ${config.outputPath}")
            } else {
                printError("[-] Error: Failed to write crawl graph to: ${config.outputPath}")
            }
        }

        if (config.assertTouch && result.totalViolationsCount > 0) {
            printError("[-] Assertion Failed: Found ${result.totalViolationsCount} touch target violations across crawled states.")
            return 1
        }
        return 0
    }

    private fun parseCrawlArgs(args: List<String>): CrawlCommandConfig {
        var maxDepth = 10
        var maxStates = 30
        var strength = 3
        var delayMs = 250L
        var assertTouch = false
        var minTouchTarget = 48
        var outputPath: String? = null
        var matrixPath: String? = null

        var i = 0
        while (i < args.size) {
            when (val arg = args[i]) {
                "--max-depth" -> {
                    if (i + 1 < args.size) maxDepth = args[++i].toIntOrNull() ?: maxDepth
                }
                "--max-states" -> {
                    if (i + 1 < args.size) maxStates = args[++i].toIntOrNull() ?: maxStates
                }
                "--t-way", "--strength" -> {
                    if (i + 1 < args.size) strength = args[++i].toIntOrNull() ?: strength
                }
                "--delay", "--delay-ms" -> {
                    if (i + 1 < args.size) delayMs = args[++i].toLongOrNull() ?: delayMs
                }
                "--assert-touch" -> assertTouch = true
                "-o", "--output" -> {
                    if (i + 1 < args.size) outputPath = args[++i]
                }
                "--matrix" -> {
                    if (i + 1 < args.size) matrixPath = args[++i]
                }
                "--min-touch-target", "--target-dp" -> {
                    if (i + 1 < args.size) minTouchTarget = args[++i].toIntOrNull() ?: minTouchTarget
                }
                "-P", "--platform" -> {
                    if (i + 1 < args.size) {
                        val p = args[++i].lowercase()
                        minTouchTarget = if (p == "ios") 44 else if (p == "desktop" || p == "web") 24 else 48
                    }
                }
            }
            i++
        }

        return CrawlCommandConfig(
            maxDepth = maxDepth,
            maxStates = maxStates,
            strength = strength,
            delayMs = delayMs,
            assertTouch = assertTouch,
            minTouchTargetDp = minTouchTarget,
            outputPath = outputPath,
            matrixPath = matrixPath
        )
    }

    private fun printError(message: String) {
        fputs("$message\n", stderr)
        fflush(stderr)
    }
}
