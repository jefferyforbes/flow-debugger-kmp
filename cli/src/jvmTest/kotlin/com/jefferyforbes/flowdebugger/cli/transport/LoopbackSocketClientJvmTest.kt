package com.jefferyforbes.flowdebugger.cli.transport

import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
