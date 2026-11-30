@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package com.jefferyforbes.flowdebugger.cli.transport

import kotlin.experimental.ExperimentalNativeApi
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

    actual fun request(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String?
    ): LoopbackHttpReply {
        val fd = socket(AF_INET, SOCK_STREAM, 0)
        if (fd < 0) return LoopbackHttpReply(-1, "", "Failed to open TCP socket")
        return try {
            val connected = memScoped {
                val addr = alloc<sockaddr_in>()
                memset(addr.ptr, 0, sizeOf<sockaddr_in>().convert())
                addr.sin_family = AF_INET.convert()
                addr.sin_port = toNetworkUShort(port)
                addr.sin_addr.s_addr = if (Platform.isLittleEndian) 0x0100007Fu else 0x7F000001u
                connect(fd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) == 0
            }
            if (!connected) {
                return LoopbackHttpReply(-1, "", "Failed to connect to 127.0.0.1:$port")
            }

            val bodyBytes = (body ?: "").encodeToByteArray()
            val wire = buildWireBytes(port, method, path, token, body != null, bodyBytes)
            sendAll(fd, wire)
            val raw = recvAll(fd).decodeToString()
            parseHttpReply(raw)
        } finally {
            close(fd)
        }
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
            append("Connection: close\r\n\r\n")
        }.encodeToByteArray()
        return header + bodyBytes
    }

    private fun sendAll(fd: Int, bytes: ByteArray) {
        var offset = 0
        bytes.usePinned { pinned ->
            while (offset < bytes.size) {
                val written = send(fd, pinned.addressOf(offset), (bytes.size - offset).convert(), 0).toInt()
                if (written <= 0) break
                offset += written
            }
        }
    }

    private fun recvAll(fd: Int): ByteArray {
        val out = ArrayList<Byte>(2048)
        val buf = ByteArray(2048)
        buf.usePinned { pinned ->
            while (true) {
                val n = recv(fd, pinned.addressOf(0), buf.size.convert(), 0).toInt()
                if (n <= 0) break
                for (i in 0 until n) out.add(buf[i])
            }
        }
        return out.toByteArray()
    }

    private fun parseHttpReply(raw: String): LoopbackHttpReply {
        val split = raw.indexOf("\r\n\r\n")
        val headerSection = if (split >= 0) raw.substring(0, split) else raw
        val responseBody = if (split >= 0) raw.substring(split + 4) else ""
        val statusCode = headerSection.lineSequence().firstOrNull()
            ?.split(' ')
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?: -1
        return LoopbackHttpReply(statusCode = statusCode, body = responseBody)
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
