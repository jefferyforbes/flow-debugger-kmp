package com.jefferyforbes.flowdebugger.smoke

import com.jefferyforbes.flowdebugger.DesktopFlowDebugger
import java.io.ByteArrayInputStream
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class HeadlessDesktopSmokeHarnessTest {

    @BeforeTest
    fun setUp() {
        System.setProperty("java.awt.headless", "true")
        DesktopFlowDebugger.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        DesktopFlowDebugger.resetForTesting()
    }

    @Test
    fun `headless smoke harness exposes health audit PNG capture multi-screen navigation and touch violation scenario`() {
        val tempDir = Files.createTempDirectory("fd_smoke_harness_test")
        val portFile = tempDir.resolve("smoke-port.json")
        val session = HeadlessDesktopSmokeHarness.startSession(
            HeadlessDesktopSmokeHarness.HarnessConfig(
                port = 0,
                portFile = portFile,
                discoveryId = "desktop_smoke_test",
                minTouchTargetDp = 24
            )
        )
        try {
            assertTrue(Files.exists(portFile))
            val portFileObj = Json.parseToJsonElement(Files.readString(portFile)).jsonObject
            assertEquals(session.handle.port, portFileObj["port"]?.jsonPrimitive?.content?.toInt())

            val (healthCode, healthBody) = httpCall(session.handle.port, "GET", "/v1/health", session.handle.token, null)
            assertEquals(200, healthCode)
            assertTrue(healthBody.contains("\"status\":\"ok\""))

            val (auditCode, auditBody) = httpCall(session.handle.port, "GET", "/v1/audit?min_touch=24", session.handle.token, null)
            assertEquals(200, auditCode)
            assertTrue(auditBody.contains("\"btn_open_details\""))
            assertTrue(auditBody.contains("\"btn_open_settings\""))
            assertTrue(auditBody.contains("\"touch_target_violations_count\":0"))

            val (capCode, capBody) = httpCall(session.handle.port, "GET", "/v1/capture", session.handle.token, null)
            assertEquals(200, capCode)
            val b64 = Json.parseToJsonElement(capBody).jsonObject["data"]!!.jsonPrimitive.content
            val pngBytes = Base64.getDecoder().decode(b64)
            assertTrue(pngBytes.size > 8)
            val decodedImg = ImageIO.read(ByteArrayInputStream(pngBytes))
            assertNotNull(decodedImg)
            assertEquals(480, decodedImg.width)
            assertEquals(800, decodedImg.height)

            // Navigate home -> details
            val (toDetailsCode, toDetailsBody) = httpCall(
                session.handle.port,
                "POST",
                "/v1/act",
                session.handle.token,
                """{"step":{"name":"OpenDetails","type":"tap","selector":{"test_tag":"btn_open_details"}},"timeout_ms":1000,"min_quiet_frames":2,"min_touch":24}"""
            )
            assertEquals(200, toDetailsCode)
            assertTrue(toDetailsBody.contains("\"txt_note\""))
            assertTrue(toDetailsBody.contains("\"btn_details_back\""))

            // Input into txt_note
            val (inputCode, inputBody) = httpCall(
                session.handle.port,
                "POST",
                "/v1/act",
                session.handle.token,
                """{"step":{"name":"TypeNote","type":"input","input_text":"ci_smoke","selector":{"test_tag":"txt_note"}},"timeout_ms":1000,"min_quiet_frames":2,"min_touch":24}"""
            )
            assertEquals(200, inputCode)
            assertTrue(inputBody.contains("\"dispatched\":true"))

            // Navigate details -> home -> settings
            val (back1Code, back1Body) = httpCall(
                session.handle.port,
                "POST",
                "/v1/act",
                session.handle.token,
                """{"step":{"name":"BackHome","type":"tap","selector":{"test_tag":"btn_details_back"}},"timeout_ms":1000,"min_quiet_frames":2,"min_touch":24}"""
            )
            assertEquals(200, back1Code)
            assertTrue(back1Body.contains("\"btn_open_settings\""))

            // Activate touch_violation scenario and open settings
            val (scenCode, _) = httpCall(
                session.handle.port,
                "POST",
                "/v1/scenario",
                session.handle.token,
                """{"scenario":"touch_violation"}"""
            )
            assertEquals(200, scenCode)

            val (toSettingsCode, toSettingsBody) = httpCall(
                session.handle.port,
                "POST",
                "/v1/act",
                session.handle.token,
                """{"step":{"name":"OpenSettings","type":"tap","selector":{"test_tag":"btn_open_settings"}},"timeout_ms":1000,"min_quiet_frames":2,"min_touch":24}"""
            )
            assertEquals(200, toSettingsCode)
            assertTrue(toSettingsBody.contains("\"btn_tiny_violation\""))
            assertTrue(toSettingsBody.contains("\"touch_target_violations_count\":1"))

            // Return settings -> home
            val (back2Code, back2Body) = httpCall(
                session.handle.port,
                "POST",
                "/v1/act",
                session.handle.token,
                """{"step":{"name":"BackFromSettings","type":"tap","selector":{"test_tag":"btn_settings_back"}},"timeout_ms":1000,"min_quiet_frames":2,"min_touch":24}"""
            )
            assertEquals(200, back2Code)
            assertTrue(back2Body.contains("\"btn_open_details\""))
        } finally {
            session.close()
            assertFalse(Files.exists(portFile))
            Files.deleteIfExists(tempDir)
        }
    }

    private fun httpCall(
        port: Int,
        method: String,
        path: String,
        token: String,
        body: String?
    ): Pair<Int, String> {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val bodyBytes = body?.toByteArray(StandardCharsets.UTF_8) ?: ByteArray(0)
            val req = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                append("X-FlowDebugger-Token: $token\r\n")
                append("Connection: close\r\n")
                if (body != null) {
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ${bodyBytes.size}\r\n")
                }
                append("\r\n")
            }
            val out = socket.getOutputStream()
            out.write(req.toByteArray(StandardCharsets.UTF_8))
            if (bodyBytes.isNotEmpty()) out.write(bodyBytes)
            out.flush()
            val raw = String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
            val split = raw.indexOf("\r\n\r\n")
            val header = if (split >= 0) raw.substring(0, split) else raw
            val respBody = if (split >= 0) raw.substring(split + 4) else ""
            val code = header.lineSequence().first().split(" ")[1].toInt()
            return code to respBody
        }
    }
}
