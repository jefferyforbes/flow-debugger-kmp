package com.jefferyforbes.flowdebugger

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.ui.lifecycle.DefaultFlowDebuggerLifecycleBridge
import com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `delayed loadInitialManifestAsync applies manifest when controller epoch is unmodified`() {
        // Arrange
        val testDispatcher = StandardTestDispatcher()
        FlowDebugger.ioDispatcher = testDispatcher
        FlowDebugger.mainDispatcher = testDispatcher

        val application = createDebuggableApplication()
        val bundledJson = """{"flows":[{"id":"bundled_flow","name":"Bundled","steps":[]}]}"""

        // Act
        FlowDebugger.init(application, defaultManifestJson = bundledJson)

        // Assert
        assertThat(FlowDebugger.isInitialized).isTrue()
        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("default_empty")

        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("bundled_flow")
    }

    @Test
    fun `init handles blank and invalid defaultManifestJson boundaryCases without altering presets`() {
        // Arrange
        val boundaryCases = listOf("", "   ", "{}", "{bad json")

        for (rawManifest in boundaryCases) {
            FlowDebugger.resetForTesting()
            FlowDebuggerController.resetForTesting()
            val application = createDebuggableApplication()
            val assets = mockk<AssetManager>()
            every { application.assets } returns assets
            every { assets.open("flows.json") } throws IOException("Missing")

            // Act
            FlowDebugger.init(application, defaultManifestJson = rawManifest)

            // Assert
            assertThat(FlowDebugger.isInitialized).isTrue()
            assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("default_empty")
            assertThat(FlowDebuggerController.lastError.value).isNull()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `init skips asset read when explicit override already exists before init`() {
        val testDispatcher = StandardTestDispatcher()
        FlowDebugger.ioDispatcher = testDispatcher
        FlowDebugger.mainDispatcher = testDispatcher

        val hotReloadJson = """{"flows":[{"id":"hot_reload_flow","name":"Hot Reload","steps":[]}]}"""
        FlowDebuggerController.loadManifestJson(hotReloadJson)
        FlowDebuggerController.recordInlineHotReload()

        val application = createDebuggableApplication()
        val assets = mockk<AssetManager>()
        every { application.assets } returns assets
        every { assets.open("flows.json") } answers {
            ByteArrayInputStream("""{"flows":[{"id":"asset_flow","name":"Asset","steps":[]}]}""".toByteArray())
        }

        FlowDebugger.init(application)
        testDispatcher.scheduler.advanceUntilIdle()

        verify(exactly = 0) { assets.open("flows.json") }
        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("hot_reload_flow")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `delayed loadInitialManifestAsync does not overwrite early loadManifestJson issued before completion`() {
        val testDispatcher = StandardTestDispatcher()
        FlowDebugger.ioDispatcher = testDispatcher
        FlowDebugger.mainDispatcher = testDispatcher

        val application = createDebuggableApplication()
        val bundledJson = """{"flows":[{"id":"bundled_flow","name":"Bundled","steps":[]}]}"""
        val earlyJson = """{"flows":[{"id":"early_flow","name":"Early","steps":[]}]}"""

        FlowDebugger.init(application, defaultManifestJson = bundledJson)
        FlowDebuggerController.loadManifestJson(earlyJson)
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("early_flow")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `delayed loadInitialManifestAsync does not overwrite early loadPreset issued before completion`() {
        val testDispatcher = StandardTestDispatcher()
        FlowDebugger.ioDispatcher = testDispatcher
        FlowDebugger.mainDispatcher = testDispatcher

        val application = createDebuggableApplication()
        val bundledJson = """{"flows":[{"id":"bundled_flow","name":"Bundled","steps":[]}]}"""
        val manualPreset = FlowDefinition(id = "manual_preset", name = "Manual", steps = emptyList())

        FlowDebugger.init(application, defaultManifestJson = bundledJson)
        FlowDebuggerController.loadPreset(manualPreset, autoExecuteFirstStep = false)
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("manual_preset")
        assertThat(FlowDebuggerController.allPresets.value).noneMatch { it.id == "bundled_flow" }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `loadInitialManifestAsync suspended at mainDispatcher does not overwrite loadManifestJson issued after asset read`() {
        val ioTestDispatcher = StandardTestDispatcher()
        val mainTestDispatcher = StandardTestDispatcher()
        FlowDebugger.ioDispatcher = ioTestDispatcher
        FlowDebugger.mainDispatcher = mainTestDispatcher

        val application = createDebuggableApplication()
        val assets = mockk<AssetManager>()
        every { application.assets } returns assets
        every { assets.open("flows.json") } answers {
            ByteArrayInputStream("""{"flows":[{"id":"asset_flow","name":"Asset","steps":[]}]}""".toByteArray())
        }

        FlowDebugger.init(application)
        ioTestDispatcher.scheduler.advanceUntilIdle()

        val overrideJson = """{"flows":[{"id":"override_flow","name":"Override","steps":[]}]}"""
        FlowDebuggerController.loadManifestJson(overrideJson)
        mainTestDispatcher.scheduler.advanceUntilIdle()

        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("override_flow")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `resetForTesting between init and async completion cancels initJob and prevents stale manifest resurrection`() {
        val queuedDispatcher = StandardTestDispatcher()
        FlowDebugger.ioDispatcher = queuedDispatcher
        FlowDebugger.mainDispatcher = queuedDispatcher

        val application = createDebuggableApplication()
        val bundledJson = """{"flows":[{"id":"bundled_flow","name":"Bundled","steps":[]}]}"""

        FlowDebugger.init(application, defaultManifestJson = bundledJson)
        FlowDebugger.resetForTesting()
        queuedDispatcher.scheduler.advanceUntilIdle()

        assertThat(FlowDebugger.isInitialized).isFalse()
        assertThat(FlowDebugger.initJob).isNull()
        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("default_empty")

        // Stale in-flight asset read racing with resetForTesting + immediate re-init must not resurrect
        val ioTestDispatcher = StandardTestDispatcher()
        val mainTestDispatcher = StandardTestDispatcher()
        FlowDebugger.ioDispatcher = ioTestDispatcher
        FlowDebugger.mainDispatcher = mainTestDispatcher

        val freshJson = """{"flows":[{"id":"fresh_flow","name":"Fresh","steps":[]}]}"""
        val staleAssetJson = """{"flows":[{"id":"stale_asset_flow","name":"Stale","steps":[]}]}"""
        val assets = mockk<AssetManager>()
        every { application.assets } returns assets
        every { assets.open("flows.json") } answers {
            FlowDebugger.resetForTesting()
            FlowDebugger.init(application, defaultManifestJson = freshJson)
            ByteArrayInputStream(staleAssetJson.toByteArray())
        }

        FlowDebugger.init(application)
        ioTestDispatcher.scheduler.advanceUntilIdle()
        mainTestDispatcher.scheduler.advanceUntilIdle()

        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("fresh_flow")
    }

    @Test
    fun `FlowDebugger init ignores invalid JSON in assets without altering presets or lastError`() {
        val application = createDebuggableApplication()
        val assets = mockk<AssetManager>()
        every { application.assets } returns assets
        every { assets.open("flows.json") } answers {
            ByteArrayInputStream("{not valid json".toByteArray())
        }

        FlowDebugger.init(application)

        assertThat(FlowDebugger.isInitialized).isTrue()
        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("default_empty")
        assertThat(FlowDebuggerController.lastError.value).isNull()
    }

    @Test
    fun `FlowDebugger init handles IOException when reading assets manifest`() {
        val application = createDebuggableApplication()
        val assets = mockk<AssetManager>()
        every { application.assets } returns assets
        every { assets.open("flows.json") } throws IOException("Corrupt asset")

        FlowDebugger.init(application)

        assertThat(FlowDebugger.isInitialized).isTrue()
        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("default_empty")
    }

    @Test
    fun `FlowDebugger init skips asset read on duplicate init call`() {
        val application = createDebuggableApplication()
        val assets = mockk<AssetManager>()
        every { application.assets } returns assets
        every { assets.open("flows.json") } answers {
            ByteArrayInputStream("""{"flows":[{"id":"asset_flow","name":"Asset","steps":[]}]}""".toByteArray())
        }

        FlowDebugger.init(application)
        FlowDebugger.init(application)

        verify(exactly = 1) { assets.open("flows.json") }
        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("asset_flow")
    }

    @Test
    fun `concurrent init and resetForTesting never leave lifecycle bridge registered when uninitialized`() {
        val originalProvider = FlowDebuggerLifecycleBridge.provider
        val netRegistrations = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(2)
        try {
            FlowDebuggerLifecycleBridge.provider = {
                object : FlowDebuggerLifecycleBridge {
                    override fun register(application: Application) {
                        netRegistrations.incrementAndGet()
                    }

                    override fun resetForTesting() {
                        netRegistrations.set(0)
                    }
                }
            }

            val application = createDebuggableApplication()
            val manifestJson = """{"flows":[{"id":"race_flow","name":"Race Flow","steps":[]}]}"""

            repeat(100) {
                FlowDebugger.resetForTesting()
                FlowDebuggerController.resetForTesting()
                netRegistrations.set(0)

                val barrier = CyclicBarrier(2)
                val initFuture = executor.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    FlowDebugger.init(application, defaultManifestJson = manifestJson)
                }
                val resetFuture = executor.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    FlowDebugger.resetForTesting()
                }
                initFuture.get(5, TimeUnit.SECONDS)
                resetFuture.get(5, TimeUnit.SECONDS)

                if (FlowDebugger.isInitialized) {
                    assertThat(netRegistrations.get()).isEqualTo(1)
                } else {
                    assertThat(netRegistrations.get()).isEqualTo(0)
                }
            }
        } finally {
            executor.shutdownNow()
            FlowDebuggerLifecycleBridge.provider = originalProvider
            FlowDebugger.resetForTesting()
        }
    }
}
