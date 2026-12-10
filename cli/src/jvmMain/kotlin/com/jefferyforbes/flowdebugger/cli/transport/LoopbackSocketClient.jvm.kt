package com.jefferyforbes.flowdebugger.cli.transport

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlin.time.TimeSource

internal actual object LoopbackSocketClient {

    private const val MAX_REQUESTS_PER_CONN = 90
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_RESPONSE_BYTES = 16 * 1024 * 1024
    internal const val DEFAULT_IDLE_EVICT_MS = 3_500L

    internal var idleEvictMs: Long = DEFAULT_IDLE_EVICT_MS

    private data class PooledConn(
        val port: Int,
        val socket: Socket,
        var requestsUsed: Int = 0,
        var lastUsedMark: TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow()
    )

    private val poolLock = Any()
    private var cachedConn: PooledConn? = null

    actual fun request(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String?,
        socketTimeoutMs: Int
    ): LoopbackHttpReply {
        val effectiveTimeoutMs = socketTimeoutMs.coerceAtLeast(1000)
        val bodyBytes = (body ?: "").toByteArray(StandardCharsets.UTF_8)
        val wire = buildHttpRequestBytes(port, method, path, token, body != null, bodyBytes)
        val isIdempotent = method.equals("GET", ignoreCase = true)

        val existing = synchronized(poolLock) { takePooledConnLocked(port) }
        if (existing != null) {
            val result = runCatching {
                existing.socket.soTimeout = effectiveTimeoutMs
                executeOnSocket(existing, wire)
            }.getOrNull()
            if (result != null && result.reply.statusCode > 0) {
                if (result.keepAlive) {
                    synchronized(poolLock) { returnPooledConnLocked(existing) }
                } else {
                    closeQuietly(existing.socket)
                }
                return result.reply
            }
            closeQuietly(existing.socket)
            if (!isIdempotent) {
                return result?.reply ?: LoopbackHttpReply(-1, "", "Connection closed during non-idempotent $method")
            }
        }
        return executeFresh(port, wire, effectiveTimeoutMs)
    }

    private data class SocketOutcome(val reply: LoopbackHttpReply, val keepAlive: Boolean)

    private fun executeFresh(port: Int, wire: ByteArray, socketTimeoutMs: Int): LoopbackHttpReply {
        var socket: Socket? = null
        return try {
            val created = Socket()
            socket = created
            created.connect(InetSocketAddress("127.0.0.1", port), 3000)
            created.soTimeout = socketTimeoutMs
            created.tcpNoDelay = true
            val conn = PooledConn(port, created, requestsUsed = 0)
            val result = executeOnSocket(conn, wire)
            if (result.reply.statusCode > 0 && result.keepAlive && conn.requestsUsed < MAX_REQUESTS_PER_CONN) {
                synchronized(poolLock) { returnPooledConnLocked(conn) }
            } else {
                closeQuietly(created)
            }
            result.reply
        } catch (t: Throwable) {
            socket?.let { closeQuietly(it) }
            LoopbackHttpReply(statusCode = -1, body = "", error = t.message ?: t.toString())
        }
    }

    private fun takePooledConnLocked(port: Int): PooledConn? {
        val conn = cachedConn ?: return null
        cachedConn = null
        val idleMs = conn.lastUsedMark.elapsedNow().inWholeMilliseconds
        if (conn.port != port ||
            conn.socket.isClosed ||
            !conn.socket.isConnected ||
            conn.requestsUsed >= MAX_REQUESTS_PER_CONN ||
            idleMs >= idleEvictMs
        ) {
            closeQuietly(conn.socket)
            return null
        }
        return conn
    }

    private fun returnPooledConnLocked(conn: PooledConn) {
        if (conn.requestsUsed >= MAX_REQUESTS_PER_CONN || conn.socket.isClosed) {
            closeQuietly(conn.socket)
            return
        }
        conn.lastUsedMark = TimeSource.Monotonic.markNow()
        cachedConn?.let { closeQuietly(it.socket) }
        cachedConn = conn
    }

    private fun executeOnSocket(conn: PooledConn, wire: ByteArray): SocketOutcome {
        val out = conn.socket.getOutputStream()
        out.write(wire)
        out.flush()
        conn.requestsUsed++
        return readHttpResponse(conn.socket.getInputStream())
    }

    private fun readHttpResponse(input: InputStream): SocketOutcome {
        val headerSection = readHeaderSection(input)
            ?: return SocketOutcome(LoopbackHttpReply(-1, "", "Response headers exceed limit"), keepAlive = false)
        val lines = headerSection.split("\r\n")
        val statusLine = lines.firstOrNull().orEmpty()
        val headerLines = lines.drop(1)
        val statusCode = parseStatusCode(statusLine)
        val contentLength = parseContentLength(headerLines)
        if (contentLength != null && (contentLength < 0 || contentLength > MAX_RESPONSE_BYTES)) {
            return SocketOutcome(LoopbackHttpReply(-1, "", "Response body exceeds limit"), keepAlive = false)
        }
        val bodyBytes = if (contentLength != null) {
            readExactBody(input, contentLength)
        } else {
            readToEofBounded(input)
                ?: return SocketOutcome(LoopbackHttpReply(-1, "", "Response body exceeds limit"), keepAlive = false)
        }
        val keepAlive = isHttpKeepAliveResponse(statusLine, headerLines, hasContentLength = contentLength != null)
        return SocketOutcome(
            reply = LoopbackHttpReply(statusCode = statusCode, body = String(bodyBytes, StandardCharsets.UTF_8)),
            keepAlive = keepAlive
        )
    }

    private fun readToEofBounded(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(1024)
        val chunk = ByteArray(4096)
        var total = 0
        while (true) {
            val read = input.read(chunk)
            if (read < 0) break
            total += read
            if (total > MAX_RESPONSE_BYTES) return null
            out.write(chunk, 0, read)
        }
        return out.toByteArray()
    }

    private fun readHeaderSection(input: InputStream): String? {
        val headerBuf = ByteArrayOutputStream(512)
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException("Unexpected EOF reading HTTP headers")
            headerBuf.write(b)
            if (headerBuf.size() > MAX_HEADER_BYTES) return null
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
        return headerBuf.toString(StandardCharsets.UTF_8)
    }

    private fun readExactBody(input: InputStream, contentLength: Int): ByteArray {
        val buf = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val n = input.read(buf, offset, contentLength - offset)
            if (n < 0) throw EOFException("Truncated HTTP response body")
            offset += n
        }
        return buf
    }

    private fun parseStatusCode(statusLine: String): Int =
        statusLine.split(' ').filter { it.isNotEmpty() }.getOrNull(1)?.toIntOrNull() ?: -1

    private fun parseContentLength(headerLines: List<String>): Int? = headerLines
        .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
        ?.substringAfter(':')
        ?.trim()
        ?.toIntOrNull()

    private fun closeQuietly(socket: Socket) {
        runCatching { socket.close() }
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
            append("Connection: keep-alive\r\n\r\n")
        }.toByteArray(StandardCharsets.UTF_8)
        return headers + bodyBytes
    }
}
