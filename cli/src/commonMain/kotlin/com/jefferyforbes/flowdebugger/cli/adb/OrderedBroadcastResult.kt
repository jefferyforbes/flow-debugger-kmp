package com.jefferyforbes.flowdebugger.cli.adb

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.SafeJson

/**
 * Parses `adb shell am broadcast --receiver-ordered` stdout envelopes (`result=<code>, data="<json>"`)
 * and distinguishes inline JSON payloads from file-pointer spillover envelopes.
 */
internal object OrderedBroadcastResult {

    sealed interface Reply {
        data class InlineAuditOrStatus(val json: String) : Reply
        data class FilePointer(val path: String, val reqId: String?) : Reply
        data object UnhandledOrEmpty : Reply
    }

    private val RESULT_CODE_REGEX = Regex("""result=(-?\d+)""")

    fun parse(stdout: String): Reply {
        if (stdout.isBlank()) return Reply.UnhandledOrEmpty
        val codeMatch = RESULT_CODE_REGEX.find(stdout)
        val resultCode = codeMatch?.groupValues?.get(1)?.toIntOrNull()
        val dataRaw = extractDataPayload(stdout) ?: return Reply.UnhandledOrEmpty
        if (resultCode != null && resultCode == 0 && dataRaw.isBlank()) {
            return Reply.UnhandledOrEmpty
        }
        val trimmed = dataRaw.trim()
        val obj = SafeJson.parseObjectOrNull(trimmed) ?: return Reply.UnhandledOrEmpty
        val transport = SafeJson.strOrNull(obj["fd_transport"])
        if (transport == "file") {
            val path = SafeJson.strOrNull(obj["path"]) ?: return Reply.UnhandledOrEmpty
            val reqId = SafeJson.strOrNull(obj["req_id"])
            return Reply.FilePointer(path = path, reqId = reqId)
        }
        return Reply.InlineAuditOrStatus(trimmed)
    }

    internal fun isExplicitUnhandledResultZero(stdout: String): Boolean {
        val code = RESULT_CODE_REGEX.find(stdout)?.groupValues?.get(1)?.toIntOrNull() ?: return false
        return code == 0 && extractDataPayload(stdout).isNullOrBlank()
    }

    private fun extractDataPayload(stdout: String): String? {
        val markerIdx = stdout.indexOf("data=\"")
        if (markerIdx < 0) return null
        val start = markerIdx + "data=\"".length
        if (start < stdout.length && stdout[start] == '"') return ""
        val remaining = stdout.substring(start)
        CliPlatformUtils.extractBalancedJsonObjectsRecoveringPrefix(remaining).firstOrNull()?.let { return it }
        val lineEnd = remaining.indexOf('\n').let { if (it < 0) remaining.length else it }
        val closingQuote = remaining.lastIndexOf('"', startIndex = (lineEnd - 1).coerceAtLeast(0))
        if (closingQuote <= 0) return null
        return remaining.substring(0, closingQuote)
    }
}
