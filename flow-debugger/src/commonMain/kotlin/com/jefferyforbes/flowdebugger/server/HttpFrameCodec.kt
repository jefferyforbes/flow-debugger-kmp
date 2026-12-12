package com.jefferyforbes.flowdebugger.server

import kotlin.math.min

/**
 * Bounded HTTP/1.1 frame parser and JSON response formatter for the loopback DevServer.
 */
internal object HttpFrameCodec {

    private const val MAX_HEADER_BYTES = 16 * 1024
    internal const val MAX_BODY_BYTES = 2 * 1024 * 1024

    data class HttpRequest(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: String
    )

    data class HttpResponse(
        val statusCode: Int,
        val statusText: String,
        val bodyJson: String
    )

    sealed class ParseOutcome {
        data class Parsed(val request: HttpRequest) : ParseOutcome()
        data class Error(val statusCode: Int, val message: String) : ParseOutcome()
    }

    fun readRequest(readChunk: (ByteArray) -> Int): ParseOutcome =
        readRequest(BufferedFrameReader(readChunk))

    fun readRequest(reader: BufferedFrameReader): ParseOutcome {
        val headerBuffer = ArrayList<Byte>(1024)
        var headerEndIndex = -1
        val scratch = ByteArray(1024)

        while (headerEndIndex < 0) {
            val read = reader.read(scratch)
            if (read <= 0) {
                return ParseOutcome.Error(400, "Incomplete HTTP request headers")
            }
            appendScratchBytes(headerBuffer, scratch, read)
            headerEndIndex = findHeaderTerminator(headerBuffer)
            if (exceedsHeaderByteLimit(headerBuffer.size, headerEndIndex)) {
                return ParseOutcome.Error(431, "Request headers exceed limit")
            }
        }

        val headerBytes = ByteArray(headerEndIndex) { headerBuffer[it] }
        val headerText = headerBytes.decodeToString()
        val bodyStart = headerEndIndex + 4
        val leftoverCount = headerBuffer.size - bodyStart
        val initialBody = ByteArray(leftoverCount) { headerBuffer[bodyStart + it] }

        return parseHeadersAndBody(headerText, initialBody, reader)
    }

    private fun appendScratchBytes(dest: MutableList<Byte>, src: ByteArray, count: Int) {
        for (i in 0 until count) {
            dest.add(src[i])
        }
    }

    private fun exceedsHeaderByteLimit(bufferSize: Int, headerEndIndex: Int): Boolean {
        val effectiveHeaderBytes = if (headerEndIndex >= 0) headerEndIndex else bufferSize
        return effectiveHeaderBytes > MAX_HEADER_BYTES
    }

    private fun parseHeadersAndBody(
        headerText: String,
        initialBody: ByteArray,
        reader: BufferedFrameReader
    ): ParseOutcome {
        val lines = headerText.split("\r\n")
        val requestLine = lines.firstOrNull()?.trim()?.split(' ')?.filter { it.isNotEmpty() }.orEmpty()
        if (requestLine.size < 2) return ParseOutcome.Error(400, "Malformed request line")

        val method = requestLine[0].uppercase()
        val (path, query) = splitPathAndQuery(requestLine[1])
        val headers = parseHeaderMap(lines)
        val contentLength = resolveContentLength(headers)
            ?: return errorForInvalidBodyHeaders(headers)

        val bodyBytes = readExactBody(initialBody, contentLength, reader)
            ?: return ParseOutcome.Error(400, "Truncated HTTP request body")

        return ParseOutcome.Parsed(
            HttpRequest(
                method = method,
                path = path,
                query = query,
                headers = headers,
                body = bodyBytes.decodeToString()
            )
        )
    }

