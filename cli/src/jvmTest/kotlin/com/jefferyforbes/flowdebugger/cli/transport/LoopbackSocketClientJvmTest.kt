package com.jefferyforbes.flowdebugger.cli.transport

import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LoopbackSocketClientJvmTest {

    @Test
    fun `LoopbackSocketClient performs authenticated HTTP roundtrip against 127_0_0_1 server`() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true) {
            server.use { srv ->
                val client = srv.accept()
                client.use { sock ->
                    val reader = sock.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    val requestLine = reader.readLine()
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                    val tokenOk = headers["x-flowdebugger-token"] == "jvm-test-token"
                    val body = """{"ok":$tokenOk,"line":"$requestLine"}"""
                    val bytes = body.toByteArray(StandardCharsets.UTF_8)
                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8) + bytes)
                    sock.getOutputStream().flush()
                }
            }
        }

        val reply = LoopbackSocketClient.request(
            port = server.localPort,
            method = "GET",
            path = "/v1/health",
            token = "jvm-test-token",
            body = null
        )
        worker.join(3000)

        assertEquals(200, reply.statusCode)
        assertTrue(reply.body.contains("\"ok\":true"))
        assertTrue(reply.body.contains("GET /v1/health"))
    }

    @Test
    fun `HTTP 1_0 response without Connection close does not pool closed socket before POST act`() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val recordedRequests = mutableListOf<String>()
        val worker = thread(isDaemon = true) {
            server.use { srv ->
                repeat(2) { idx ->
                    val client = srv.accept()
                    client.use { sock ->
                        val reader = sock.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                        val requestLine = reader.readLine().orEmpty()
                        recordedRequests += requestLine
                        var contentLength = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                        }
                        if (contentLength > 0) {
                            val chars = CharArray(contentLength)
                            var read = 0
                            while (read < contentLength) {
                                val n = reader.read(chars, read, contentLength - read)
                                if (n < 0) break
                                read += n
                            }
                        }
                        val body = if (idx == 0) """{"isOpen":true}""" else """{"ok":true}"""
                        val bytes = body.toByteArray(StandardCharsets.UTF_8)
                        val resp = "HTTP/1.0 200 OK\r\nContent-Length: ${bytes.size}\r\n\r\n"
                        sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8) + bytes)
                        sock.getOutputStream().flush()
                    }
                }
            }
        }

        val statusReply = LoopbackSocketClient.request(
            port = server.localPort,
            method = "GET",
            path = "/v1/status"
        )
        val actReply = LoopbackSocketClient.request(
            port = server.localPort,
            method = "POST",
            path = "/v1/act",
            body = """{"action":"tap","target":"btn_1"}"""
        )
        worker.join(3000)

        assertEquals(200, statusReply.statusCode)
        assertEquals(200, actReply.statusCode)
        assertEquals("""{"ok":true}""", actReply.body)
        assertEquals(listOf("GET /v1/status HTTP/1.1", "POST /v1/act HTTP/1.1"), recordedRequests)
    }

    @Test
    fun `negative Content-Length response is rejected without allocation failure`() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true) {
            server.use { srv ->
                val client = srv.accept()
                client.use { sock ->
                    val reader = sock.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: -5\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            }
        }

        val reply = LoopbackSocketClient.request(
            port = server.localPort,
            method = "GET",
            path = "/v1/status"
        )
        worker.join(3000)

        assertEquals(-1, reply.statusCode)
        assertFalse(reply.error.isNullOrBlank())
    }
}
