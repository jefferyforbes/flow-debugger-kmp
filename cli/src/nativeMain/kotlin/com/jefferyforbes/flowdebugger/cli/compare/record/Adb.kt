package com.jefferyforbes.flowdebugger.cli.compare.record

/** adb wrapper using argv only. */
internal class Adb(private val serial: String?) : AdbRunner {
    override fun run(args: List<String>): AdbResult = capture(*args.toTypedArray()).let { AdbResult(it.first, it.second) }

    private fun base(): List<String> = buildList { add("adb"); if (!serial.isNullOrBlank()) { add("-s"); add(serial) } }

    fun run(vararg args: String): Int = Proc.run(base() + args)
    fun capture(vararg args: String): Pair<Int, String> = Proc.capture(base() + args)
    fun spawn(vararg args: String): Int = Proc.spawn(base() + args)
    fun spawnTo(file: String, vararg args: String): Int = Proc.spawn(base() + args, file)
    fun runTo(file: String, vararg args: String): Int = Proc.run(base() + args, file)
}
