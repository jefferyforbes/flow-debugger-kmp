package com.jefferyforbes.flowdebugger

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.receiver.FlowDebuggerBroadcastReceiver
import com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks
import io.mockk.Ordering
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Test
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.io.File
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class FlowDebuggerBroadcastReceiverTest {

    private val testDispatcher = StandardTestDispatcher()
    private val receiver = FlowDebuggerBroadcastReceiver()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        FlowDebugger.isInitialized = true
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.clearActivityForTesting()
        mockkObject(FlowDebuggerController)
    }

    @After
    fun tearDown() {
        unmockkAll()
        FlowDebugger.resetForTesting()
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
    fun `AndroidManifest registers STATE_TOGGLE, SCENARIO, DISPATCH_STEP and excludes APPLY_STATE`() {
        val manifestFile = listOf(
            File("src/androidMain/AndroidManifest.xml"),
            File("flow-debugger/src/androidMain/AndroidManifest.xml")
        ).first { it.isFile }
        val manifestXml = manifestFile.readText()

        assertThat(manifestXml).contains("com.jefferyforbes.flowdebugger.STATE_TOGGLE")
        assertThat(manifestXml).contains("com.jefferyforbes.flowdebugger.SCENARIO")
        assertThat(manifestXml).contains("com.jefferyforbes.flowdebugger.DISPATCH_STEP")
        assertThat(manifestXml).contains("com.jefferyforbes.flowdebugger.CLEAR_TOGGLES")
        assertThat(manifestXml).doesNotContain("com.jefferyforbes.flowdebugger.APPLY_STATE")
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
}
