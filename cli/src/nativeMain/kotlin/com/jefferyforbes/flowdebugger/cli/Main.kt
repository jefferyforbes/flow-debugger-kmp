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

    if (rawArgs.isEmpty() || isGlobalHelpRequested(rawArgs)) {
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

    parsed.driver?.let { FlowDebuggerCli.driverModeOverride = it }
    parsed.allowLogcatFallback?.let { FlowDebuggerCli.allowLogcatFallbackOverride = it }

    val exitCode = FlowDebuggerCli.dispatchCommand(command, parsed.device, parsed.targetPackage, parsed.commandArgs)
    exitProcess(exitCode)
}

private val GLOBAL_VALUE_FLAGS = setOf("-s", "--device", "-p", "--package", "--driver")
private val GLOBAL_HELP_FLAGS = setOf("-h", "--help")

private fun isGlobalHelpRequested(rawArgs: List<String>): Boolean {
    var i = 0
    while (i < rawArgs.size) {
        val arg = rawArgs[i]
        when {
            arg in GLOBAL_HELP_FLAGS -> return true
            arg in GLOBAL_VALUE_FLAGS -> i += 2
            !arg.startsWith("-") -> return false
            else -> i++
        }
    }
    return false
}
