package com.jefferyforbes.flowdebugger

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Resources
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.view.Window
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowManifest
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.receiver.FlowDebuggerBroadcastReceiver
import io.mockk.EqMatcher
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end integration tests validating runtime interaction between FlowDebuggerBroadcastReceiver,
 * FlowDebuggerController state machine, manifest reloading, and layout auditing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FlowDebuggerIntegrationTest {

    private val testDispatcher = StandardTestDispatcher()
    private val receiver = FlowDebuggerBroadcastReceiver()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebugger.isInitialized = true
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.clearActivityForTesting()
    }

    @After
    fun tearDown() {
        unmockkAll()
        FlowDebugger.resetForTesting()
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.clearActivityForTesting()
        Dispatchers.resetMain()
    }

    private fun createDebuggableContext(packageName: String = "com.example.integration"): Context {
        val context = mockk<Context>(relaxed = true)
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo
        every { context.packageName } returns packageName
        return context
    }

    private fun createMockIntent(
        action: String,
        extras: Map<String, Any?> = emptyMap()
    ): Intent {
        val intent = mockk<Intent>(relaxed = true)
        every { intent.action } returns action
        every { intent.getStringExtra(any()) } answers {
            val key = firstArg<String>()
            extras[key] as? String
        }
        every { intent.getIntExtra(any(), any()) } answers {
            val key = firstArg<String>()
            val defaultVal = secondArg<Int>()
            (extras[key] as? Int) ?: defaultVal
        }
        every { intent.getBooleanExtra(any(), any()) } answers {
            val key = firstArg<String>()
            val defaultVal = secondArg<Boolean>()
            (extras[key] as? Boolean) ?: defaultVal
        }
        every { intent.hasExtra(any()) } answers {
            val key = firstArg<String>()
            extras.containsKey(key)
        }
        return intent
    }

    @Test
    fun `broadcast receiver ACTION play loads preset and dispatches first step to listener`() {
        val testManifest = FlowManifest(
            version = 1,
            appId = "com.example.integration",
            flows = listOf(
                FlowDefinition(
                    id = "checkout_flow",
                    name = "Checkout Flow",
                    steps = listOf(
                        FlowStep(name = "Cart Screen", type = StepType.ROUTE, target = "cart/summary"),
                        FlowStep(name = "Payment Screen", type = StepType.ROUTE, target = "cart/payment")
                    )
                )
            )
        )
        FlowDebuggerController.applyManifest(testManifest)

        val dispatchedSteps = mutableListOf<FlowStep>()
        FlowDebuggerController.setOnStepDispatchedListener { step ->
            dispatchedSteps.add(step)
        }

        val context = createDebuggableContext()
        val intent = createMockIntent(
            "com.jefferyforbes.flowdebugger.ACTION",
            mapOf("action" to "play", "preset" to "checkout_flow", "delay" to 2)
        )

        receiver.onReceive(context, intent)
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("checkout_flow")
        assertThat(FlowDebuggerController.playbackState.value).isEqualTo(PlaybackState.COMPLETED)
        assertThat(dispatchedSteps).hasSize(2)
        assertThat(dispatchedSteps[0].target).isEqualTo("cart/summary")
        assertThat(dispatchedSteps[1].target).isEqualTo("cart/payment")
    }

    @Test
    fun `broadcast receiver HOT_RELOAD updates presets dynamically from manifest extra`() {
        val customManifestJson = """
            {
              "version": 1,
              "app_id": "com.example.integration",
              "flows": [
                {
                  "id": "hot_reloaded_journey",
                  "name": "Hot Reloaded Journey",
                  "description": "Dynamically pushed manifest",
                  "steps": [
                    { "name": "Dynamic Step 1", "type": "route", "target": "screen/dynamic" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val context = createDebuggableContext()
        val intent = createMockIntent(
            "com.jefferyforbes.flowdebugger.HOT_RELOAD",
            mapOf("manifest" to customManifestJson)
        )

        receiver.onReceive(context, intent)
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(FlowDebuggerController.allPresets.value).hasSize(1)
        assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("hot_reloaded_journey")
        assertThat(FlowDebuggerController.activePreset.value.steps.first().target).isEqualTo("screen/dynamic")
    }

    @Test
    fun `overlay broadcasts toggle layout bounds and touch bounds in controller`() {
        val context = createDebuggableContext()

        // Enable layout bounds via simple action
        receiver.onReceive(context, createMockIntent("com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_ON"))
        assertThat(FlowDebuggerController.isLayoutBoundsEnabled.value).isTrue()

        // Disable layout bounds via simple action
        receiver.onReceive(context, createMockIntent("com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_OFF"))
        assertThat(FlowDebuggerController.isLayoutBoundsEnabled.value).isFalse()

        // Enable touch bounds via simple action
        receiver.onReceive(context, createMockIntent("com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_ON"))
        assertThat(FlowDebuggerController.isTouchTargetOverlayEnabled.value).isTrue()

        // Enable touch bounds with custom 44dp threshold via composite ACTION
        val touchActionIntent = createMockIntent(
            "com.jefferyforbes.flowdebugger.ACTION",
            mapOf("action" to "touch_bounds_on", "min_touch_target" to 44)
        )
        receiver.onReceive(context, touchActionIntent)
        assertThat(FlowDebuggerController.isTouchTargetOverlayEnabled.value).isTrue()
        assertThat(FlowDebuggerController.minTouchTargetDp.value).isEqualTo(44)

        // Disable touch bounds via simple action
        receiver.onReceive(context, createMockIntent("com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_OFF"))
        assertThat(FlowDebuggerController.isTouchTargetOverlayEnabled.value).isFalse()
    }

    @Test
    fun `controller auditLayout executes real LayoutAuditor and populates lastAuditReport`() {
        val tempDir = Files.createTempDirectory("flow_debugger_integration_test").toFile()
        try {
            val mockActivity = mockk<Activity>()
            val mockWindow = mockk<Window>()
            val mockDecorView = mockk<ViewGroup>()
            val mockResources = mockk<Resources>()
            val displayMetrics = DisplayMetrics().apply {
                density = 2f
                widthPixels = 824
                heightPixels = 1784
            }

            every { mockActivity.window } returns mockWindow
            every { mockWindow.decorView } returns mockDecorView
            every { mockActivity.resources } returns mockResources
            every { mockResources.displayMetrics } returns displayMetrics
            every { mockActivity.filesDir } returns tempDir
            every { mockActivity.getExternalFilesDir(null) } returns null
            every { mockActivity.isFinishing } returns false
            every { mockActivity.isDestroyed } returns false
            every { mockDecorView.isShown } returns true
            every { mockDecorView.tag } returns null
            every { mockDecorView.width } returns 824
            every { mockDecorView.height } returns 1784
            every { mockDecorView.id } returns 0
            every { mockDecorView.isClickable } returns false
            every { mockDecorView.isLongClickable } returns false
            every { mockDecorView.isFocusable } returns false
            every { mockDecorView.hasOnClickListeners() } returns false
            every { mockDecorView.layoutParams } returns null
            every { mockDecorView.paddingLeft } returns 0
            every { mockDecorView.paddingTop } returns 0
            every { mockDecorView.paddingRight } returns 0
            every { mockDecorView.paddingBottom } returns 0
            every { mockDecorView.resources } returns mockResources
            every { mockDecorView.getLocationInWindow(any()) } answers {
                val arr = firstArg<IntArray>()
                arr[0] = 0
                arr[1] = 0
            }

            val validButton = mockk<View>()
            every { validButton.isShown } returns true
            every { validButton.tag } returns null
            every { validButton.id } returns 100
            every { validButton.isClickable } returns true
            every { validButton.isLongClickable } returns false
            every { validButton.isFocusable } returns false
            every { validButton.hasOnClickListeners() } returns false
            every { validButton.width } returns 96 // 48dp at 2x density
            every { validButton.height } returns 96
            every { validButton.paddingLeft } returns 0
            every { validButton.paddingTop } returns 0
            every { validButton.paddingRight } returns 0
            every { validButton.paddingBottom } returns 0
            every { validButton.layoutParams } returns null
            every { validButton.resources } returns mockResources
            every { validButton.getLocationInWindow(any()) } answers {
                val arr = firstArg<IntArray>()
                arr[0] = 10
                arr[1] = 10
            }

            val smallButton = mockk<View>()
            every { smallButton.isShown } returns true
            every { smallButton.tag } returns null
            every { smallButton.id } returns 101
            every { smallButton.isClickable } returns true
            every { smallButton.isLongClickable } returns false
            every { smallButton.isFocusable } returns false
            every { smallButton.hasOnClickListeners() } returns false
            every { smallButton.width } returns 60 // 30dp at 2x density (fails 48dp)
            every { smallButton.height } returns 60
            every { smallButton.paddingLeft } returns 0
            every { smallButton.paddingTop } returns 0
            every { smallButton.paddingRight } returns 0
            every { smallButton.paddingBottom } returns 0
            every { smallButton.layoutParams } returns null
            every { smallButton.resources } returns mockResources
            every { smallButton.getLocationInWindow(any()) } answers {
                val arr = firstArg<IntArray>()
                arr[0] = 10
                arr[1] = 120
            }

            every { mockDecorView.childCount } returns 2
            every { mockDecorView.getChildAt(0) } returns validButton
            every { mockDecorView.getChildAt(1) } returns smallButton

            PlatformDispatcher.attachActivity(mockActivity)

            val resultJson = FlowDebuggerController.auditLayout(minTouchTargetDp = 48)

            assertThat(resultJson).contains("touch_target_violations_count")
            val report = FlowDebuggerController.lastAuditReport.value
            assertThat(report).isNotNull
            assertThat(report?.touchTargetViolationsCount).isEqualTo(1)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `state toggle and scenario broadcasts forward APPLY_STATE intent without self-loop`() {
        mockkConstructor(Intent::class)
        every { constructedWith<Intent>(EqMatcher("com.jefferyforbes.flowdebugger.APPLY_STATE")).action } returns
            "com.jefferyforbes.flowdebugger.APPLY_STATE"

        val activity = mockk<Activity>(relaxed = true)
        every { activity.packageName } returns "com.example.integration"
        PlatformDispatcher.attachActivity(activity)

        val dispatchedViaListener = mutableListOf<FlowStep>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatchedViaListener.add(it) }

        val context = createDebuggableContext()
        receiver.onReceive(
            context,
            createMockIntent(
                "com.jefferyforbes.flowdebugger.ACTION",
                mapOf("action" to "state_toggle", "scenario" to "loyalty_active=true")
            )
        )
        receiver.onReceive(
            context,
            createMockIntent(
                "com.jefferyforbes.flowdebugger.ACTION",
                mapOf("action" to "state_toggle", "scenario" to "network=offline")
            )
        )
        receiver.onReceive(
            context,
            createMockIntent(
                "com.jefferyforbes.flowdebugger.SCENARIO",
                mapOf("scenario" to "checkout_empty")
            )
        )

        val sentIntents = mutableListOf<Intent>()
        verify(exactly = 3) { activity.sendBroadcast(capture(sentIntents)) }
        verify(atLeast = 1) {
            constructedWith<Intent>(EqMatcher("com.jefferyforbes.flowdebugger.APPLY_STATE"))
                .putExtra("scenario_id", "checkout_empty")
        }
        verify(atLeast = 1) {
            constructedWith<Intent>(EqMatcher("com.jefferyforbes.flowdebugger.APPLY_STATE"))
                .putExtra("toggle_loyalty_active", true)
        }
        verify(atLeast = 1) {
            constructedWith<Intent>(EqMatcher("com.jefferyforbes.flowdebugger.APPLY_STATE"))
                .putExtra("network", "offline")
        }
        assertThat(dispatchedViaListener).isEmpty()

        // Feeding outbound APPLY_STATE back into receiver must be a no-op (zero self-loop)
        receiver.onReceive(context, sentIntents.last())
        verify(exactly = 3) { activity.sendBroadcast(any()) }
    }

    @Test
    fun `dispatchStep merges controller scenario and toggles with step overrides on outbound intent`() {
        mockkConstructor(Intent::class)

        val activity = mockk<Activity>(relaxed = true)
        every { activity.packageName } returns "com.example.integration"
        PlatformDispatcher.attachActivity(activity)

        val context = createDebuggableContext()
        receiver.onReceive(
            context,
            createMockIntent(
                "com.jefferyforbes.flowdebugger.SCENARIO",
                mapOf(
                    "scenario" to "base_scenario",
                    "state_toggles" to """{"loyalty":false,"vip":true}""",
                    "state_extras" to """{"network":"offline"}"""
                )
            )
        )

        val stepJson =
            """{"name":"Override Step","type":"route","target":"checkout/pay","scenario_id":"step_scenario","state_toggles":{"loyalty":true},"extras":{"network":"online","cart_id":"99"}}"""
        receiver.onReceive(
            context,
            createMockIntent(
                "com.jefferyforbes.flowdebugger.DISPATCH_STEP",
                mapOf("step" to stepJson)
            )
        )

        verify(exactly = 1) {
            constructedWith<Intent>(EqMatcher("com.jefferyforbes.flowdebugger.NAVIGATE_ROUTE"))
                .putExtra("route", "checkout/pay")
        }
        verify(exactly = 1) {
            constructedWith<Intent>(EqMatcher("com.jefferyforbes.flowdebugger.NAVIGATE_ROUTE"))
                .putExtra("scenario_id", "step_scenario")
        }
        verify(exactly = 1) {
            constructedWith<Intent>(EqMatcher("com.jefferyforbes.flowdebugger.NAVIGATE_ROUTE"))
                .putExtra("toggle_loyalty", true)
        }
        verify(exactly = 1) {
            constructedWith<Intent>(EqMatcher("com.jefferyforbes.flowdebugger.NAVIGATE_ROUTE"))
                .putExtra("toggle_vip", true)
        }
        verify(exactly = 1) {
            constructedWith<Intent>(EqMatcher("com.jefferyforbes.flowdebugger.NAVIGATE_ROUTE"))
                .putExtra("network", "online")
        }
        verify(exactly = 1) {
            constructedWith<Intent>(EqMatcher("com.jefferyforbes.flowdebugger.NAVIGATE_ROUTE"))
                .putExtra("cart_id", "99")
        }

        // clear_toggles resets scenario/toggles/extras and emits clean APPLY_STATE without listener events
        val dispatched = mutableListOf<FlowStep>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatched.add(it) }
        receiver.onReceive(
            context,
            createMockIntent(
                "com.jefferyforbes.flowdebugger.ACTION",
                mapOf("action" to "clear_toggles")
            )
        )
        assertThat(FlowDebuggerController.activeScenario.value).isNull()
        assertThat(FlowDebuggerController.stateToggles.value).isEmpty()
        assertThat(FlowDebuggerController.stateExtras.value).isEmpty()
        assertThat(dispatched).isEmpty()
        assertThat(FlowDebuggerBroadcastReceiver.buildStatusJson()).contains("\"activeScenario\":null")
    }

    @Test
    fun `delayed FlowDebugger init does not overwrite inline HOT_RELOAD broadcast received before async load completes`() {
        // Arrange
        FlowDebugger.resetForTesting()
        FlowDebugger.ioDispatcher = testDispatcher
        FlowDebugger.mainDispatcher = testDispatcher
        val testReceiver = FlowDebuggerBroadcastReceiver(
            ioDispatcher = testDispatcher,
            mainDispatcher = testDispatcher
        )

        val application = mockk<Application>(relaxed = true)
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        val assets = mockk<AssetManager>()
        every { application.applicationInfo } returns appInfo
        every { application.packageName } returns "com.example.integration"
        every { application.assets } returns assets
        every { assets.open("flows.json") } answers {
            ByteArrayInputStream(
                """{"app_id":"com.example.integration","flows":[{"id":"bundled_asset_flow","name":"Bundled Asset","steps":[]}]}""".toByteArray()
            )
        }

        // Act
        FlowDebugger.init(application)

        val hotReloadJson = """{"app_id":"com.example.integration","flows":[{"id":"hot_reload_flow","name":"Hot Reload","steps":[]}]}"""
        testReceiver.onReceive(
            application,
            createMockIntent(
                "com.jefferyforbes.flowdebugger.HOT_RELOAD",
                mapOf("manifest" to hotReloadJson)
            )
        )

        testDispatcher.scheduler.advanceUntilIdle()

        // Assert
        assertThat(FlowDebuggerController.hasExplicitHotReload).isTrue()
        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("hot_reload_flow")
    }

    @Test
    fun `mismatched app_id HOT_RELOAD broadcast rolls back without overwriting initialized preset or dispatching steps`() {
        // Arrange
        FlowDebugger.resetForTesting()
        FlowDebugger.ioDispatcher = testDispatcher
        FlowDebugger.mainDispatcher = testDispatcher
        val testReceiver = FlowDebuggerBroadcastReceiver(
            ioDispatcher = testDispatcher,
            mainDispatcher = testDispatcher
        )

        val application = mockk<Application>(relaxed = true)
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        val assets = mockk<AssetManager>()
        every { application.applicationInfo } returns appInfo
        every { application.packageName } returns "com.example.integration"
        every { application.assets } returns assets
        every { assets.open("flows.json") } answers {
            ByteArrayInputStream(
                """{"app_id":"com.example.integration","flows":[{"id":"bundled_asset_flow","name":"Bundled Asset","steps":[]}]}""".toByteArray()
            )
        }

        var dispatchedCount = 0
        FlowDebuggerController.setOnStepDispatchedListener { dispatchedCount++ }

        FlowDebugger.init(application)
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("bundled_asset_flow")

        // Act: send invalid/mismatched app_id inline HOT_RELOAD
        testReceiver.onReceive(
            application,
            createMockIntent(
                "com.jefferyforbes.flowdebugger.HOT_RELOAD",
                mapOf("manifest" to """{"app_id":"com.other.app","flows":[{"id":"hijacked","name":"Hijacked","steps":[]}]}""")
            )
        )
        testDispatcher.scheduler.advanceUntilIdle()

        // Assert rollback: bundled preset remains intact, explicit hot-reload flag stays false, zero dispatches
        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("bundled_asset_flow")
        assertThat(FlowDebuggerController.hasExplicitHotReload).isFalse()
        assertThat(dispatchedCount).isEqualTo(0)
    }

    @Test
    fun `SET_DELAY broadcast enforces boundaryCases without overwriting valid delay`() {
        // Arrange
        val context = createDebuggableContext()
        val boundaryCases = listOf(
            -5 to 3,
            0 to 3,
            1 to 1,
            12 to 12
        )

        for ((delayInput, expectedDelay) in boundaryCases) {
            FlowDebuggerController.resetForTesting()

            // Act
            receiver.onReceive(
                context,
                createMockIntent(
                    "com.jefferyforbes.flowdebugger.SET_DELAY",
                    mapOf("delay" to delayInput)
                )
            )

            // Assert
            assertThat(FlowDebuggerController.delaySeconds.value).isEqualTo(expectedDelay)
        }
    }

    @Test
    fun `delayed FlowDebugger init applies asset manifest when no broadcast overrides it and allows PLAY`() {
        FlowDebugger.resetForTesting()
        FlowDebugger.ioDispatcher = testDispatcher
        FlowDebugger.mainDispatcher = testDispatcher
        val testReceiver = FlowDebuggerBroadcastReceiver(
            ioDispatcher = testDispatcher,
            mainDispatcher = testDispatcher
        )

        val application = mockk<Application>(relaxed = true)
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        val assets = mockk<AssetManager>()
        every { application.applicationInfo } returns appInfo
        every { application.packageName } returns "com.example.integration"
        every { application.assets } returns assets
        every { assets.open("flows.json") } answers {
            ByteArrayInputStream(
                """{"app_id":"com.example.integration","flows":[{"id":"bundled_asset_flow","name":"Bundled Asset","steps":[{"name":"Home Step","type":"route","target":"home/main"}]}]}""".toByteArray()
            )
        }

        val dispatched = mutableListOf<FlowStep>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatched.add(it) }

        FlowDebugger.init(application)
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("bundled_asset_flow")

        testReceiver.onReceive(
            application,
            createMockIntent(
                "com.jefferyforbes.flowdebugger.ACTION",
                mapOf("action" to "play", "preset" to "bundled_asset_flow")
            )
        )
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(dispatched.map { it.target }).containsExactly("home/main")
    }

    @Test
    fun `FlowDebugger resetForTesting before HOT_RELOAD cancels pending asset load without resurrecting stale manifest`() {
        FlowDebugger.resetForTesting()
        FlowDebugger.ioDispatcher = testDispatcher
        FlowDebugger.mainDispatcher = testDispatcher
        val testReceiver = FlowDebuggerBroadcastReceiver(
            ioDispatcher = testDispatcher,
            mainDispatcher = testDispatcher
        )

        val application = mockk<Application>(relaxed = true)
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        val assets = mockk<AssetManager>()
        every { application.applicationInfo } returns appInfo
        every { application.packageName } returns "com.example.integration"
        every { application.assets } returns assets
        every { assets.open("flows.json") } answers {
            ByteArrayInputStream(
                """{"app_id":"com.example.integration","flows":[{"id":"stale_asset_flow","name":"Stale Asset","steps":[]}]}""".toByteArray()
            )
        }

        FlowDebugger.init(application)
        FlowDebugger.resetForTesting()
        FlowDebugger.isInitialized = true

        val hotReloadJson = """{"app_id":"com.example.integration","flows":[{"id":"hot_reload_flow","name":"Hot Reload","steps":[]}]}"""
        testReceiver.onReceive(
            application,
            createMockIntent(
                "com.jefferyforbes.flowdebugger.HOT_RELOAD",
                mapOf("manifest" to hotReloadJson)
            )
        )

        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("hot_reload_flow")
    }

    @Test
    fun `manifest updates and preset loads during playback clear keepScreenOn and emit state update only when scenario active`() {
        FlowDebuggerController.resetForTesting()
        FlowDebuggerController.playbackDispatcherOverride = testDispatcher
        mockkObject(PlatformDispatcher)
        every { PlatformDispatcher.setKeepScreenOn(any()) } answers { callOriginal() }
        every { PlatformDispatcher.dispatchStep(any()) } just Runs

        val steps = listOf(
            FlowStep(name = "Step 0", type = StepType.ROUTE, target = "screen/0", delaySec = 1),
            FlowStep(name = "Step 1", type = StepType.ROUTE, target = "screen/1", delaySec = 1)
        )
        val playingPreset = FlowDefinition(id = "playing", name = "Playing", steps = steps)
        val nextPreset = FlowDefinition(
            id = "next",
            name = "Next",
            steps = listOf(FlowStep(name = "Next 0", type = StepType.ROUTE, target = "next/0"))
        )
        val nextManifest = FlowManifest(version = 1, flows = listOf(nextPreset))

        // 1. applyManifest while PLAYING and activeScenario != null
        FlowDebuggerController.loadPreset(playingPreset, autoExecuteFirstStep = false)
        FlowDebuggerController.updateScenarioState(
            scenarioId = "active_promo",
            toggles = mapOf("flag" to true),
            extras = mapOf("tier" to "silver")
        )
        FlowDebuggerController.play()
        testDispatcher.scheduler.runCurrent()
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()

        FlowDebuggerController.applyManifest(nextManifest)
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
        assertThat(FlowDebuggerController.playbackState.value).isEqualTo(PlaybackState.IDLE)
        verify(exactly = 1) {
            PlatformDispatcher.dispatchStep(
                match {
                    it.name == "state_update" &&
                        it.scenarioId == null &&
                        it.stateToggles.isEmpty() &&
                        it.extras.isEmpty()
                }
            )
        }
        testDispatcher.scheduler.advanceTimeBy(5_000L)
        testDispatcher.scheduler.runCurrent()
        verify(exactly = 0) { PlatformDispatcher.dispatchStep(match { it.name == "Step 1" }) }

        // 2. applyInitialManifestIfUnmodified while PLAYING and activeScenario != null
        FlowDebuggerController.resetForTesting()
        FlowDebuggerController.playbackDispatcherOverride = testDispatcher
        val epoch = FlowDebuggerController.snapshotManifestEpoch()
        FlowDebuggerController.updateScenarioState(scenarioId = "boot_scenario")
        val initialManifest = FlowManifest(version = 1, flows = listOf(playingPreset))
        assertThat(FlowDebuggerController.applyInitialManifestIfUnmodified(initialManifest, epoch)).isTrue()
        verify(exactly = 2) {
            PlatformDispatcher.dispatchStep(
                match {
                    it.name == "state_update" &&
                        it.scenarioId == null &&
                        it.stateToggles.isEmpty() &&
                        it.extras.isEmpty()
                }
            )
        }

        // 3. applyManifest without scenario state must not broadcast state_update
        FlowDebuggerController.applyManifest(nextManifest)
        verify(exactly = 2) {
            PlatformDispatcher.dispatchStep(match { it.name == "state_update" && it.scenarioId == null })
        }

        // 4. loadPreset while PLAYING stops loop and disables keepScreenOn
        FlowDebuggerController.loadPreset(playingPreset, autoExecuteFirstStep = false)
        FlowDebuggerController.play()
        testDispatcher.scheduler.runCurrent()
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()

        FlowDebuggerController.loadPreset(nextPreset, autoExecuteFirstStep = false)
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
        assertThat(FlowDebuggerController.playbackState.value).isEqualTo(PlaybackState.IDLE)
        testDispatcher.scheduler.advanceTimeBy(5_000L)
        testDispatcher.scheduler.runCurrent()
        verify(exactly = 0) { PlatformDispatcher.dispatchStep(match { it.name == "Step 1" }) }
    }

    @Test
    fun `pause stop and jumpToStep during playback release keepScreenOn and jump dispatches target step`() {
        FlowDebuggerController.resetForTesting()
        FlowDebuggerController.playbackDispatcherOverride = testDispatcher
        mockkObject(PlatformDispatcher)
        every { PlatformDispatcher.setKeepScreenOn(any()) } answers { callOriginal() }
        every { PlatformDispatcher.dispatchStep(any()) } just Runs

        val preset = FlowDefinition(
            id = "playback_controls",
            name = "Playback Controls",
            steps = listOf(
                FlowStep(name = "Step 0", type = StepType.ROUTE, target = "screen/0", delaySec = 1),
                FlowStep(name = "Step 1", type = StepType.ROUTE, target = "screen/1", delaySec = 1)
            )
        )

        // 1. pause() while PLAYING drops keepScreenOn
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)
        FlowDebuggerController.play()
        testDispatcher.scheduler.runCurrent()
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()
        FlowDebuggerController.pause()
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
        assertThat(FlowDebuggerController.playbackState.value).isEqualTo(PlaybackState.PAUSED)

        // 2. stop() while PLAYING drops keepScreenOn
        FlowDebuggerController.play()
        testDispatcher.scheduler.runCurrent()
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()
        FlowDebuggerController.stop()
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
        assertThat(FlowDebuggerController.playbackState.value).isEqualTo(PlaybackState.IDLE)

        // 3. jumpToStep(1) while PLAYING drops keepScreenOn and dispatches Step 1
        FlowDebuggerController.play()
        testDispatcher.scheduler.runCurrent()
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()
        FlowDebuggerController.jumpToStep(1)
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
        assertThat(FlowDebuggerController.playbackState.value).isEqualTo(PlaybackState.PAUSED)
        verify(exactly = 1) { PlatformDispatcher.dispatchStep(match { it.name == "Step 1" }) }
    }

    @Test
    fun `dispatchActivityStep validates Activity subclass, resolved package, and falls back to activeScenario`() {
        class ValidTargetActivity : Activity()

        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.clearActivityForTesting()
        val pm = mockk<PackageManager>()
        val hostActivity = mockk<Activity>(relaxed = true)
        every { hostActivity.classLoader } returns ValidTargetActivity::class.java.classLoader
        every { hostActivity.packageName } returns "com.example.host"
        every { hostActivity.packageManager } returns pm
        every { hostActivity.isFinishing } returns false
        every { hostActivity.isDestroyed } returns false
        PlatformDispatcher.attachActivity(hostActivity)
        FlowDebuggerController.updateScenarioState(scenarioId = "fallback_sc")

        val builtIntent = mockk<Intent>(relaxed = true)
        val samePkgComponent = mockk<ComponentName> { every { packageName } returns "com.example.host" }
        val otherPkgComponent = mockk<ComponentName> { every { packageName } returns "com.evil.other" }
        PlatformDispatcher.activityIntentFactory = { _, _ -> builtIntent }
        every { builtIntent.resolveActivity(pm) } returns samePkgComponent

        PlatformDispatcher.dispatchStep(FlowStep("Go", StepType.ACTIVITY, ValidTargetActivity::class.java.name))
        verify(exactly = 1) { builtIntent.setPackage("com.example.host") }
        verify(exactly = 1) { builtIntent.putExtra("scenario_id", "fallback_sc") }
        verify(exactly = 1) { hostActivity.startActivity(builtIntent) }
        assertThat(FlowDebuggerController.lastError.value).isNull()

        every { builtIntent.resolveActivity(pm) } returns otherPkgComponent
        for (target in listOf(ValidTargetActivity::class.java.name, "java.lang.String", "com.example.Missing")) {
            FlowDebuggerController.clearError()
            PlatformDispatcher.dispatchStep(FlowStep("Bad", StepType.ACTIVITY, target))
            assertThat(FlowDebuggerController.lastError.value).isNotNull()
        }
        every { hostActivity.packageManager } returns null
        FlowDebuggerController.clearError()
        PlatformDispatcher.dispatchStep(FlowStep("NullPm", StepType.ACTIVITY, ValidTargetActivity::class.java.name))
        assertThat(FlowDebuggerController.lastError.value).contains("resolved to package 'null'")

        every { hostActivity.classLoader } returns null
        every { hostActivity.packageManager } returns pm
        every { builtIntent.resolveActivity(pm) } returns samePkgComponent
        PlatformDispatcher.dispatchStep(FlowStep("NullCl", StepType.ACTIVITY, "android.app.Activity"))
        verify(exactly = 2) { hostActivity.startActivity(any()) }
    }

    @Test
    fun `dispatchStep errors, ScreenOnDelegate defaults, and controller auditLayout JSON branches work cleanly`() {
        val delegate = object : PlatformDispatcher.ScreenOnDelegate {
            override fun setKeepScreenOn(activity: Activity, enabled: Boolean) = Unit
        }
        val activity = mockk<Activity>(relaxed = true).apply {
            every { packageName } returns "com.example.host"
            every { isFinishing } returns false
            every { isDestroyed } returns false
        }
        delegate.disableAll()
        delegate.removeActivity(activity)
        delegate.clear()
        PlatformDispatcher.screenOnDelegate = delegate
        PlatformDispatcher.attachActivity(activity)
        FlowDebuggerController.updateScenarioState(scenarioId = "dl_sc")
        mockkConstructor(Intent::class)
        every { anyConstructed<Intent>().setPackage(any()) } returns mockk(relaxed = true)
        every { anyConstructed<Intent>().resolveActivity(any()) } returns null
        every { anyConstructed<Intent>().putExtra(any<String>(), any<String>()) } returns mockk(relaxed = true)
        PlatformDispatcher.dispatchStep(FlowStep("DL_OK", StepType.DEEPLINK, "app://ok"))
        verify(exactly = 1) { anyConstructed<Intent>().setPackage("com.example.host") }
        verify(exactly = 1) { activity.startActivity(any()) }
        verify(exactly = 1) { anyConstructed<Intent>().putExtra("scenario_id", "dl_sc") }

        FlowDebuggerController.clearError()
        PlatformDispatcher.dispatchStep(FlowStep("DL_UNSAFE", StepType.DEEPLINK, "file:///etc/hosts"))
        assertThat(FlowDebuggerController.lastError.value).contains("Blocked unsafe deeplink scheme")

        for (unsafeTarget in listOf("data:text/html,<script>1</script>", "android-app://com.other/path", "   ")) {
            FlowDebuggerController.clearError()
            PlatformDispatcher.dispatchStep(FlowStep("DL_BLOCKED", StepType.DEEPLINK, unsafeTarget))
            assertThat(FlowDebuggerController.lastError.value).isNotNull()
        }

        val evilComponent = mockk<ComponentName> { every { packageName } returns "com.evil.other" }
        every { anyConstructed<Intent>().resolveActivity(any()) } returns evilComponent
        FlowDebuggerController.clearError()
        PlatformDispatcher.dispatchStep(FlowStep("DL_CROSS_PKG", StepType.DEEPLINK, "app://ok"))
        assertThat(FlowDebuggerController.lastError.value).contains("resolved to package 'com.evil.other'")
        every { anyConstructed<Intent>().resolveActivity(any()) } returns null
        every { activity.startActivity(any()) } throws RuntimeException()
        every { activity.sendBroadcast(any()) } throws IllegalStateException("bcast fail")

        PlatformDispatcher.dispatchStep(FlowStep("DL", StepType.DEEPLINK, "app://test"))
        assertThat(FlowDebuggerController.lastError.value).contains("RuntimeException")
        PlatformDispatcher.dispatchStep(FlowStep("BC", StepType.BROADCAST, "com.example.BCAST"))
        assertThat(FlowDebuggerController.lastError.value).contains("bcast fail")

        mockkObject(PlatformDispatcher)
        every { PlatformDispatcher.auditLayout(any()) } returnsMany listOf(
            """{"activity":"Main","density":2.0,"screen_width_dp":400,"screen_height_dp":800,"touch_target_violations_count":0,"total_interactive_elements":1,"total_views_inspected":1}""",
            """{"activity":"","density":2.0,"screen_width_dp":400,"screen_height_dp":800,"touch_target_violations_count":0,"total_interactive_elements":0,"total_views_inspected":0}""",
            """{"status":"stubbed"}""",
            """{"error":"boom"}""",
            "{bad json"
        )
        FlowDebuggerController.auditLayout(48)
        assertThat(FlowDebuggerController.lastAuditReport.value?.activityName).isEqualTo("Main")
        FlowDebuggerController.auditLayout(48)
        FlowDebuggerController.auditLayout(48)
        assertThat(FlowDebuggerController.lastError.value).contains("not yet supported")
        FlowDebuggerController.auditLayout(48)
        assertThat(FlowDebuggerController.lastError.value).contains("boom")
        FlowDebuggerController.clearError()
        FlowDebuggerController.auditLayout(48)
        assertThat(FlowDebuggerController.lastError.value).isNull()

        unmockkAll()
        FlowDebuggerController.resetForTesting()
        mockkObject(PlatformDispatcher)
        every { PlatformDispatcher.setKeepScreenOn(any()) } answers { callOriginal() }
        every { PlatformDispatcher.dispatchStep(any()) } just Runs
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
        FlowDebuggerController.open()
        FlowDebuggerController.open()
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()
        verify(exactly = 1) { PlatformDispatcher.setKeepScreenOn(true) }
        FlowDebuggerController.close()
        FlowDebuggerController.close()
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
        verify(exactly = 1) { PlatformDispatcher.setKeepScreenOn(false) }
        FlowDebuggerController.loadPreset(
            FlowDefinition("p_tog", "PT", steps = listOf(FlowStep("S", StepType.ROUTE, "r", delaySec = 2))),
            autoExecuteFirstStep = false
        )
        FlowDebuggerController.play()
        FlowDebuggerController.toggle()
        verify(exactly = 2) { PlatformDispatcher.setKeepScreenOn(true) }
        FlowDebuggerController.resetForTesting()
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()

        every { PlatformDispatcher.dispatchStep(any()) } throws IllegalStateException("dispatch boom")
        FlowDebuggerController.clearScenarioState()
        assertThat(FlowDebuggerController.lastError.value).contains("dispatch boom")
    }

    @Test
    fun `keeps screen-on state accurate across manifest loads, toggle, pause, playback completion, and intent factories`() {
        var disableAllCalls = 0
        val delegate = object : PlatformDispatcher.ScreenOnDelegate {
            override fun setKeepScreenOn(activity: Activity, enabled: Boolean) = Unit
            override fun disableAll() {
                disableAllCalls++
            }
        }
        val activity = mockk<Activity>(relaxed = true).apply {
            every { packageName } returns "com.example.host"
            every { isFinishing } returns false
            every { isDestroyed } returns false
        }
        PlatformDispatcher.screenOnDelegate = delegate
        assertThat(PlatformDispatcher.screenOnDelegate).isSameAs(delegate)
        assertThat(PlatformDispatcher.activityIntentFactory(activity, Activity::class.java)).isNotNull()

        PlatformDispatcher.attachActivity(activity)
        assertThat(FlowDebuggerController.loadManifestJson("""{"flows":[{"id":"e","name":"E","steps":[]}]}""")).isTrue()
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
        assertThat(disableAllCalls).isEqualTo(0)

        FlowDebuggerController.open()
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()
        FlowDebuggerController.pause()
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()
        assertThat(disableAllCalls).isEqualTo(0)
        FlowDebuggerController.close()
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()

        FlowDebuggerController.toggle()
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()
        FlowDebuggerController.toggle()
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()

        val oneStepPreset = FlowDefinition(
            id = "one_step",
            name = "One Step",
            steps = listOf(FlowStep("Only", StepType.ROUTE, "route_only", delaySec = 1))
        )
        FlowDebuggerController.loadPreset(oneStepPreset, autoExecuteFirstStep = false)
        val disableBeforeComplete = disableAllCalls
        FlowDebuggerController.play()
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()
        testDispatcher.scheduler.advanceTimeBy(1_500L)
        testDispatcher.scheduler.runCurrent()
        assertThat(FlowDebuggerController.playbackState.value).isEqualTo(PlaybackState.COMPLETED)
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
        assertThat(disableAllCalls).isGreaterThan(disableBeforeComplete)

        mockkObject(PlatformDispatcher)
        every { PlatformDispatcher.dispatchStep(any()) } throws RuntimeException("boom")
        FlowDebuggerController.updateScenarioState(scenarioId = "sc_err")
        FlowDebuggerController.clearError()
        FlowDebuggerController.loadManifestJson("""{"flows":[{"id":"e2","name":"E2","steps":[]}]}""")
        assertThat(FlowDebuggerController.lastError.value).isEqualTo("boom")
        unmockkAll()

        PlatformDispatcher.clearActivityForTesting()
        assertThat(FlowDebuggerController.auditLayout()).isEqualTo("""{"error": "No active activity"}""")
        assertThat(PlatformDispatcher.activityIntentFactory(activity, Activity::class.java)).isNotNull()
    }

    @Test
    fun `keeps screen-on state synchronized with engagement under concurrent transitions`() {
        val lastDelegateState = AtomicReference<Boolean?>(null)
        PlatformDispatcher.screenOnDelegate = object : PlatformDispatcher.ScreenOnDelegate {
            override fun setKeepScreenOn(activity: Activity, enabled: Boolean) {
                Thread.yield()
                lastDelegateState.set(enabled)
            }

            override fun disableAll() {
                Thread.yield()
                lastDelegateState.set(false)
            }
        }
        val activity = mockk<Activity>(relaxed = true).apply {
            every { isFinishing } returns false
            every { isDestroyed } returns false
        }
        PlatformDispatcher.attachActivity(activity)
        val preset = FlowDefinition(
            id = "concurrent_keep_screen",
            name = "Concurrent Keep Screen",
            steps = listOf(FlowStep("Step 1", StepType.ROUTE, "r1", delaySec = 1))
        )
        val executor = Executors.newFixedThreadPool(4)
        try {
            FlowDebuggerController.playbackDispatcherOverride = Dispatchers.Default
            FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)
            repeat(100) { iter ->
                val barrier = CyclicBarrier(4)
                val f1 = executor.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    FlowDebuggerController.open()
                }
                val f2 = executor.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    FlowDebuggerController.close()
                }
                val f3 = executor.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    FlowDebuggerController.toggle()
                }
                val f4 = executor.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    if (iter % 2 == 0) FlowDebuggerController.play() else FlowDebuggerController.stop()
                }
                f1.get(5, TimeUnit.SECONDS)
                f2.get(5, TimeUnit.SECONDS)
                f3.get(5, TimeUnit.SECONDS)
                f4.get(5, TimeUnit.SECONDS)
                assertThat(PlatformDispatcher.isKeepScreenOn).isEqualTo(FlowDebuggerController.isEngaged.value)
                assertThat(lastDelegateState.get()).isEqualTo(FlowDebuggerController.isEngaged.value)
            }
        } finally {
            executor.shutdownNow()
            FlowDebuggerController.resetForTesting()
            PlatformDispatcher.clearActivityForTesting()
        }
    }
}
