package com.jefferyforbes.flowdebugger

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Looper
import android.os.Process
import android.util.Log
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.receiver.FlowDebuggerBroadcastReceiver
import com.jefferyforbes.flowdebugger.receiver.toWireName
import com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks
import kotlinx.serialization.json.Json
import io.mockk.Ordering
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class FlowDebuggerBroadcastReceiverTest {

    private val testDispatcher = StandardTestDispatcher()
    private val receiver = FlowDebuggerBroadcastReceiver()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        FlowDebugger.isInitialized = true
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.clearActivityForTesting()
        mockkObject(FlowDebuggerController)
    }

    @After
    fun tearDown() {
        unmockkAll()
        FlowDebugger.resetForTesting()
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.clearActivityForTesting()
        Dispatchers.resetMain()
    }

    @Test
    fun `ignores broadcast when application is not debuggable`() {
        FlowDebugger.isEnabledInRelease = false
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = 0 // not debuggable
        }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.TOGGLE"

        receiver.onReceive(context, intent)

        verify(exactly = 0) { FlowDebuggerController.toggle() }
    }

    @Test
    fun `accepts broadcast when application is not debuggable but isEnabledInRelease is true`() {
        FlowDebugger.isEnabledInRelease = true
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = 0 // not debuggable
        }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.TOGGLE"

        receiver.onReceive(context, intent)

        verify(exactly = 1) { FlowDebuggerController.toggle() }
    }

    @Test
    fun `ignores broadcast when FlowDebugger is not initialized`() {
        FlowDebugger.isInitialized = false
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.TOGGLE"

        receiver.onReceive(context, intent)

        verify(exactly = 0) { FlowDebuggerController.toggle() }
    }

    @Test
    fun `handles toggle broadcast when application is debuggable`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.TOGGLE"

        receiver.onReceive(context, intent)

        verify(exactly = 1) { FlowDebuggerController.toggle() }
    }

    @Test
    fun `handles layout bounds broadcasts`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        val intentOn = mockk<Intent>()
        every { intentOn.action } returns "com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_ON"
        receiver.onReceive(context, intentOn)
        verify(exactly = 1) { FlowDebuggerController.setLayoutBoundsEnabled(true) }

        val intentOff = mockk<Intent>()
        every { intentOff.action } returns "com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_OFF"
        receiver.onReceive(context, intentOff)
        verify(exactly = 1) { FlowDebuggerController.setLayoutBoundsEnabled(false) }
    }

    @Test
    fun `TOUCH_BOUNDS_ON broadcast updates touch target overlay threshold from min_touch_target extra`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_ON"
        every { intent.getIntExtra("min_touch_target", -1) } returns 56
        every { intent.getIntExtra("target_dp", -1) } returns -1
        every { intent.getStringExtra("platform") } returns null
        every { intent.getStringExtra("target_platform") } returns null

        receiver.onReceive(context, intent)

        verify(exactly = 1) { FlowDebuggerController.setTouchTargetOverlayEnabled(true, 56) }
    }

    @Test
    fun `TOUCH_BOUNDS_ON broadcast resolves platform extra to touch threshold`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_ON"
        every { intent.getIntExtra("min_touch_target", -1) } returns -1
        every { intent.getIntExtra("target_dp", -1) } returns -1
        every { intent.getStringExtra("platform") } returns "ios"

        receiver.onReceive(context, intent)

        verify(exactly = 1) { FlowDebuggerController.setTouchTargetOverlayEnabled(true, 44) }
    }

    @Test
    fun `composite ACTION with touch_bounds_on action updates touch target overlay threshold`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.ACTION"
        every { intent.getStringExtra("action") } returns "touch_bounds_on"
        every { intent.getStringExtra("sub_action") } returns null
        every { intent.getStringExtra("command") } returns null
        every { intent.getStringExtra("preset") } returns null
        every { intent.getIntExtra("min_touch_target", -1) } returns 52
        every { intent.getIntExtra("target_dp", -1) } returns -1
        every { intent.getStringExtra("platform") } returns null
        every { intent.getStringExtra("target_platform") } returns null
        every { intent.hasExtra("min_touch_target") } returns true
        every { intent.hasExtra("target_dp") } returns false
        every { intent.hasExtra("platform") } returns false
        every { intent.hasExtra("touch_bounds") } returns false
        every { intent.hasExtra("layout_bounds") } returns false
        every { intent.getIntExtra("delay", -1) } returns -1

        receiver.onReceive(context, intent)

        verify(exactly = 1) { FlowDebuggerController.setTouchTargetOverlayEnabled(true, 52) }
    }

    @Test
    fun `hot reload rejects paths outside data local tmp and sibling prefix directories`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        // Path traversal attack targeting /etc/hosts or arbitrary private app paths
        val maliciousIntent = mockk<Intent>()
        every { maliciousIntent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
        every { maliciousIntent.getStringExtra("file") } returns "/etc/hosts"

        receiver.onReceive(context, maliciousIntent)

        verify(exactly = 0) { FlowDebuggerController.loadManifestJson(any()) }

        // Direct unit verification of CWE-22 sibling directory prefix check
        val tempRoot = Files.createTempDirectory("flow_debugger_test").toFile()
        try {
            val allowedDir = File(tempRoot, "tmp").apply { mkdirs() }
            val siblingEvilDir = File(tempRoot, "tmp_evil").apply { mkdirs() }
            val validFile = File(allowedDir, "flows.json")
            val siblingEvilFile = File(siblingEvilDir, "flows.json")
            val traversalFile = File(allowedDir, "../tmp_evil/flows.json")

            assertThat(
                FlowDebuggerBroadcastReceiver.isPathWithinAllowedDirectory(validFile, allowedDir)
            ).isTrue()
            assertThat(
                FlowDebuggerBroadcastReceiver.isPathWithinAllowedDirectory(siblingEvilFile, allowedDir)
            ).isFalse()
            assertThat(
                FlowDebuggerBroadcastReceiver.isPathWithinAllowedDirectory(traversalFile, allowedDir)
            ).isFalse()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `handles set delay broadcast`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.SET_DELAY"
        every { intent.getIntExtra("delay", -1) } returns 5

        receiver.onReceive(context, intent)

        verify(exactly = 1) { FlowDebuggerController.setDelaySeconds(5) }
    }

    @Test
    fun `platform dispatcher updates active screen and sends broadcast on route step`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()

        val activity = mockk<Activity>(relaxed = true)
        every { activity.packageName } returns "com.example.host"
        PlatformDispatcher.attachActivity(activity)

        val step = FlowStep(
            name = "Checkout Payment",
            type = StepType.ROUTE,
            target = "checkout/payment",
            scenarioId = "promo_applied",
            stateToggles = mapOf("loyalty_active" to true),
            extras = mapOf("basket_id" to "42")
        )

        FlowDebuggerController.loadPreset(
            FlowDefinition(
                id = "checkout",
                name = "Checkout",
                steps = listOf(step)
            )
        )

        assertThat(FlowDebuggerController.activeScreenName.value).isEqualTo("checkout/payment")
        val intentSlot = slot<Intent>()
        verify(exactly = 1) { activity.sendBroadcast(capture(intentSlot)) }
    }

    @Test
    fun `lifecycle callbacks update activeScreenName across multi-activity transitions while preserving single-activity routes`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebuggerLifecycleCallbacks.lastResumedActivityClass = null

        class FirstHostActivity : Activity()
        class SecondHostActivity : Activity()

        val callbacks = FlowDebuggerLifecycleCallbacks()
        val firstActivity = mockk<FirstHostActivity>(relaxed = true)
        val secondActivity = mockk<SecondHostActivity>(relaxed = true)

        // 1. FirstHostActivity resumes -> activeScreenName becomes "FirstHostActivity"
        callbacks.onActivityResumed(firstActivity)
        assertThat(FlowDebuggerController.activeScreenName.value).isEqualTo("FirstHostActivity")

        // 2. Single-Activity route step updates activeScreenName -> re-resuming FirstHostActivity preserves route
        FlowDebuggerController.updateActiveScreen("checkout/payment")
        callbacks.onActivityResumed(firstActivity)
        assertThat(FlowDebuggerController.activeScreenName.value).isEqualTo("checkout/payment")

        // 3. Transitioning to SecondHostActivity updates activeScreenName to "SecondHostActivity"
        callbacks.onActivityResumed(secondActivity)
        assertThat(FlowDebuggerController.activeScreenName.value).isEqualTo("SecondHostActivity")
    }

    @Test
    fun `ACTION broadcast loads preset before executing action`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        val testPreset = FlowDefinition(
            id = "checkout_flow",
            name = "Checkout Flow",
            steps = listOf(FlowStep(name = "Step 1", type = StepType.ROUTE))
        )
        every { FlowDebuggerController.allPresets } returns MutableStateFlow(listOf(testPreset))
        every { FlowDebuggerController.loadPreset(any(), any()) } returns Unit
        every { FlowDebuggerController.play() } returns Unit

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.ACTION"
        every { intent.getStringExtra("action") } returns "play"
        every { intent.getStringExtra("preset") } returns "checkout_flow"
        every { intent.hasExtra("touch_bounds") } returns false
        every { intent.hasExtra("layout_bounds") } returns false
        every { intent.getIntExtra("delay", -1) } returns -1

        receiver.onReceive(context, intent)

        verify(ordering = Ordering.ORDERED) {
            FlowDebuggerController.loadPreset(match { it.id == "checkout_flow" }, false)
            FlowDebuggerController.play()
        }
    }

    @Test
    fun `handles standalone play, pause, and stop broadcasts and rejects unknown prefixes`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo
        every { FlowDebuggerController.play() } returns Unit
        every { FlowDebuggerController.pause() } returns Unit
        every { FlowDebuggerController.stop() } returns Unit

        val playIntent = mockk<Intent>()
        every { playIntent.action } returns "com.jefferyforbes.flowdebugger.PLAY"
        receiver.onReceive(context, playIntent)
        verify(exactly = 1) { FlowDebuggerController.play() }

        val pauseIntent = mockk<Intent>()
        every { pauseIntent.action } returns "com.jefferyforbes.flowdebugger.PAUSE"
        receiver.onReceive(context, pauseIntent)
        verify(exactly = 1) { FlowDebuggerController.pause() }

        val stopIntent = mockk<Intent>()
        every { stopIntent.action } returns "com.jefferyforbes.flowdebugger.STOP"
        receiver.onReceive(context, stopIntent)
        verify(exactly = 1) { FlowDebuggerController.stop() }

        val unknownPrefixIntent = mockk<Intent>()
        every { unknownPrefixIntent.action } returns "com.example.other.PLAY"
        receiver.onReceive(context, unknownPrefixIntent)
        verify(exactly = 1) { FlowDebuggerController.play() }
    }

    @Test
    fun `ACTION broadcast reports error and does not play when preset ID is unknown`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        val testPreset = FlowDefinition(
            id = "checkout_flow",
            name = "Checkout Flow",
            steps = listOf(FlowStep(name = "Step 1", type = StepType.ROUTE))
        )
        every { FlowDebuggerController.allPresets } returns MutableStateFlow(listOf(testPreset))
        every { FlowDebuggerController.reportError(any()) } returns Unit
        every { FlowDebuggerController.play() } returns Unit

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.ACTION"
        every { intent.getStringExtra("action") } returns "play"
        every { intent.getStringExtra("preset") } returns "missing_preset"
        every { intent.hasExtra("touch_bounds") } returns false
        every { intent.hasExtra("layout_bounds") } returns false
        every { intent.getIntExtra("delay", -1) } returns -1

        receiver.onReceive(context, intent)

        verify(exactly = 1) { FlowDebuggerController.reportError("Preset 'missing_preset' not found") }
        verify(exactly = 0) { FlowDebuggerController.loadPreset(any(), any()) }
        verify(exactly = 0) { FlowDebuggerController.play() }
    }

    @Test
    fun `handles action aliases in ACTION broadcast with whitespace trimming`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo
        every { FlowDebuggerController.stepNext() } returns Unit
        every { FlowDebuggerController.stepPrevious() } returns Unit
        every { FlowDebuggerController.pause() } returns Unit
        every { FlowDebuggerController.stop() } returns Unit
        every { FlowDebuggerController.open() } returns Unit
        every { FlowDebuggerController.close() } returns Unit
        every { FlowDebuggerController.play() } returns Unit

        fun sendAction(actionStr: String) {
            val intent = mockk<Intent>()
            every { intent.action } returns "com.jefferyforbes.flowdebugger.ACTION"
            every { intent.getStringExtra("action") } returns actionStr
            every { intent.getStringExtra("preset") } returns null
            every { intent.hasExtra("touch_bounds") } returns false
            every { intent.hasExtra("layout_bounds") } returns false
            every { intent.getIntExtra("delay", -1) } returns -1
            receiver.onReceive(context, intent)
        }

        sendAction("step_next")
        sendAction("next")
        sendAction("  step_next  ")
        verify(exactly = 3) { FlowDebuggerController.stepNext() }

        sendAction("step_prev")
        sendAction("prev")
        sendAction("  step_prev  ")
        verify(exactly = 3) { FlowDebuggerController.stepPrevious() }

        sendAction("pause")
        sendAction("  pause  ")
        verify(exactly = 2) { FlowDebuggerController.pause() }

        sendAction("stop")
        sendAction("  stop  ")
        verify(exactly = 2) { FlowDebuggerController.stop() }

        sendAction("open_drawer")
        sendAction("open")
        sendAction("  open_drawer  ")
        verify(exactly = 3) { FlowDebuggerController.open() }

        sendAction("close_drawer")
        sendAction("close")
        sendAction("  close_drawer  ")
        verify(exactly = 3) { FlowDebuggerController.close() }

        sendAction("  play  ")
        verify(exactly = 1) { FlowDebuggerController.play() }
    }

    @Test
    fun `atomic 1-step preset does not double-dispatch step 0 on action play`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()

        val dispatchedSteps = mutableListOf<FlowStep>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatchedSteps.add(it) }

        val singleStepPreset = FlowDefinition(
            id = "single_step",
            name = "Single Step Flow",
            steps = listOf(FlowStep(name = "Step 0", type = StepType.ROUTE, target = "home"))
        )
        FlowDebuggerController.loadManifestJson(
            """
            {
              "flows": [
                {
                  "id": "single_step",
                  "name": "Single Step Flow",
                  "steps": [{"name": "Step 0", "type": "route", "target": "home"}]
                }
              ]
            }
            """.trimIndent()
        )

        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.ACTION"
        every { intent.getStringExtra("action") } returns "play"
        every { intent.getStringExtra("preset") } returns "single_step"
        every { intent.hasExtra("touch_bounds") } returns false
        every { intent.hasExtra("layout_bounds") } returns false
        every { intent.getIntExtra("delay", -1) } returns -1

        receiver.onReceive(context, intent)
        testDispatcher.scheduler.advanceUntilIdle()

        assertThat(dispatchedSteps).hasSize(1)
        assertThat(dispatchedSteps[0].name).isEqualTo("Step 0")
    }

    @Test
    fun `HOT_RELOAD broadcast loads manifest directly from manifest or json extra without disk read`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        mockkObject(FlowDebuggerController)
        every { FlowDebuggerController.loadManifestJson(any(), any()) } returns true

        val directJson = """{"flows":[{"id":"direct_flow","name":"Direct","steps":[]}]}"""
        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
        every { intent.getStringExtra("manifest") } returns directJson
        every { intent.getStringExtra("json") } returns null
        every { intent.getStringExtra("file") } returns null

        receiver.onReceive(context, intent)

        verify(exactly = 1) { FlowDebuggerController.loadManifestJson(directJson, validateAppId = true) }
    }

    @Test
    fun `ACTION broadcast loads manifest directly from json extra before applying actions`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        mockkObject(FlowDebuggerController)
        every { FlowDebuggerController.loadManifestJson(any(), any()) } returns true
        every { FlowDebuggerController.allPresets } returns MutableStateFlow(emptyList())
        every { FlowDebuggerController.toggle() } returns Unit

        val directJson = """{"flows":[{"id":"action_flow","name":"Action Flow","steps":[]}]}"""
        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.ACTION"
        every { intent.getStringExtra("manifest") } returns null
        every { intent.getStringExtra("json") } returns directJson
        every { intent.getStringExtra("action") } returns "toggle"
        every { intent.getStringExtra("preset") } returns null
        every { intent.hasExtra("touch_bounds") } returns false
        every { intent.hasExtra("layout_bounds") } returns false
        every { intent.getIntExtra("delay", -1) } returns -1

        receiver.onReceive(context, intent)

        verify(ordering = Ordering.ORDERED) {
            FlowDebuggerController.loadManifestJson(directJson, validateAppId = true)
            FlowDebuggerController.toggle()
        }
    }

    @Test
    fun `STATUS broadcast builds and formats status JSON from controller state`() {
        val statusJson = FlowDebuggerBroadcastReceiver.buildStatusJson()
        assertThat(statusJson).contains("\"isOpen\":")
        assertThat(statusJson).contains("\"playbackState\":")
        assertThat(statusJson).contains("\"activePreset\":")
        assertThat(statusJson).contains("\"delaySeconds\":")
        assertThat(statusJson).contains("\"isKeepScreenOn\":false")
        assertThat(statusJson).contains("\"minTouchTargetDp\":48")

        FlowDebuggerController.open()
        FlowDebuggerController.setMinTouchTargetDp(44)
        val engagedStatusJson = FlowDebuggerBroadcastReceiver.buildStatusJson()
        assertThat(engagedStatusJson).contains("\"isKeepScreenOn\":true")
        assertThat(engagedStatusJson).contains("\"minTouchTargetDp\":44")
    }

    @Test
    fun `AUDIT_LAYOUT broadcast triggers auditLayout with custom min_touch_target extra`() {
        every { FlowDebuggerController.auditLayout(any()) } returns "{}"
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.AUDIT_LAYOUT"
        every { intent.getIntExtra("min_touch_target", -1) } returns 44
        every { intent.getIntExtra("target_dp", -1) } returns -1
        every { intent.getStringExtra("platform") } returns null
        every { intent.getStringExtra("target_platform") } returns null

        receiver.onReceive(context, intent)
        testDispatcher.scheduler.advanceUntilIdle()

        verify(exactly = 1) { FlowDebuggerController.auditLayout(44) }
    }

    @Test
    fun `AUDIT_LAYOUT broadcast resolves platform extra to platform touch threshold`() {
        every { FlowDebuggerController.auditLayout(any()) } returns "{}"
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.AUDIT_LAYOUT"
        every { intent.getIntExtra("min_touch_target", -1) } returns -1
        every { intent.getIntExtra("target_dp", -1) } returns -1
        every { intent.getStringExtra("platform") } returns "ios"
        every { intent.getStringExtra("target_platform") } returns null

        receiver.onReceive(context, intent)
        testDispatcher.scheduler.advanceUntilIdle()

        verify(exactly = 1) { FlowDebuggerController.auditLayout(44) }
    }

    @Test
    fun `ACTION audit_layout triggers auditLayout with platform desktop threshold`() {
        every { FlowDebuggerController.auditLayout(any()) } returns "{}"
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.ACTION"
        every { intent.getStringExtra("action") } returns "audit_layout"
        every { intent.getStringExtra("platform") } returns "desktop"
        every { intent.getStringExtra("target_platform") } returns null
        every { intent.getStringExtra("preset") } returns null
        every { intent.getStringExtra("manifest") } returns null
        every { intent.getStringExtra("json") } returns null
        every { intent.getIntExtra("min_touch_target", -1) } returns -1
        every { intent.getIntExtra("target_dp", -1) } returns -1
        every { intent.hasExtra("touch_bounds") } returns false
        every { intent.hasExtra("layout_bounds") } returns false
        every { intent.hasExtra("min_touch_target") } returns false
        every { intent.hasExtra("target_dp") } returns false
        every { intent.hasExtra("platform") } returns true
        every { intent.getIntExtra("delay", -1) } returns -1

        receiver.onReceive(context, intent)
        testDispatcher.scheduler.advanceUntilIdle()

        verify(exactly = 1) { FlowDebuggerController.auditLayout(24) }
    }

    @Test
    fun `handles STATE_TOGGLE via crawler scenario key=value, toggle_key, JSON, CSV, and clear_toggles`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()

        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo

        fun sendIntent(action: String, strings: Map<String, String?> = emptyMap(), booleans: Map<String, Boolean> = emptyMap()) {
            val intent = mockk<Intent>()
            every { intent.action } returns action
            every { intent.getStringExtra(any()) } answers { strings[firstArg<String>()] }
            every { intent.hasExtra(any()) } answers {
                val k = firstArg<String>()
                strings.containsKey(k) || booleans.containsKey(k)
            }
            every { intent.getBooleanExtra(any(), any()) } answers {
                booleans[firstArg<String>()] ?: secondArg<Boolean>()
            }
            receiver.onReceive(context, intent)
        }

        // Crawler format: ACTION + state_toggle + scenario "k=v" (boolean and categorical)
        sendIntent(
            "com.jefferyforbes.flowdebugger.ACTION",
            strings = mapOf("action" to "state_toggle", "scenario" to "loyalty_active=true")
        )
        sendIntent(
            "com.jefferyforbes.flowdebugger.ACTION",
            strings = mapOf("action" to "state_toggle", "scenario" to "network=offline")
        )
        assertThat(FlowDebuggerController.stateToggles.value).containsEntry("loyalty_active", true)
        assertThat(FlowDebuggerController.stateExtras.value).containsEntry("network", "offline")

        // Standalone STATE_TOGGLE with toggle_key + boolean extra, state_key + enabled, JSON, CSV
        sendIntent(
            "com.jefferyforbes.flowdebugger.STATE_TOGGLE",
            strings = mapOf("toggle_key" to "promo_banner"),
            booleans = mapOf("toggle_value" to false)
        )
        sendIntent(
            "com.jefferyforbes.flowdebugger.STATE_TOGGLE",
            strings = mapOf("state_key" to "beta_ui"),
            booleans = mapOf("enabled" to true)
        )
        sendIntent(
            "com.jefferyforbes.flowdebugger.STATE_TOGGLE",
            strings = mapOf("state_toggles" to """{"dark_checkout":true,"express_pay":false}""")
        )
        sendIntent(
            "com.jefferyforbes.flowdebugger.STATE_TOGGLE",
            strings = mapOf("state_toggles" to "csv_flag_a=true, csv_flag_b=false")
        )
        assertThat(FlowDebuggerController.stateToggles.value).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                "loyalty_active" to true,
                "promo_banner" to false,
                "beta_ui" to true,
                "dark_checkout" to true,
                "express_pay" to false,
                "csv_flag_a" to true,
                "csv_flag_b" to false
            )
        )

        // clear_toggles=true resets existing before applying new toggles
        sendIntent(
            "com.jefferyforbes.flowdebugger.STATE_TOGGLE",
            strings = mapOf("toggle_key" to "fresh_only", "toggle_value" to "true"),
            booleans = mapOf("clear_toggles" to true)
        )
        assertThat(FlowDebuggerController.stateToggles.value).containsExactlyEntriesOf(mapOf("fresh_only" to true))
        assertThat(FlowDebuggerController.stateExtras.value).isEmpty()
        assertThat(FlowDebuggerController.lastError.value).isNull()
    }

    @Test
    fun `handles SCENARIO, clear_toggles, and exposes scenario state in StatusPayload`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()

        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo

        fun sendIntent(action: String, strings: Map<String, String?> = emptyMap()) {
            val intent = mockk<Intent>()
            every { intent.action } returns action
            every { intent.getStringExtra(any()) } answers { strings[firstArg<String>()] }
            every { intent.hasExtra(any()) } answers { strings.containsKey(firstArg<String>()) }
            receiver.onReceive(context, intent)
        }

        sendIntent(
            "com.jefferyforbes.flowdebugger.SCENARIO",
            strings = mapOf("scenario" to "checkout_empty", "state_toggles" to "vip=true")
        )
        sendIntent(
            "com.jefferyforbes.flowdebugger.ACTION",
            strings = mapOf("action" to "state_toggle", "scenario" to "env=staging")
        )

        val statusJson = FlowDebuggerBroadcastReceiver.buildStatusJson()
        assertThat(statusJson).contains("\"activeScenario\":\"checkout_empty\"")
        assertThat(statusJson).contains("\"activeStateToggles\":{\"vip\":true}")
        assertThat(statusJson).contains("\"activeStateExtras\":{\"env\":\"staging\"}")

        sendIntent(
            "com.jefferyforbes.flowdebugger.ACTION",
            strings = mapOf("action" to "clear_toggles")
        )
        assertThat(FlowDebuggerController.activeScenario.value).isNull()
        assertThat(FlowDebuggerController.stateToggles.value).isEmpty()
        assertThat(FlowDebuggerController.stateExtras.value).isEmpty()
    }

    @Test
    fun `handles DISPATCH_STEP via JSON step extra and explicit step_type extras`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()

        val dispatched = mutableListOf<FlowStep>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatched.add(it) }

        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo

        val jsonStepIntent = mockk<Intent>()
        every { jsonStepIntent.action } returns "com.jefferyforbes.flowdebugger.DISPATCH_STEP"
        every { jsonStepIntent.getStringExtra("step") } returns
            """{"name":"Cart JSON","type":"route","target":"cart/summary","scenario_id":"promo","state_toggles":{"vip":true},"extras":{"cart_id":"7"}}"""
        receiver.onReceive(context, jsonStepIntent)

        assertThat(dispatched).hasSize(1)
        assertThat(dispatched[0].name).isEqualTo("Cart JSON")
        assertThat(FlowDebuggerController.activeScenario.value).isEqualTo("promo")
        assertThat(FlowDebuggerController.stateToggles.value).containsEntry("vip", true)
        assertThat(FlowDebuggerController.stateExtras.value).containsEntry("cart_id", "7")

        val explicitIntent = mockk<Intent>()
        every { explicitIntent.action } returns "com.jefferyforbes.flowdebugger.ACTION"
        every { explicitIntent.getStringExtra(any()) } answers {
            when (firstArg<String>()) {
                "action" -> "dispatch_step"
                "step_type" -> "deeplink"
                "target" -> "app://checkout/pay"
                "name" -> "Pay Deeplink"
                "scenario" -> "pay_ready"
                "state_toggles" -> "fast_pay=true"
                else -> null
            }
        }
        every { explicitIntent.hasExtra(any()) } returns false
        every { explicitIntent.getIntExtra(any(), any()) } returns -1

        val activity = mockk<Activity>(relaxed = true)
        PlatformDispatcher.attachActivity(activity)
        receiver.onReceive(context, explicitIntent)

        assertThat(dispatched).hasSize(2)
        assertThat(dispatched[1].type).isEqualTo(StepType.DEEPLINK)
        assertThat(dispatched[1].target).isEqualTo("app://checkout/pay")
        assertThat(FlowDebuggerController.activeScenario.value).isEqualTo("pay_ready")
        assertThat(FlowDebuggerController.stateToggles.value).containsEntry("fast_pay", true)
    }

    @Test
    fun `rejects malformed keys, oversized payloads, and CRLF control chars without partial mutation`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebuggerController.updateScenarioState(
            scenarioId = "valid_initial",
            toggles = mapOf("seeded_flag" to true),
            extras = mapOf("seeded_key" to "ok")
        )

        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo

        fun sendRejectable(action: String, strings: Map<String, String?>) {
            FlowDebuggerController.clearError()
            val intent = mockk<Intent>()
            every { intent.action } returns action
            every { intent.getStringExtra(any()) } answers { strings[firstArg<String>()] }
            every { intent.hasExtra(any()) } answers { strings.containsKey(firstArg<String>()) }
            receiver.onReceive(context, intent)
            assertThat(FlowDebuggerController.lastError.value).isNotNull()
            assertThat(FlowDebuggerController.activeScenario.value).isEqualTo("valid_initial")
            assertThat(FlowDebuggerController.stateToggles.value).containsExactlyEntriesOf(mapOf("seeded_flag" to true))
            assertThat(FlowDebuggerController.stateExtras.value).containsExactlyEntriesOf(mapOf("seeded_key" to "ok"))
        }

        // Invalid key regex, >64 char key, invalid scenario regex, >128 char scenario
        sendRejectable("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("toggle_key" to "bad key!", "toggle_value" to "true"))
        sendRejectable("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("toggle_key" to "k".repeat(65), "toggle_value" to "true"))
        sendRejectable("com.jefferyforbes.flowdebugger.SCENARIO", mapOf("scenario" to "bad scenario!"))
        sendRejectable("com.jefferyforbes.flowdebugger.SCENARIO", mapOf("scenario" to "s".repeat(129)))

        // CRLF / control character injection
        sendRejectable("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("scenario" to "network=off\r\nline"))
        sendRejectable("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("toggle_key" to "flag\u0000", "toggle_value" to "true"))

        // Oversized value (> 256 chars) and oversized toggle map (> 64 entries)
        sendRejectable("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("scenario" to "note=${"x".repeat(257)}"))
        val sixtyFiveToggles = (1..65).joinToString(",") { "flag_$it=true" }
        sendRejectable("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_toggles" to sixtyFiveToggles))

        // Atomic batch rejection: valid entry followed by invalid entry mutates nothing
        sendRejectable("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_toggles" to "good_flag=true,bad key=false"))
        sendRejectable("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("toggle_key" to "good_flag", "toggle_value" to "maybe"))

        // Malformed DISPATCH_STEP payloads
        sendRejectable("com.jefferyforbes.flowdebugger.DISPATCH_STEP", mapOf("step" to "{not_json"))
        sendRejectable("com.jefferyforbes.flowdebugger.DISPATCH_STEP", mapOf("step_type" to "route", "target" to ""))
        sendRejectable("com.jefferyforbes.flowdebugger.DISPATCH_STEP", mapOf("step_type" to "unknown", "target" to "home"))
    }

    @Test
    fun `AndroidManifest removes static receiver and SUPPORTED_ACTIONS exposes all 23 actions without APPLY_STATE`() {
        val manifestFile = listOf(
            File("src/androidMain/AndroidManifest.xml"),
            File("flow-debugger/src/androidMain/AndroidManifest.xml")
        ).first { it.isFile }
        val manifestXml = manifestFile.readText()

        assertThat(manifestXml).doesNotContain("<receiver")
        assertThat(manifestXml).doesNotContain("android:exported")
        assertThat(manifestXml).doesNotContain("FlowDebuggerBroadcastReceiver")
        assertThat(FlowDebuggerBroadcastReceiver.SUPPORTED_ACTIONS).hasSize(23)
        assertThat(FlowDebuggerBroadcastReceiver.SUPPORTED_ACTIONS).contains(
            "com.jefferyforbes.flowdebugger.STATE_TOGGLE",
            "com.jefferyforbes.flowdebugger.SCENARIO",
            "com.jefferyforbes.flowdebugger.DISPATCH_STEP",
            "com.jefferyforbes.flowdebugger.CLEAR_TOGGLES",
            "com.jefferyforbes.flowdebugger.SUPPRESS_UI",
            "com.jefferyforbes.flowdebugger.RESTORE_UI"
        )
        assertThat(FlowDebuggerBroadcastReceiver.SUPPORTED_ACTIONS)
            .doesNotContain("com.jefferyforbes.flowdebugger.APPLY_STATE")
    }

    @Test
    fun `CLEAR_TOGGLES broadcast clears scenario toggles and extras`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebuggerController.updateScenarioState(
            scenarioId = "checkout",
            toggles = mapOf("vip" to true),
            extras = mapOf("tier" to "gold")
        )
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.CLEAR_TOGGLES"

        receiver.onReceive(context, intent)

        assertThat(FlowDebuggerController.activeScenario.value).isNull()
        assertThat(FlowDebuggerController.stateToggles.value).isEmpty()
        assertThat(FlowDebuggerController.stateExtras.value).isEmpty()
    }

    @Test
    fun `hotReloadIoScope uses injected ioDispatcher and finishes pendingResult in finally`() {
        val customIoDispatcher = StandardTestDispatcher()
        val spyReceiver = spyk(
            FlowDebuggerBroadcastReceiver(
                ioDispatcher = customIoDispatcher,
                mainDispatcher = customIoDispatcher
            )
        )
        val pendingResult = mockk<BroadcastReceiver.PendingResult>(relaxed = true)
        every { spyReceiver.goAsync() } returns pendingResult

        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo
        every { context.packageName } returns "com.example.test"

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
        every { intent.getStringExtra("manifest") } returns null
        every { intent.getStringExtra("json") } returns null
        every { intent.getStringExtra("file") } returns "/etc/passwd"

        spyReceiver.onReceive(context, intent)
        verify(exactly = 0) { pendingResult.finish() }

        customIoDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 1) { pendingResult.finish() }
    }

    @Test
    fun `rejects DISPATCH_STEP receiver self-loops, empty CSV extras, and protects reserved Intent keys`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()

        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo

        fun send(action: String, strings: Map<String, String?> = emptyMap()) {
            val intent = mockk<Intent>()
            every { intent.action } returns action
            every { intent.getStringExtra(any()) } answers { strings[firstArg<String>()] }
            every { intent.hasExtra(any()) } answers { strings.containsKey(firstArg<String>()) }
            receiver.onReceive(context, intent)
        }

        // Self-loop broadcast targeting receiver command is rejected
        send(
            "com.jefferyforbes.flowdebugger.DISPATCH_STEP",
            mapOf("step_type" to "broadcast", "target" to "com.jefferyforbes.flowdebugger.DISPATCH_STEP")
        )
        assertThat(FlowDebuggerController.lastError.value).contains("cannot invoke receiver actions")

        // Empty CSV value in extras is rejected fail-closed
        FlowDebuggerController.clearError()
        send(
            "com.jefferyforbes.flowdebugger.STATE_TOGGLE",
            mapOf("state_extras" to "valid=1,empty_key=")
        )
        assertThat(FlowDebuggerController.lastError.value).isNotNull()

        // Reserved extra collision check: custom extra cannot overwrite scenario_id, route, or toggle_*
        val mockActivity = mockk<Activity>(relaxed = true)
        every { mockActivity.packageName } returns "com.example.shop"
        PlatformDispatcher.attachActivity(mockActivity)
        mockkConstructor(Intent::class)
        every { anyConstructed<Intent>().setPackage(any()) } returns mockk(relaxed = true)
        every { anyConstructed<Intent>().putExtra(any<String>(), any<String>()) } returns mockk(relaxed = true)
        every { anyConstructed<Intent>().putExtra(any<String>(), any<Boolean>()) } returns mockk(relaxed = true)

        PlatformDispatcher.dispatchStep(
            FlowStep(
                name = "Route Check",
                type = StepType.ROUTE,
                target = "real/route",
                scenarioId = "real_scenario",
                stateToggles = mapOf("vip" to true),
                extras = mapOf(
                    "scenario_id" to "spoofed",
                    "route" to "spoofed_route",
                    "toggle_vip" to "false",
                    "currency" to "GBP"
                )
            )
        )
        verify(exactly = 1) { anyConstructed<Intent>().putExtra("currency", "GBP") }
        verify(exactly = 1) { anyConstructed<Intent>().putExtra("scenario_id", "real_scenario") }
        verify(exactly = 1) { anyConstructed<Intent>().putExtra("route", "real/route") }
        verify(exactly = 1) { anyConstructed<Intent>().putExtra("toggle_vip", true) }
        verify(exactly = 0) { anyConstructed<Intent>().putExtra("scenario_id", "spoofed") }
        verify(exactly = 0) { anyConstructed<Intent>().putExtra("route", "spoofed_route") }
        verify(exactly = 0) { anyConstructed<Intent>().putExtra("toggle_vip", "false") }
        PlatformDispatcher.clearActivityForTesting()
        unmockkAll()
    }

    @Test
    fun `handles STATE_TOGGLE via toggles alias extra`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()

        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.STATE_TOGGLE"
        every { intent.getStringExtra("toggles") } returns """{"fast_lane":true}"""
        every { intent.getStringExtra(neq("toggles")) } returns null
        every { intent.hasExtra("toggles") } returns true
        every { intent.hasExtra(neq("toggles")) } returns false

        receiver.onReceive(context, intent)
        assertThat(FlowDebuggerController.stateToggles.value).containsEntry("fast_lane", true)
    }

    @Test
    fun `rapid back-to-back file HOT_RELOAD cancels prior job and finishes pending result`() {
        // Arrange
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebugger.isInitialized = true

        val tempDir = Files.createTempDirectory("fd_hot_reload_file_race").toFile()
        try {
            val firstFile = File(tempDir, "first.json").apply {
                writeText("""{"flows":[{"id":"first_file_flow","name":"First File","steps":[]}]}""")
            }
            val secondFile = File(tempDir, "second.json").apply {
                writeText("""{"flows":[{"id":"second_file_flow","name":"Second File","steps":[]}]}""")
            }
            FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = tempDir

            val customIoDispatcher = StandardTestDispatcher()
            val spyReceiver = spyk(
                FlowDebuggerBroadcastReceiver(
                    ioDispatcher = customIoDispatcher,
                    mainDispatcher = customIoDispatcher
                )
            )
            val pending1 = mockk<BroadcastReceiver.PendingResult>(relaxed = true)
            val pending2 = mockk<BroadcastReceiver.PendingResult>(relaxed = true)
            every { spyReceiver.goAsync() } returnsMany listOf(pending1, pending2)

            val context = mockk<Context>()
            val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
            every { context.applicationInfo } returns appInfo
            every { context.packageName } returns "com.example.test"

            fun createFileIntent(path: String): Intent {
                val intent = mockk<Intent>()
                every { intent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
                every { intent.getStringExtra("manifest") } returns null
                every { intent.getStringExtra("json") } returns null
                every { intent.getStringExtra("file") } returns path
                return intent
            }

            // Act
            spyReceiver.onReceive(context, createFileIntent(firstFile.absolutePath))
            val job1 = FlowDebuggerBroadcastReceiver.activeHotReloadJob
            assertThat(job1).isNotNull()

            spyReceiver.onReceive(context, createFileIntent(secondFile.absolutePath))
            val job2 = FlowDebuggerBroadcastReceiver.activeHotReloadJob

            // Assert
            assertThat(job1!!.isCancelled).isTrue()
            assertThat(job2).isNotSameAs(job1)
            verify(exactly = 0) { pending2.finish() }

            customIoDispatcher.scheduler.advanceUntilIdle()

            verify(exactly = 1) { pending1.finish() }
            verify(exactly = 1) { pending2.finish() }
            assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("second_file_flow")
            assertThat(FlowDebuggerBroadcastReceiver.activeHotReloadJob).isNull()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `file HOT_RELOAD enforces boundaryCases for empty, missing, outside-dir, and valid files`() {
        // Arrange
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebugger.isInitialized = true

        val tempDir = Files.createTempDirectory("fd_hot_reload_boundaries").toFile()
        try {
            val emptyFile = File(tempDir, "empty.json").apply { writeText("") }
            val missingFile = File(tempDir, "missing.json")
            val validFile = File(tempDir, "valid.json").apply {
                writeText("""{"flows":[{"id":"valid_file_flow","name":"Valid","steps":[]}]}""")
            }
            val boundaryCases = listOf(
                emptyFile.absolutePath to "default_empty",
                missingFile.absolutePath to "default_empty",
                "/etc/passwd" to "default_empty",
                validFile.absolutePath to "valid_file_flow"
            )

            for ((path, expectedPresetId) in boundaryCases) {
                FlowDebuggerController.resetForTesting()
                FlowDebuggerBroadcastReceiver.resetForTesting()
                FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = tempDir

                val customIoDispatcher = StandardTestDispatcher()
                val spyReceiver = spyk(
                    FlowDebuggerBroadcastReceiver(
                        ioDispatcher = customIoDispatcher,
                        mainDispatcher = customIoDispatcher
                    )
                )
                val pending = mockk<BroadcastReceiver.PendingResult>(relaxed = true)
                every { spyReceiver.goAsync() } returns pending

                val context = mockk<Context>()
                val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
                every { context.applicationInfo } returns appInfo
                every { context.packageName } returns "com.example.test"

                val intent = mockk<Intent>()
                every { intent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
                every { intent.getStringExtra("manifest") } returns null
                every { intent.getStringExtra("json") } returns null
                every { intent.getStringExtra("file") } returns path

                // Act
                spyReceiver.onReceive(context, intent)
                customIoDispatcher.scheduler.advanceUntilIdle()

                // Assert
                verify(exactly = 1) { pending.finish() }
                assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly(expectedPresetId)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `rapid back-to-back inline HOT_RELOAD cancels prior job and finishes pending result`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebugger.isInitialized = true

        val customIoDispatcher = StandardTestDispatcher()
        val customMainDispatcher = StandardTestDispatcher()
        val spyReceiver = spyk(
            FlowDebuggerBroadcastReceiver(
                ioDispatcher = customIoDispatcher,
                mainDispatcher = customMainDispatcher
            )
        )
        val pending1 = mockk<BroadcastReceiver.PendingResult>(relaxed = true)
        val pending2 = mockk<BroadcastReceiver.PendingResult>(relaxed = true)
        val pending3 = mockk<BroadcastReceiver.PendingResult>(relaxed = true)
        val pending4 = mockk<BroadcastReceiver.PendingResult>(relaxed = true)
        every { spyReceiver.goAsync() } returnsMany listOf(pending1, pending2, pending3, pending4)

        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo
        every { context.packageName } returns "com.example.test"

        fun createInlineIntent(id: String): Intent {
            val intent = mockk<Intent>()
            every { intent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
            every { intent.getStringExtra("manifest") } returns """{"flows":[{"id":"$id","name":"$id","steps":[]}]}"""
            every { intent.getStringExtra("json") } returns null
            every { intent.getStringExtra("file") } returns null
            return intent
        }

        spyReceiver.onReceive(context, createInlineIntent("inline_first"))
        val job1 = FlowDebuggerBroadcastReceiver.activeHotReloadJob
        assertThat(job1).isNotNull()

        spyReceiver.onReceive(context, createInlineIntent("inline_second"))
        assertThat(job1!!.isCancelled).isTrue()
        verify(exactly = 0) { pending2.finish() }

        customMainDispatcher.scheduler.advanceUntilIdle()

        verify(exactly = 1) { pending1.finish() }
        verify(exactly = 1) { pending2.finish() }
        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("inline_second")

        // Inline HOT_RELOAD also cancels a queued file HOT_RELOAD job
        val tempDir = Files.createTempDirectory("fd_inline_cancels_file").toFile()
        try {
            val file = File(tempDir, "stale.json").apply {
                writeText("""{"flows":[{"id":"stale_file_flow","name":"Stale","steps":[]}]}""")
            }
            FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = tempDir
            val fileIntent = mockk<Intent>()
            every { fileIntent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
            every { fileIntent.getStringExtra("manifest") } returns null
            every { fileIntent.getStringExtra("json") } returns null
            every { fileIntent.getStringExtra("file") } returns file.absolutePath

            spyReceiver.onReceive(context, fileIntent)
            val fileJob = FlowDebuggerBroadcastReceiver.activeHotReloadJob
            spyReceiver.onReceive(context, createInlineIntent("inline_wins"))

            assertThat(fileJob!!.isCancelled).isTrue()
            customIoDispatcher.scheduler.advanceUntilIdle()
            customMainDispatcher.scheduler.advanceUntilIdle()

            verify(exactly = 1) { pending3.finish() }
            verify(exactly = 1) { pending4.finish() }
            assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("inline_wins")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `separate receiver instances share companion hot reload job and supervisor across broadcasts`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebugger.isInitialized = true

        val tempDir = Files.createTempDirectory("fd_shared_companion").toFile()
        try {
            val firstFile = File(tempDir, "first.json").apply {
                writeText("""{"flows":[{"id":"first_file_flow","name":"First","steps":[]}]}""")
            }
            val secondFile = File(tempDir, "second.json").apply {
                writeText("""{"flows":[{"id":"second_file_flow","name":"Second","steps":[]}]}""")
            }
            FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = tempDir

            val customIoDispatcher = StandardTestDispatcher()
            val customMainDispatcher = StandardTestDispatcher()
            val receiverOne = FlowDebuggerBroadcastReceiver(customIoDispatcher, customMainDispatcher)
            val receiverTwo = FlowDebuggerBroadcastReceiver(customIoDispatcher, customMainDispatcher)

            val context = mockk<Context>()
            val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
            every { context.applicationInfo } returns appInfo
            every { context.packageName } returns "com.example.test"

            fun createFileIntent(path: String): Intent {
                val intent = mockk<Intent>()
                every { intent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
                every { intent.getStringExtra("manifest") } returns null
                every { intent.getStringExtra("json") } returns null
                every { intent.getStringExtra("file") } returns path
                return intent
            }

            receiverOne.onReceive(context, createFileIntent(firstFile.absolutePath))
            val jobFromFirst = FlowDebuggerBroadcastReceiver.activeHotReloadJob
            assertThat(jobFromFirst).isNotNull()

            receiverTwo.onReceive(context, createFileIntent(secondFile.absolutePath))
            val jobFromSecond = FlowDebuggerBroadcastReceiver.activeHotReloadJob
            assertThat(jobFromFirst!!.isCancelled).isTrue()
            assertThat(jobFromSecond).isNotSameAs(jobFromFirst)

            customIoDispatcher.scheduler.advanceUntilIdle()
            customMainDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("second_file_flow")

            // FlowDebugger.resetForTesting() cancels queued receiver jobs and replaces supervisor cleanly
            receiverOne.onReceive(context, createFileIntent(firstFile.absolutePath))
            val queuedJob = FlowDebuggerBroadcastReceiver.activeHotReloadJob
            assertThat(queuedJob).isNotNull()

            FlowDebugger.resetForTesting()
            assertThat(queuedJob!!.isCancelled).isTrue()
            assertThat(FlowDebuggerBroadcastReceiver.activeHotReloadJob).isNull()

            FlowDebugger.isInitialized = true
            FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = tempDir
            receiverTwo.onReceive(context, createFileIntent(secondFile.absolutePath))
            customIoDispatcher.scheduler.advanceUntilIdle()
            customMainDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("second_file_flow")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `hot reload serializes under controller mutex so cancelled stale file read cannot overwrite newer inline reload`() =
        runTest {
            unmockkAll()
            FlowDebuggerController.resetForTesting()
            FlowDebuggerBroadcastReceiver.resetForTesting()
            FlowDebugger.isInitialized = true

            val tempDir = Files.createTempDirectory("fd_mutex_serialization").toFile()
            try {
                val staleFile = File(tempDir, "stale.json").apply {
                    writeText("""{"flows":[{"id":"stale_file_flow","name":"Stale File","steps":[]}]}""")
                }
                val newerFile = File(tempDir, "newer.json").apply {
                    writeText("""{"flows":[{"id":"newer_file_flow","name":"Newer File","steps":[]}]}""")
                }
                FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = tempDir

                val unconfined = UnconfinedTestDispatcher(testScheduler)
                val receiverOne = FlowDebuggerBroadcastReceiver(unconfined, unconfined)
                val receiverTwo = FlowDebuggerBroadcastReceiver(unconfined, unconfined)

                val context = mockk<Context>()
                val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
                every { context.applicationInfo } returns appInfo
                every { context.packageName } returns "com.example.test"

                fun createFileIntent(path: String): Intent {
                    val intent = mockk<Intent>()
                    every { intent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
                    every { intent.getStringExtra("manifest") } returns null
                    every { intent.getStringExtra("json") } returns null
                    every { intent.getStringExtra("file") } returns path
                    return intent
                }

                fun createInlineIntent(id: String): Intent {
                    val intent = mockk<Intent>()
                    every { intent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
                    every { intent.getStringExtra("manifest") } returns """{"flows":[{"id":"$id","name":"$id","steps":[]}]}"""
                    every { intent.getStringExtra("json") } returns null
                    every { intent.getStringExtra("file") } returns null
                    return intent
                }

                // Case 1: file read completes, suspends on mutex, then newer inline cancels it
                FlowDebuggerController.mutex.lock()
                try {
                    receiverOne.onReceive(context, createFileIntent(staleFile.absolutePath))
                    val staleFileJob = FlowDebuggerBroadcastReceiver.activeHotReloadJob
                    assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("default_empty")

                    receiverTwo.onReceive(context, createInlineIntent("newer_inline_flow"))
                    assertThat(staleFileJob!!.isCancelled).isTrue()
                } finally {
                    if (FlowDebuggerController.mutex.isLocked) {
                        FlowDebuggerController.mutex.unlock()
                    }
                }
                testScheduler.advanceUntilIdle()
                assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("newer_inline_flow")

                // Case 2: older inline suspends on mutex, then newer file cancels it
                FlowDebuggerController.mutex.lock()
                try {
                    receiverOne.onReceive(context, createInlineIntent("older_inline_flow"))
                    val olderInlineJob = FlowDebuggerBroadcastReceiver.activeHotReloadJob
                    receiverTwo.onReceive(context, createFileIntent(newerFile.absolutePath))
                    assertThat(olderInlineJob!!.isCancelled).isTrue()
                } finally {
                    if (FlowDebuggerController.mutex.isLocked) {
                        FlowDebuggerController.mutex.unlock()
                    }
                }
                testScheduler.advanceUntilIdle()
                assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("newer_file_flow")
            } finally {
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun `resetForTesting restores default allowed hot reload directory`() {
        val tempDir = Files.createTempDirectory("fd_allowed_dir_reset").toFile()
        try {
            FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = tempDir
            assertThat(FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory).isEqualTo(tempDir)

            FlowDebuggerBroadcastReceiver.resetForTesting()

            assertThat(FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory)
                .isEqualTo(File("/data/local/tmp"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `three overlapping hot reload jobs preserve second job when first completes until third cancels second`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebugger.isInitialized = true

        val dispatcher1 = StandardTestDispatcher(TestCoroutineScheduler())
        val dispatcher2 = StandardTestDispatcher(TestCoroutineScheduler())
        val dispatcher3 = StandardTestDispatcher(TestCoroutineScheduler())
        val receiver1 = FlowDebuggerBroadcastReceiver(dispatcher1, dispatcher1)
        val receiver2 = FlowDebuggerBroadcastReceiver(dispatcher2, dispatcher2)
        val receiver3 = FlowDebuggerBroadcastReceiver(dispatcher3, dispatcher3)

        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo

        fun createInlineHotReloadIntent(id: String): Intent {
            val intent = mockk<Intent>()
            every { intent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
            every { intent.getStringExtra("manifest") } returns """{"flows":[{"id":"$id","name":"$id","steps":[]}]}"""
            every { intent.getStringExtra("json") } returns null
            every { intent.getStringExtra("file") } returns null
            return intent
        }

        receiver1.onReceive(context, createInlineHotReloadIntent("flow_1"))
        val job1 = FlowDebuggerBroadcastReceiver.activeHotReloadJob!!

        receiver2.onReceive(context, createInlineHotReloadIntent("flow_2"))
        val job2 = FlowDebuggerBroadcastReceiver.activeHotReloadJob!!
        assertThat(job1.isCancelled).isTrue()
        assertThat(job2).isNotSameAs(job1)
        assertThat(FlowDebuggerBroadcastReceiver.activeHotReloadJob).isSameAs(job2)

        dispatcher1.scheduler.advanceUntilIdle()
        assertThat(FlowDebuggerBroadcastReceiver.activeHotReloadJob).isSameAs(job2)
        assertThat(job2.isCancelled).isFalse()

        receiver3.onReceive(context, createInlineHotReloadIntent("flow_3"))
        val job3 = FlowDebuggerBroadcastReceiver.activeHotReloadJob!!
        assertThat(job2.isCancelled).isTrue()
        assertThat(FlowDebuggerBroadcastReceiver.activeHotReloadJob).isSameAs(job3)

        dispatcher2.scheduler.advanceUntilIdle()
        dispatcher3.scheduler.advanceUntilIdle()
        assertThat(FlowDebuggerBroadcastReceiver.activeHotReloadJob).isNull()
        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("flow_3")
    }

    @Test
    fun `action inline manifest cancels queued file hot reload and resists stale overwrite under concurrency`() =
        runTest {
            unmockkAll()
            FlowDebuggerController.resetForTesting()
            FlowDebuggerBroadcastReceiver.resetForTesting()
            FlowDebugger.isInitialized = true

            val tempDir = Files.createTempDirectory("fd_action_vs_hotreload").toFile()
            try {
                val staleFile = File(tempDir, "stale.json").apply {
                    writeText("""{"flows":[{"id":"stale_file_flow","name":"Stale File","steps":[]}]}""")
                }
                FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = tempDir

                val context = mockk<Context>()
                val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
                every { context.applicationInfo } returns appInfo
                every { context.packageName } returns "com.example.test"

                fun createFileHotReloadIntent(path: String): Intent {
                    val intent = mockk<Intent>()
                    every { intent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
                    every { intent.getStringExtra("manifest") } returns null
                    every { intent.getStringExtra("json") } returns null
                    every { intent.getStringExtra("file") } returns path
                    return intent
                }

                fun createActionInlineIntent(manifestExtra: String?, jsonExtra: String?): Intent {
                    val intent = mockk<Intent>()
                    every { intent.action } returns "com.jefferyforbes.flowdebugger.ACTION"
                    every { intent.getStringExtra("manifest") } returns manifestExtra
                    every { intent.getStringExtra("json") } returns jsonExtra
                    every { intent.getStringExtra("action") } returns "load"
                    every { intent.getStringExtra("preset") } returns null
                    every { intent.hasExtra(any()) } returns false
                    every { intent.getStringExtra("scenario") } returns null
                    every { intent.getStringExtra("scenario_id") } returns null
                    every { intent.getStringExtra("state_toggles") } returns null
                    every { intent.getStringExtra("toggles") } returns null
                    every { intent.getStringExtra("toggle_key") } returns null
                    every { intent.getStringExtra("state_key") } returns null
                    every { intent.getStringExtra("state_extras") } returns null
                    every { intent.getStringExtra("extras") } returns null
                    every { intent.getIntExtra("delay", -1) } returns -1
                    return intent
                }

                // Part 1: Deterministic queued file HOT_RELOAD cancelled by ACTION inline manifest
                val ioTestDispatcher = StandardTestDispatcher()
                val mainTestDispatcher = StandardTestDispatcher()
                val queuedReceiver = FlowDebuggerBroadcastReceiver(ioTestDispatcher, mainTestDispatcher)
                queuedReceiver.onReceive(context, createFileHotReloadIntent(staleFile.absolutePath))
                val queuedJob = FlowDebuggerBroadcastReceiver.activeHotReloadJob!!

                val validInlineJson = """{"flows":[{"id":"inline_action_flow","name":"Inline Action","steps":[]}]}"""
                queuedReceiver.onReceive(context, createActionInlineIntent(validInlineJson, null))
                assertThat(queuedJob.isCancelled).isTrue()
                assertThat(FlowDebuggerController.hasExplicitHotReload).isTrue()
                assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("inline_action_flow")

                ioTestDispatcher.scheduler.advanceUntilIdle()
                mainTestDispatcher.scheduler.advanceUntilIdle()
                assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("inline_action_flow")

                // Part 2: Invalid inline manifest on ACTION must not mark hasExplicitHotReload
                FlowDebuggerController.resetForTesting()
                queuedReceiver.onReceive(context, createActionInlineIntent(null, "{invalid json"))
                assertThat(FlowDebuggerController.hasExplicitHotReload).isFalse()

                // Part 3: Multi-thread race between HOT_RELOAD reaching mainDispatcher and ACTION inline commit
                repeat(40) { round ->
                    FlowDebuggerController.resetForTesting()
                    FlowDebuggerBroadcastReceiver.resetForTesting()
                    FlowDebugger.isInitialized = true
                    FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = tempDir

                    val enteredMain = CountDownLatch(1)
                    val racingMainDispatcher = object : CoroutineDispatcher() {
                        override fun dispatch(context: CoroutineContext, block: Runnable) {
                            enteredMain.countDown()
                            Dispatchers.Default.dispatch(context, block)
                        }
                    }
                    val raceReceiver = FlowDebuggerBroadcastReceiver(Dispatchers.IO, racingMainDispatcher)
                    raceReceiver.onReceive(context, createFileHotReloadIntent(staleFile.absolutePath))
                    val hotReloadJob = FlowDebuggerBroadcastReceiver.activeHotReloadJob

                    assertThat(enteredMain.await(5, TimeUnit.SECONDS)).isTrue()
                    val newerActionJson =
                        """{"flows":[{"id":"newer_action_$round","name":"Newer $round","steps":[]}]}"""
                    raceReceiver.onReceive(context, createActionInlineIntent(newerActionJson, null))
                    hotReloadJob?.join()

                    assertThat(FlowDebuggerController.hasExplicitHotReload).isTrue()
                    assertThat(FlowDebuggerController.allPresets.value.map { it.id })
                        .containsExactly("newer_action_$round")
                }
            } finally {
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun `buildStatusJson emits all PlaybackState wire names and STATUS broadcast logs payload`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebugger.isInitialized = true
        val preset = FlowDefinition(id = "st_id", name = "St", steps = listOf(
            FlowStep("S0", StepType.ROUTE, "r0", delaySec = 2),
            FlowStep("S1", StepType.ROUTE, "r1", delaySec = 2)
        ))
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)
        FlowDebuggerController.setDelaySeconds(4)
        FlowDebuggerController.updateActiveScreen("Home")
        FlowDebuggerController.updateScenarioState("sc", mapOf("vip" to true), mapOf("env" to "qa"))

        val observed = mutableListOf<String>()
        FlowDebuggerController.play()
        observed += FlowDebuggerBroadcastReceiver.buildStatusJson()
        FlowDebuggerController.open()
        FlowDebuggerController.setTouchTargetOverlayEnabled(true)
        FlowDebuggerController.setLayoutBoundsEnabled(true)
        FlowDebuggerController.stepNext()
        FlowDebuggerController.close()
        observed += FlowDebuggerBroadcastReceiver.buildStatusJson()
        FlowDebuggerController.stepNext()
        FlowDebuggerController.stepNext()
        observed += FlowDebuggerBroadcastReceiver.buildStatusJson()
        FlowDebuggerController.stop()
        observed += FlowDebuggerBroadcastReceiver.buildStatusJson()

        val decoded = observed.map { Json.decodeFromString(FlowDebuggerBroadcastReceiver.Companion.StatusPayload.serializer(), it) }
        assertThat(decoded.map { it.playbackState }).containsExactly("PLAYING", "PAUSED", "COMPLETED", "IDLE")
        assertThat(PlaybackState.entries.map { it.toWireName() }).containsExactly("IDLE", "PLAYING", "PAUSED", "COMPLETED")
        with(decoded.first()) {
            assertThat(isOpen).isFalse()
            assertThat(delaySeconds).isEqualTo(4)
            assertThat(activeScreen).isEqualTo("Home")
            assertThat(touchBoundsOverlay).isFalse()
            assertThat(layoutBoundsOverlay).isFalse()
            assertThat(lastAuditViolations).isEqualTo(-1)
            assertThat(lastError).isNull()
            assertThat(isKeepScreenOn).isTrue()
            assertThat(activeScenario).isEqualTo("sc")
            assertThat(activeStateToggles).containsEntry("vip", true)
            assertThat(activeStateExtras).containsEntry("env", "qa")
            assertThat(minTouchTargetDp).isEqualTo(48)
            assertThat(activePreset.id).isEqualTo("st_id")
            assertThat(activePreset.name).isEqualTo("St")
            assertThat(activePreset.currentStep).isEqualTo(0)
            assertThat(activePreset.totalSteps).isEqualTo(2)
        }
        with(decoded[1]) {
            assertThat(isKeepScreenOn).isFalse()
            assertThat(touchBoundsOverlay).isTrue()
            assertThat(layoutBoundsOverlay).isTrue()
            assertThat(activePreset.currentStep).isEqualTo(1)
        }
        FlowDebuggerController.open()
        val openJson = FlowDebuggerBroadcastReceiver.buildStatusJson()
        assertThat(Json.decodeFromString(FlowDebuggerBroadcastReceiver.Companion.StatusPayload.serializer(), openJson).isOpen).isTrue()
        FlowDebuggerController.resetForTesting()
        val defaultJson = FlowDebuggerBroadcastReceiver.buildStatusJson()
        assertThat(defaultJson).contains("\"isKeepScreenOn\":false")
        assertThat(defaultJson).contains("\"activeStateToggles\":{}")
        assertThat(defaultJson).contains("\"minTouchTargetDp\":48")
        mockkStatic(Log::class)
        every { Log.i(any(), any()) } returns 0
        val ctx = mockk<Context>().apply { every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE } }
        val statusIntent = mockk<Intent>().apply { every { action } returns "com.jefferyforbes.flowdebugger.STATUS" }
        receiver.onReceive(ctx, statusIntent)
        verify(exactly = 1) { Log.i("FLOW_DEBUGGER_STATUS", match { it.contains("\"default_empty\"") }) }

        every { Log.i(any(), any()) } throws RuntimeException("no android log")
        val baos = ByteArrayOutputStream()
        val prevOut = System.out
        System.setOut(PrintStream(baos))
        try {
            receiver.onReceive(ctx, statusIntent)
        } finally {
            System.setOut(prevOut)
        }
        assertThat(baos.toString()).contains("\"default_empty\"")
    }

    @Test
    fun `FD-07 enforces API 34 sentFromUid, release flags, auth token, and external manifest app_id`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebugger.isInitialized = true
        FlowDebuggerController.setTargetAppId("com.example.sec")

        fun ctx(debuggable: Boolean, nullInfo: Boolean = false): Context = mockk<Context>(relaxed = true).apply {
            every { applicationInfo } returns if (nullInfo) null else ApplicationInfo().apply { flags = if (debuggable) ApplicationInfo.FLAG_DEBUGGABLE else 0 }
            every { packageName } returns "com.example.sec"
        }
        fun toggleIntent(token: String? = null) = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.TOGGLE"
            every { getStringExtra("auth_token") } returns token
        }

        receiver.onReceive(ctx(true, nullInfo = true), toggleIntent())
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        FlowDebuggerBroadcastReceiver.sdkIntOverride = 34
        FlowDebuggerBroadcastReceiver.sentFromUidProvider = { Process.myUid() }
        FlowDebuggerBroadcastReceiver.defaultHotReloadPath = "/tmp/custom.json"
        FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = File("/tmp")
        FlowDebuggerBroadcastReceiver.resetForTesting()
        assertThat(FlowDebuggerBroadcastReceiver.sdkIntOverride).isNull()
        assertThat(FlowDebuggerBroadcastReceiver.sentFromUidProvider).isNull()
        assertThat(FlowDebuggerBroadcastReceiver.defaultHotReloadPath).isEqualTo(FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH)
        assertThat(FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory).isEqualTo(File("/data/local/tmp"))

        FlowDebuggerBroadcastReceiver.sdkIntOverride = 34
        FlowDebuggerBroadcastReceiver.sentFromUidProvider = { Process.myUid() }
        FlowDebuggerController.close()
        receiver.onReceive(ctx(true), toggleIntent())
        assertThat(FlowDebuggerController.isOpen.value).isTrue()

        FlowDebuggerBroadcastReceiver.myUidProvider = { 1000 }
        for ((uid, expectedOpen) in listOf(-1 to false, 10123 to false, Process.SHELL_UID to true, Process.ROOT_UID to true, 1000 to true)) {
            FlowDebuggerController.close()
            FlowDebuggerBroadcastReceiver.sentFromUidProvider = { uid }
            receiver.onReceive(ctx(true), toggleIntent())
            assertThat(FlowDebuggerController.isOpen.value).isEqualTo(expectedOpen)
        }

        FlowDebugger.isEnabledInRelease = true
        FlowDebugger.allowExternalBroadcastsInRelease = false
        FlowDebuggerBroadcastReceiver.sentFromUidProvider = { Process.SHELL_UID }
        FlowDebuggerController.close()
        receiver.onReceive(ctx(false), toggleIntent())
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        FlowDebuggerBroadcastReceiver.sentFromUidProvider = { 1000 }
        FlowDebugger.broadcastAuthToken = "sec-123"
        for (tok in listOf(null, "short", "sec-999")) {
            receiver.onReceive(ctx(false), toggleIntent(tok))
            assertThat(FlowDebuggerController.isOpen.value).isFalse()
        }
        FlowDebugger.allowExternalBroadcastsInRelease = true
        FlowDebuggerBroadcastReceiver.sentFromUidProvider = { Process.SHELL_UID }
        receiver.onReceive(ctx(false), toggleIntent("sec-123"))
        assertThat(FlowDebuggerController.isOpen.value).isTrue()

        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebugger.broadcastAuthToken = null
        val noIdJson = """{"flows":[{"id":"no_id","name":"NoId","steps":[]}]}"""
        val matchJson = """{"app_id":"com.example.sec","flows":[{"id":"ext_ok","name":"ExtOk","steps":[]}]}"""
        val relCtx = ctx(false)
        receiver.onReceive(relCtx, mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.ACTION"
            every { getStringExtra("manifest") } returns noIdJson
            every { getStringExtra("action") } returns "load"
        })
        assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")

        val tempDir = Files.createTempDirectory("fd_sec_reload").toFile()
        try {
            FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = tempDir
            val sharedDefault = File(tempDir, "flows.json").apply { writeText(noIdJson) }
            val pkgFile = File(tempDir, "flows_com.example.sec.json").apply { writeText(matchJson) }
            val oversized = File(tempDir, "big.json").apply { writeBytes(ByteArray(1_048_577) { ' '.code.toByte() }) }
            val exactMax = File(tempDir, "exact_max.json").apply {
                val base = """{"app_id":"com.example.sec","flows":[{"id":"max_ok","name":"MaxOk","steps":[]}]}"""
                writeText(base.padEnd(1_048_576, ' '))
            }
            FlowDebuggerBroadcastReceiver.defaultHotReloadPath = sharedDefault.absolutePath
            val disp = StandardTestDispatcher()
            val secReceiver = FlowDebuggerBroadcastReceiver(disp, disp)

            secReceiver.onReceive(ctx(true), mockk<Intent>(relaxed = true).apply {
                every { action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
                every { getStringExtra("file") } returns exactMax.absolutePath
            })
            disp.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("max_ok")

            FlowDebuggerController.resetForTesting()
            FlowDebuggerController.setTargetAppId("com.example.sec")
            secReceiver.onReceive(ctx(true), mockk<Intent>(relaxed = true).apply {
                every { action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
                every { getStringExtra("file") } returns oversized.absolutePath
            })
            disp.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")

            secReceiver.onReceive(ctx(true), mockk<Intent>(relaxed = true).apply {
                every { action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
                every { getStringExtra("file") } returns sharedDefault.absolutePath
            })
            disp.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")

            sharedDefault.delete()
            secReceiver.onReceive(ctx(true), mockk<Intent>(relaxed = true).apply {
                every { action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
                every { getStringExtra("file") } returns null
            })
            disp.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("ext_ok")
            assertThat(pkgFile.exists()).isTrue()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `FD-08 target_platform resolves thresholds and preserves custom minTouchTargetDp across actions`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebugger.isInitialized = true
        val ctx = mockk<Context>().apply { every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE } }
        fun intent(action: String, extras: Map<String, Any?> = emptyMap()) = mockk<Intent>(relaxed = true).apply {
            every { this@apply.action } returns action
            every { getStringExtra(any()) } answers { extras[firstArg()] as? String }
            every { getIntExtra(any(), any()) } answers { (extras[firstArg()] as? Int) ?: secondArg() }
            every { getBooleanExtra(any(), any()) } answers { (extras[firstArg()] as? Boolean) ?: secondArg() }
            every { hasExtra(any()) } answers { extras.containsKey(firstArg()) }
        }

        FlowDebuggerController.setMinTouchTargetDp(44)
        for ((i, expectTouchOn, expectAuditErr) in listOf(
            Triple(intent("com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_ON"), true, false),
            Triple(intent("com.jefferyforbes.flowdebugger.AUDIT_LAYOUT"), false, true),
            Triple(intent("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to "toggle", "touch_bounds" to true)), true, false),
            Triple(intent("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to "touch_bounds_on")), true, false),
            Triple(intent("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to "audit_layout")), false, true)
        )) {
            FlowDebuggerController.setTouchTargetOverlayEnabled(false)
            FlowDebuggerController.clearError()
            receiver.onReceive(ctx, i)
            assertThat(FlowDebuggerController.minTouchTargetDp.value).isEqualTo(44)
            if (expectTouchOn) assertThat(FlowDebuggerController.isTouchTargetOverlayEnabled.value).isTrue()
            if (expectAuditErr) assertThat(FlowDebuggerController.lastError.value).contains("No active activity")
        }

        receiver.onReceive(ctx, intent("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to "toggle", "target_platform" to "desktop")))
        assertThat(FlowDebuggerController.minTouchTargetDp.value).isEqualTo(24)

        val matrix = listOf("  iOS  " to 44, "desktop" to 24, "macos" to 24, "web" to 24, "android" to 48, "other" to null)
        for ((plat, expected) in matrix) {
            assertThat(receiver.resolveMinTouchTargetOrNull(intent("A", mapOf("target_platform" to plat)))).isEqualTo(expected)
        }
        assertThat(receiver.resolveMinTouchTargetOrNull(intent("A", mapOf("min_touch_target" to 0, "target_dp" to 36)))).isEqualTo(36)
        assertThat(receiver.resolveMinTouchTargetOrNull(intent("A", mapOf("target_dp" to 0)))).isNull()
    }

    @Test
    fun `command maps and parser validation cover remaining action and boundary branches`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebugger.isInitialized = true
        FlowDebuggerController.loadPreset(
            FlowDefinition("p", "P", steps = listOf(FlowStep("S0", StepType.ROUTE, "r0"), FlowStep("S1", StepType.ROUTE, "r1"))),
            autoExecuteFirstStep = false
        )
        val ctx = mockk<Context>().apply { every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE } }
        fun send(action: String, extras: Map<String, Any?> = emptyMap()) {
            val i = mockk<Intent>(relaxed = true).apply {
                every { this@apply.action } returns action
                every { getStringExtra(any()) } answers { extras[firstArg()] as? String }
                every { getIntExtra(any(), any()) } answers { (extras[firstArg()] as? Int) ?: secondArg() }
                every { getBooleanExtra(any(), any()) } answers { (extras[firstArg()] as? Boolean) ?: secondArg() }
                every { hasExtra(any()) } answers { extras.containsKey(firstArg()) }
            }
            receiver.onReceive(ctx, i)
        }

        for (cmd in listOf("TOGGLE_TOUCH_BOUNDS", "TOGGLE_LAYOUT_BOUNDS", "STEP_NEXT", "STEP_PREV")) {
            send("com.jefferyforbes.flowdebugger.$cmd")
        }
        send("com.jefferyforbes.flowdebugger.SET_DELAY", mapOf("delay" to 0))
        assertThat(FlowDebuggerController.delaySeconds.value).isEqualTo(3)
        send("com.jefferyforbes.flowdebugger.SET_DELAY", mapOf("delay" to 5))
        assertThat(FlowDebuggerController.delaySeconds.value).isEqualTo(5)

        for (sub in listOf("open_drawer", "close_drawer", "touch_bounds_off", "toggle_touch_bounds", "layout_bounds_on", "layout_bounds_off", "toggle_layout_bounds", "unknown_cmd")) {
            send("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to sub))
        }
        val openBeforeSub = FlowDebuggerController.isOpen.value
        for (sub in listOf("state_toggle", "state-toggle", "scenario")) {
            send("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to sub, "toggle_key" to "sub_$sub", "toggle_value" to "true"))
            assertThat(FlowDebuggerController.stateToggles.value).containsEntry("sub_$sub", true)
            assertThat(FlowDebuggerController.isOpen.value).isEqualTo(openBeforeSub)
        }
        for (clr in listOf("clear_toggles", "reset_toggles")) {
            send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("toggle_key" to "pre_clr", "toggle_value" to "true"))
            assertThat(FlowDebuggerController.stateToggles.value).containsEntry("pre_clr", true)
            send("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to clr))
            assertThat(FlowDebuggerController.stateToggles.value).isEmpty()
            assertThat(FlowDebuggerController.isOpen.value).isEqualTo(openBeforeSub)
        }
        send("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to "load", "state_toggles" to "k_load=true"))
        assertThat(FlowDebuggerController.stateToggles.value).containsEntry("k_load", true)
        assertThat(FlowDebuggerController.isOpen.value).isEqualTo(openBeforeSub)
        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to "load", "state_toggles" to "k=bad"))
        assertThat(FlowDebuggerController.lastError.value).isNotNull()

        send("com.jefferyforbes.flowdebugger.ACTION", mapOf("touch_bounds" to "bad", "layout_bounds" to "bad"))
        assertThat(FlowDebuggerController.isOpen.value).isTrue()
        assertThat(FlowDebuggerController.isTouchTargetOverlayEnabled.value).isFalse()
        assertThat(FlowDebuggerController.isLayoutBoundsEnabled.value).isFalse()

        send("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to "set_delay", "delay" to 7, "touch_bounds" to false, "layout_bounds" to true, "state_toggles" to "k=true"))
        assertThat(FlowDebuggerController.delaySeconds.value).isEqualTo(7)
        assertThat(FlowDebuggerController.isLayoutBoundsEnabled.value).isTrue()

        FlowDebuggerController.clearError()
        val openPreToggle = FlowDebuggerController.isOpen.value
        send("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to "toggle", "state_toggles" to "k=bad_bool"))
        assertThat(FlowDebuggerController.isOpen.value).isEqualTo(openPreToggle)
        assertThat(FlowDebuggerController.lastError.value).isNotNull()
        send("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to "toggle", "state_toggles" to "k_ok_tog=true"))
        assertThat(FlowDebuggerController.isOpen.value).isEqualTo(!openPreToggle)
        assertThat(FlowDebuggerController.stateToggles.value).containsEntry("k_ok_tog", true)

        // Test boolean extra fallback paths (true, false, ambiguous int 1/0/2)
        val boolIntent = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.ACTION"
            every { getStringExtra(any()) } returns null
            every { hasExtra("touch_bounds") } returns true
            every { hasExtra("layout_bounds") } returns true
            every { getBooleanExtra("touch_bounds", false) } returns false
            every { getBooleanExtra("touch_bounds", true) } returns true
            every { getIntExtra("touch_bounds", Int.MIN_VALUE) } returns 1
            every { getBooleanExtra("layout_bounds", any()) } returns true
        }
        receiver.onReceive(ctx, boolIntent)
        assertThat(FlowDebuggerController.isTouchTargetOverlayEnabled.value).isTrue()
        every { boolIntent.getIntExtra("touch_bounds", Int.MIN_VALUE) } returns 0
        receiver.onReceive(ctx, boolIntent)
        assertThat(FlowDebuggerController.isTouchTargetOverlayEnabled.value).isFalse()
        every { boolIntent.getIntExtra("touch_bounds", Int.MIN_VALUE) } returns 2
        every { boolIntent.hasExtra("reset_existing") } returns true
        every { boolIntent.getBooleanExtra("reset_existing", any()) } returns true
        val openBeforeResetToggle = FlowDebuggerController.isOpen.value
        receiver.onReceive(ctx, boolIntent)
        assertThat(FlowDebuggerController.isOpen.value).isEqualTo(!openBeforeResetToggle)
        assertThat(FlowDebuggerController.stateToggles.value).isEmpty()

        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE")
        assertThat(FlowDebuggerController.lastError.value).contains("No valid scenario")

        val sixtyFourToggles = (1..64).joinToString(",") { "f_$it=true" }
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_toggles" to sixtyFourToggles))
        assertThat(FlowDebuggerController.stateToggles.value).hasSize(64)
        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("toggle_key" to "f_65", "toggle_value" to "true"))
        assertThat(FlowDebuggerController.lastError.value).contains("Combined state exceeds")
        FlowDebuggerController.clearScenarioState()

        val sixtyFourJson = (1..64).joinToString(",", "{", "}") { "\"j$it\":true" }
        val sixtyFiveJson = (1..65).joinToString(",", "{", "}") { "\"k$it\":true" }
        val sixtyFiveExtrasJson = (1..65).joinToString(",", "{", "}") { "\"e$it\":\"v\"" }
        val maxVal = "a".repeat(256)
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("scenario_id" to "sc_ok", "scenario" to "  sp_k  =  $maxVal  "))
        assertThat(FlowDebuggerController.activeScenario.value).isEqualTo("sc_ok")
        assertThat(FlowDebuggerController.stateExtras.value["sp_k"]).hasSize(256)
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("scenario" to "sc_only"))
        assertThat(FlowDebuggerController.activeScenario.value).isEqualTo("sc_only")
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("scenario_id" to "sc_win", "scenario" to "sc_lose"))
        assertThat(FlowDebuggerController.activeScenario.value).isEqualTo("sc_win")
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("toggle_key" to "  tk_sp  ", "toggle_value" to "true"))
        assertThat(FlowDebuggerController.stateToggles.value).containsEntry("tk_sp", true)
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_key" to "sk_bool", "state_value" to "true"))
        assertThat(FlowDebuggerController.stateToggles.value).containsEntry("sk_bool", true)
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_key" to "sk_ok", "state_value" to "  $maxVal  "))
        assertThat(FlowDebuggerController.stateExtras.value["sk_ok"]).hasSize(256)
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_toggles" to "  {\"jb\":\"true\", \"jf\":false}  ", "state_extras" to "{\"ex\":\"$maxVal\"}"))
        assertThat(FlowDebuggerController.stateToggles.value).containsEntry("jb", true).containsEntry("jf", false)
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_toggles" to "{k_len:true}"))
        assertThat(FlowDebuggerController.stateToggles.value).containsEntry("k_len", true)
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_toggles" to " ca = true , cb = false ", "state_extras" to "  ea  =  1  , eb = 2 "))
        assertThat(FlowDebuggerController.stateToggles.value).containsEntry("ca", true).containsEntry("cb", false)
        assertThat(FlowDebuggerController.stateExtras.value).containsEntry("ea", "1").containsEntry("eb", "2")
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("reset_existing" to true, "scenario_id" to "sc_reset"))
        assertThat(FlowDebuggerController.activeScenario.value).isEqualTo("sc_reset")
        assertThat(FlowDebuggerController.stateToggles.value).isEmpty()
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("reset_existing" to true, "toggle_key" to "t_r", "toggle_value" to "true"))
        assertThat(FlowDebuggerController.stateToggles.value).containsExactlyEntriesOf(mapOf("t_r" to true))
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("reset_existing" to true, "state_key" to "e_r", "state_value" to "v_r"))
        assertThat(FlowDebuggerController.stateExtras.value).containsExactlyEntriesOf(mapOf("e_r" to "v_r"))
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("reset_existing" to true, "state_toggles" to sixtyFourJson))
        assertThat(FlowDebuggerController.stateToggles.value).hasSize(64)
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("reset_existing" to true, "state_toggles" to "{\"jb\":\"true\"}".padEnd(16_384, ' ')))
        assertThat(FlowDebuggerController.stateToggles.value).hasSize(1)

        val snapshotToggles = FlowDebuggerController.stateToggles.value
        val snapshotExtras = FlowDebuggerController.stateExtras.value
        val snapshotScenario = FlowDebuggerController.activeScenario.value
        for (badExtras in listOf(
            mapOf("scenario_id" to "should_not_apply", "reset_existing" to "1"),
            mapOf("scenario_id" to "should_not_apply", "reset_existing" to "false", "toggle_key" to "bad key", "toggle_value" to "true"),
            mapOf("scenario_id" to "should_not_apply", "reset" to "2"),
            mapOf("scenario_id" to "should_not_apply", "clear_toggles" to "a\nb"),
            mapOf("toggle_key" to "should_not_apply", "toggle_value" to "true", "scenario_id" to "a\nb"),
            mapOf("toggle_key" to "should_not_apply", "toggle_value" to "true", "scenario_id" to null),
            mapOf("scenario_id" to "should_not_apply", "scenario" to "=val"),
            mapOf("scenario_id" to "should_not_apply", "scenario" to "bad key=1"),
            mapOf("scenario_id" to "should_not_apply", "scenario" to "k="),
            mapOf("scenario_id" to "should_not_apply", "scenario" to "k=${"a".repeat(257)}"),
            mapOf("scenario_id" to "should_not_apply", "toggle_key" to "bad key", "toggle_value" to "true"),
            mapOf("scenario_id" to "should_not_apply", "toggle_key" to "tk", "toggle_value" to "a\nb"),
            mapOf("scenario_id" to "should_not_apply", "toggle_key" to "tk", "toggle_value" to "bad"),
            mapOf("scenario_id" to "should_not_apply", "toggle_key" to "tk", "value" to "not_bool"),
            mapOf("scenario_id" to "should_not_apply", "state_key" to "sk", "state_value" to "a\nb"),
            mapOf("scenario_id" to "should_not_apply", "state_key" to "sk", "state_value" to "x".repeat(257)),
            mapOf("scenario_id" to "should_not_apply", "state_key" to "sk"),
            mapOf("scenario_id" to "should_not_apply", "state_toggles" to ""),
            mapOf("state_toggles" to "{}"),
            mapOf("scenario_id" to "should_not_apply", "state_toggles" to " ".repeat(16_385)),
            mapOf("scenario_id" to "should_not_apply", "state_toggles" to """{"bad key":true}"""),
            mapOf("scenario_id" to "should_not_apply", "state_toggles" to """{"a":[1]}"""),
            mapOf("scenario_id" to "should_not_apply", "state_toggles" to sixtyFiveJson),
            mapOf("scenario_id" to "should_not_apply", "state_extras" to sixtyFiveExtrasJson),
            mapOf("scenario_id" to "should_not_apply", "state_toggles" to "[1,2]"),
            mapOf("scenario_id" to "should_not_apply", "state_toggles" to "=1"),
            mapOf("scenario_id" to "should_not_apply", "state_toggles" to "a=true,"),
            mapOf("scenario_id" to "should_not_apply", "state_toggles" to ",a=true"),
            mapOf("scenario_id" to "should_not_apply", "state_toggles" to "a=true,$sixtyFourToggles"),
            mapOf("scenario_id" to "should_not_apply", "state_extras" to """{"k":123}"""),
            mapOf("scenario_id" to "should_not_apply", "state_extras" to """{"k":"${"x".repeat(257)}"}"""),
            mapOf("scenario_id" to "should_not_apply", "state_extras" to "k=a\nb"),
            mapOf("scenario_id" to "should_not_apply", "state_extras" to "k=")
        )) {
            FlowDebuggerController.clearError()
            send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", badExtras)
            assertThat(FlowDebuggerController.lastError.value).isNotNull()
            if (badExtras["state_toggles"] == "=1" || badExtras["state_toggles"] == ",a=true") {
                assertThat(FlowDebuggerController.lastError.value).contains("Malformed entry")
            }
            if (badExtras["state_toggles"] == "a=true,$sixtyFourToggles") {
                assertThat(FlowDebuggerController.lastError.value).contains("'state_toggles' exceeds 64 entries")
            }
            if (badExtras["scenario"] == "=val") assertThat(FlowDebuggerController.lastError.value).contains("Invalid toggle key")
            assertThat(FlowDebuggerController.activeScenario.value).isEqualTo(snapshotScenario)
            assertThat(FlowDebuggerController.stateToggles.value).isEqualTo(snapshotToggles)
            assertThat(FlowDebuggerController.stateExtras.value).isEqualTo(snapshotExtras)
        }

        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("reset_existing" to true))
        assertThat(FlowDebuggerController.stateExtras.value).isEmpty()

        val dispatched = mutableListOf<FlowStep>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatched.add(it) }
        val validStepJson = """{"name":"StepJ","type":"ROUTE","target":"home","unknown_field":123}"""
        val maxLenStepJson = validStepJson.padEnd(16_384, ' ')
        val maxNameStep = """{"name":"$maxVal","type":"ROUTE","target":"$maxVal"}"""
        val validDispatchCases = listOf(
            mapOf("step" to maxLenStepJson) to Triple("StepJ", StepType.ROUTE, "home"),
            mapOf("step" to maxNameStep) to Triple(maxVal, StepType.ROUTE, maxVal),
            mapOf("type" to "route", "name" to "   ", "target" to "home") to Triple("dispatch_step", StepType.ROUTE, "home"),
            mapOf("step_type" to "activity", "name" to "  ActStep  ", "target" to "  com.example.MainActivity  ") to Triple("ActStep", StepType.ACTIVITY, "com.example.MainActivity"),
            mapOf("step_type" to "deeplink", "target" to "app://home") to Triple("dispatch_step", StepType.DEEPLINK, "app://home"),
            mapOf("step_type" to "deep_link", "target" to "app://home2") to Triple("dispatch_step", StepType.DEEPLINK, "app://home2"),
            mapOf("step_type" to "deep-link", "target" to "app://home3") to Triple("dispatch_step", StepType.DEEPLINK, "app://home3"),
            mapOf("step_type" to "broadcast", "target" to "com.other.ACTION") to Triple("dispatch_step", StepType.BROADCAST, "com.other.ACTION"),
            mapOf("step_type" to "broadcast", "target" to PlatformDispatcher.APPLY_STATE_ACTION) to Triple("dispatch_step", StepType.BROADCAST, PlatformDispatcher.APPLY_STATE_ACTION),
            mapOf("step_type" to "action", "target" to "") to Triple("dispatch_step", StepType.BROADCAST, ""),
            mapOf("step_type" to "scenario", "target" to "") to Triple("dispatch_step", StepType.BROADCAST, ""),
            mapOf("step_type" to "state_toggle", "target" to "") to Triple("dispatch_step", StepType.BROADCAST, ""),
            mapOf("step_type" to "state-toggle", "target" to "") to Triple("dispatch_step", StepType.BROADCAST, "")
        )
        for ((extras, expected) in validDispatchCases) {
            val countBefore = dispatched.size
            send("com.jefferyforbes.flowdebugger.DISPATCH_STEP", extras)
            assertThat(dispatched).hasSize(countBefore + 1)
            val last = dispatched.last()
            assertThat(Triple(last.name, last.type, last.target)).isEqualTo(expected)
        }
        send("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to "dispatch_step", "step" to validStepJson))
        assertThat(dispatched.last().name).isEqualTo("StepJ")

        val badDispatchCases = listOf(
            mapOf("step" to " ".repeat(16_385)),
            mapOf("target" to "home"),
            mapOf("step_type" to "a\nb", "target" to "home"),
            mapOf("step_type" to "route", "target" to "a\nb"),
            mapOf("step_type" to "route", "target" to "home", "name" to "a\nb"),
            mapOf("step_type" to "activity", "target" to ""),
            mapOf("step_type" to "broadcast", "target" to "com.jefferyforbes.flowdebugger.TOGGLE"),
            mapOf("step" to """{"name":" ","type":"ROUTE","target":"home"}"""),
            mapOf("step" to """{"name":"${"n".repeat(257)}","type":"ROUTE","target":"home"}"""),
            mapOf("step" to """{"name":"ok","type":"ROUTE","target":"${"t".repeat(257)}"}"""),
            mapOf("step" to """{"name":"ok","type":"ROUTE","target":"home","scenario_id":"bad scenario!"}"""),
            mapOf("step" to """{"name":"ok","type":"ROUTE","target":"home","state_toggles":{"bad key":true}}"""),
            mapOf("step" to """{"name":"ok","type":"ROUTE","target":"home","extras":{"bad key":"v"}}"""),
            mapOf("step" to """{"name":"ok","type":"ROUTE","target":"home","state_toggles":$sixtyFiveJson}"""),
            mapOf("step" to """{"name":"ok","type":"ROUTE","target":"home","extras":$sixtyFiveExtrasJson}"""),
            mapOf("step_type" to "route", "target" to "home", "scenario_id" to "bad scenario!")
        )
        for (badStep in badDispatchCases) {
            val countBefore = dispatched.size
            FlowDebuggerController.clearError()
            send("com.jefferyforbes.flowdebugger.DISPATCH_STEP", badStep)
            assertThat(dispatched).hasSize(countBefore)
            assertThat(FlowDebuggerController.lastError.value).isNotNull()
        }
        assertThat(FlowDebuggerController.lastError.value).contains("scenario_id")
    }

    @Test
    fun `default main dispatcher defers inline hot reload when main looper exists and reset cancels active job`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebugger.isInitialized = true
        mockkStatic(Looper::class)
        every { Looper.getMainLooper() } returns mockk<Looper>()

        val defaultReceiver = FlowDebuggerBroadcastReceiver()
        val ctx = mockk<Context>().apply {
            every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        }
        val inlineIntent = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
            every { getStringExtra(any()) } returns null
            every { getStringExtra("manifest") } returns """{"flows":[{"id":"looper_flow","name":"Looper","steps":[]}]}"""
        }

        defaultReceiver.onReceive(ctx, inlineIntent)
        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("default_empty")
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(FlowDebuggerController.allPresets.value.map { it.id }).containsExactly("looper_flow")

        FlowDebuggerController.resetForTesting()
        val pausedDisp = StandardTestDispatcher()
        val pausedReceiver = FlowDebuggerBroadcastReceiver(ioDispatcher = pausedDisp, mainDispatcher = pausedDisp)
        pausedReceiver.onReceive(ctx, inlineIntent)
        val pendingJob = FlowDebuggerBroadcastReceiver.activeHotReloadJob
        assertThat(pendingJob).isNotNull()
        FlowDebuggerBroadcastReceiver.sentFromUidProvider = { 1000 }
        assertThat(FlowDebuggerBroadcastReceiver.sentFromUidProvider).isNotNull()
        FlowDebuggerBroadcastReceiver.myUidProvider = { 9999 }

        FlowDebuggerBroadcastReceiver.resetForTesting()
        assertThat(pendingJob?.isCancelled).isTrue()
        assertThat(FlowDebuggerBroadcastReceiver.myUidProvider()).isNotEqualTo(9999)
    }

    @Test
    fun `hot reload file enforces exact 1MiB boundary and records file metadata only on valid manifest`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebugger.isInitialized = true
        val disp = StandardTestDispatcher()
        val testReceiver = FlowDebuggerBroadcastReceiver(ioDispatcher = disp, mainDispatcher = disp)
        val tempDir = Files.createTempDirectory("fd_hot_reload_exact").toFile()
        try {
            FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = tempDir
            val ctx = mockk<Context>().apply {
                every { packageName } returns "com.example.hr"
                every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
            }

            val badFile = File(tempDir, "bad.json").apply { writeText("{not-json") }
            val badIntent = mockk<Intent>(relaxed = true).apply {
                every { action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
                every { getStringExtra(any()) } returns null
                every { getStringExtra("file") } returns badFile.absolutePath
            }
            testReceiver.onReceive(ctx, badIntent)
            disp.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.hasExplicitHotReload).isFalse()
            assertThat(FlowDebuggerController.lastHotReloadModifiedMs).isEqualTo(-1L)

            val baseJson = """{"flows":[{"id":"max_1mb","name":"Max1MB","steps":[]}]}"""
            val exactOneMiB = baseJson + " ".repeat(1_048_576 - baseJson.toByteArray().size)
            val maxFile = File(tempDir, "exact_1mb.json").apply { writeText(exactOneMiB) }
            assertThat(maxFile.length()).isEqualTo(1_048_576L)
            val okIntent = mockk<Intent>(relaxed = true).apply {
                every { action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
                every { getStringExtra(any()) } returns null
                every { getStringExtra("file") } returns maxFile.absolutePath
            }
            testReceiver.onReceive(ctx, okIntent)
            disp.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("max_1mb")
            assertThat(FlowDebuggerController.hasExplicitHotReload).isTrue()
            assertThat(FlowDebuggerController.lastHotReloadModifiedMs).isEqualTo(maxFile.lastModified())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `rejects null applicationInfo and covers composite thresholds, state mutation edge cases, and dispatch errors`() {
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        FlowDebugger.isInitialized = true
        FlowDebugger.isEnabledInRelease = true

        val nullAppInfoCtx = mockk<Context>().apply {
            every { applicationInfo } returns null
        }
        val toggleIntent = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.TOGGLE"
        }
        receiver.onReceive(nullAppInfoCtx, toggleIntent)
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        val ctx = mockk<Context>().apply {
            every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        }
        fun send(action: String, extras: Map<String, Any?> = emptyMap()) {
            val i = mockk<Intent>(relaxed = true).apply {
                every { this@apply.action } returns action
                every { getStringExtra(any()) } answers { extras[firstArg()] as? String }
                every { getIntExtra(any(), any()) } answers { (extras[firstArg()] as? Int) ?: secondArg() }
                every { getBooleanExtra(any(), any()) } answers { (extras[firstArg()] as? Boolean) ?: secondArg() }
                every { hasExtra(any()) } answers { extras.containsKey(firstArg()) }
            }
            receiver.onReceive(ctx, i)
        }

        send("com.jefferyforbes.flowdebugger.AUDIT_LAYOUT", mapOf("min_touch_target" to 32))
        assertThat(FlowDebuggerController.minTouchTargetDp.value).isEqualTo(32)
        send("com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_ON", mapOf("min_touch_target" to 40))
        assertThat(FlowDebuggerController.minTouchTargetDp.value).isEqualTo(40)
        send("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to "audit_layout", "min_touch_target" to 28))
        assertThat(FlowDebuggerController.minTouchTargetDp.value).isEqualTo(28)
        send("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to "touch_bounds_on", "min_touch_target" to 36))
        assertThat(FlowDebuggerController.minTouchTargetDp.value).isEqualTo(36)

        for (subAction in listOf("state_toggle", "state-toggle", "scenario")) {
            FlowDebuggerController.clearError()
            send("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to subAction))
            assertThat(FlowDebuggerController.lastError.value).contains("No valid scenario")
        }

        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.ACTION", mapOf("action" to "toggle", "clear_toggles" to "false"))
        assertThat(FlowDebuggerController.isOpen.value).isFalse()
        assertThat(FlowDebuggerController.lastError.value).contains("No valid scenario")

        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("reset_existing" to "true\n"))
        assertThat(FlowDebuggerController.lastError.value).contains("Invalid control characters in 'reset_existing'")

        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("scenario_id" to "promo_only"))
        assertThat(FlowDebuggerController.activeScenario.value).isEqualTo("promo_only")
        assertThat(FlowDebuggerController.lastError.value).isNull()

        FlowDebuggerController.clearScenarioState()
        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("scenario" to "bad scenario!", "toggle_key" to "k", "toggle_value" to "true"))
        assertThat(FlowDebuggerController.stateToggles.value).isEmpty()
        assertThat(FlowDebuggerController.lastError.value).isNotNull()

        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("toggle_key" to "bad key!"))
        assertThat(FlowDebuggerController.lastError.value).contains("Invalid toggle key 'bad key!'")

        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("toggle_key" to 123))
        assertThat(FlowDebuggerController.lastError.value).contains("Invalid toggle key ''")

        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_key" to "k", "state_value" to "v\u0007"))
        assertThat(FlowDebuggerController.lastError.value).contains("Invalid control characters in 'state_value'")
        assertThat(FlowDebuggerController.stateExtras.value).isEmpty()

        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_toggles" to "[1,2,3]"))
        assertThat(FlowDebuggerController.lastError.value).contains("Malformed entry '[1'")

        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_toggles" to "a=true\n"))
        assertThat(FlowDebuggerController.lastError.value).contains("Invalid control characters in 'state_toggles'")
        assertThat(FlowDebuggerController.stateToggles.value).isEmpty()

        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_toggles" to """{"spaced_flag":" true "}"""))
        assertThat(FlowDebuggerController.stateToggles.value["spaced_flag"]).isTrue()

        FlowDebuggerController.clearScenarioState()
        val sixtyFourExtrasJson = (1..64).joinToString(",", "{", "}") { "\"ex_$it\":\"v_$it\"" }
        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_extras" to sixtyFourExtrasJson))
        assertThat(FlowDebuggerController.lastError.value).isNull()
        assertThat(FlowDebuggerController.stateExtras.value).hasSize(64)

        FlowDebuggerController.clearScenarioState()
        val fortyToggles = (1..40).joinToString(",") { "t_$it=true" }
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_toggles" to fortyToggles))
        assertThat(FlowDebuggerController.stateToggles.value).hasSize(40)
        val thirtyMoreToggles = (41..70).joinToString(",") { "t_$it=true" }
        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.STATE_TOGGLE", mapOf("state_toggles" to thirtyMoreToggles))
        assertThat(FlowDebuggerController.stateToggles.value).hasSize(40)
        assertThat(FlowDebuggerController.lastError.value).contains("Combined state exceeds 64 entries")

        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.DISPATCH_STEP", mapOf("step_type" to "route", "target" to "/home\n"))
        assertThat(FlowDebuggerController.lastError.value).contains("Invalid control characters in 'target'")
        FlowDebuggerController.clearError()
        send("com.jefferyforbes.flowdebugger.DISPATCH_STEP", mapOf("step_type" to "route", "target" to "/home", "name" to "bad\nname"))
        assertThat(FlowDebuggerController.lastError.value).contains("Invalid control characters in 'name'")
    }

    @Test
    fun `blank non-null broadcastAuthToken fails closed even with matching auth_token and resetForTesting cancels active job`() {
        val releaseCtx = mockk<Context>().apply {
            every { applicationInfo } returns ApplicationInfo().apply { flags = 0 }
        }
        val debugCtx = mockk<Context>().apply {
            every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        }
        fun toggleIntentWithToken(token: String?): Intent = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.TOGGLE"
            every { getStringExtra("auth_token") } returns token
        }

        FlowDebuggerBroadcastReceiver.sdkIntOverride = 34
        FlowDebuggerBroadcastReceiver.myUidProvider = { 1000 }
        FlowDebuggerBroadcastReceiver.sentFromUidProvider = { 1000 }
        FlowDebugger.isEnabledInRelease = true
        FlowDebugger.allowExternalBroadcastsInRelease = true

        for (blankToken in listOf("", "   ")) {
            FlowDebugger.broadcastAuthToken = blankToken
            FlowDebuggerController.close()
            receiver.onReceive(releaseCtx, toggleIntentWithToken(blankToken))
            assertThat(FlowDebuggerController.isOpen.value).isFalse()
            receiver.onReceive(debugCtx, toggleIntentWithToken(blankToken))
            assertThat(FlowDebuggerController.isOpen.value).isFalse()
            receiver.onReceive(releaseCtx, toggleIntentWithToken(null))
            assertThat(FlowDebuggerController.isOpen.value).isFalse()
        }

        FlowDebugger.broadcastAuthToken = null
        receiver.onReceive(releaseCtx, toggleIntentWithToken(null))
        assertThat(FlowDebuggerController.isOpen.value).isTrue()

        val tempDir = Files.createTempDirectory("fd_reset_job").toFile()
        try {
            val delayedDispatcher = StandardTestDispatcher()
            val delayedReceiver = FlowDebuggerBroadcastReceiver(delayedDispatcher, delayedDispatcher)
            FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = tempDir
            FlowDebuggerBroadcastReceiver.defaultHotReloadPath = File(tempDir, "flows.json").absolutePath
            val pkgFile = File(tempDir, "flows_com.example.reset.json").apply {
                writeText("""{"app_id":"com.example.reset","flows":[{"id":"should_cancel","name":"Cancel","steps":[]}]}""")
            }
            val hotReloadIntent = mockk<Intent>(relaxed = true).apply {
                every { action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
                every { getStringExtra("file") } returns pkgFile.absolutePath
            }
            delayedReceiver.onReceive(debugCtx, hotReloadIntent)
            val scheduledJob = FlowDebuggerBroadcastReceiver.activeHotReloadJob
            assertThat(scheduledJob).isNotNull()
            FlowDebuggerBroadcastReceiver.resetForTesting()
            assertThat(scheduledJob?.isCancelled).isTrue()
            assertThat(FlowDebuggerBroadcastReceiver.activeHotReloadJob).isNull()
            assertThat(FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory).isEqualTo(File("/data/local/tmp"))
            assertThat(FlowDebuggerBroadcastReceiver.defaultHotReloadPath).isEqualTo(FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH)
            delayedDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `release builds on API below 34 reject tokenless broadcasts including API 33`() {
        val releaseCtx = mockk<Context>().apply {
            every { applicationInfo } returns ApplicationInfo().apply { flags = 0 }
        }
        fun toggleIntentWithToken(token: String?): Intent = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.TOGGLE"
            every { getStringExtra("auth_token") } returns token
        }

        FlowDebugger.isEnabledInRelease = true
        FlowDebugger.allowExternalBroadcastsInRelease = false
        FlowDebugger.broadcastAuthToken = null
        FlowDebuggerBroadcastReceiver.sdkIntOverride = 32
        FlowDebuggerController.close()
        receiver.onReceive(releaseCtx, toggleIntentWithToken(null))
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        FlowDebuggerBroadcastReceiver.sdkIntOverride = 33
        FlowDebugger.allowExternalBroadcastsInRelease = true
        FlowDebugger.broadcastAuthToken = null
        FlowDebuggerController.close()
        receiver.onReceive(releaseCtx, toggleIntentWithToken(null))
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        FlowDebugger.allowExternalBroadcastsInRelease = false
        FlowDebuggerController.close()
        receiver.onReceive(releaseCtx, toggleIntentWithToken(null))
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        FlowDebugger.broadcastAuthToken = "rel-secret"
        FlowDebuggerController.close()
        receiver.onReceive(releaseCtx, toggleIntentWithToken("rel-secret"))
        assertThat(FlowDebuggerController.isOpen.value).isTrue()

        FlowDebugger.allowExternalBroadcastsInRelease = true
        FlowDebugger.broadcastAuthToken = "rel-secret"
        FlowDebuggerController.close()
        receiver.onReceive(releaseCtx, toggleIntentWithToken("rel-secret"))
        assertThat(FlowDebuggerController.isOpen.value).isTrue()
    }

    @Test
    fun `inline manifest extras exceeding MAX_HOT_RELOAD_BYTES are rejected before parsing`() {
        val debugCtx = mockk<Context>().apply {
            every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        }
        val oversizedJson = "x".repeat(FlowDebuggerBroadcastReceiver.MAX_HOT_RELOAD_BYTES.toInt() + 1)
        val actionIntent = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.ACTION"
            every { getStringExtra(any()) } returns null
            every { getStringExtra("manifest") } returns oversizedJson
        }
        FlowDebuggerController.clearError()
        receiver.onReceive(debugCtx, actionIntent)
        assertThat(FlowDebuggerController.lastError.value).contains("exceeds maximum allowed size")

        val hotReloadIntent = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
            every { getStringExtra(any()) } returns null
            every { getStringExtra("manifest") } returns oversizedJson
        }
        FlowDebuggerController.clearError()
        receiver.onReceive(debugCtx, hotReloadIntent)
        assertThat(FlowDebuggerController.lastError.value).contains("exceeds maximum allowed size")
    }

    @Test
    fun `debuggable builds on API below 34 reject tokenless broadcasts when allowExternalBroadcastsInDebug is false`() {
        val debugCtx = mockk<Context>().apply {
            every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        }
        fun toggleIntentWithToken(token: String?): Intent = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.TOGGLE"
            every { getStringExtra("auth_token") } returns token
        }

        FlowDebugger.allowExternalBroadcastsInDebug = false
        FlowDebugger.broadcastAuthToken = null
        FlowDebuggerBroadcastReceiver.sdkIntOverride = 33
        FlowDebuggerController.close()
        receiver.onReceive(debugCtx, toggleIntentWithToken(null))
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        FlowDebugger.broadcastAuthToken = "dbg-secret"
        receiver.onReceive(debugCtx, toggleIntentWithToken("wrong"))
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        receiver.onReceive(debugCtx, toggleIntentWithToken("dbg-secret"))
        assertThat(FlowDebuggerController.isOpen.value).isTrue()
    }
}
