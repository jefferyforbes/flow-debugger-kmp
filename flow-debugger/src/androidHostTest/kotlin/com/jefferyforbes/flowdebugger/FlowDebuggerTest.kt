package com.jefferyforbes.flowdebugger

import android.app.Application
import android.content.res.AssetManager
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream

class FlowDebuggerTest {

    @Before
    fun setUp() {
        FlowDebugger.resetForTesting()
        FlowDebuggerController.resetForTesting()
    }

    @After
    fun tearDown() {
        FlowDebugger.resetForTesting()
        FlowDebuggerController.resetForTesting()
    }

    @Test
    fun `FlowDebugger is not initialized by default`() {
        assertThat(FlowDebugger.isInitialized).isFalse()
    }

    @Test
    fun `FlowDebugger init sets isInitialized to true`() {
        val application = mockk<Application>(relaxed = true)
        val assets = mockk<AssetManager>()
        every { application.assets } returns assets
        every { assets.open("flows.json") } throws Exception("No assets file")

        FlowDebugger.init(application)

        assertThat(FlowDebugger.isInitialized).isTrue()
    }

    @Test
    fun `FlowDebugger init loads custom manifest json string`() {
        val application = mockk<Application>(relaxed = true)
        val manifestJson = """
            {
              "flows": [
                {
                  "id": "custom_flow",
                  "name": "Custom Flow",
                  "steps": []
                }
              ]
            }
        """.trimIndent()

        FlowDebugger.init(application, defaultManifestJson = manifestJson)

        assertThat(FlowDebugger.isInitialized).isTrue()
        assertThat(FlowDebuggerController.allPresets.value).anyMatch { it.id == "custom_flow" }
    }

    @Test
    fun `FlowDebugger init loads manifest from assets if no custom manifest provided`() {
        val application = mockk<Application>(relaxed = true)
        val assets = mockk<AssetManager>()
        every { application.assets } returns assets

        val assetJson = """
            {
              "flows": [
                {
                  "id": "asset_flow",
                  "name": "Asset Flow",
                  "steps": []
                }
              ]
            }
        """.trimIndent()
        every { assets.open("flows.json") } answers { ByteArrayInputStream(assetJson.toByteArray()) }

        FlowDebugger.init(application)

        assertThat(FlowDebugger.isInitialized).isTrue()
        assertThat(FlowDebuggerController.allPresets.value).anyMatch { it.id == "asset_flow" }
    }

    @Test
    fun `resetForTesting resets isInitialized to false`() {
        val application = mockk<Application>(relaxed = true)
        val assets = mockk<AssetManager>()
        every { application.assets } returns assets
        every { assets.open("flows.json") } throws Exception("No assets file")

        FlowDebugger.init(application)
        assertThat(FlowDebugger.isInitialized).isTrue()

        FlowDebugger.resetForTesting()
        assertThat(FlowDebugger.isInitialized).isFalse()
    }

    @Test
    fun `FlowDebugger init is idempotent`() {
        val application = mockk<Application>(relaxed = true)
        val assets = mockk<AssetManager>()
        every { application.assets } returns assets
        every { assets.open("flows.json") } throws Exception("No assets file")

        FlowDebugger.init(application)
        assertThat(FlowDebugger.isInitialized).isTrue()

        // Second init call should not throw or duplicate callbacks
        FlowDebugger.init(application)
        assertThat(FlowDebugger.isInitialized).isTrue()
    }
}
