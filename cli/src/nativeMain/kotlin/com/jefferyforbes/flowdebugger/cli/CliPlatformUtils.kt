package com.jefferyforbes.flowdebugger.cli

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily

@OptIn(ExperimentalNativeApi::class)
internal object CliPlatformUtils {

    fun computeExitCode(status: Int, osFamily: OsFamily = Platform.osFamily): Int {
        return if (status >= 0) {
            if (osFamily == OsFamily.WINDOWS) status else (status shr 8) and 0xFF
        } else -1
    }

    fun escapeShellArg(arg: String, osFamily: OsFamily = Platform.osFamily): String {
        return if (osFamily == OsFamily.WINDOWS) {
            "\"" + arg.replace("\"", "\\\"") + "\""
        } else {
            "'" + arg.replace("'", "'\\''") + "'"
        }
    }
}
