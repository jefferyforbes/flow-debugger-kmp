@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class, ObsoleteWorkersApi::class)

package com.jefferyforbes.flowdebugger.cli.transport

import com.jefferyforbes.flowdebugger.cli.platform.cinterop.fd_socket_send_flags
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
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.SOCK_STREAM
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.memset
import platform.posix.recv
import platform.posix.send
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.usleep
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LoopbackSocketClientNativeTest {

    @Test
    fun `HTTP 1_0 response without Connection close does not pool closed socket before POST act`() {
        val serverFd = socket(AF_INET, SOCK_STREAM, 0)
        assertTrue(serverFd >= 0, "Failed to create loopback server socket")

        val port = memScoped {
            val addr = alloc<sockaddr_in>()
            memset(addr.ptr, 0, sizeOf<sockaddr_in>().convert())
            addr.sin_family = AF_INET.convert()
            addr.sin_port = 0u
            addr.sin_addr.s_addr = if (Platform.isLittleEndian) 0x0100007Fu else 0x7F000001u
            assertEquals(0, bind(serverFd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()))
            assertEquals(0, listen(serverFd, 4))

            val bound = alloc<sockaddr_in>()
            val len = alloc<socklen_tVar>()
            len.value = sizeOf<sockaddr_in>().convert()
            assertEquals(0, getsockname(serverFd, bound.ptr.reinterpret<sockaddr>(), len.ptr))
            fromNetworkUShort(bound.sin_port)
        }

        val worker = Worker.start()
        val future = worker.execute(TransferMode.SAFE, { serverFd }) { listenFd ->
            val seen = mutableListOf<String>()
            try {
                repeat(2) { idx ->
                    val clientFd = accept(listenFd, null, null)
                    if (clientFd >= 0) {
                        try {
                            val reqText = readHeaders(clientFd)
                            seen += reqText.lineSequence().firstOrNull().orEmpty()
                            val body = if (idx == 0) """{"isOpen":true}""" else """{"ok":true}"""
                            val bodyBytes = body.encodeToByteArray()
                            val resp = ("HTTP/1.0 200 OK\r\nContent-Length: ${bodyBytes.size}\r\n\r\n").encodeToByteArray() + bodyBytes
                            sendBytes(clientFd, resp)
                        } finally {
                            close(clientFd)
                        }
                    }
                }
            } finally {
                close(listenFd)
            }
            seen
        }

        val statusReply = LoopbackSocketClient.request(port = port, method = "GET", path = "/v1/status")
        val actReply = LoopbackSocketClient.request(
            port = port,
            method = "POST",
            path = "/v1/act",
            body = """{"action":"tap","target":"btn_1"}"""
        )
        val recorded = future.result
        worker.requestTermination().result

        assertEquals(200, statusReply.statusCode)
        assertEquals(200, actReply.statusCode)
        assertEquals("""{"ok":true}""", actReply.body)
        assertEquals(listOf("GET /v1/status HTTP/1.1", "POST /v1/act HTTP/1.1"), recorded)
    }

    @Test
    fun `no Content-Length response that times out mid-stream fails closed with status -1 and empty body`() {
        val serverFd = socket(AF_INET, SOCK_STREAM, 0)
        assertTrue(serverFd >= 0, "Failed to create loopback server socket")

        val port = memScoped {
            val addr = alloc<sockaddr_in>()
            memset(addr.ptr, 0, sizeOf<sockaddr_in>().convert())
            addr.sin_family = AF_INET.convert()
            addr.sin_port = 0u
            addr.sin_addr.s_addr = if (Platform.isLittleEndian) 0x0100007Fu else 0x7F000001u
            assertEquals(0, bind(serverFd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()))
            assertEquals(0, listen(serverFd, 4))

            val bound = alloc<sockaddr_in>()
            val len = alloc<socklen_tVar>()
            len.value = sizeOf<sockaddr_in>().convert()
            assertEquals(0, getsockname(serverFd, bound.ptr.reinterpret<sockaddr>(), len.ptr))
            fromNetworkUShort(bound.sin_port)
        }

        val worker = Worker.start()
        val future = worker.execute(TransferMode.SAFE, { serverFd }) { listenFd ->
            try {
                val clientFd = accept(listenFd, null, null)
                if (clientFd >= 0) {
                    try {
                        readHeaders(clientFd)
                        val partial = "HTTP/1.1 200 OK\r\n\r\n{\"partial\":".encodeToByteArray()
                        sendBytes(clientFd, partial)
                        usleep(1_300_000u)
                    } finally {
                        close(clientFd)
                    }
                }
            } finally {
                close(listenFd)
            }
            Unit
        }

        val reply = LoopbackSocketClient.request(
            port = port,
            method = "POST",
            path = "/v1/act",
            body = """{"action":"tap"}""",
            socketTimeoutMs = 1_000
        )
        future.result
        worker.requestTermination().result

        assertEquals(-1, reply.statusCode)
        assertEquals("", reply.body)
        assertNotNull(reply.error)
        assertTrue(reply.error.contains("Socket recv failed"), "Expected recv failure error, got: ${reply.error}")
    }

    @Test
    fun `coalesced response with valid headers under 16 KB and body pushing chunk past 16 KB succeeds`() {
        val serverFd = socket(AF_INET, SOCK_STREAM, 0)
        assertTrue(serverFd >= 0, "Failed to create loopback server socket")

        val port = memScoped {
            val addr = alloc<sockaddr_in>()
            memset(addr.ptr, 0, sizeOf<sockaddr_in>().convert())
            addr.sin_family = AF_INET.convert()
            addr.sin_port = 0u
            addr.sin_addr.s_addr = if (Platform.isLittleEndian) 0x0100007Fu else 0x7F000001u
            assertEquals(0, bind(serverFd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()))
            assertEquals(0, listen(serverFd, 4))

            val bound = alloc<sockaddr_in>()
            val len = alloc<socklen_tVar>()
            len.value = sizeOf<sockaddr_in>().convert()
            assertEquals(0, getsockname(serverFd, bound.ptr.reinterpret<sockaddr>(), len.ptr))
            fromNetworkUShort(bound.sin_port)
        }

        val largeHeaderValue = "H".repeat(15_000)
        val bodyJson = """{"payload":"${"B".repeat(4_000)}"}"""
        val bodyBytes = bodyJson.encodeToByteArray()
        val fullResponse = (
            "HTTP/1.1 200 OK\r\n" +
                "X-Pad: $largeHeaderValue\r\n" +
                "Content-Length: ${bodyBytes.size}\r\n" +
                "Connection: close\r\n\r\n" +
                bodyJson
            ).encodeToByteArray()

        val worker = Worker.start()
        val future = worker.execute(TransferMode.SAFE, { serverFd to fullResponse }) { (listenFd, wire) ->
            try {
                val clientFd = accept(listenFd, null, null)
                if (clientFd >= 0) {
                    try {
                        readHeaders(clientFd)
                        sendBytes(clientFd, wire)
                    } finally {
                        close(clientFd)
                    }
                }
            } finally {
                close(listenFd)
            }
            Unit
        }

        val reply = LoopbackSocketClient.request(
            port = port,
            method = "GET",
            path = "/v1/screen",
            socketTimeoutMs = 2_000
        )
        future.result
        worker.requestTermination().result

        assertEquals(200, reply.statusCode, "Coalesced <16 KB headers + body must not fail header cap: ${reply.error}")
        assertEquals(bodyJson, reply.body)
    }

    private fun fromNetworkUShort(value: UShort): Int {
        val raw = value.toInt() and 0xFFFF
        return if (Platform.isLittleEndian) {
            ((raw and 0xFF) shl 8) or ((raw ushr 8) and 0xFF)
        } else {
            raw
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun readHeaders(fd: Int): String {
    val buf = ByteArray(2048)
    val acc = ArrayList<Byte>()
    buf.usePinned { pinned ->
        while (acc.size < 4096) {
            val n = recv(fd, pinned.addressOf(0), buf.size.convert(), 0).toInt()
            if (n <= 0) break
            for (i in 0 until n) acc.add(buf[i])
            val text = acc.toByteArray().decodeToString()
            if (text.contains("\r\n\r\n")) return text
        }
    }
    return acc.toByteArray().decodeToString()
}

@OptIn(ExperimentalForeignApi::class)
private fun sendBytes(fd: Int, bytes: ByteArray) {
    var offset = 0
    val flags = fd_socket_send_flags()
    bytes.usePinned { pinned ->
        while (offset < bytes.size) {
            val n = send(fd, pinned.addressOf(offset), (bytes.size - offset).convert(), flags).toInt()
            if (n <= 0) break
            offset += n
        }
    }
}
