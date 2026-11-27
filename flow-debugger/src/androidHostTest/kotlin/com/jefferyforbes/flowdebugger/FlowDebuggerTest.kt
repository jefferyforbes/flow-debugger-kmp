package com.jefferyforbes.flowdebugger

import android.app.Application
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.receiver.FlowDebuggerBroadcastReceiver
import com.jefferyforbes.flowdebugger.receiver.toWireName
import com.jefferyforbes.flowdebugger.ui.lifecycle.DefaultFlowDebuggerLifecycleBridge
import com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class FlowDebuggerTest {

    @Before
    fun setUp() {
        FlowDebugger.resetForTesting()
        FlowDebuggerController.resetForTesting()
    }

    @After
    fun tearDown() {
        unmockkAll()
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
        assertThat(rulesText).contains("-keep,allowshrinking enum com.jefferyforbes.flowdebugger.model.** { *; }")
        assertThat(rulesText).doesNotContain("-keep,allowobfuscation,allowshrinking enum com.jefferyforbes.flowdebugger.model.**")
        assertThat(PlaybackState.entries.map { it.toWireName() })
            .containsExactly("IDLE", "PLAYING", "PAUSED", "COMPLETED")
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

    @Test
    fun `init preserves JvmOverloads, registers dynamic receiver by SDK and release flags, and resetForTesting unregisters`() {
        val initParamCounts = FlowDebugger::class.java.methods
            .filter { it.name == "init" }
            .map { it.parameterCount }
            .toSet()
        assertThat(initParamCounts).contains(1, 2, 3, 4, 5)

        val nullAppInfoApp = mockk<Application>(relaxed = true)
        every { nullAppInfoApp.applicationInfo } returns null
        FlowDebugger.init(nullAppInfoApp, enableInRelease = false)
        assertThat(FlowDebugger.isInitialized).isFalse()

        mockkConstructor(IntentFilter::class)
        val addedActions = mutableListOf<String>()
        every { anyConstructed<IntentFilter>().addAction(capture(addedActions)) } returns Unit

        val debugApp = createDebuggableApplication()
        every { debugApp.packageName } returns "com.example.dbg"
        FlowDebugger.ioDispatcher = StandardTestDispatcher()
        FlowDebugger.sdkIntOverride = 32
        FlowDebugger.init(debugApp)
        val jobBeforeReset = FlowDebugger.initJob
        assertThat(FlowDebuggerController.targetAppId.value).isEqualTo("com.example.dbg")
        assertThat(addedActions).containsExactlyInAnyOrderElementsOf(FlowDebuggerBroadcastReceiver.SUPPORTED_ACTIONS)
        val registered32 = FlowDebugger.registeredReceiver!!
        verify(exactly = 1) { debugApp.registerReceiver(registered32, any()) }
        every { debugApp.unregisterReceiver(registered32) } throws IllegalArgumentException("Already unregistered")
        FlowDebugger.resetForTesting()
        assertThat(jobBeforeReset?.isCancelled).isTrue()
        assertThat(FlowDebuggerController.targetAppId.value).isNull()
        verify(exactly = 1) { debugApp.unregisterReceiver(registered32) }
        assertThat(FlowDebugger.registeredReceiver).isNull()

        val releaseApp = mockk<Application>(relaxed = true)
        every { releaseApp.applicationInfo } returns ApplicationInfo().apply { flags = 0 }
        FlowDebugger.sdkIntOverride = 33
        FlowDebugger.init(releaseApp, enableInRelease = true, allowExternalBroadcastsInRelease = false, broadcastAuthToken = "  ")
        verify(exactly = 1) { releaseApp.registerReceiver(any(), any(), Context.RECEIVER_NOT_EXPORTED) }
        assertThat(FlowDebugger.broadcastAuthToken).isEqualTo("  ")
        FlowDebugger.resetForTesting()

        FlowDebugger.init(releaseApp, enableInRelease = true, allowExternalBroadcastsInRelease = true, broadcastAuthToken = "")
        assertThat(FlowDebugger.broadcastAuthToken).isEqualTo("")
        FlowDebugger.resetForTesting()

        FlowDebugger.sdkIntOverride = 33
        FlowDebugger.init(releaseApp, enableInRelease = true, allowExternalBroadcastsInRelease = true, broadcastAuthToken = "tok-1")
        verify(exactly = 1) { releaseApp.registerReceiver(any(), any(), Context.RECEIVER_EXPORTED) }
        assertThat(FlowDebugger.allowExternalBroadcastsInRelease).isTrue()
        assertThat(FlowDebugger.broadcastAuthToken).isEqualTo("tok-1")
        FlowDebugger.resetForTesting()
        assertThat(FlowDebugger.allowExternalBroadcastsInRelease).isFalse()
        assertThat(FlowDebugger.sdkIntOverride).isNull()

        val failingApp = createDebuggableApplication()
        every { failingApp.registerReceiver(any(), any(), any()) } throws SecurityException("Denied")
        FlowDebugger.sdkIntOverride = 33
        FlowDebugger.init(failingApp)
        assertThat(FlowDebugger.registeredReceiver).isNull()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `resetForTesting invokes lifecycle bridge reset, closes asset stream, and honours cancelled initJob`() {
        val originalProvider = FlowDebuggerLifecycleBridge.provider
        val resetCalls = AtomicInteger(0)
        var streamClosed = false
        try {
            FlowDebuggerLifecycleBridge.provider = {
                object : FlowDebuggerLifecycleBridge {
                    override fun register(application: Application) {
                        FlowDebugger.initJob?.cancel()
                    }
                    override fun resetForTesting() {
                        resetCalls.incrementAndGet()
                    }
                }
            }
            FlowDebugger.resetForTesting()
            val app = createDebuggableApplication()
            FlowDebugger.init(app)
            assertThat(FlowDebugger.initJob).isNull()
            FlowDebugger.resetForTesting()
            assertThat(resetCalls.get()).isEqualTo(1)

            val dispatcher = StandardTestDispatcher()
            FlowDebugger.ioDispatcher = dispatcher
            FlowDebugger.mainDispatcher = dispatcher
            val assets = mockk<AssetManager>()
            every { app.assets } returns assets
            every { app.registerActivityLifecycleCallbacks(any()) } returns Unit
            val payload = """{"flows":[{"id":"closed_flow","name":"Closed","steps":[]}]}""".toByteArray()
            every { assets.open("flows.json") } answers {
                object : ByteArrayInputStream(payload) {
                    override fun close() {
                        streamClosed = true
                        super.close()
                    }
                }
            }
            FlowDebuggerLifecycleBridge.provider = originalProvider
            FlowDebugger.init(app)
            FlowDebugger.initJob?.cancel()
            dispatcher.scheduler.advanceUntilIdle()
            verify(exactly = 0) { assets.open("flows.json") }

            FlowDebugger.resetForTesting()
            FlowDebugger.ioDispatcher = dispatcher
            FlowDebugger.mainDispatcher = dispatcher
            FlowDebugger.init(app)
            dispatcher.scheduler.advanceUntilIdle()
            assertThat(streamClosed).isTrue()
            assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("closed_flow")
        } finally {
            FlowDebuggerLifecycleBridge.provider = originalProvider
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `initializes manifest asynchronously across distinct io and main dispatchers`() = runTest {
        val ioDisp = StandardTestDispatcher(testScheduler)
        val mainDisp = StandardTestDispatcher(testScheduler)
        FlowDebugger.ioDispatcher = ioDisp
        FlowDebugger.mainDispatcher = mainDisp

        val app = createDebuggableApplication()
        every { app.packageName } returns "com.example.async"
        val json = """{"flows":[{"id":"async_flow","name":"Async Flow","steps":[]}]}"""

        FlowDebugger.init(app, defaultManifestJson = json)
        assertThat(FlowDebugger.initJob).isNotNull()
        testScheduler.advanceUntilIdle()
        FlowDebugger.initJob?.join()

        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("async_flow")
    }

    @Test
    fun `concurrent initialization and reset never leave an initialized debugger without target application identity`() {
        val assets = mockk<AssetManager>()
        every { assets.open("flows.json") } throws IOException("No asset")
        val app = createDebuggableApplication().apply {
            every { packageName } returns "com.example.concurrent"
            every { this@apply.assets } returns assets
            every { unregisterReceiver(any()) } answers {
                Thread.yield()
                Unit
            }
        }
        val validManifest = """{"app_id":"com.example.concurrent","flows":[{"id":"conc_flow","name":"Conc","steps":[]}]}"""
        val executor = Executors.newFixedThreadPool(2)
        val lostTargetWhileInitialized = AtomicBoolean(false)
        try {
            repeat(150) { iter ->
                FlowDebugger.resetForTesting()
                FlowDebugger.ioDispatcher = StandardTestDispatcher()
                FlowDebugger.mainDispatcher = StandardTestDispatcher()
                if (iter % 2 == 0) {
                    FlowDebugger.init(app, defaultManifestJson = validManifest)
                }
                val barrier = CyclicBarrier(2)
                val initFuture = executor.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    FlowDebugger.init(app, defaultManifestJson = validManifest)
                }
                val resetFuture = executor.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    FlowDebugger.resetForTesting()
                }
                initFuture.get(5, TimeUnit.SECONDS)
                resetFuture.get(5, TimeUnit.SECONDS)
                if (FlowDebugger.isInitialized && FlowDebuggerController.targetAppId.value != "com.example.concurrent") {
                    lostTargetWhileInitialized.set(true)
                }
                if (FlowDebugger.isInitialized) {
                    assertThat(FlowDebuggerController.loadExternalManifestJson(validManifest, requireExplicitAppId = true)).isTrue()
                }
            }
            assertThat(lostTargetWhileInitialized.get()).isFalse()
            FlowDebugger.resetForTesting()
            assertThat(FlowDebugger.isInitialized).isFalse()
            assertThat(FlowDebuggerController.targetAppId.value).isNull()
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `repeated FlowDebugger init does not mutate isEnabledInRelease after initial registration`() {
        val app = createDebuggableApplication()
        FlowDebugger.init(app, enableInRelease = false)
        assertThat(FlowDebugger.isEnabledInRelease).isFalse()

        FlowDebugger.init(app, enableInRelease = true)
        assertThat(FlowDebugger.isEnabledInRelease).isFalse()
    }

    @Test
    fun `partial init failure does not allow subsequent init to mutate active receiver security policy`() {
        val app = createDebuggableApplication()
        FlowDebugger.lifecycleBridge = object : FlowDebuggerLifecycleBridge {
            var calls = 0
            override fun register(application: Application) {
                calls++
                if (calls == 1) throw RuntimeException("Bridge init failed")
            }

            override fun resetForTesting() = Unit
        }

        FlowDebugger.init(
            application = app,
            enableInRelease = false,
            allowExternalBroadcastsInRelease = false,
            broadcastAuthToken = "initial-secret"
        )
        assertThat(FlowDebugger.isInitialized).isTrue()

        FlowDebugger.init(
            application = app,
            enableInRelease = true,
            allowExternalBroadcastsInRelease = true,
            broadcastAuthToken = null
        )
        assertThat(FlowDebugger.isEnabledInRelease).isFalse()
        assertThat(FlowDebugger.allowExternalBroadcastsInRelease).isFalse()
        assertThat(FlowDebugger.broadcastAuthToken).isEqualTo("initial-secret")
    }

    @Test
    fun `DefaultFlowDebuggerLifecycleBridge unregisters registered callbacks on resetForTesting`() {
        val app = createDebuggableApplication()
        val bridge = DefaultFlowDebuggerLifecycleBridge()
        bridge.register(app)
        verify(exactly = 1) { app.registerActivityLifecycleCallbacks(any()) }

        bridge.resetForTesting()
        verify(exactly = 1) { app.unregisterActivityLifecycleCallbacks(any()) }
    }

    @Test
    fun `allowExternalBroadcastsInDebug false registers RECEIVER_NOT_EXPORTED on API 33 and total registration failure keeps isInitialized false`() {
        val debugApp = createDebuggableApplication()
        FlowDebugger.sdkIntOverride = 33
        FlowDebugger.init(debugApp, allowExternalBroadcastsInDebug = false)
        verify(exactly = 1) { debugApp.registerReceiver(any(), any(), Context.RECEIVER_NOT_EXPORTED) }
        assertThat(FlowDebugger.allowExternalBroadcastsInDebug).isFalse()

        FlowDebugger.resetForTesting()

        val failingApp = createDebuggableApplication()
        every { failingApp.registerReceiver(any(), any(), any()) } throws SecurityException("Denied")
        FlowDebugger.lifecycleBridge = object : FlowDebuggerLifecycleBridge {
            override fun register(application: Application) {
                throw RuntimeException("Bridge init failed")
            }

            override fun resetForTesting() = Unit
        }
        FlowDebugger.sdkIntOverride = 33
        FlowDebugger.init(failingApp)
        assertThat(FlowDebugger.isInitialized).isFalse()
    }
}
