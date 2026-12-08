package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.crawl.LazyScrollDriver
import com.jefferyforbes.flowdebugger.cli.parity.ParityCommand
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutonomousIntegrationTest {

    private fun startStubServer(handler: (String) -> String): Pair<Int, () -> Unit> {
        val server = ServerSocket(0)
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        thread(isDaemon = true) {
            while (running.get()) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    socket.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                        val requestLine = reader.readLine().orEmpty()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val body = handler(requestLine)
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                        s.getOutputStream().write(bytes)
                        s.getOutputStream().flush()
                    }
                }
            }
        }
        return server.localPort to {
            running.set(false)
            runCatching { server.close() }
        }
    }

    @Test
    fun `parity command detects matching and divergent semantics trees across endpoints`() {
        val screenA = """{"nodes":[{"testTag":"btn_pay","label":"Pay","role":"Button"},{"testTag":"only_a","label":"A","role":"Text"}]}"""
        val screenB = """{"nodes":[{"testTag":"btn_pay","label":"Pay","role":"Button"},{"testTag":"only_b","label":"B","role":"Text"}]}"""

        val (portA, stopA) = startStubServer { req ->
            if (req.contains("/v1/waitForIdle")) """{"idle":true}""" else screenA
        }
        val (portB, stopB) = startStubServer { req ->
            if (req.contains("/v1/waitForIdle")) """{"idle":true}""" else screenB
        }

        try {
            val epA = DevServerClient.EndpointConfig(port = portA, token = "t")
            val epB = DevServerClient.EndpointConfig(port = portB, token = "t")

            val diff = ParityCommand.compareEndpoints(epA, epB)
            assertFalse(diff.inSync)
            assertEquals(listOf("only_a|A|Text"), diff.missingInB)
            assertEquals(listOf("only_b|B|Text"), diff.missingInA)
            assertTrue(diff.reportJson.contains("only_a|A|Text"))

            val same = ParityCommand.compareEndpoints(epA, epA)
            assertTrue(same.inSync)
            assertTrue(same.missingInA.isEmpty())
            assertTrue(same.missingInB.isEmpty())
        } finally {
            stopA()
            stopB()
        }
    }

    @Test
    fun `lazy scroll driver scrolls until target node appears`() {
        val scrollCount = AtomicInteger(0)
        val (port, stop) = startStubServer { req ->
            when {
                req.contains("/v1/waitForIdle") -> """{"idle":true}"""
                req.contains("/v1/act") -> {
                    scrollCount.incrementAndGet()
                    """{"ok":true}"""
                }
                else -> {
                    if (scrollCount.get() == 0) {
                        """{"nodes":[{"testTag":"item_0"}]}"""
                    } else {
                        """{"nodes":[{"testTag":"item_1"},{"testTag":"target_item"}]}"""
                    }
                }
            }
        }

        try {
            val ep = DevServerClient.EndpointConfig(port = port, token = "t")
            val result = LazyScrollDriver.scrollTo(ep, maxScrolls = 3) { node ->
                node["testTag"]?.jsonPrimitive?.content == "target_item"
            }
            assertTrue(result.found)
            assertEquals(1, result.scrollsPerformed)
            assertTrue(result.visitedNodeKeys.isNotEmpty())
        } finally {
            stop()
        }
    }

    @Test
    fun `parity and lazy scroll support real SemanticScreenSnapshot elements and FlowStep scroll payload`() {
        val snapA = """{"screen_fingerprint":"a","activity":"Home","density":2.0,"screen_width_dp":390,"screen_height_dp":844,"target_threshold_dp":48,"touch_target_violations_count":0,"layout_issues_count":0,"total_interactive_elements":2,"elements":[{"id":"b1","class":"ComposeSemanticsNode(Button)","selector":{"test_tag":"btn_pay"},"text":"Pay","test_tag":"btn_pay"},{"id":"b2","class":"ComposeSemanticsNode(Text)","selector":{"text":"OnlyA"},"text":"OnlyA"}]}"""
        val snapB = """{"screen_fingerprint":"b","activity":"Home","density":2.0,"screen_width_dp":390,"screen_height_dp":844,"target_threshold_dp":48,"touch_target_violations_count":0,"layout_issues_count":0,"total_interactive_elements":2,"elements":[{"id":"b1","class":"ComposeSemanticsNode(Button)","selector":{"test_tag":"btn_pay"},"text":"Pay","test_tag":"btn_pay"},{"id":"b3","class":"ComposeSemanticsNode(Text)","selector":{"text":"OnlyB"},"text":"OnlyB"}]}"""
        val (pA, stopA) = startStubServer { req -> if (req.contains("/v1/waitForIdle")) """{"idle":true}""" else snapA }
        val (pB, stopB) = startStubServer { req -> if (req.contains("/v1/waitForIdle")) """{"idle":true}""" else snapB }
        try {
            val diff = ParityCommand.compareEndpoints(
                DevServerClient.EndpointConfig(pA, "t"),
                DevServerClient.EndpointConfig(pB, "t")
            )
            assertFalse(diff.inSync)
            assertEquals(listOf("OnlyA|ComposeSemanticsNode(Text)"), diff.missingInB)
            assertEquals(listOf("OnlyB|ComposeSemanticsNode(Text)"), diff.missingInA)
        } finally {
            stopA()
            stopB()
        }

        val scrolls = AtomicInteger(0)
        var capturedBody = ""
        DevServerClient.requestOverride = { _, method, path, _, body ->
            when {
                method == "GET" && path.startsWith("/v1/waitForIdle") ->
                    LoopbackHttpReply(200, """{"idle":true}""")
                method == "POST" && path == "/v1/act" -> {
                    capturedBody = body.orEmpty()
                    scrolls.incrementAndGet()
                    LoopbackHttpReply(200, """{"dispatched":true}""")
                }
                else -> {
                    val elem = if (scrolls.get() == 0) """{"id":"i0","class":"Box","selector":{"test_tag":"i0"},"test_tag":"i0"}"""
                    else """{"id":"target","class":"Box","selector":{"test_tag":"target_item"},"test_tag":"target_item"}"""
                    LoopbackHttpReply(200, """{"elements":[$elem]}""")
                }
            }
        }
        try {
            val res = LazyScrollDriver.scrollTo(DevServerClient.EndpointConfig(9999, "t"), maxScrolls = 2) { node ->
                node["test_tag"]?.jsonPrimitive?.content == "target_item"
            }
            assertTrue(res.found)
            assertEquals(1, res.scrollsPerformed)
            assertTrue(capturedBody.contains("\"type\":\"scroll\""))
            assertTrue(capturedBody.contains("\"step\""))
        } finally {
            DevServerClient.requestOverride = null
        }
    }
}
