package com.jefferyforbes.flowdebugger.cli.compare.record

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
    fun runTo(file: String, vararg args: String): Int = processExecutor.run(base() + args, file)

    fun broadcast(action: String, pkg: String? = null, extraArgs: List<String> = emptyList()): Int =
        run(*buildBroadcastArgs(action, pkg, extraArgs).toTypedArray())

    companion object {
        internal fun buildBroadcastArgs(
            action: String,
            pkg: String? = null,
            extraArgs: List<String> = emptyList()
        ): List<String> {
            require(action.isNotBlank()) { "Broadcast action must not be blank." }
            if (pkg != null) {
                require(CliPlatformUtils.isValidPackageName(pkg)) { "Invalid Android package name: '$pkg'" }
            }
            return buildList {
                add("shell")
                add("am")
                add("broadcast")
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
    }
}
