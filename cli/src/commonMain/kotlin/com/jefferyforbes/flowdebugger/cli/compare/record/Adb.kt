package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.CliRuntime

/** adb wrapper using argv only. */
internal class Adb(private val serial: String?) : AdbRunner {
    override fun run(args: List<String>): AdbResult = capture(*args.toTypedArray()).let { AdbResult(it.first, it.second) }

    private fun base(): List<String> = buildList { add("adb"); if (!serial.isNullOrBlank()) { add("-s"); add(serial) } }

    fun run(vararg args: String): Int = CliRuntime.runProcess(base() + args)
    fun capture(vararg args: String): Pair<Int, String> = CliRuntime.captureProcess(base() + args)
    fun spawn(vararg args: String): Int = CliRuntime.spawnProcess(base() + args)
    fun runTo(file: String, vararg args: String): Int = CliRuntime.runProcess(base() + args, file)
}
