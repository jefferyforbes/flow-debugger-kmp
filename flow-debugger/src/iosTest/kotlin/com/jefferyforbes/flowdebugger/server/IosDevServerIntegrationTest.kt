@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.IosFlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import kotlin.experimental.ExperimentalNativeApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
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
import platform.posix.SOL_SOCKET
import platform.posix.SO_RCVTIMEO
import platform.posix.SO_SNDTIMEO
import platform.posix.close
import platform.posix.connect
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.timeval

class IosDevServerIntegrationTest {

    @BeforeTest
    fun setUp() {
        IosFlowDebugger.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        IosFlowDebugger.resetForTesting()
    }

    @Test
    fun `IosFlowDebugger DevServer binds loopback socket and serves authenticated routes`() {
        val handle = IosFlowDebugger.startDevServer(port = 0, discoveryId = "ios_it")
        try {
            assertTrue(handle.port > 0)
            assertTrue(handle.isRunning)

            val (healthCode, healthBody) = posixHttpCall(handle.port, "GET", "/v1/health", null, null)
            assertEquals(200, healthCode)
            assertTrue(healthBody.contains("\"platform\":\"ios\""))

            val manifestJson = """{"version":2,"flows":[{"id":"ios_live","name":"iOS Live","steps":[{"name":"S1","type":"route","target":"home"}]}]}"""
            val (manifestCode, _) = posixHttpCall(handle.port, "POST", "/v1/manifest", handle.token, manifestJson)
            assertEquals(200, manifestCode)
            assertEquals("ios_live", FlowDebuggerController.activePreset.value.id)

            assertTrue(IosFlowDebugger.handleIncomingUrl("flowdebugger://scenario?scenario=vip_ios"))
            assertEquals("vip_ios", FlowDebuggerController.activeScenario.value)
            assertTrue(IosFlowDebugger.handleIncomingUrl("flowdebugger://state-toggle?key=banner&value=true"))
            assertEquals(true, FlowDebuggerController.stateToggles.value["banner"])

            // Stalled idle client must not block concurrent requests
            val stalledFd = openConnectedSocket(handle.port)
            try {
                val (concurrentCode, _) = posixHttpCall(handle.port, "GET", "/v1/health", null, null)
                assertEquals(200, concurrentCode)
            } finally {
                close(stalledFd)
            }

            // Coalesced pipelined keep-alive frames in a single send() must all succeed without pollReadable deadlock
            val pipelinedRaw = posixRawBurst(
                port = handle.port,
                wire = (
                    "GET /v1/health HTTP/1.1\r\nHost: 127.0.0.1:${handle.port}\r\nConnection: keep-alive\r\n\r\n" +
                        "GET /v1/status HTTP/1.1\r\nHost: 127.0.0.1:${handle.port}\r\n" +
                        "X-FlowDebugger-Token: ${handle.token}\r\nConnection: close\r\n\r\n"
                    ).encodeToByteArray()
            )
            assertEquals(
                2,
                Regex("HTTP/1\\.1 200 OK").findAll(pipelinedRaw).count(),
                "Expected 2 HTTP 200 OK responses on iOS pipelined keep-alive socket, got: $pipelinedRaw"
            )
            assertTrue(pipelinedRaw.contains("\"ios_live\""))
        } finally {
            handle.stop()
            assertFalse(handle.isRunning)
        }
    }

    private fun posixRawBurst(port: Int, wire: ByteArray): String {
        val fd = openConnectedSocket(port)
        try {
            var sentOffset = 0
            wire.usePinned { pinned ->
                while (sentOffset < wire.size) {
                    val n = send(fd, pinned.addressOf(sentOffset), (wire.size - sentOffset).convert(), 0).toInt()
                    if (n <= 0) break
                    sentOffset += n
                }
            }
            val allBytes = ArrayList<Byte>()
            val buf = ByteArray(2048)
            buf.usePinned { pinned ->
                while (true) {
                    val n = recv(fd, pinned.addressOf(0), buf.size.convert(), 0).toInt()
                    if (n <= 0) break
                    for (i in 0 until n) allBytes.add(buf[i])
                }
            }
            return allBytes.toByteArray().decodeToString()
        } finally {
            close(fd)
        }
    }

    private fun openConnectedSocket(port: Int): Int {
        val fd = socket(AF_INET, SOCK_STREAM, 0)
        require(fd >= 0) { "socket() failed" }
        val connected = memScoped {
            val tv = alloc<timeval>()
            tv.tv_sec = 5L
            tv.tv_usec = 0
            setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, tv.ptr, sizeOf<timeval>().convert())
            setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, tv.ptr, sizeOf<timeval>().convert())

            val addr = alloc<sockaddr_in>()
            addr.sin_len = sizeOf<sockaddr_in>().toUByte()
            addr.sin_family = AF_INET.convert()
            val v = port and 0xFFFF
            addr.sin_port = if (Platform.isLittleEndian) {
                (((v and 0xFF) shl 8) or ((v ushr 8) and 0xFF)).toUShort()
            } else {
                v.toUShort()
            }
            addr.sin_addr.s_addr = if (Platform.isLittleEndian) 0x0100007Fu else 0x7F000001u
            connect(fd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) == 0
        }
        if (!connected) {
            close(fd)
            error("connect(127.0.0.1:$port) failed")
        }
        return fd
    }

    private fun posixHttpCall(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String?
    ): Pair<Int, String> {
        val fd = openConnectedSocket(port)
        try {

            val bodyBytes = (body ?: "").encodeToByteArray()
            val req = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                if (token != null) append("X-FlowDebugger-Token: $token\r\n")
                if (body != null) {
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ${bodyBytes.size}\r\n")
                }
                append("Connection: close\r\n\r\n")
            }.encodeToByteArray() + bodyBytes

            var sentOffset = 0
            req.usePinned { pinned ->
                while (sentOffset < req.size) {
                    val n = send(fd, pinned.addressOf(sentOffset), (req.size - sentOffset).convert(), 0).toInt()
                    if (n <= 0) break
                    sentOffset += n
                }
            }

            val allBytes = ArrayList<Byte>()
            val buf = ByteArray(2048)
            buf.usePinned { pinned ->
                while (true) {
                    val n = recv(fd, pinned.addressOf(0), buf.size.convert(), 0).toInt()
                    if (n <= 0) break
                    for (i in 0 until n) allBytes.add(buf[i])
                }
            }

            val raw = allBytes.toByteArray().decodeToString()
            val split = raw.indexOf("\r\n\r\n")
            val head = if (split >= 0) raw.substring(0, split) else raw
            val respBody = if (split >= 0) raw.substring(split + 4) else ""
            val code = head.lineSequence().first().split(' ').getOrNull(1)?.toIntOrNull() ?: -1
            return code to respBody
        } finally {
            close(fd)
        }
    }
}
