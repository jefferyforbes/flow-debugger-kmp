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

    fun extractLastJsonPayload(text: String): String? {
        val lastClose = text.lastIndexOf('}')
        if (lastClose == -1) return null

        var depth = 0
        var startIdx = -1
        for (i in lastClose downTo 0) {
            val c = text[i]
            if (c == '}') {
                depth++
            } else if (c == '{') {
                depth--
                if (depth == 0) {
                    startIdx = i
                    break
                }
            }
        }

        return if (startIdx != -1) {
            text.substring(startIdx, lastClose + 1).trim()
        } else {
            null
        }
    }
}
