package com.jefferyforbes.flowdebugger.server

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.jefferyforbes.flowdebugger.DesktopFlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.inspector.PlatformScreenCapture
import com.jefferyforbes.flowdebugger.inspector.ScreenCaptureOutcome
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import java.awt.Dimension
import java.io.File
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import javax.swing.JPanel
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
        PlatformScreenCapture.captureOverride = null
        DesktopFlowDebugger.resetForTesting()
    }

    @Test
    fun `DesktopDevServer supports screen snapshot, atomic act settlement diff, and PNG capture with overlay restoration`() = runComposeUiTest {
        var pageTwo by mutableStateOf(false)
        setContent {
            if (!pageTwo) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("btn_open_page2")
                        .clickable { pageTwo = true }
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .testTag("btn_page2_small")
                        .clickable { }
                )
            }
        }
        val owner = onRoot().fetchSemanticsNode().root?.semanticsOwner
            ?: error("Expected SemanticsOwner")
        DesktopFlowDebugger.registerSemanticsOwner("act_root", owner)

        val panel = JPanel().apply { size = Dimension(120, 80) }
        DesktopFlowDebugger.init(rootComponent = panel, minTouchTargetDp = 24)
        FlowDebuggerController.setLayoutBoundsEnabled(false)
        FlowDebuggerController.setTouchTargetOverlayEnabled(false)

        val handle = DesktopFlowDebugger.startDevServer(port = 0, discoveryId = "desktop_act")
        try {
            val (screenCode, screenBody) = awaitHttpCall(handle.port, "GET", "/v1/screen?min_touch=24", handle.token, null)
            assertEquals(200, screenCode)
            assertTrue(screenBody.contains("\"screen_fingerprint\""))
            assertTrue(screenBody.contains("\"test_tag\":\"btn_open_page2\""))

            val actBody = """{"step":{"name":"OpenPage2","type":"tap","selector":{"test_tag":"btn_open_page2"}},"timeout_ms":500,"min_quiet_frames":2,"min_touch":24}"""
            val (actCode, actResp) = awaitHttpCall(handle.port, "POST", "/v1/act", handle.token, actBody)
            assertEquals(200, actCode)
            assertTrue(pageTwo)
            assertTrue(actResp.contains("\"screen_changed\":true"))
            assertTrue(actResp.contains("\"btn_page2_small\""))
            assertTrue(actResp.contains("\"btn_open_page2\""))
            assertTrue(actResp.contains("\"new_touch_violations_count\":1"))

            // Capture real Swing JPanel PNG via Desktop PlatformScreenCapture while verifying overlay state restores.
            val (capCode, capBody) = awaitHttpCall(
                handle.port,
                "GET",
                "/v1/capture?bounds=true&touch=true&keep_overlays=false",
                handle.token,
                null
            )
            assertEquals(200, capCode)
            assertTrue(capBody.contains("\"format\":\"png\""))
            assertTrue(capBody.contains("\"width_px\":120"))
            assertTrue(capBody.contains("\"height_px\":80"))
            assertTrue(capBody.contains("\"data\":\"iVBOR"))
            assertFalse(FlowDebuggerController.isLayoutBoundsEnabled.value)
            assertFalse(FlowDebuggerController.isTouchTargetOverlayEnabled.value)
            assertFalse(FlowDebuggerController.isPullTabSuppressed.value)

            PlatformScreenCapture.captureOverride = { ScreenCaptureOutcome.Error("simulated failure") }
            val (errCode, _) = awaitHttpCall(handle.port, "GET", "/v1/capture", handle.token, null)
            assertEquals(500, errCode)
        } finally {
            handle.stop()
        }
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

            val (healthCode, healthBody) = awaitHttpCall(handle.port, "GET", "/v1/health", null, null)
            assertEquals(200, healthCode)
            assertTrue(healthBody.contains("\"platform\":\"desktop\""))

            val (unauthCode, _) = awaitHttpCall(handle.port, "GET", "/v1/audit", null, null)
            assertEquals(401, unauthCode)

            val (auditCode, auditBody) = awaitHttpCall(handle.port, "GET", "/v1/audit?min_touch=48", handle.token, null)
            assertEquals(200, auditCode)
            assertTrue(auditBody.contains("devserver_btn"))

            val stepJson = """{"name":"TapBtn","type":"tap","selector":{"test_tag":"devserver_btn"}}"""
            val (stepCode, _) = awaitHttpCall(handle.port, "POST", "/v1/step", handle.token, stepJson)
            assertEquals(200, stepCode)
            assertEquals(1, clicked)

            val manifestJson = """{"version":2,"flows":[{"id":"live","name":"Live","steps":[{"name":"S1","type":"route","target":"home"}]}]}"""
            val (manifestCode, _) = awaitHttpCall(handle.port, "POST", "/v1/manifest", handle.token, manifestJson)
            assertEquals(200, manifestCode)
            assertEquals("live", FlowDebuggerController.activePreset.value.id)
        } finally {
            handle.stop()
            assertFalse(handle.isRunning)
            handle.discoveryPath?.let { assertFalse(File(it).exists()) }
        }
    }

    @Test
    fun `DesktopDevServer captures unhandled Compose onClick and route exceptions into HTTP error and status lastError`() = runComposeUiTest {
        setContent {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .testTag("btn_explode")
                    .clickable { throw IllegalStateException("Boom on desktop click") }
            )
        }
        val owner = onRoot().fetchSemanticsNode().root?.semanticsOwner
            ?: error("Expected SemanticsOwner")
        DesktopFlowDebugger.registerSemanticsOwner("explode_root", owner)

        val panel = JPanel().apply { size = Dimension(120, 80) }
        DesktopFlowDebugger.init(rootComponent = panel, minTouchTargetDp = 24)

        val handle = DesktopFlowDebugger.startDevServer(port = 0, discoveryId = "desktop_explode")
        try {
            val actBody = """{"step":{"name":"Explode","type":"tap","selector":{"test_tag":"btn_explode"}},"timeout_ms":300,"min_quiet_frames":1}"""
            val (actCode, actResp) = awaitHttpCall(handle.port, "POST", "/v1/act", handle.token, actBody)
            assertEquals(422, actCode)
            assertTrue(actResp.contains("IllegalStateException"))
            assertTrue(actResp.contains("Boom on desktop click"))

            val (statusCode, statusResp) = awaitHttpCall(handle.port, "GET", "/v1/status", handle.token, null)
            assertEquals(200, statusCode)
            assertTrue(statusResp.contains("Boom on desktop click"))

            PlatformScreenCapture.captureOverride = {
                throw IllegalStateException("Capture exploded")
            }
            val (capCode, capResp) = awaitHttpCall(handle.port, "GET", "/v1/capture", handle.token, null)
            assertEquals(500, capCode)
            assertTrue(capResp.contains("Capture exploded"))
            assertTrue(capResp.contains("stack_trace"))

            val (_, statusAfterCap) = awaitHttpCall(handle.port, "GET", "/v1/status", handle.token, null)
            assertTrue(statusAfterCap.contains("Capture exploded"))
        } finally {
            PlatformScreenCapture.captureOverride = null
            handle.stop()
        }
    }

    @Test
    fun `DesktopDevServer invalidates cached preSnapshot when async UI state changes before act`() = runComposeUiTest {
        var showAsyncBanner by mutableStateOf(false)
        setContent {
            Column {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("btn_noop")
                        .clickable { }
                )
                if (showAsyncBanner) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("btn_async_banner")
                            .clickable { }
                    )
                }
            }
        }
        val owner = onRoot().fetchSemanticsNode().root?.semanticsOwner
            ?: error("Expected SemanticsOwner")
        DesktopFlowDebugger.registerSemanticsOwner("async_cache_root", owner)
        val panel = JPanel().apply { size = Dimension(120, 80) }
        DesktopFlowDebugger.init(rootComponent = panel, minTouchTargetDp = 48)

        val handle = DesktopFlowDebugger.startDevServer(port = 0, discoveryId = "desktop_async_cache")
        try {
            val (screenCode, _) = awaitHttpCall(handle.port, "GET", "/v1/screen?min_touch=48", handle.token, null)
            assertEquals(200, screenCode)

            // Simulate an out-of-band UI change (e.g., async dialog/banner) without calling fd_act
            showAsyncBanner = true
            waitForIdle()

            val actBody = """{"step":{"name":"TapNoop","type":"tap","selector":{"test_tag":"btn_noop"}},"timeout_ms":300,"min_quiet_frames":1,"min_touch":48}"""
            val (actCode, actResp) = awaitHttpCall(handle.port, "POST", "/v1/act", handle.token, actBody)
            assertEquals(200, actCode)
            // Cache must miss on changed layoutSignature so preSnapshot reflects btn_async_banner already present
            assertTrue(actResp.contains("\"screen_changed\":false"))
            assertTrue(actResp.contains("\"added_element_ids\":[]"))
        } finally {
            handle.stop()
        }
    }

    @Test
    fun `DesktopDevServer supports ref acting, POST v1 wait, and inline include_screenshot`() = runComposeUiTest {
        var clickedCount by mutableStateOf(0)
        setContent {
            Column {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("btn_ref_target")
                        .clickable { clickedCount++ }
                )
                if (clickedCount > 0) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("btn_appeared_after_ref")
                            .clickable { }
                    )
                }
            }
        }
        val owner = onRoot().fetchSemanticsNode().root?.semanticsOwner
            ?: error("Expected SemanticsOwner")
        DesktopFlowDebugger.registerSemanticsOwner("wave1_contract_root", owner)
        val panel = JPanel().apply { size = Dimension(120, 80) }
        DesktopFlowDebugger.init(rootComponent = panel, minTouchTargetDp = 48)

        val handle = DesktopFlowDebugger.startDevServer(port = 0, discoveryId = "desktop_wave1_contract")
        try {
            val (screenCode, screenBody) = awaitHttpCall(
                handle.port,
                "GET",
                "/v1/screen?min_touch=48&include_screenshot=true&scale=0.5",
                handle.token,
                null
            )
            assertEquals(200, screenCode)
            assertTrue(screenBody.contains("\"ref\":\"e1\""))
            assertTrue(screenBody.contains("\"screenshot_base64\":\"iVBOR"))

            val (actCode, actResp) = awaitHttpCall(
                handle.port,
                "POST",
                "/v1/act",
                handle.token,
                """{"ref":"e1","action":"tap","include_screenshot":true,"timeout_ms":300,"min_quiet_frames":1}"""
            )
            assertEquals(200, actCode)
            assertEquals(1, clickedCount)
            assertTrue(actResp.contains("\"btn_appeared_after_ref\""))
            assertTrue(actResp.contains("\"screenshot_base64\":\"iVBOR"))

            val (waitHitCode, waitHitResp) = awaitHttpCall(
                handle.port,
                "POST",
                "/v1/wait",
                handle.token,
                """{"test_tag":"btn_appeared_after_ref","timeout_ms":400,"poll_interval_ms":20,"include_screenshot":true}"""
            )
            assertEquals(200, waitHitCode)
            assertTrue(waitHitResp.contains("\"matched\":true"))
            assertTrue(waitHitResp.contains("\"screenshot_base64\":\"iVBOR"))

            val (waitMissCode, waitMissResp) = awaitHttpCall(
                handle.port,
                "POST",
                "/v1/wait",
                handle.token,
                """{"test_tag":"nonexistent_node","timeout_ms":80,"poll_interval_ms":20}"""
            )
            assertEquals(408, waitMissCode)
            assertTrue(waitMissResp.contains("\"matched\":false"))

            val (actMissCode, _) = awaitHttpCall(
                handle.port,
                "POST",
                "/v1/act",
                handle.token,
                """{"ref":"e999","action":"tap"}"""
            )
            assertEquals(422, actMissCode)

            val (batchMissCode, batchMissResp) = awaitHttpCall(
                handle.port,
                "POST",
                "/v1/act/batch",
                handle.token,
                """{"steps":[{"ref":"e999","action":"tap"}]}"""
            )
            assertEquals(200, batchMissCode)
            assertTrue(batchMissResp.contains("\"allDispatched\":false"))
            assertTrue(batchMissResp.contains("\"settled\":false"))
            assertTrue(
                TelemetryRingBuffer.query(kind = TelemetryEventKind.FrameMetrics).any { it.name.startsWith("act:") },
                "Expected FrameMetrics telemetry recorded by /v1/act"
            )
        } finally {
            handle.stop()
        }
    }

    @Test
    fun `DesktopDevServer closes cleanly without spurious HTTP 400 when keep-alive client sends clean EOF`() {
        val handle = DesktopFlowDebugger.startDevServer(port = 0, discoveryId = "desktop_keepalive_eof")
        try {
            val req = buildString {
                append("GET /v1/health HTTP/1.1\r\n")
                append("Host: 127.0.0.1:${handle.port}\r\n")
                append("Connection: keep-alive\r\n\r\n")
            }.toByteArray(StandardCharsets.UTF_8)

            Socket("127.0.0.1", handle.port).use { sock ->
                sock.soTimeout = 3000
                val out = sock.getOutputStream()
                val input = sock.getInputStream()
                out.write(req)
                out.flush()

                // Signal clean client EOF after first keep-alive request (simulates pooled socket close)
                sock.shutdownOutput()

                val raw = input.readAllBytes().toString(StandardCharsets.UTF_8)
                assertTrue(raw.startsWith("HTTP/1.1 200 OK"), "Expected 200 OK for /v1/health, got: $raw")
                assertEquals(
                    1,
                    Regex("HTTP/1\\.1 ").findAll(raw).count(),
                    "Server must not emit a second HTTP 400 response after clean EOF: $raw"
                )
            }
        } finally {
            handle.stop()
        }
    }

    @Test
    fun `DesktopDevServer serves coalesced pipelined keep-alive frames written in a single TCP burst`() {
        val handle = DesktopFlowDebugger.startDevServer(port = 0, discoveryId = "desktop_pipelined_keepalive")
        try {
            val delayBody = """{"seconds":5}"""
            val burst = buildString {
                append("GET /v1/health HTTP/1.1\r\n")
                append("Host: 127.0.0.1:${handle.port}\r\n")
                append("Connection: keep-alive\r\n\r\n")
                append("POST /v1/delay HTTP/1.1\r\n")
                append("Host: 127.0.0.1:${handle.port}\r\n")
                append("X-FlowDebugger-Token: ${handle.token}\r\n")
                append("Content-Type: application/json\r\n")
                append("Content-Length: ${delayBody.length}\r\n")
                append("Connection: keep-alive\r\n\r\n")
                append(delayBody)
                append("GET /v1/status HTTP/1.1\r\n")
                append("Host: 127.0.0.1:${handle.port}\r\n")
                append("X-FlowDebugger-Token: ${handle.token}\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(StandardCharsets.UTF_8)

            Socket("127.0.0.1", handle.port).use { sock ->
                sock.soTimeout = 3000
                sock.getOutputStream().write(burst)
                sock.getOutputStream().flush()
                val raw = sock.getInputStream().readAllBytes().toString(StandardCharsets.UTF_8)
                assertEquals(
                    3,
                    Regex("HTTP/1\\.1 200 OK").findAll(raw).count(),
                    "Expected 3 HTTP 200 OK responses for pipelined burst, got: $raw"
                )
                assertTrue(raw.contains("\"delay_seconds\":5"), "Expected updated delay in pipelined POST /v1/delay: $raw")
                assertTrue(raw.contains("\"delaySeconds\":5"), "Expected updated delaySeconds in pipelined GET /v1/status: $raw")
            }
        } finally {
            handle.stop()
        }
    }

    private fun ComposeUiTest.awaitHttpCall(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String?
    ): Pair<Int, String> {
        val future = CompletableFuture.supplyAsync {
            httpCall(port, method, path, token, body)
        }
        while (!future.isDone) {
            waitForIdle()
            Thread.sleep(10)
        }
        return future.get()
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
