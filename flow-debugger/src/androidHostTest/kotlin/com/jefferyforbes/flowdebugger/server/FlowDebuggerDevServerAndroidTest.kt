package com.jefferyforbes.flowdebugger.server

import java.net.Socket
import java.nio.charset.StandardCharsets
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowDebuggerDevServerAndroidTest {

    private var handle: FlowDebuggerDevServer.Handle? = null

    @After
    fun tearDown() {
        handle?.stop()
        handle = null
    }

    @Test
    fun `Android FlowDebuggerDevServer serves loopback health, enforces auth, and stops cleanly`() {
        val started = FlowDebuggerDevServer.start(port = 0)
        handle = started
        assertTrue(started.port > 0)
        assertTrue(started.isRunning)

        val (healthCode, healthBody) = httpCall(started.port, "GET", "/v1/health", null)
        assertEquals(200, healthCode)
        assertTrue(healthBody.contains("\"platform\":\"android\""))

        val (unauthCode, _) = httpCall(started.port, "GET", "/v1/status", "wrong-token")
        assertEquals(401, unauthCode)

        val (statusCode, statusBody) = httpCall(started.port, "GET", "/v1/status", started.token)
        assertEquals(200, statusCode)
        assertTrue(statusBody.contains("\"activePreset\""))

        started.stop()
        assertFalse(started.isRunning)
    }

    private fun httpCall(port: Int, method: String, path: String, token: String?): Pair<Int, String> {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3000
            val req = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                if (token != null) append("X-FlowDebugger-Token: $token\r\n")
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().write(req.toByteArray(StandardCharsets.UTF_8))
            socket.getOutputStream().flush()
            val raw = socket.getInputStream().readAllBytes().toString(StandardCharsets.UTF_8)
            val split = raw.indexOf("\r\n\r\n")
            val header = if (split >= 0) raw.substring(0, split) else raw
            val body = if (split >= 0) raw.substring(split + 4) else ""
            val code = header.lineSequence().firstOrNull()
                ?.split(' ')
                ?.filter { it.isNotEmpty() }
                ?.getOrNull(1)
                ?.toIntOrNull()
                ?: -1
            return code to body
        }
    }
}
