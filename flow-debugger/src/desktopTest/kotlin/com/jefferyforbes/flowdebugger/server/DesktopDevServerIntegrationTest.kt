package com.jefferyforbes.flowdebugger.server

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.jefferyforbes.flowdebugger.DesktopFlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import java.io.File
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopDevServerIntegrationTest {

    @BeforeTest
    fun setUp() {
        DesktopFlowDebugger.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        DesktopFlowDebugger.resetForTesting()
    }

    @Test
    fun `DesktopFlowDebugger DevServer serves live loopback HTTP audit, manifest reload, and step dispatch`() = runComposeUiTest {
        var clicked = 0
        setContent {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .testTag("devserver_btn")
                    .clickable { clicked++ }
            )
        }
        val owner = onRoot().fetchSemanticsNode().root?.semanticsOwner
            ?: error("Expected SemanticsOwner")
        DesktopFlowDebugger.registerSemanticsOwner("devserver_root", owner)

        val handle = DesktopFlowDebugger.startDevServer(port = 0, discoveryId = "desktop_it")
        try {
            assertTrue(handle.port > 0)
            assertTrue(handle.isRunning)
            val discoveryPath = handle.discoveryPath
            assertTrue(discoveryPath != null && File(discoveryPath).isFile)

            val (healthCode, healthBody) = httpCall(handle.port, "GET", "/v1/health", null, null)
            assertEquals(200, healthCode)
            assertTrue(healthBody.contains("\"platform\":\"desktop\""))

            val (unauthCode, _) = httpCall(handle.port, "GET", "/v1/audit", null, null)
            assertEquals(401, unauthCode)

            val (auditCode, auditBody) = httpCall(handle.port, "GET", "/v1/audit?min_touch=48", handle.token, null)
            assertEquals(200, auditCode)
            assertTrue(auditBody.contains("devserver_btn"))

            val stepJson = """{"name":"TapBtn","type":"tap","selector":{"test_tag":"devserver_btn"}}"""
            val (stepCode, _) = httpCall(handle.port, "POST", "/v1/step", handle.token, stepJson)
            assertEquals(200, stepCode)
            assertEquals(1, clicked)

            val manifestJson = """{"version":2,"flows":[{"id":"live","name":"Live","steps":[{"name":"S1","type":"route","target":"home"}]}]}"""
            val (manifestCode, _) = httpCall(handle.port, "POST", "/v1/manifest", handle.token, manifestJson)
            assertEquals(200, manifestCode)
            assertEquals("live", FlowDebuggerController.activePreset.value.id)
        } finally {
            handle.stop()
            assertFalse(handle.isRunning)
            handle.discoveryPath?.let { assertFalse(File(it).exists()) }
        }
    }

    private fun httpCall(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String?
    ): Pair<Int, String> {
        val bodyBytes = (body ?: "").toByteArray(StandardCharsets.UTF_8)
        val req = buildString {
            append("$method $path HTTP/1.1\r\n")
            append("Host: 127.0.0.1:$port\r\n")
            if (token != null) append("X-FlowDebugger-Token: $token\r\n")
            if (body != null) {
                append("Content-Type: application/json\r\n")
                append("Content-Length: ${bodyBytes.size}\r\n")
            }
            append("Connection: close\r\n\r\n")
        }.toByteArray(StandardCharsets.UTF_8) + bodyBytes

        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5000
            sock.getOutputStream().write(req)
            sock.getOutputStream().flush()
            val raw = sock.getInputStream().readAllBytes().toString(StandardCharsets.UTF_8)
            val split = raw.indexOf("\r\n\r\n")
            val head = if (split >= 0) raw.substring(0, split) else raw
            val respBody = if (split >= 0) raw.substring(split + 4) else ""
            val code = head.lineSequence().first().split(' ').getOrNull(1)?.toIntOrNull() ?: -1
            return code to respBody
        }
    }
}
