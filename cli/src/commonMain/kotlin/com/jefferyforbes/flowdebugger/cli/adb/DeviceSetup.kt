package com.jefferyforbes.flowdebugger.cli.adb

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime

internal object DeviceSetup {
    fun apply(adb: AdbRunner, size: String?, density: String?) {
        CliRuntime.writeStdoutLine("Configuring device to ${size ?: "-"} @ ${density ?: "-"}dpi portrait")
        adb.run(listOf("shell", "settings", "put", "system", "accelerometer_rotation", "0"))
        adb.run(listOf("shell", "settings", "put", "system", "user_rotation", "0"))
        if (!size.isNullOrBlank()) adb.run(listOf("shell", "wm", "size", CliPlatformUtils.escapeAdbShellArg(size)))
        if (!density.isNullOrBlank()) adb.run(listOf("shell", "wm", "density", CliPlatformUtils.escapeAdbShellArg(density)))
        CliRuntime.sleepMs(1000)
    }

    fun reset(adb: AdbRunner) {
        adb.run(listOf("shell", "wm", "size", "reset"))
        adb.run(listOf("shell", "wm", "density", "reset"))
        adb.run(listOf("shell", "settings", "put", "system", "accelerometer_rotation", "1"))
    }
}
