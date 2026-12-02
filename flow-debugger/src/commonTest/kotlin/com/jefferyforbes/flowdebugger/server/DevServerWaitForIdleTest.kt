package com.jefferyforbes.flowdebugger.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DevServerWaitForIdleTest {

    @Test
    fun `waitForIdle returns 401 when token is missing or invalid`() = runBlocking {
        val request = HttpFrameCodec.HttpRequest(
            method = "GET",
            path = "/v1/waitForIdle",
            query = emptyMap(),
            headers = mapOf("x-flowdebugger-token" to "wrong"),
            body = ""
        )
        val response = DevServerRouter.handleRequestSuspend(request, expectedToken = "secret")
        assertEquals(401, response.statusCode)
    }

    @Test
    fun `waitForIdle returns 200 with idle elapsed_ms and clamped min_quiet_frames`() = runBlocking {
        val request = HttpFrameCodec.HttpRequest(
            method = "GET",
            path = "/v1/waitForIdle",
            query = mapOf("timeoutMs" to "200", "minQuietFrames" to "99"),
            headers = mapOf("x-flowdebugger-token" to "secret"),
            body = ""
        )
        val response = DevServerRouter.handleRequestSuspend(request, expectedToken = "secret")
        assertEquals(200, response.statusCode)

        val json = Json.parseToJsonElement(response.bodyJson).jsonObject
        assertTrue(json["idle"]?.jsonPrimitive?.boolean == true)
        assertTrue((json["elapsed_ms"]?.jsonPrimitive?.long ?: -1L) >= 0L)
        assertEquals(10, json["min_quiet_frames"]?.jsonPrimitive?.int)
    }

    @Test
    fun `waitForIdle uses default min_quiet_frames when query is empty`() = runBlocking {
        val request = HttpFrameCodec.HttpRequest(
            method = "GET",
            path = "/v1/waitForIdle",
            query = emptyMap(),
            headers = mapOf("x-flowdebugger-token" to "secret"),
            body = ""
        )
        val response = DevServerRouter.handleRequestSuspend(request, expectedToken = "secret")
        assertEquals(200, response.statusCode)

        val json = Json.parseToJsonElement(response.bodyJson).jsonObject
        assertEquals(2, json["min_quiet_frames"]?.jsonPrimitive?.int)
    }
}
