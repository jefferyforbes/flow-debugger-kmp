package com.jefferyforbes.flowdebugger

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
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

    private fun createDebuggableApplication(): Application {
        val application = mockk<Application>(relaxed = true)
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { application.applicationInfo } returns appInfo
        return application
    }

    @Test
    fun `FlowDebugger is not initialized by default`() {
        assertThat(FlowDebugger.isInitialized).isFalse()
    }

    @Test
    fun `FlowDebugger init sets isInitialized to true for debuggable application`() {
        val application = createDebuggableApplication()
        val assets = mockk<AssetManager>()
        every { application.assets } returns assets
        every { assets.open("flows.json") } throws Exception("No assets file")

        FlowDebugger.init(application)

        assertThat(FlowDebugger.isInitialized).isTrue()
    }

    @Test
    fun `FlowDebugger init loads custom manifest json string`() {
        val application = createDebuggableApplication()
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
        val application = createDebuggableApplication()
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
        val application = createDebuggableApplication()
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
        val application = createDebuggableApplication()
        val assets = mockk<AssetManager>()
        every { application.assets } returns assets
        every { assets.open("flows.json") } throws Exception("No assets file")

        FlowDebugger.init(application)
        assertThat(FlowDebugger.isInitialized).isTrue()

        // Second init call should not throw or duplicate callbacks
        FlowDebugger.init(application)
        assertThat(FlowDebugger.isInitialized).isTrue()
    }

    @Test
    fun `FlowDebugger init does not initialize in release when enableInRelease is false`() {
        val application = mockk<Application>(relaxed = true)
        val appInfo = ApplicationInfo().apply {
            flags = 0 // not debuggable
        }
        every { application.applicationInfo } returns appInfo

        FlowDebugger.init(application, enableInRelease = false)

        assertThat(FlowDebugger.isInitialized).isFalse()
        assertThat(FlowDebugger.isEnabledInRelease).isFalse()
        verify(exactly = 0) { application.registerActivityLifecycleCallbacks(any()) }
    }

    @Test
    fun `FlowDebugger init initializes in release when enableInRelease is true`() {
        val application = mockk<Application>(relaxed = true)
        val appInfo = ApplicationInfo().apply {
            flags = 0 // not debuggable
        }
        every { application.applicationInfo } returns appInfo

        FlowDebugger.init(application, enableInRelease = true)

        assertThat(FlowDebugger.isInitialized).isTrue()
        assertThat(FlowDebugger.isEnabledInRelease).isTrue()
        verify(exactly = 1) { application.registerActivityLifecycleCallbacks(any()) }
    }

    @Test
    fun `FlowDebugger init directly registers FlowDebuggerLifecycleCallbacks`() {
        val application = createDebuggableApplication()
        val callbackSlot = slot<Application.ActivityLifecycleCallbacks>()
        every { application.registerActivityLifecycleCallbacks(capture(callbackSlot)) } returns Unit

        FlowDebugger.init(application)

        assertThat(FlowDebugger.isInitialized).isTrue()
        assertThat(callbackSlot.isCaptured).isTrue()
        assertThat(callbackSlot.captured).isInstanceOf(FlowDebuggerLifecycleCallbacks::class.java)
    }
}
