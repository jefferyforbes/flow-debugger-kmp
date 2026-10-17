package com.jefferyforbes.flowdebugger

import android.app.Activity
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
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FlowDebuggerBroadcastReceiverTest {

    private val receiver = FlowDebuggerBroadcastReceiver()

    @Before
    fun setUp() {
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
    }

    @Test
    fun `ignores broadcast when application is not debuggable`() {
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
        every { FlowDebuggerController.loadPreset(any()) } returns Unit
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
            FlowDebuggerController.loadPreset(match { it.id == "checkout_flow" })
            FlowDebuggerController.play()
        }
    }
}
