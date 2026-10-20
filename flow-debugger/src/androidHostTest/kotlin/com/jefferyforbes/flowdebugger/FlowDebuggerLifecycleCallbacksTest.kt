package com.jefferyforbes.flowdebugger

import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.os.Build
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.inspector.LayoutBoundsOverlayView
import com.jefferyforbes.flowdebugger.inspector.TouchTargetOverlayView
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FlowDebuggerLifecycleCallbacksTest {

    private val testDispatcher = StandardTestDispatcher()
    private var currentCallbacks: FlowDebuggerLifecycleCallbacks? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.clearActivityForTesting()
        FlowDebuggerLifecycleCallbacks.lastResumedActivityClass = null
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = null
    }

    @After
    fun tearDown() {
        currentCallbacks?.cancelScopeForTesting()
        currentCallbacks = null
        unmockkAll()
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.clearActivityForTesting()
        FlowDebuggerLifecycleCallbacks.lastResumedActivityClass = null
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = null
        Dispatchers.resetMain()
    }

    open class TestActivityA : Activity()
    open class TestActivityB : Activity()

    private inline fun <reified T : Activity> createTypedMockActivity(
        isFinishing: Boolean = false,
        isDestroyed: Boolean = false
    ): T {
        val activity = mockk<T>(relaxed = true)
        val window = mockk<Window>(relaxed = true)
        val decorView = mockk<ViewGroup>(relaxed = true)
        val vto = mockk<ViewTreeObserver>(relaxed = true)
        val resources = mockk<Resources>(relaxed = true)
        val displayMetrics = DisplayMetrics().apply {
            density = 2.0f
            widthPixels = 1080
            heightPixels = 1920
        }
        every { resources.displayMetrics } returns displayMetrics
        every { activity.resources } returns resources
        every { vto.isAlive } returns true
        every { decorView.viewTreeObserver } returns vto
        every { window.decorView } returns decorView
        every { activity.window } returns window
        every { activity.isFinishing } returns isFinishing
        every { activity.isDestroyed } returns isDestroyed
        every { activity.packageName } returns "com.example.host"
        every { activity.runOnUiThread(any()) } answers { (firstArg() as Runnable).run() }
        return activity
    }

    private fun createMockActivity(isFinishing: Boolean = false, isDestroyed: Boolean = false): Activity {
        return createTypedMockActivity<Activity>(isFinishing, isDestroyed)
    }

    @Test
    fun `predictive back callback registers on API 33 when drawer opens and unregisters when drawer closes`() {
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = Build.VERSION_CODES.TIRAMISU
        val activity = createMockActivity()
        val dispatcher = mockk<OnBackInvokedDispatcher>(relaxed = true)
        val callbackSlot = slot<OnBackInvokedCallback>()
        every { activity.onBackInvokedDispatcher } returns dispatcher
        every {
            dispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                capture(callbackSlot)
            )
        } returns Unit

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activity)
        testDispatcher.scheduler.advanceUntilIdle()

        // 1. Drawer is initially closed -> not registered
        assertThat(callbackSlot.isCaptured).isFalse()

        // 2. Open drawer -> registers callback
        FlowDebuggerController.open()
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(callbackSlot.isCaptured).isTrue()
        verify(exactly = 1) {
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, any())
        }

        // 3. Invoking callback closes drawer
        callbackSlot.captured.onBackInvoked()
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        // 4. Drawer is closed -> callback is unregistered
        verify(exactly = 1) {
            dispatcher.unregisterOnBackInvokedCallback(callbackSlot.captured)
        }
    }

    @Test
    fun `predictive back callback unregisters when activity pauses or destroys`() {
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = Build.VERSION_CODES.TIRAMISU
        val activity = createMockActivity()
        val dispatcher = mockk<OnBackInvokedDispatcher>(relaxed = true)
        val callbackSlot = slot<OnBackInvokedCallback>()
        every { activity.onBackInvokedDispatcher } returns dispatcher
        every {
            dispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                capture(callbackSlot)
            )
        } returns Unit

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activity)
        FlowDebuggerController.open()
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(callbackSlot.isCaptured).isTrue()

        // Pause unregisters
        callbacks.onActivityPaused(activity)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(atLeast = 1) {
            dispatcher.unregisterOnBackInvokedCallback(callbackSlot.captured)
        }
    }

    @Test
    fun `predictive back callback unregisters when activity is destroyed with drawer open`() {
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = Build.VERSION_CODES.TIRAMISU
        val activity = createMockActivity()
        val dispatcher = mockk<OnBackInvokedDispatcher>(relaxed = true)
        val callbackSlot = slot<OnBackInvokedCallback>()
        every { activity.onBackInvokedDispatcher } returns dispatcher
        every {
            dispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                capture(callbackSlot)
            )
        } returns Unit

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activity)
        FlowDebuggerController.open()
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(callbackSlot.isCaptured).isTrue()

        // Destroy unregisters
        callbacks.onActivityDestroyed(activity)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(atLeast = 1) {
            dispatcher.unregisterOnBackInvokedCallback(callbackSlot.captured)
        }
    }

    @Test
    fun `rapid multi-activity transitions unregister and re-register back callback on topmost activity`() {
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = Build.VERSION_CODES.TIRAMISU
        val activityA = createTypedMockActivity<TestActivityA>()
        val dispatcherA = mockk<OnBackInvokedDispatcher>(relaxed = true)
        val callbackSlotA = slot<OnBackInvokedCallback>()
        every { activityA.onBackInvokedDispatcher } returns dispatcherA
        every {
            dispatcherA.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                capture(callbackSlotA)
            )
        } returns Unit

        val activityB = createTypedMockActivity<TestActivityB>()
        val dispatcherB = mockk<OnBackInvokedDispatcher>(relaxed = true)
        val callbackSlotB = slot<OnBackInvokedCallback>()
        every { activityB.onBackInvokedDispatcher } returns dispatcherB
        every {
            dispatcherB.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                capture(callbackSlotB)
            )
        } returns Unit

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }

        // 1. Resume Activity A and open drawer
        callbacks.onActivityResumed(activityA)
        FlowDebuggerController.open()
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(callbackSlotA.isCaptured).isTrue()
        verify(exactly = 1) { dispatcherA.registerOnBackInvokedCallback(any(), any()) }

        // 2. Transition: Pause Activity A -> callback unregisters on A
        callbacks.onActivityPaused(activityA)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(atLeast = 1) { dispatcherA.unregisterOnBackInvokedCallback(callbackSlotA.captured) }

        // 3. Resume Activity B -> callback registers on B because drawer remains open
        callbacks.onActivityResumed(activityB)
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(callbackSlotB.isCaptured).isTrue()
        verify(exactly = 1) { dispatcherB.registerOnBackInvokedCallback(any(), any()) }

        // 4. Activity B finishes/destroys -> unregisters on B and detaches B
        callbacks.onActivityPaused(activityB)
        callbacks.onActivityDestroyed(activityB)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(atLeast = 1) { dispatcherB.unregisterOnBackInvokedCallback(callbackSlotB.captured) }

        // 5. Back to Activity A: Resume Activity A -> re-registers callback on A
        callbacks.onActivityResumed(activityA)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 2) { dispatcherA.registerOnBackInvokedCallback(any(), any()) }
    }

    @Test
    fun `onActivityDestroyed detaches activity from PlatformDispatcher`() {
        val activity = createMockActivity()
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }

        callbacks.onActivityResumed(activity)
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(PlatformDispatcher.auditLayout()).doesNotContain("No active activity")

        callbacks.onActivityDestroyed(activity)
        assertThat(PlatformDispatcher.auditLayout()).isEqualTo("""{"error": "No active activity"}""")
    }

    @Test
    fun `PlatformDispatcher guards dispatchStep and auditLayout against finishing or destroyed activities and reports error`() {
        val activity = createMockActivity(isFinishing = true)
        PlatformDispatcher.attachActivity(activity)

        val step = FlowStep(name = "Test", type = StepType.ROUTE, target = "home")
        PlatformDispatcher.dispatchStep(step)
        verify(exactly = 0) { activity.sendBroadcast(any()) }
        assertThat(FlowDebuggerController.lastError.value).contains("Cannot dispatch step 'Test': no active Activity")

        FlowDebuggerController.clearError()
        PlatformDispatcher.clearActivityForTesting()
        PlatformDispatcher.dispatchStep(step)
        assertThat(FlowDebuggerController.lastError.value).contains("Cannot dispatch step 'Test': no active Activity")

        val auditResult = PlatformDispatcher.auditLayout()
        assertThat(auditResult).isEqualTo("""{"error": "No active activity"}""")
    }

    @Test
    fun `PlatformDispatcher skips broadcast for StepType ROUTE when in-process listener is registered`() {
        val activity = createMockActivity(isFinishing = false)
        PlatformDispatcher.attachActivity(activity)

        FlowDebuggerController.setOnStepDispatchedListener { }

        val step = FlowStep(name = "Test", type = StepType.ROUTE, target = "voice")
        PlatformDispatcher.dispatchStep(step)
        verify(exactly = 0) { activity.sendBroadcast(any()) }
    }

    @Test
    fun `PlatformDispatcher sends broadcast for StepType ROUTE when no in-process listener is registered`() {
        val activity = createMockActivity(isFinishing = false)
        PlatformDispatcher.attachActivity(activity)

        FlowDebuggerController.setOnStepDispatchedListener(null)

        val step = FlowStep(name = "Test", type = StepType.ROUTE, target = "voice")
        PlatformDispatcher.dispatchStep(step)
        verify(exactly = 1) { activity.sendBroadcast(any()) }
    }

    @Test
    fun `PlatformDispatcher preserves broadcast for StepType BROADCAST even when in-process listener is registered`() {
        val activity = createMockActivity(isFinishing = false)
        PlatformDispatcher.attachActivity(activity)

        FlowDebuggerController.setOnStepDispatchedListener { }

        val step = FlowStep(name = "Test Broadcast", type = StepType.BROADCAST, target = "com.example.CUSTOM_ACTION")
        PlatformDispatcher.dispatchStep(step)
        verify(exactly = 1) { activity.sendBroadcast(any()) }
    }

    @Test
    fun `overlay tree observers attach only when visible and detach when gone`() {
        val context = mockk<Context>(relaxed = true)
        val activity = createMockActivity()
        val vto = mockk<ViewTreeObserver>(relaxed = true)
        every { vto.isAlive } returns true

        val touchOverlay = spyk(TouchTargetOverlayView(context, activity))
        every { touchOverlay.viewTreeObserver } returns vto

        touchOverlay.onVisibilityChanged(touchOverlay, View.VISIBLE)
        verify(exactly = 1) { vto.addOnScrollChangedListener(touchOverlay) }
        verify(exactly = 1) { vto.addOnGlobalLayoutListener(touchOverlay) }

        touchOverlay.onVisibilityChanged(touchOverlay, View.GONE)
        verify(exactly = 1) { vto.removeOnScrollChangedListener(touchOverlay) }
        verify(exactly = 1) { vto.removeOnGlobalLayoutListener(touchOverlay) }

        val layoutOverlay = spyk(LayoutBoundsOverlayView(context, activity))
        every { layoutOverlay.viewTreeObserver } returns vto

        layoutOverlay.onVisibilityChanged(layoutOverlay, View.VISIBLE)
        verify(exactly = 1) { vto.addOnScrollChangedListener(layoutOverlay) }
        verify(exactly = 1) { vto.addOnGlobalLayoutListener(layoutOverlay) }

        layoutOverlay.onVisibilityChanged(layoutOverlay, View.GONE)
        verify(exactly = 1) { vto.removeOnScrollChangedListener(layoutOverlay) }
        verify(exactly = 1) { vto.removeOnGlobalLayoutListener(layoutOverlay) }
    }

    @Test
    fun `window callback is unwrapped when activity is destroyed`() {
        val activity = createMockActivity()
        val originalCallback = mockk<Window.Callback>(relaxed = true)
        val window = activity.window
        var currentCallback: Window.Callback? = originalCallback
        every { window.callback } answers { currentCallback }
        every { window.callback = any() } answers { currentCallback = firstArg() }

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activity)

        assertThat(window.callback).isInstanceOf(com.jefferyforbes.flowdebugger.ui.lifecycle.WindowCallbackWrapper::class.java)

        callbacks.onActivityDestroyed(activity)

        assertThat(window.callback).isSameAs(originalCallback)
    }

    @Test
    fun `same-class Activity transition ignores old instance pause when new instance is already resumed`() {
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = Build.VERSION_CODES.TIRAMISU
        val instance1 = createTypedMockActivity<TestActivityA>()
        val instance2 = createTypedMockActivity<TestActivityA>()
        val dispatcher2 = mockk<OnBackInvokedDispatcher>(relaxed = true)
        val callbackSlot2 = slot<OnBackInvokedCallback>()
        every { instance2.onBackInvokedDispatcher } returns dispatcher2
        every {
            dispatcher2.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                capture(callbackSlot2)
            )
        } returns Unit

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        FlowDebuggerController.open()

        callbacks.onActivityResumed(instance1)
        callbacks.onActivityResumed(instance2)
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(callbackSlot2.isCaptured).isTrue()

        // Pausing the older instance of the same class must not unregister instance2's callback
        callbacks.onActivityPaused(instance1)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 0) { dispatcher2.unregisterOnBackInvokedCallback(any()) }
    }

    @Test
    fun `resuming activity while FlowDebugger is engaged adds keep screen on flags and sets decorView keepScreenOn`() {
        val activity = createMockActivity()
        val window = activity.window
        val decorView = window.decorView

        FlowDebuggerController.open()
        assertThat(FlowDebuggerController.isEngaged.value).isTrue()

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activity)

        verify { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        verify { decorView.keepScreenOn = true }
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()
    }

    @Test
    fun `disengaging FlowDebugger clears keep screen on flags if host did not have them originally`() {
        val activity = createMockActivity()
        val window = activity.window
        val decorView = window.decorView

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activity)

        FlowDebuggerController.open()
        verify { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        verify { decorView.keepScreenOn = true }
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()

        FlowDebuggerController.close()
        verify { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        verify { decorView.keepScreenOn = false }
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
    }

    @Test
    fun `disengaging FlowDebugger preserves FLAG_KEEP_SCREEN_ON if host activity already had it`() {
        val activity = createMockActivity()
        val window = activity.window
        val decorView = window.decorView
        val layoutParams = WindowManager.LayoutParams().apply {
            flags = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        }
        every { window.attributes } returns layoutParams

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activity)

        FlowDebuggerController.open()
        verify { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

        FlowDebuggerController.close()
        // clearFlags must NOT be called because host already owned the flag
        verify(exactly = 0) { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        verify { decorView.keepScreenOn = false }
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
    }

    @Test
    fun `new activity resumed during engaged playback automatically inherits keepScreenOn`() {
        val instance1 = createTypedMockActivity<TestActivityA>()
        val instance2 = createTypedMockActivity<TestActivityB>()
        val window1 = instance1.window
        val window2 = instance2.window
        val decorView2 = window2.decorView
        val step = FlowStep(name = "Step", type = StepType.ROUTE, target = "screen")
        val preset = FlowDefinition(id = "preset", name = "Preset", steps = listOf(step))
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(instance1)

        FlowDebuggerController.play()
        assertThat(FlowDebuggerController.isEngaged.value).isTrue()
        verify { window1.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

        // Journey step transitions to Activity B
        callbacks.onActivityResumed(instance2)
        verify { window2.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        verify { decorView2.keepScreenOn = true }
    }
}
