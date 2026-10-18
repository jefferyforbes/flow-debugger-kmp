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
        var inString = false
        var isEscaped = false
        var depth = 0
        var currentStart = -1
        var lastValidPayload: String? = null

        for (i in text.indices) {
            val c = text[i]
            if (inString) {
                if (isEscaped) {
                    isEscaped = false
                } else if (c == '\\') {
                    isEscaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> {
                        if (depth == 0) {
                            currentStart = i
                        }
                        depth++
                    }
                    '}' -> {
                        if (depth > 0) {
                            depth--
                            if (depth == 0 && currentStart != -1) {
                                lastValidPayload = text.substring(currentStart, i + 1).trim()
                            }
                        }
                    }
                }
            }
        }

        return lastValidPayload
    }

    fun parseLogcatAuditOutput(logcatOutput: String): String? {
        val lines = mutableListOf<String>()
        var inAuditBlock = false
        var depth = 0
        var sawOpeningBrace = false
        var inString = false
        var isEscaped = false

        for (line in logcatOutput.lines()) {
            if (line.startsWith("---------")) continue
            val hasAuditTag = line.contains("FLOW_DEBUGGER_AUDIT:")

            if (hasAuditTag) {
                if (!inAuditBlock || (sawOpeningBrace && depth == 0)) {
                    lines.clear()
                    depth = 0
                    sawOpeningBrace = false
                    inString = false
                    isEscaped = false
                }
                inAuditBlock = true
                var content = line.substringAfter("FLOW_DEBUGGER_AUDIT:")
                if (content.startsWith(" ")) {
                    content = content.substring(1)
                }
                lines.add(content)
                for (c in content) {
                    if (inString) {
                        if (isEscaped) isEscaped = false
                        else if (c == '\\') isEscaped = true
                        else if (c == '"') inString = false
                    } else {
                        when (c) {
                            '"' -> inString = true
                            '{' -> {
                                depth++
                                sawOpeningBrace = true
                            }
                            '}' -> {
                                if (depth > 0) depth--
                            }
                        }
                    }
                }
                if (sawOpeningBrace && depth == 0) {
                    inAuditBlock = false
                }
            } else if (inAuditBlock && line.isNotBlank()) {
                val isAnotherLogHeader = (line.matches(Regex("""^[0-9]{2}-[0-9]{2}\s.*""")) ||
                    line.matches(Regex("""^[VDIWEAF]/.*"""))) && !line.startsWith(" ")
                if (isAnotherLogHeader) {
                    inAuditBlock = false
                    continue
                }

                lines.add(line)
                for (c in line) {
                    if (inString) {
                        if (isEscaped) isEscaped = false
                        else if (c == '\\') isEscaped = true
                        else if (c == '"') inString = false
                    } else {
                        when (c) {
                            '"' -> inString = true
                            '{' -> {
                                depth++
                                sawOpeningBrace = true
                            }
                            '}' -> {
                                if (depth > 0) depth--
                            }
                        }
                    }
                }
                if (sawOpeningBrace && depth == 0) {
                    inAuditBlock = false
                }
            }
        }
        val rawJson = lines.joinToString("\n").trim()
        return extractLastJsonPayload(rawJson)
    }

    fun parseDeviceSerials(adbDevicesOutput: String): List<String> {
        val lines = adbDevicesOutput.lines().drop(1).map { it.trim() }.filter { it.endsWith("device") }
        return lines.map { it.substringBefore("\t").trim() }.filter { it.isNotBlank() }
    }

    fun selectPreferredDevice(devices: List<String>): String? {
        if (devices.isEmpty()) return null
        if (devices.size == 1) return devices.first()
        val emulator = devices.firstOrNull { it.startsWith("emulator-") }
        return emulator ?: devices.first()
    }
}
