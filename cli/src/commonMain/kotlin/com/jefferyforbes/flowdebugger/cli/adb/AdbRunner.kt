package com.jefferyforbes.flowdebugger.cli.adb

/** Injectable adb seam; args exclude the leading "adb" and any "-s serial". */
internal interface AdbRunner {
    fun run(args: List<String>): AdbResult
}
