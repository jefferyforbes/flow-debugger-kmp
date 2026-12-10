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

    @Test
    fun `pooled keep-alive reuse header and body limits EOF body and non-idempotent failure behave accurately`() {
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true) {
            server.use { srv ->
                // Conn 1: keep-alive GET #1, then immediately close before #2 (GET should retry on Conn 2)
                srv.accept().use { sock ->
                    val inp = sock.getInputStream()
                    val reader = inp.bufferedReader(StandardCharsets.UTF_8)
                    while (true) {
                        val l = reader.readLine() ?: break
                        if (l.isEmpty()) break
                    }
                    val b1 = """{"first":1}"""
                    val resp1 = "HTTP/1.1 200 OK\r\nContent-Length: ${b1.length}\r\nConnection: keep-alive\r\n\r\n$b1"
                    sock.getOutputStream().write(resp1.toByteArray(StandardCharsets.UTF_8))
                    sock.getOutputStream().flush()
                }
                // Conn 2: retry for GET #2 -> keep-alive, then accept POST #3 and close before responding
                srv.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    while (true) {
                        val l = reader.readLine() ?: break
                        if (l.isEmpty()) break
                    }
                    val b2 = """{"retried":true}"""
                    val resp2 = "HTTP/1.1 200 OK\r\nContent-Length: ${b2.length}\r\n\r\n$b2"
                    sock.getOutputStream().write(resp2.toByteArray(StandardCharsets.UTF_8))
                    sock.getOutputStream().flush()
                    // Close immediately so pooled POST #3 hits closed socket and must NOT retry
                }
                // Conn 3: response without Content-Length (EOF body)
                srv.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    while (true) {
                        val l = reader.readLine() ?: break
                        if (l.isEmpty()) break
                    }
                    val resp3 = "HTTP/1.1 201 Created\r\n\r\nno-content-length-body"
                    sock.getOutputStream().write(resp3.toByteArray(StandardCharsets.UTF_8))
                    sock.getOutputStream().flush()
                }
                // Conn 4: oversized Content-Length (> 16MB)
                srv.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    while (true) {
                        val l = reader.readLine() ?: break
                        if (l.isEmpty()) break
                    }
                    val resp4 = "HTTP/1.1 200 OK\r\nContent-Length: ${16 * 1024 * 1024 + 1}\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(resp4.toByteArray(StandardCharsets.UTF_8))
                    sock.getOutputStream().flush()
                }
                // Conn 5: oversized headers (> 16KB)
                srv.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    while (true) {
                        val l = reader.readLine() ?: break
                        if (l.isEmpty()) break
                    }
                    val bigHeader = "X-Big: " + "a".repeat(17 * 1024)
                    val resp5 = "HTTP/1.1 200 OK\r\n$bigHeader\r\n\r\n"
                    sock.getOutputStream().write(resp5.toByteArray(StandardCharsets.UTF_8))
                    sock.getOutputStream().flush()
                }
                // Conn 6: truncated body
                srv.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    while (true) {
                        val l = reader.readLine() ?: break
                        if (l.isEmpty()) break
                    }
                    val resp6 = "HTTP/1.1 200 OK\r\nContent-Length: 20\r\nConnection: close\r\n\r\nabc"
                    sock.getOutputStream().write(resp6.toByteArray(StandardCharsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            }
        }

        val r1 = LoopbackSocketClient.request(server.localPort, "GET", "/1", socketTimeoutMs = 100)
        assertEquals(200, r1.statusCode)
        assertEquals("""{"first":1}""", r1.body)

        // GET retries transparently when pooled socket was closed by server
        val r2 = LoopbackSocketClient.request(server.localPort, "GET", "/2")
        assertEquals(200, r2.statusCode)
        assertEquals("""{"retried":true}""", r2.body)

        // POST on stale pooled socket fails without blind retry
        val rPost = LoopbackSocketClient.request(server.localPort, "POST", "/act", body = "{}")
        assertEquals(-1, rPost.statusCode)
        assertTrue(rPost.error?.contains("POST") == true || rPost.error?.contains("EOF") == true)

        val rEofBody = LoopbackSocketClient.request(server.localPort, "GET", "/3")
        assertEquals(201, rEofBody.statusCode)
        assertEquals("no-content-length-body", rEofBody.body)

        val rTooBigBody = LoopbackSocketClient.request(server.localPort, "GET", "/4")
        assertEquals(-1, rTooBigBody.statusCode)
        assertTrue(rTooBigBody.error?.contains("exceeds limit") == true)

        val rTooBigHeaders = LoopbackSocketClient.request(server.localPort, "GET", "/5")
        assertEquals(-1, rTooBigHeaders.statusCode)
        assertTrue(rTooBigHeaders.error?.contains("headers exceed limit") == true)

        val rTruncated = LoopbackSocketClient.request(server.localPort, "GET", "/6")
        assertEquals(-1, rTruncated.statusCode)
        assertTrue(rTruncated.error?.contains("Truncated") == true)

        worker.join(5000)
    }

    @Test
    fun `idle TTL evicts stale keep-alive socket before non-idempotent POST and bounds EOF reads`() {
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val worker = thread(start = true) {
            server.use { srv ->
                // Conn 1: serves GET keep-alive, then closes after client idles
                srv.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val body = """{"ok":true}"""
                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: keep-alive\r\n\r\n$body"
                    sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                    sock.getOutputStream().flush()
                }
                // Conn 2: fresh socket dialed for POST after idle eviction
                srv.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val body = """{"posted":true}"""
                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                    sock.getOutputStream().flush()
                }
                // Conn 3: response without Content-Length exceeding 16 MiB limit
                srv.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = sock.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
                    val block = ByteArray(64 * 1024) { 'x'.code.toByte() }
                    runCatching {
                        repeat(260) { out.write(block) }
                        out.flush()
                    }
                }
            }
        }

        val prevEvict = LoopbackSocketClient.idleEvictMs
        try {
            LoopbackSocketClient.idleEvictMs = 25L
            val r1 = LoopbackSocketClient.request(server.localPort, "GET", "/status")
            assertEquals(200, r1.statusCode)
            Thread.sleep(60L)
            val r2 = LoopbackSocketClient.request(server.localPort, "POST", "/v1/act", body = "{}")
            assertEquals(200, r2.statusCode)
            assertEquals("""{"posted":true}""", r2.body)

            val rOversized = LoopbackSocketClient.request(server.localPort, "GET", "/oversized-eof")
            assertEquals(-1, rOversized.statusCode)
            assertTrue(rOversized.error?.contains("exceeds limit") == true)
        } finally {
            LoopbackSocketClient.idleEvictMs = prevEvict
            worker.join(5000)
        }
    }
}
