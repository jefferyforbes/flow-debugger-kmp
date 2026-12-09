package com.jefferyforbes.flowdebugger.ui

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.EnvOverrideState
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.server.DevServerRouter
import com.jefferyforbes.flowdebugger.server.HttpFrameCodec
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExtendedGesturesAndEnvTest {

    private val json = Json { ignoreUnknownKeys = true }

    @BeforeTest
    fun setUp() {
        FlowDebuggerController.resetForTesting()
        FlowDebuggerEnvOverride.reset()
    }

    @AfterTest
    fun tearDown() {
        FlowDebuggerController.resetForTesting()
        FlowDebuggerEnvOverride.reset()
    }

    @Test
    fun `extended gesture step types deserialize from snake and kebab case JSON`() {
        val longPress = json.decodeFromString<FlowStep>("""{"name":"lp","type":"long-press","target":"card"}""")
        val swipe = json.decodeFromString<FlowStep>("""{"name":"sw","type":"swipe","direction":"left","swipe_distance_fraction":0.8}""")
        val back = json.decodeFromString<FlowStep>("""{"name":"bk","type":"back"}""")
        val dismissKb = json.decodeFromString<FlowStep>("""{"name":"dk","type":"dismiss-keyboard"}""")

        assertEquals(StepType.LONG_PRESS, longPress.type)
        assertEquals(StepType.SWIPE, swipe.type)
        assertEquals(0.8f, swipe.swipeDistanceFraction)
        assertEquals(StepType.BACK, back.type)
        assertEquals(StepType.DISMISS_KEYBOARD, dismissKb.type)
    }

    @Test
    fun `FlowDebuggerEnvOverride clamps font scale validates orientation and responds to DevServer env route`() {
        FlowDebuggerEnvOverride.update(EnvOverrideState(fontScale = 5.0f, darkMode = true, rtl = true, orientation = "LANDSCAPE"))
        assertEquals(3.0f, FlowDebuggerEnvOverride.current().fontScale)
        assertEquals(true, FlowDebuggerEnvOverride.current().darkMode)
        assertEquals(true, FlowDebuggerEnvOverride.current().rtl)
        assertEquals("landscape", FlowDebuggerEnvOverride.current().orientation)

        val token = "tok-env"
        val headers = mapOf("x-flowdebugger-token" to token)
        val postResp = DevServerRouter.handleRequest(
            HttpFrameCodec.HttpRequest("POST", "/v1/env", emptyMap(), headers, """{"font_scale":2.0,"rtl":true,"orientation":"portrait"}"""),
            token
        )
        assertEquals(200, postResp.statusCode)
        assertTrue(postResp.bodyJson.contains("\"font_scale\":2.0"))
        assertTrue(postResp.bodyJson.contains("\"rtl\":true"))

        val getResp = DevServerRouter.handleRequest(
            HttpFrameCodec.HttpRequest("GET", "/v1/env", emptyMap(), headers, ""),
            token
        )
        assertEquals(200, getResp.statusCode)
        assertEquals(2.0f, FlowDebuggerEnvOverride.current().fontScale)

        val resetResp = DevServerRouter.handleRequest(
            HttpFrameCodec.HttpRequest("POST", "/v1/env", emptyMap(), headers, """{"reset":true}"""),
            token
        )
        assertEquals(200, resetResp.statusCode)
        assertNull(FlowDebuggerEnvOverride.current().fontScale)
        assertNull(FlowDebuggerEnvOverride.current().rtl)
    }
}
