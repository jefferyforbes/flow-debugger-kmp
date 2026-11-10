package com.jefferyforbes.flowdebugger

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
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
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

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
        FlowDebugger.isInitialized = true
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.clearActivityForTesting()
    }

    @After
    fun tearDown() {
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
}
