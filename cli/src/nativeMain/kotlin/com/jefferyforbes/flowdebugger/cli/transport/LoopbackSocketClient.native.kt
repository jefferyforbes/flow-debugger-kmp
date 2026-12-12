@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class, ExperimentalAtomicApi::class)

package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.platform.cinterop.fd_configure_socket
import com.jefferyforbes.flowdebugger.cli.platform.cinterop.fd_last_errno
import com.jefferyforbes.flowdebugger.cli.platform.cinterop.fd_socket_send_flags
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.experimental.ExperimentalNativeApi
import kotlin.time.TimeSource
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import platform.posix.AF_INET
import platform.posix.EINTR
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.connect
import platform.posix.memset
import platform.posix.recv
import platform.posix.send
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket

internal actual object LoopbackSocketClient {

    private const val MAX_REQUESTS_PER_CONN = 90
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_RESPONSE_BYTES = 16 * 1024 * 1024
    internal const val DEFAULT_IDLE_EVICT_MS = 3_500L

    internal var idleEvictMs: Long = DEFAULT_IDLE_EVICT_MS

    private class PooledConn(
        val port: Int,
        val fd: Int,
        var requestsUsed: Int = 0,
        var lastUsedMark: TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow()
    )

    private data class SocketOutcome(val reply: LoopbackHttpReply, val keepAlive: Boolean)

    private val cachedConn = AtomicReference<PooledConn?>(null)

    actual fun request(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String?,
        socketTimeoutMs: Int
    ): LoopbackHttpReply {
        val effectiveTimeoutMs = socketTimeoutMs.coerceAtLeast(1000)
        val bodyBytes = (body ?: "").encodeToByteArray()
        val wire = buildWireBytes(port, method, path, token, body != null, bodyBytes)
        val isIdempotent = method.equals("GET", ignoreCase = true)

        val existing = takePooledConn(port)
        if (existing != null) {
            fd_configure_socket(existing.fd, effectiveTimeoutMs)
            val outcome = executeOnSocket(existing, wire)
            if (outcome != null && outcome.reply.statusCode > 0) {
                if (outcome.keepAlive && existing.requestsUsed < MAX_REQUESTS_PER_CONN) {
                    returnPooledConn(existing)
                } else {
                    close(existing.fd)
                }
                return outcome.reply
            }
            close(existing.fd)
            if (!isIdempotent) {
                return outcome?.reply ?: LoopbackHttpReply(-1, "", "Connection closed during non-idempotent $method")
            }
        }
        return executeFresh(port, wire, effectiveTimeoutMs)
    }

    private fun executeFresh(port: Int, wire: ByteArray, socketTimeoutMs: Int): LoopbackHttpReply {
        val fd = socket(AF_INET, SOCK_STREAM, 0)
        if (fd < 0) return LoopbackHttpReply(-1, "", "Failed to open TCP socket")
        fd_configure_socket(fd, socketTimeoutMs)
        if (!connectLoopbackSocket(fd, port)) {
            close(fd)
            return LoopbackHttpReply(-1, "", "Failed to connect to 127.0.0.1:$port")
        }
        val conn = PooledConn(port, fd, requestsUsed = 0)
        val outcome = executeOnSocket(conn, wire) ?: run {
            close(fd)
            return LoopbackHttpReply(-1, "", "Failed to write HTTP request to 127.0.0.1:$port")
        }
        finishConnection(conn, outcome)
        return outcome.reply
    }

    private fun connectLoopbackSocket(fd: Int, port: Int): Boolean = memScoped {
        val addr = alloc<sockaddr_in>()
        memset(addr.ptr, 0, sizeOf<sockaddr_in>().convert())
        addr.sin_family = AF_INET.convert()
        addr.sin_port = toNetworkUShort(port)
        addr.sin_addr.s_addr = if (Platform.isLittleEndian) 0x0100007Fu else 0x7F000001u
        var rc: Int
        do {
            rc = connect(fd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert())
        } while (rc != 0 && fd_last_errno() == EINTR)
        rc == 0
    }

    private fun finishConnection(conn: PooledConn, outcome: SocketOutcome) {
        if (outcome.reply.statusCode > 0 && outcome.keepAlive && conn.requestsUsed < MAX_REQUESTS_PER_CONN) {
            returnPooledConn(conn)
        } else {
            close(conn.fd)
        }
    }

    private fun takePooledConn(port: Int): PooledConn? {
        val conn = cachedConn.exchange(null) ?: return null
        val idleMs = conn.lastUsedMark.elapsedNow().inWholeMilliseconds
        if (conn.port != port || conn.requestsUsed >= MAX_REQUESTS_PER_CONN || idleMs >= idleEvictMs) {
            close(conn.fd)
            return null
        }
        return conn
    }

    private fun returnPooledConn(conn: PooledConn) {
        if (conn.requestsUsed >= MAX_REQUESTS_PER_CONN) {
            close(conn.fd)
            return
        }
        conn.lastUsedMark = TimeSource.Monotonic.markNow()
        if (!cachedConn.compareAndSet(null, conn)) {
            val previous = cachedConn.exchange(conn)
            if (previous != null && previous !== conn) {
                close(previous.fd)
            }
        }
    }

    private fun executeOnSocket(conn: PooledConn, wire: ByteArray): SocketOutcome? {
        if (!sendAll(conn.fd, wire)) return null
        conn.requestsUsed++
        return readHttpResponse(conn.fd)
    }

    private sealed interface HeaderReadOutcome {
        data class Parsed(val headerSection: String, val initialBody: ByteArray) : HeaderReadOutcome
        data class Failed(val error: String) : HeaderReadOutcome
    }

    private fun readHttpResponse(fd: Int): SocketOutcome {
        val (headerSection, initialBody) = when (val hdr = readHeaderSection(fd)) {
            is HeaderReadOutcome.Failed -> return SocketOutcome(LoopbackHttpReply(-1, "", hdr.error), keepAlive = false)
            is HeaderReadOutcome.Parsed -> hdr.headerSection to hdr.initialBody
        }
        val lines = headerSection.split("\r\n")
        val statusLine = lines.firstOrNull().orEmpty()
        val headerLines = lines.drop(1)
        val statusCode = statusLine.split(' ').filter { it.isNotEmpty() }.getOrNull(1)?.toIntOrNull() ?: -1
        val contentLength = headerLines
            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?.toIntOrNull()
        if (contentLength == null) {
            val (rest, eofErr) = recvRemainingToEof(fd, initialBody)
            if (eofErr != null) {
                return SocketOutcome(LoopbackHttpReply(-1, "", eofErr), keepAlive = false)
            }
            return SocketOutcome(LoopbackHttpReply(statusCode, rest.decodeToString()), keepAlive = false)
        }
        if (contentLength < 0 || contentLength > MAX_RESPONSE_BYTES) {
            return SocketOutcome(LoopbackHttpReply(-1, "", "Response body exceeds limit"), keepAlive = false)
        }
        val bodyBytes = readExactBody(fd, initialBody, contentLength)
            ?: return SocketOutcome(LoopbackHttpReply(-1, "", "Truncated HTTP response body"), keepAlive = false)
        val keepAlive = isHttpKeepAliveResponse(statusLine, headerLines, hasContentLength = true)
        return SocketOutcome(LoopbackHttpReply(statusCode, bodyBytes.decodeToString()), keepAlive = keepAlive)
    }

    private fun recvHandlingEintr(fd: Int, buf: ByteArray, offset: Int, maxLen: Int): Pair<Int, Int> {
        var n = 0
        var err = 0
        buf.usePinned { pinned ->
            do {
                n = recv(fd, pinned.addressOf(offset), maxLen.convert(), 0).toInt()
                err = if (n < 0) fd_last_errno() else 0
            } while (n < 0 && err == EINTR)
        }
        return n to err
    }

    private fun readHeaderSection(fd: Int): HeaderReadOutcome {
        val headerBuf = ArrayList<Byte>(512)
        val scratch = ByteArray(4096)
        var headerEnd = -1
        var recvError: String? = null
        while (headerEnd < 0) {
            val (n, err) = recvHandlingEintr(fd, scratch, 0, scratch.size)
            if (n < 0) {
                recvError = "Socket recv failed (errno=$err)"
                break
            }
            if (n == 0) break
            appendBytes(headerBuf, scratch, n)
            headerEnd = findHeaderTerminator(headerBuf)
            if (exceedsHeaderByteLimit(headerBuf, headerEnd)) {
                return HeaderReadOutcome.Failed("Response headers exceed limit")
            }
        }
        if (headerEnd < 0) return HeaderReadOutcome.Failed(recvError ?: "Unexpected EOF reading HTTP headers")
        val headerSection = ByteArray(headerEnd) { headerBuf[it] }.decodeToString()
        val bodyStart = headerEnd + 4
        val initialBody = ByteArray(headerBuf.size - bodyStart) { headerBuf[bodyStart + it] }
        return HeaderReadOutcome.Parsed(headerSection, initialBody)
    }

    private fun exceedsHeaderByteLimit(headerBuf: List<Byte>, headerEnd: Int): Boolean {
        val effectiveBytes = if (headerEnd >= 0) headerEnd else headerBuf.size
        return effectiveBytes > MAX_HEADER_BYTES
    }

    private fun readExactBody(fd: Int, initialBody: ByteArray, contentLength: Int): ByteArray? {
        if (contentLength == 0) return ByteArray(0)
        val out = ByteArray(contentLength)
        var offset = copyInitialBody(initialBody, out, contentLength)
        while (offset < contentLength) {
            val (n, _) = recvHandlingEintr(fd, out, offset, contentLength - offset)
            if (n <= 0) return null
            offset += n
        }
        return out
    }

    private fun recvRemainingToEof(fd: Int, initialBody: ByteArray): Pair<ByteArray, String?> {
        if (initialBody.size > MAX_RESPONSE_BYTES) {
            return ByteArray(0) to "Response body exceeds limit"
        }
        val out = ArrayList<Byte>(initialBody.size + 1024)
        appendBytes(out, initialBody, initialBody.size)
        val buf = ByteArray(4096)
        var recvError: String? = null
        while (true) {
            val (n, err) = recvHandlingEintr(fd, buf, 0, buf.size)
            if (n < 0) {
                recvError = "Socket recv failed (errno=$err)"
                break
            }
            if (n == 0) break
            if (out.size + n > MAX_RESPONSE_BYTES) {
                return ByteArray(0) to "Response body exceeds limit"
            }
            appendBytes(out, buf, n)
        }
        return out.toByteArray() to recvError
    }

    private fun appendBytes(dest: MutableList<Byte>, src: ByteArray, count: Int) {
        for (i in 0 until count) dest.add(src[i])
    }

    private fun copyInitialBody(initialBody: ByteArray, dest: ByteArray, contentLength: Int): Int {
        val copyCount = minOf(initialBody.size, contentLength)
        for (i in 0 until copyCount) dest[i] = initialBody[i]
        return copyCount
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

    private fun buildWireBytes(
        port: Int,
        method: String,
        path: String,
        token: String?,
        hasBody: Boolean,
        bodyBytes: ByteArray
    ): ByteArray {
        val header = buildString {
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
        }.encodeToByteArray()
        return header + bodyBytes
    }

    private fun sendAll(fd: Int, bytes: ByteArray): Boolean {
        var offset = 0
        val flags = fd_socket_send_flags()
        bytes.usePinned { pinned ->
            while (offset < bytes.size) {
                val written = send(fd, pinned.addressOf(offset), (bytes.size - offset).convert(), flags).toInt()
                if (written < 0) {
                    if (fd_last_errno() == EINTR) continue
                    return false
                }
                if (written == 0) return false
                offset += written
            }
        }
        return true
    }

    private fun toNetworkUShort(value: Int): UShort {
        val v = value and 0xFFFF
        return if (Platform.isLittleEndian) {
            (((v and 0xFF) shl 8) or ((v ushr 8) and 0xFF)).toUShort()
        } else {
            v.toUShort()
        }
    }
}
