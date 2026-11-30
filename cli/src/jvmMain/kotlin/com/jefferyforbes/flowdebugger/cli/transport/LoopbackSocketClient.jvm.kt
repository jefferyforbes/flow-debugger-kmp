package com.jefferyforbes.flowdebugger.cli.transport

import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

internal actual object LoopbackSocketClient {

    actual fun request(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String?
    ): LoopbackHttpReply {
        return try {
            val bodyBytes = (body ?: "").toByteArray(StandardCharsets.UTF_8)
            val wire = buildHttpRequestBytes(port, method, path, token, body != null, bodyBytes)
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 3000)
                socket.soTimeout = 5000
                socket.getOutputStream().write(wire)
                socket.getOutputStream().flush()
                val raw = socket.getInputStream().readAllBytes().toString(StandardCharsets.UTF_8)
                parseHttpReply(raw)
            }
        } catch (t: Throwable) {
            LoopbackHttpReply(statusCode = -1, body = "", error = t.message ?: t.toString())
        }
    }

    private fun buildHttpRequestBytes(
        port: Int,
        method: String,
        path: String,
        token: String?,
        hasBody: Boolean,
        bodyBytes: ByteArray
    ): ByteArray {
        val headers = buildString {
            append("$method $path HTTP/1.1\r\n")
            append("Host: 127.0.0.1:$port\r\n")
            if (!token.isNullOrBlank()) {
                append("X-FlowDebugger-Token: $token\r\n")
            }
            if (hasBody) {
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ${bodyBytes.size}\r\n")
            }
            append("Connection: close\r\n\r\n")
        }.toByteArray(StandardCharsets.UTF_8)
        return headers + bodyBytes
    }

    private fun parseHttpReply(raw: String): LoopbackHttpReply {
        val split = raw.indexOf("\r\n\r\n")
        val headerSection = if (split >= 0) raw.substring(0, split) else raw
        val responseBody = if (split >= 0) raw.substring(split + 4) else ""
        val statusCode = headerSection.lineSequence().firstOrNull()
            ?.split(' ')
            ?.filter { it.isNotEmpty() }
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?: -1
        return LoopbackHttpReply(statusCode = statusCode, body = responseBody)
    }
}
