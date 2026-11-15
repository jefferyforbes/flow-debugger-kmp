package com.jefferyforbes.flowdebugger

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.ui.lifecycle.DefaultFlowDebuggerLifecycleBridge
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
import java.io.File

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
    fun `FlowDebugger init does not overwrite explicit hot reload manifest when hasExplicitHotReload is true`() {
        val application = createDebuggableApplication()
        val hotReloadJson = """
            {
              "flows": [
                {
                  "id": "hot_reload_flow",
                  "name": "Hot Reload Flow",
                  "steps": []
                }
              ]
            }
        """.trimIndent()
        FlowDebuggerController.loadManifestJson(hotReloadJson)
        FlowDebuggerController.recordInlineHotReload()
        assertThat(FlowDebuggerController.hasExplicitHotReload).isTrue()
        assertThat(FlowDebuggerController.allPresets.value).anyMatch { it.id == "hot_reload_flow" }

        val bundledManifestJson = """
            {
              "flows": [
                {
                  "id": "bundled_flow",
                  "name": "Bundled Flow",
                  "steps": []
                }
              ]
            }
        """.trimIndent()

        FlowDebugger.init(application, defaultManifestJson = bundledManifestJson)

        assertThat(FlowDebugger.isInitialized).isTrue()
        assertThat(FlowDebuggerController.allPresets.value).noneMatch { it.id == "bundled_flow" }
        assertThat(FlowDebuggerController.allPresets.value).anyMatch { it.id == "hot_reload_flow" }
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

    @Test
    fun `FlowDebuggerLifecycleBridge provider resolves DefaultFlowDebuggerLifecycleBridge via reflection`() {
        val bridge = FlowDebuggerLifecycleBridge.provider()
        val reflectedBridge = DefaultFlowDebuggerLifecycleBridge::class.java
            .getDeclaredConstructor()
            .newInstance()

        assertThat(bridge).isInstanceOf(DefaultFlowDebuggerLifecycleBridge::class.java)
        assertThat(reflectedBridge).isInstanceOf(DefaultFlowDebuggerLifecycleBridge::class.java)

        val application = createDebuggableApplication()
        val callbackSlot = slot<Application.ActivityLifecycleCallbacks>()
        every { application.registerActivityLifecycleCallbacks(capture(callbackSlot)) } returns Unit

        bridge.register(application)

        assertThat(callbackSlot.isCaptured).isTrue()
        assertThat(callbackSlot.captured).isInstanceOf(FlowDebuggerLifecycleCallbacks::class.java)
    }

    @Test
    fun `consumer ProGuard rules retain DefaultFlowDebuggerLifecycleBridge constructor`() {
        val rulesFile = listOf(
            File("consumer-rules.pro"),
            File("flow-debugger/consumer-rules.pro")
        ).firstOrNull { it.isFile }

        assertThat(rulesFile)
            .withFailMessage("Expected consumer-rules.pro to exist in module or repo root")
            .isNotNull()

        val rulesText = requireNotNull(rulesFile).readText()
        assertThat(rulesText).isNotBlank()

        val bridgeClassName = DefaultFlowDebuggerLifecycleBridge::class.java.name
        val keepRuleRegex = Regex(
            """-keep\s+class\s+${Regex.escape(bridgeClassName)}\s*\{[^}]*<init>\(\);[^}]*\}"""
        )
        assertThat(keepRuleRegex.containsMatchIn(rulesText))
            .withFailMessage("Expected consumer-rules.pro to keep $bridgeClassName { <init>(); }")
            .isTrue()
    }

    @Test
    fun `consumer ProGuard rules preserve Compose view names, semantics fallbacks, and serialization`() {
        val reflectedClass = Class.forName(DefaultFlowDebuggerLifecycleBridge::class.java.name)
        assertThat(reflectedClass.getDeclaredConstructor().newInstance())
            .isInstanceOf(DefaultFlowDebuggerLifecycleBridge::class.java)

        val rulesFile = listOf(
            File("consumer-rules.pro"),
            File("flow-debugger/consumer-rules.pro")
        ).firstOrNull { it.isFile }
        val rulesText = requireNotNull(rulesFile).readText()

        assertThat(rulesText).contains("-keepnames class androidx.compose.ui.platform.AndroidComposeView")
        assertThat(rulesText).contains("-keepnames class androidx.compose.ui.platform.ComposeView")
        assertThat(rulesText).contains("-keepnames class androidx.compose.ui.platform.AbstractComposeView")
        assertThat(rulesText).contains("*** getKey(...);")
        assertThat(rulesText).contains("*** getValue(...);")
        assertThat(rulesText).contains("com.jefferyforbes.flowdebugger.**")
    }
}
