package com.jefferyforbes.flowdebugger.cli.compare.record

/** Injectable adb seam; args exclude the leading "adb" and any "-s serial". */
internal interface AdbRunner {
    fun run(args: List<String>): AdbResult
}