    private fun parseHeaderMap(lines: List<String>): Map<String, String> {
        val headers = LinkedHashMap<String, String>(lines.size)
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colonIdx = line.indexOf(':')
            if (colonIdx <= 0) continue
            headers[line.substring(0, colonIdx).trim().lowercase()] = line.substring(colonIdx + 1).trim()
        }
        return headers
    }

    private fun resolveContentLength(headers: Map<String, String>): Int? {
        if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) return null
        val raw = headers["content-length"] ?: return 0
        return raw.toIntOrNull()?.takeIf { it in 0..MAX_BODY_BYTES }
    }

    private fun errorForInvalidBodyHeaders(headers: Map<String, String>): ParseOutcome.Error {
        if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
            return ParseOutcome.Error(501, "Chunked Transfer-Encoding is not supported")
        }
        val raw = headers["content-length"]?.toIntOrNull()
        return if (raw != null && raw > MAX_BODY_BYTES) {
            ParseOutcome.Error(413, "Payload exceeds 2 MB limit")
        } else {
            ParseOutcome.Error(400, "Invalid Content-Length")
        }
    }

    private fun readExactBody(
        initialBody: ByteArray,
        contentLength: Int,
        reader: BufferedFrameReader
    ): ByteArray? {
        if (contentLength == 0) {
            if (initialBody.isNotEmpty()) {
                reader.unread(initialBody, 0, initialBody.size)
            }
            return ByteArray(0)
        }
        val out = ByteArray(contentLength)
        val copyInitial = min(initialBody.size, contentLength)
        initialBody.copyInto(out, destinationOffset = 0, startIndex = 0, endIndex = copyInitial)
        if (initialBody.size > contentLength) {
            reader.unread(initialBody, contentLength, initialBody.size)
            return out
        }
        var offset = copyInitial
        val buf = ByteArray(4096)
        while (offset < contentLength) {
            val read = reader.read(buf)
            if (read <= 0) return null
            val take = min(read, contentLength - offset)
            buf.copyInto(out, destinationOffset = offset, startIndex = 0, endIndex = take)
            if (read > take) {
                reader.unread(buf, take, read)
            }
            offset += take
        }
        return out
    }

    private fun findHeaderTerminator(bytes: List<Byte>): Int {
        if (bytes.size < 4) return -1
        for (i in 0..(bytes.size - 4)) {
            if (bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    internal fun splitPathAndQuery(rawTarget: String): Pair<String, Map<String, String>> {
        val qIdx = rawTarget.indexOf('?')
        if (qIdx < 0) return rawTarget to emptyMap()
        return rawTarget.substring(0, qIdx) to parseQueryString(rawTarget.substring(qIdx + 1))
    }

    private fun parseQueryString(rawQuery: String): Map<String, String> {
        val queryMap = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            val eqIdx = pair.indexOf('=')
            val key = decodeComponent(if (eqIdx < 0) pair else pair.substring(0, eqIdx))
            val value = if (eqIdx < 0) "" else decodeComponent(pair.substring(eqIdx + 1))
            if (key.isNotEmpty()) queryMap[key] = value
        }
        return queryMap
    }

    private fun decodeComponent(raw: String): String {
        val bytes = ArrayList<Byte>(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            when {
                ch == '+' -> {
                    bytes.add(' '.code.toByte())
                    i++
                }
                ch == '%' && i + 2 < raw.length -> {
                    val hi = raw[i + 1].digitToIntOrNull(16)
                    val lo = raw[i + 2].digitToIntOrNull(16)
                    if (hi != null && lo != null) {
                        bytes.add(((hi shl 4) or lo).toByte())
                        i += 3
                    } else {
                        bytes.add(ch.code.toByte())
                        i++
                    }
                }
                else -> {
                    val encoded = ch.toString().encodeToByteArray()
                    encoded.forEach { bytes.add(it) }
                    i++
                }
            }
        }
        return bytes.toByteArray().decodeToString()
    }

    fun formatResponse(response: HttpResponse, keepAlive: Boolean = false): ByteArray {
        val bodyBytes = response.bodyJson.encodeToByteArray()
        val connHeader = if (keepAlive) "keep-alive" else "close"
        val headers = buildString {
            append("HTTP/1.1 ").append(response.statusCode).append(' ').append(response.statusText).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: ").append(connHeader).append("\r\n\r\n")
        }.encodeToByteArray()
        return headers + bodyBytes
    }
}
