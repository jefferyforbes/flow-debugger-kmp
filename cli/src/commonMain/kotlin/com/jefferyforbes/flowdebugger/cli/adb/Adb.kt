package com.jefferyforbes.flowdebugger.cli.adb

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.ProcessExecutor

/** adb wrapper using argv only. */
internal class Adb(
    private val serial: String?,
    private val processExecutor: ProcessExecutor = CliRuntime.processExecutorOverride ?: CliRuntime.defaultProcessExecutor
) : AdbRunner {
    override fun run(args: List<String>): AdbResult = capture(*args.toTypedArray()).let { AdbResult(it.first, it.second) }

    private fun base(): List<String> = buildList { add("adb"); if (!serial.isNullOrBlank()) { add("-s"); add(serial) } }

    fun run(vararg args: String): Int = processExecutor.run(base() + args)
    fun capture(vararg args: String): Pair<Int, String> = processExecutor.capture(base() + args)
    fun spawn(vararg args: String): Int = processExecutor.spawn(base() + args)
    fun await(handle: Int): Int = processExecutor.await(handle)
    fun killAndAwait(handle: Int): Int = processExecutor.killAndAwait(handle)
    fun runTo(file: String, vararg args: String): Int = processExecutor.run(base() + args, file)

    fun broadcast(
        action: String,
        pkg: String? = null,
        extraArgs: List<String> = emptyList(),
        ordered: Boolean = false
    ): Int = run(*buildBroadcastArgs(action, pkg, extraArgs, ordered).toTypedArray())

    fun startActivity(
        pkg: String,
        activity: String,
        extraArgs: List<String> = emptyList(),
        stopFirst: Boolean = true
    ): Int = run(*buildStartActivityArgs(pkg, activity, extraArgs, stopFirst).toTypedArray())

    companion object {
        internal fun buildBroadcastArgs(
            action: String,
            pkg: String? = null,
            extraArgs: List<String> = emptyList(),
            ordered: Boolean = false
        ): List<String> {
            require(action.isNotBlank()) { "Broadcast action must not be blank." }
            if (pkg != null) {
                require(CliPlatformUtils.isValidPackageName(pkg)) { "Invalid Android package name: '$pkg'" }
            }
            return buildList {
                add("shell")
                add("am")
                add("broadcast")
                if (ordered) {
                    add("--receiver-ordered")
                }
                add("-a")
                add(CliPlatformUtils.escapeAdbShellArg(action))
                if (pkg != null) {
                    add("-p")
                    add(CliPlatformUtils.escapeAdbShellArg(pkg))
                }
                for (arg in extraArgs) {
                    add(CliPlatformUtils.escapeAdbShellArg(arg))
                }
            }
        }

        internal fun buildStartActivityArgs(
            pkg: String,
            activity: String,
            extraArgs: List<String> = emptyList(),
            stopFirst: Boolean = true
        ): List<String> {
            require(CliPlatformUtils.isValidPackageName(pkg)) { "Invalid Android package name: '$pkg'" }
            require(activity.isNotBlank()) { "Activity name must not be blank." }
            return buildList {
                add("shell")
                add("am")
                add("start")
                if (stopFirst) add("-S")
                add("-n")
                add(CliPlatformUtils.escapeAdbShellArg("$pkg/$activity"))
                for (arg in extraArgs) {
                    add(CliPlatformUtils.escapeAdbShellArg(arg))
                }
            }
        }
    }
}
