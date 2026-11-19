@file:OptIn(
    ExperimentalForeignApi::class,
    ExperimentalNativeApi::class
)

package com.jefferyforbes.flowdebugger.cli

import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.experimental.ExperimentalNativeApi
import kotlin.system.exitProcess

/**
 * Entry point for the standalone Kotlin/Native Flow Debugger & Layout Auditor CLI.
 */
fun main(args: Array<String>) {
    val rawArgs = args.toList()
    if (rawArgs.contains("-v") || rawArgs.contains("--version")) {
        println("flow_debugger $CLI_VERSION")
        exitProcess(0)
    }

    val hasHelpFlag = rawArgs.contains("-h") || rawArgs.contains("--help")
    if (rawArgs.isEmpty() || (hasHelpFlag && !rawArgs.contains("compare"))) {
        FlowDebuggerCli.printUsage()
        exitProcess(0)
    }

    val parsed = CliPlatformUtils.parseGlobalCliArgs(rawArgs)
    if (parsed.error != null) {
        FlowDebuggerCli.printError("[-] Error: ${parsed.error}")
        exitProcess(1)
    }

    val command = parsed.command
    if (command == null) {
        FlowDebuggerCli.printError("[-] Error: No command specified.")
        FlowDebuggerCli.printUsage()
        exitProcess(1)
    }

    val exitCode = FlowDebuggerCli.dispatchCommand(command, parsed.device, parsed.targetPackage, parsed.commandArgs)
    exitProcess(exitCode)
}
