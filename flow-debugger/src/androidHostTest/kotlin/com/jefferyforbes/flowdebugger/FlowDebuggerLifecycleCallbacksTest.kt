package com.jefferyforbes.flowdebugger

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.DisplayMetrics
import android.view.InputQueue
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.SurfaceHolder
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
import com.jefferyforbes.flowdebugger.ui.window.ActivityWindowKeepScreenOnHelper
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.unmockkStatic
import io.mockk.verify
import java.lang.ref.WeakReference
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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

    internal data class KeepScreenOnMatrixCase(
        val hadWindowFlag: Boolean,
        val hadDecorKeepScreenOn: Boolean
    )

    internal data class DeferredLifecycleAbortCase(
        val becomeFinishing: Boolean,
        val becomeDestroyed: Boolean
    )

    internal class FakeScreenOnDelegate : PlatformDispatcher.ScreenOnDelegate {
        val setKeepScreenOnCalls = mutableListOf<Pair<Activity, Boolean>>()
        val removedActivities = mutableListOf<Activity>()
        var disableAllCallCount: Int = 0
        var clearCallCount: Int = 0
        var callCount: Int = 0

        override fun setKeepScreenOn(activity: Activity, enabled: Boolean) {
            callCount++
            setKeepScreenOnCalls.add(activity to enabled)
        }

        override fun disableAll() {
            callCount++
            disableAllCallCount++
        }

        override fun removeActivity(activity: Activity) {
            callCount++
            removedActivities.add(activity)
        }

        override fun clear() {
            callCount++
            clearCallCount++
        }
    }

    internal class KeepScreenOnHarness(
        val activity: Activity,
        private val windowFlags: AtomicInteger,
        private val decorKeepScreenOnState: AtomicBoolean
    ) {
        fun hasKeepScreenOnFlag(): Boolean =
            (windowFlags.get() and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0

        fun isDecorKeepScreenOn(): Boolean = decorKeepScreenOnState.get()
    }

    private fun createThreadSafeKeepScreenOnHarness(): KeepScreenOnHarness {
        val windowFlags = AtomicInteger(0)
        val decorKeepScreenOnState = AtomicBoolean(false)
        val decorView = object : View(null) {
            override fun getKeepScreenOn(): Boolean = decorKeepScreenOnState.get()

            override fun setKeepScreenOn(keepScreenOn: Boolean) {
                decorKeepScreenOnState.set(keepScreenOn)
            }
        }
        val stubWindow = object : Window(null) {
            override fun addFlags(flags: Int) {
                windowFlags.updateAndGet { current -> current or flags }
            }

            override fun clearFlags(flags: Int) {
                windowFlags.updateAndGet { current -> current and flags.inv() }
            }

            override fun getDecorView(): View = decorView
            override fun peekDecorView(): View = decorView
            override fun takeSurface(callback: SurfaceHolder.Callback2?) = Unit
            override fun takeInputQueue(callback: InputQueue.Callback?) = Unit
            override fun isFloating(): Boolean = false
            override fun setContentView(layoutResID: Int) = Unit
            override fun setContentView(view: View?) = Unit
            override fun setContentView(view: View?, params: ViewGroup.LayoutParams?) = Unit
            override fun addContentView(view: View?, params: ViewGroup.LayoutParams?) = Unit
            override fun getCurrentFocus(): View? = null
            override fun getLayoutInflater(): LayoutInflater = throw UnsupportedOperationException()
            override fun setTitle(title: CharSequence?) = Unit
            @Suppress("OVERRIDE_DEPRECATION")
            override fun setTitleColor(textColor: Int) = Unit
            override fun openPanel(featureId: Int, event: KeyEvent?) = Unit
            override fun closePanel(featureId: Int) = Unit
            override fun togglePanel(featureId: Int, event: KeyEvent?) = Unit
            override fun invalidatePanelMenu(featureId: Int) = Unit
            override fun performPanelShortcut(featureId: Int, keyCode: Int, event: KeyEvent?, flags: Int): Boolean = false
            override fun performPanelIdentifierAction(featureId: Int, id: Int, flags: Int): Boolean = false
            override fun closeAllPanels() = Unit
            override fun performContextMenuIdentifierAction(id: Int, flags: Int): Boolean = false
            override fun onConfigurationChanged(newConfig: Configuration?) = Unit
            override fun setBackgroundDrawable(drawable: Drawable?) = Unit
            override fun setFeatureDrawableResource(featureId: Int, resId: Int) = Unit
            override fun setFeatureDrawableUri(featureId: Int, uri: Uri?) = Unit
            override fun setFeatureDrawable(featureId: Int, drawable: Drawable?) = Unit
            override fun setFeatureDrawableAlpha(featureId: Int, alpha: Int) = Unit
            override fun setFeatureInt(featureId: Int, value: Int) = Unit
            override fun takeKeyEvents(get: Boolean) = Unit
            override fun superDispatchKeyEvent(event: KeyEvent?): Boolean = false
            override fun superDispatchKeyShortcutEvent(event: KeyEvent?): Boolean = false
            override fun superDispatchTouchEvent(event: MotionEvent?): Boolean = false
            override fun superDispatchTrackballEvent(event: MotionEvent?): Boolean = false
            override fun superDispatchGenericMotionEvent(event: MotionEvent?): Boolean = false
            override fun saveHierarchyState(): Bundle = Bundle()
            override fun restoreHierarchyState(savedInstanceState: Bundle?) = Unit
            override fun onActive() = Unit
            override fun setChildDrawable(childInt: Int, drawable: Drawable?) = Unit
            override fun setChildInt(childInt: Int, value: Int) = Unit
            override fun isShortcutKey(keyCode: Int, event: KeyEvent?): Boolean = false
            override fun setVolumeControlStream(streamType: Int) = Unit
            override fun getVolumeControlStream(): Int = 0
            @Suppress("OVERRIDE_DEPRECATION")
            override fun getStatusBarColor(): Int = 0
            @Suppress("OVERRIDE_DEPRECATION")
            override fun setStatusBarColor(color: Int) = Unit
            @Suppress("OVERRIDE_DEPRECATION")
            override fun getNavigationBarColor(): Int = 0
            @Suppress("OVERRIDE_DEPRECATION")
            override fun setNavigationBarColor(color: Int) = Unit
            override fun setDecorCaptionShade(decorCaptionShade: Int) = Unit
            override fun setResizingCaptionDrawable(drawable: Drawable?) = Unit
        }
        val activity = object : Activity() {
            override fun isFinishing(): Boolean = false
            override fun isDestroyed(): Boolean = false
            override fun getWindow(): Window = stubWindow
        }
        return KeepScreenOnHarness(activity, windowFlags, decorKeepScreenOnState)
    }

    private fun createWeakKeepScreenOnProbe(): WeakReference<Activity> {
        val probe = Activity()
        ActivityWindowKeepScreenOnHelper.apply(probe, true)
        return WeakReference(probe)
    }

    private fun awaitGarbageCollection(weakRef: WeakReference<*>) {
        repeat(20) {
            if (weakRef.get() == null) return
            System.gc()
            System.runFinalization()
            Thread.yield()
        }
        assertThat(weakRef.get()).isNull()
    }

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
        // Arrange
        val activity = createMockActivity()
        val window = activity.window
        val decorView = window.decorView
        val layoutParams = WindowManager.LayoutParams().apply {
            flags = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        }
        every { window.attributes } returns layoutParams
        every { decorView.keepScreenOn } returns false

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activity)

        // Act
        FlowDebuggerController.open()
        verify { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

        FlowDebuggerController.close()

        // Assert — clearFlags must NOT be called because host already owned the flag;
        // decorView.keepScreenOn was false originally so it is restored to false
        verify(exactly = 0) { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        verify(exactly = 1) { decorView.keepScreenOn = false }
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
    }

    @Test
    fun `disengaging FlowDebugger preserves host keepScreenOn state across all four flag and decor combinations`() {
        val keepScreenOnMatrixCases = listOf(
            KeepScreenOnMatrixCase(hadWindowFlag = false, hadDecorKeepScreenOn = false),
            KeepScreenOnMatrixCase(hadWindowFlag = false, hadDecorKeepScreenOn = true),
            KeepScreenOnMatrixCase(hadWindowFlag = true, hadDecorKeepScreenOn = false),
            KeepScreenOnMatrixCase(hadWindowFlag = true, hadDecorKeepScreenOn = true)
        )

        for (case in keepScreenOnMatrixCases) {
            // Arrange
            FlowDebuggerController.resetForTesting()
            PlatformDispatcher.clearActivityForTesting()
            val activity = createMockActivity()
            val window = activity.window
            val decorView = window.decorView
            val layoutParams = WindowManager.LayoutParams().apply {
                flags = if (case.hadWindowFlag) WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON else 0
            }
            var decorKeepScreenOn = case.hadDecorKeepScreenOn
            every { window.attributes } returns layoutParams
            every { decorView.keepScreenOn } answers { decorKeepScreenOn }
            every { decorView.keepScreenOn = any() } answers { decorKeepScreenOn = firstArg() }

            val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
            callbacks.onActivityResumed(activity)

            // Act
            FlowDebuggerController.open()
            verify(exactly = 1) { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            assertThat(decorKeepScreenOn).isTrue()

            FlowDebuggerController.close()

            // Assert
            verify(exactly = if (case.hadWindowFlag) 0 else 1) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            verify(exactly = if (case.hadDecorKeepScreenOn) 0 else 1) {
                decorView.keepScreenOn = false
            }
            assertThat(decorKeepScreenOn).isEqualTo(case.hadDecorKeepScreenOn)
            assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
            callbacks.cancelScopeForTesting()
        }
    }

    @Test
    fun `re-engaging while already engaged does not overwrite original host keepScreenOn state`() {
        // Arrange
        val activity = createMockActivity()
        val window = activity.window
        val decorView = window.decorView
        val layoutParams = WindowManager.LayoutParams().apply { flags = 0 }
        var decorKeepScreenOn = false
        every { window.attributes } returns layoutParams
        every { decorView.keepScreenOn } answers { decorKeepScreenOn }
        every { decorView.keepScreenOn = any() } answers { decorKeepScreenOn = firstArg() }
        every { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } answers {
            layoutParams.flags = layoutParams.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        }

        val step = FlowStep(name = "Step", type = StepType.ROUTE, target = "screen")
        val preset = FlowDefinition(id = "preset", name = "Preset", steps = listOf(step))
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activity)

        // Act
        FlowDebuggerController.open()
        // Host window now carries FlowDebugger's flag; re-applying must preserve original host state (false, false)
        FlowDebuggerController.play()
        callbacks.onActivityResumed(activity)
        FlowDebuggerController.stop()
        FlowDebuggerController.close()

        // Assert
        verify(exactly = 1) { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        verify(exactly = 1) { decorView.keepScreenOn = false }
        assertThat(decorKeepScreenOn).isFalse()
    }

    @Test
    fun `resuming untracked activity while disengaged is a no-op that never clobbers host keepScreenOn`() {
        // Arrange
        val activity = createMockActivity()
        val window = activity.window
        val decorView = window.decorView
        val layoutParams = WindowManager.LayoutParams().apply {
            flags = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        }
        var decorKeepScreenOn = true
        every { window.attributes } returns layoutParams
        every { decorView.keepScreenOn } answers { decorKeepScreenOn }
        every { decorView.keepScreenOn = any() } answers { decorKeepScreenOn = firstArg() }

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        assertThat(FlowDebuggerController.isEngaged.value).isFalse()

        // Act
        callbacks.onActivityResumed(activity)

        // Assert
        verify(exactly = 0) { window.addFlags(any()) }
        verify(exactly = 0) { window.clearFlags(any()) }
        verify(exactly = 0) { decorView.keepScreenOn = any() }
        assertThat(decorKeepScreenOn).isTrue()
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

    @Test
    fun `disengaging on activity B restores both activity A and activity B via disableAll and leaves A clean on resume`() {
        // Arrange
        val activityA = createTypedMockActivity<TestActivityA>()
        val windowA = activityA.window
        val decorViewA = windowA.decorView
        val paramsA = WindowManager.LayoutParams().apply {
            flags = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        }
        var decorA = false
        every { windowA.attributes } returns paramsA
        every { decorViewA.keepScreenOn } answers { decorA }
        every { decorViewA.keepScreenOn = any() } answers { decorA = firstArg() }

        val activityB = createTypedMockActivity<TestActivityB>()
        val windowB = activityB.window
        val decorViewB = windowB.decorView
        val paramsB = WindowManager.LayoutParams().apply { flags = 0 }
        var decorB = true
        every { windowB.attributes } returns paramsB
        every { decorViewB.keepScreenOn } answers { decorB }
        every { decorViewB.keepScreenOn = any() } answers { decorB = firstArg() }

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }

        // Act
        callbacks.onActivityResumed(activityA)
        FlowDebuggerController.open()
        callbacks.onActivityPaused(activityA)
        callbacks.onActivityResumed(activityB)
        FlowDebuggerController.close()
        callbacks.onActivityPaused(activityB)
        callbacks.onActivityResumed(activityA)

        // Assert
        verify(exactly = 1) { windowA.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        verify(exactly = 0) { windowA.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        verify(exactly = 1) { decorViewA.keepScreenOn = false }
        assertThat(decorA).isFalse()

        verify(exactly = 1) { windowB.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        verify(exactly = 1) { windowB.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        verify(exactly = 0) { decorViewB.keepScreenOn = false }
        assertThat(decorB).isTrue()
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
    }

    @Test
    fun `setKeepScreenOn false invokes disableAll even when currentActivityRef is null and attachActivity syncs engaged state`() {
        // Arrange
        val fakeDelegate = FakeScreenOnDelegate()
        PlatformDispatcher.screenOnDelegate = fakeDelegate
        val activity = createMockActivity()

        // Act
        PlatformDispatcher.attachActivity(activity)
        assertThat(fakeDelegate.setKeepScreenOnCalls).containsExactly(activity to false)
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()

        FlowDebuggerController.open()
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()
        assertThat(fakeDelegate.setKeepScreenOnCalls).containsExactly(
            activity to false,
            activity to true
        )

        PlatformDispatcher.detachActivity(activity)
        assertThat(fakeDelegate.removedActivities).containsExactly(activity)

        // Disengage while currentActivityRef is null — disableAll must still be called
        FlowDebuggerController.close()
        assertThat(fakeDelegate.disableAllCallCount).isEqualTo(1)
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()

        // Re-engage while detached, then attachActivity syncs true
        FlowDebuggerController.open()
        PlatformDispatcher.attachActivity(activity)
        assertThat(PlatformDispatcher.isKeepScreenOn).isTrue()
        assertThat(fakeDelegate.setKeepScreenOnCalls.last()).isEqualTo(activity to true)

        PlatformDispatcher.clearActivityForTesting()

        // Assert
        assertThat(fakeDelegate.clearCallCount).isEqualTo(1)
        assertThat(fakeDelegate.callCount).isEqualTo(6)
    }

    @Test
    fun `minimal ScreenOnDelegate uses default no-op implementations cleanly`() {
        // Arrange
        val calls = mutableListOf<Pair<Activity, Boolean>>()
        PlatformDispatcher.screenOnDelegate = object : PlatformDispatcher.ScreenOnDelegate {
            override fun setKeepScreenOn(activity: Activity, enabled: Boolean) {
                calls.add(activity to enabled)
            }
        }
        val activity = createMockActivity()

        // Act
        PlatformDispatcher.attachActivity(activity)
        PlatformDispatcher.setKeepScreenOn(true)
        PlatformDispatcher.setKeepScreenOn(false)
        PlatformDispatcher.detachActivity(activity)
        PlatformDispatcher.clearActivityForTesting()

        // Assert
        assertThat(calls).containsExactly(
            activity to false,
            activity to true
        )
        assertThat(PlatformDispatcher.isKeepScreenOn).isFalse()
    }

    @Test
    fun `deferred invalid keepScreenOn enable runnable is aborted when disengaged before UI execution`() {
        // Arrange
        val activity = createMockActivity()
        val window = activity.window
        val decorView = window.decorView
        val pendingRunnables = mutableListOf<Runnable>()
        every { activity.runOnUiThread(any()) } answers {
            pendingRunnables.add(firstArg())
        }
        val mainLooper = mockk<Looper>(relaxed = true)
        mockkStatic(Looper::class)
        try {
            every { Looper.getMainLooper() } returns mainLooper
            every { Looper.myLooper() } returns null

            val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }

            // Act
            FlowDebuggerController.open()
            callbacks.onActivityResumed(activity)
            assertThat(pendingRunnables).hasSize(1)

            // Disengage via close() (disableAll) and via apply(false) before queued UI runnable fires
            FlowDebuggerController.close()
            pendingRunnables.forEach { it.run() }
            pendingRunnables.clear()

            // Also verify direct apply(activity, false) while hostState == null drops pending entry cleanly without UI dispatch
            ActivityWindowKeepScreenOnHelper.apply(activity, true)
            assertThat(pendingRunnables).hasSize(1)
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(1)
            val queuedEnable = pendingRunnables.toList()
            pendingRunnables.clear()
            clearMocks(activity, answers = false, recordedCalls = true)

            ActivityWindowKeepScreenOnHelper.apply(activity, false)
            assertThat(pendingRunnables).isEmpty()
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isZero()
            verify(exactly = 0) { activity.runOnUiThread(any()) }
            queuedEnable.forEach { it.run() }

            // Assert
            verify(exactly = 0) { window.addFlags(any()) }
            verify(exactly = 0) { decorView.keepScreenOn = true }
            verify(exactly = 0) { window.clearFlags(any()) }
        } finally {
            unmockkStatic(Looper::class)
        }
    }

    @Test
    fun `deferred invalid keepScreenOn runnable is aborted when activity becomes finishing or destroyed before UI execution`() {
        val abortCases = listOf(
            DeferredLifecycleAbortCase(becomeFinishing = true, becomeDestroyed = false),
            DeferredLifecycleAbortCase(becomeFinishing = false, becomeDestroyed = true)
        )

        for (case in abortCases) {
            // Arrange
            FlowDebuggerController.resetForTesting()
            PlatformDispatcher.clearActivityForTesting()
            var finishing = false
            var destroyed = false
            val activity = createMockActivity()
            every { activity.isFinishing } answers { finishing }
            every { activity.isDestroyed } answers { destroyed }
            val window = activity.window
            val decorView = window.decorView
            val pendingRunnables = mutableListOf<Runnable>()
            every { activity.runOnUiThread(any()) } answers {
                pendingRunnables.add(firstArg())
            }
            val mainLooper = mockk<Looper>(relaxed = true)
            mockkStatic(Looper::class)
            try {
                every { Looper.getMainLooper() } returns mainLooper
                every { Looper.myLooper() } returns null

                val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }

                // Act
                FlowDebuggerController.open()
                callbacks.onActivityResumed(activity)
                assertThat(pendingRunnables).hasSize(1)
                assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(1)

                finishing = case.becomeFinishing
                destroyed = case.becomeDestroyed
                pendingRunnables.forEach { it.run() }

                // Assert
                assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isZero()
                verify(exactly = 0) { window.addFlags(any()) }
                verify(exactly = 0) { decorView.keepScreenOn = true }
                callbacks.cancelScopeForTesting()
            } finally {
                unmockkStatic(Looper::class)
            }
        }
    }

    @Test
    fun `deferred invalid keepScreenOn disable runnable skips restoration and preserves hostState when re-enabled before UI execution`() {
        // Arrange
        val activity = createMockActivity()
        val window = activity.window
        val decorView = window.decorView
        val layoutParams = WindowManager.LayoutParams().apply { flags = 0 }
        var decorKeepScreenOn = false
        every { window.attributes } returns layoutParams
        every { decorView.keepScreenOn } answers { decorKeepScreenOn }
        every { decorView.keepScreenOn = any() } answers { decorKeepScreenOn = firstArg() }
        every { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } answers {
            layoutParams.flags = layoutParams.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        }

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activity)
        FlowDebuggerController.open()
        verify(exactly = 1) { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

        val pendingRunnables = mutableListOf<Runnable>()
        every { activity.runOnUiThread(any()) } answers {
            pendingRunnables.add(firstArg())
        }
        val mainLooper = mockk<Looper>(relaxed = true)
        mockkStatic(Looper::class)
        try {
            every { Looper.getMainLooper() } returns mainLooper
            every { Looper.myLooper() } returns null

            // Act — disengage then rapidly re-engage before UI thread processes disable
            FlowDebuggerController.close()
            FlowDebuggerController.open()
            assertThat(pendingRunnables).hasSize(2)
            pendingRunnables.forEach { it.run() }

            // Assert — stale disable must NOT clear flags or discard original hostState
            verify(exactly = 0) { window.clearFlags(any()) }
            verify(exactly = 0) { decorView.keepScreenOn = false }

            // Subsequent synchronous disengage still restores original (false, false) host state
            every { Looper.myLooper() } returns mainLooper
            FlowDebuggerController.close()
            verify(exactly = 1) { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            verify(exactly = 1) { decorView.keepScreenOn = false }
        } finally {
            unmockkStatic(Looper::class)
        }
    }

    @Test
    fun `finishing or destroyed activity ignores keepScreenOn apply without scheduling UI work`() {
        val invalidLifecycleCases = listOf(
            DeferredLifecycleAbortCase(becomeFinishing = true, becomeDestroyed = false),
            DeferredLifecycleAbortCase(becomeFinishing = false, becomeDestroyed = true)
        )
        val mainLooper = mockk<Looper>(relaxed = true)
        mockkStatic(Looper::class)
        try {
            every { Looper.getMainLooper() } returns mainLooper
            every { Looper.myLooper() } returns null

            for (case in invalidLifecycleCases) {
                // Arrange
                val activity = createMockActivity(
                    isFinishing = case.becomeFinishing,
                    isDestroyed = case.becomeDestroyed
                )

                // Act
                ActivityWindowKeepScreenOnHelper.apply(activity, true)

                // Assert
                verify(exactly = 0) { activity.runOnUiThread(any()) }
                verify(exactly = 0) { activity.window }
            }
        } finally {
            unmockkStatic(Looper::class)
        }
    }

    @Test
    fun `keepScreenOn executes inline on main looper and when Looper throws and handles null window safely`() {
        // Arrange
        val mainLooper = mockk<Looper>(relaxed = true)
        val mainThreadActivity = createMockActivity()
        val mainWindow = mainThreadActivity.window
        val throwingLooperActivity = createMockActivity()
        val throwingWindow = throwingLooperActivity.window
        val nullWindowActivity = createMockActivity()
        every { nullWindowActivity.window } returns null

        mockkStatic(Looper::class)
        try {
            // Act 1: Main looper matches myLooper -> inline execution without runOnUiThread
            every { Looper.getMainLooper() } returns mainLooper
            every { Looper.myLooper() } returns mainLooper
            ActivityWindowKeepScreenOnHelper.apply(mainThreadActivity, true)

            // Assert 1
            verify(exactly = 0) { mainThreadActivity.runOnUiThread(any()) }
            verify(exactly = 1) { mainWindow.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

            // Act 2: Looper.getMainLooper() throws -> caught and executed inline
            every { Looper.getMainLooper() } throws RuntimeException("invalid looper")
            ActivityWindowKeepScreenOnHelper.apply(throwingLooperActivity, true)

            // Assert 2
            verify(exactly = 0) { throwingLooperActivity.runOnUiThread(any()) }
            verify(exactly = 1) { throwingWindow.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

            // Act 3: Null window does not throw and disableAll remains safe
            ActivityWindowKeepScreenOnHelper.apply(nullWindowActivity, true)
            ActivityWindowKeepScreenOnHelper.disableAll()
            verify(exactly = 1) { mainWindow.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        } finally {
            unmockkStatic(Looper::class)
        }
    }

    @Test
    fun `onActivityDestroyed and clearActivityForTesting evict keepScreenOn tracking while mismatched detach preserves current activity`() {
        // Arrange
        val activityA = createTypedMockActivity<TestActivityA>()
        val windowA = activityA.window
        val decorViewA = windowA.decorView
        val activityB = createTypedMockActivity<TestActivityB>()
        val windowB = activityB.window
        val decorViewB = windowB.decorView
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activityA)
        FlowDebuggerController.open()
        verify(exactly = 1) { windowA.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

        // Act 1: Detaching unrelated activityB leaves activityA tracked and current
        PlatformDispatcher.detachActivity(activityB)
        assertThat(PlatformDispatcher.auditLayout()).doesNotContain("No active activity")

        // Act 2: Track activityB too, then destroy activityA — close must restore ONLY activityB
        callbacks.onActivityResumed(activityB)
        verify(exactly = 1) { windowB.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        callbacks.onActivityDestroyed(activityA)
        FlowDebuggerController.close()

        // Assert 1
        verify(exactly = 0) { windowA.clearFlags(any()) }
        verify(exactly = 0) { decorViewA.keepScreenOn = false }
        verify(exactly = 1) { windowB.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

        // Act 3: Re-engage activityB, then clearActivityForTesting, then disableAll must not touch activityB
        FlowDebuggerController.open()
        verify(exactly = 2) { windowB.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        PlatformDispatcher.clearActivityForTesting()
        ActivityWindowKeepScreenOnHelper.disableAll()

        // Assert 2
        verify(exactly = 1) { windowB.clearFlags(any()) }
        verify(exactly = 1) { decorViewB.keepScreenOn = false }
    }

    @Test
    fun `garbage collected WeakReference entries are pruned cleanly during subsequent keepScreenOn operations`() {
        // Arrange
        val mainLooper = mockk<Looper>(relaxed = true)
        mockkStatic(Looper::class)
        try {
            every { Looper.getMainLooper() } returns mainLooper
            every { Looper.myLooper() } returns null

            // Phase 1: Prune dead entry inside apply() (line 39) before UI sync runs
            val weakProbe1 = createWeakKeepScreenOnProbe()
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(1)
            awaitGarbageCollection(weakProbe1)
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(1)

            val liveActivity = createMockActivity()
            val liveWindow = liveActivity.window
            val liveParams = WindowManager.LayoutParams().apply { flags = 0 }
            var liveDecorOn = false
            every { liveWindow.attributes } returns liveParams
            every { liveWindow.decorView.keepScreenOn } answers { liveDecorOn }
            every { liveWindow.decorView.keepScreenOn = any() } answers { liveDecorOn = firstArg() }
            val pendingRunnables = mutableListOf<Runnable>()
            every { liveActivity.runOnUiThread(any()) } answers {
                pendingRunnables.add(firstArg())
            }

            // Act 1
            ActivityWindowKeepScreenOnHelper.apply(liveActivity, true)

            // Assert 1 — dead probe1 pruned in apply(), leaving only liveActivity
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(1)
            assertThat(pendingRunnables).hasSize(1)

            // Phase 2: Prune dead entry inside syncEntryOnUiThread() initial lock (line 109) when hostState != null
            pendingRunnables.removeAt(0).run()
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(1)

            ActivityWindowKeepScreenOnHelper.apply(liveActivity, true)
            assertThat(pendingRunnables).hasSize(1)

            val weakProbe2 = createWeakKeepScreenOnProbe()
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(2)
            awaitGarbageCollection(weakProbe2)
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(2)

            // Act 2 — hostState != null skips stillEngaged block, so only entry-lookup prune runs
            pendingRunnables.removeAt(0).run()

            // Assert 2
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(1)

            // Phase 3: Prune dead entry inside syncEntryOnUiThread() stillEngaged lock (line 131)
            ActivityWindowKeepScreenOnHelper.clear()
            val liveActivity2 = createMockActivity()
            val liveWindow2 = liveActivity2.window
            val liveParams2 = WindowManager.LayoutParams().apply { flags = 0 }
            var weakProbe3: WeakReference<Activity>? = null
            every { liveWindow2.attributes } answers {
                if (weakProbe3 == null) {
                    val created = createWeakKeepScreenOnProbe()
                    weakProbe3 = created
                    assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(2)
                    awaitGarbageCollection(created)
                }
                liveParams2
            }
            every { liveActivity2.runOnUiThread(any()) } answers {
                pendingRunnables.add(firstArg())
            }

            // Act 3
            ActivityWindowKeepScreenOnHelper.apply(liveActivity2, true)
            pendingRunnables.removeAt(0).run()

            // Assert 3 — probe3 allocated after line 109 and GC'd before line 131 is pruned at line 131
            assertThat(weakProbe3?.get()).isNull()
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(1)

            // Phase 4: disableAll restores liveActivity2 and drops entry
            every { Looper.myLooper() } returns mainLooper
            ActivityWindowKeepScreenOnHelper.disableAll()
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isZero()
            verify(exactly = 1) { liveWindow2.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            verify(exactly = 1) { liveWindow2.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        } finally {
            unmockkStatic(Looper::class)
        }
    }

    @Test
    fun `direct keepScreenOn disable after UI sync restores host window flags and decor state without clobbering`() {
        val matrixCases = listOf(
            KeepScreenOnMatrixCase(hadWindowFlag = false, hadDecorKeepScreenOn = false),
            KeepScreenOnMatrixCase(hadWindowFlag = true, hadDecorKeepScreenOn = false),
            KeepScreenOnMatrixCase(hadWindowFlag = false, hadDecorKeepScreenOn = true),
            KeepScreenOnMatrixCase(hadWindowFlag = true, hadDecorKeepScreenOn = true)
        )

        for (case in matrixCases) {
            // Arrange
            ActivityWindowKeepScreenOnHelper.clear()
            val activity = createMockActivity()
            val window = activity.window
            val decorView = window.decorView
            val layoutParams = WindowManager.LayoutParams().apply {
                flags = if (case.hadWindowFlag) WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON else 0
            }
            var decorKeepScreenOn = case.hadDecorKeepScreenOn
            every { window.attributes } returns layoutParams
            every { decorView.keepScreenOn } answers { decorKeepScreenOn }
            every { decorView.keepScreenOn = any() } answers { decorKeepScreenOn = firstArg() }
            every { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } answers {
                layoutParams.flags = layoutParams.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            }
            every { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } answers {
                layoutParams.flags = layoutParams.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
            }

            // Act
            ActivityWindowKeepScreenOnHelper.apply(activity, true)
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(1)
            assertThat((layoutParams.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0).isTrue()
            assertThat(decorKeepScreenOn).isTrue()

            ActivityWindowKeepScreenOnHelper.apply(activity, false)

            // Assert
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isZero()
            assertThat((layoutParams.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)
                .isEqualTo(case.hadWindowFlag)
            assertThat(decorKeepScreenOn).isEqualTo(case.hadDecorKeepScreenOn)
            verify(exactly = if (case.hadWindowFlag) 0 else 1) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            verify(exactly = if (case.hadDecorKeepScreenOn) 0 else 1) {
                decorView.keepScreenOn = false
            }
        }
    }

    @Test
    fun `tracked activity transitioning to finishing or destroyed is evicted by apply and syncEntryOnUiThread`() {
        val abortCases = listOf(
            DeferredLifecycleAbortCase(becomeFinishing = true, becomeDestroyed = false),
            DeferredLifecycleAbortCase(becomeFinishing = false, becomeDestroyed = true)
        )

        for (case in abortCases) {
            // Arrange — Phase 1: already-tracked activity becomes finishing/destroyed before apply(false)
            ActivityWindowKeepScreenOnHelper.clear()
            var finishingA = false
            var destroyedA = false
            val activityA = createMockActivity()
            every { activityA.isFinishing } answers { finishingA }
            every { activityA.isDestroyed } answers { destroyedA }

            ActivityWindowKeepScreenOnHelper.apply(activityA, true)
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(1)

            // Act 1
            finishingA = case.becomeFinishing
            destroyedA = case.becomeDestroyed
            ActivityWindowKeepScreenOnHelper.apply(activityA, false)

            // Assert 1
            assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isZero()

            // Arrange — Phase 2: already-tracked activity becomes finishing/destroyed before queued syncEntryOnUiThread
            var finishingB = false
            var destroyedB = false
            val activityB = createMockActivity()
            every { activityB.isFinishing } answers { finishingB }
            every { activityB.isDestroyed } answers { destroyedB }
            val pendingRunnables = mutableListOf<Runnable>()
            val mainLooper = mockk<Looper>(relaxed = true)
            mockkStatic(Looper::class)
            try {
                every { Looper.getMainLooper() } returns mainLooper
                every { Looper.myLooper() } returns mainLooper
                ActivityWindowKeepScreenOnHelper.apply(activityB, true)
                assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isEqualTo(1)

                every { Looper.myLooper() } returns null
                every { activityB.runOnUiThread(any()) } answers {
                    pendingRunnables.add(firstArg())
                }
                ActivityWindowKeepScreenOnHelper.apply(activityB, false)
                assertThat(pendingRunnables).hasSize(1)

                // Act 2
                finishingB = case.becomeFinishing
                destroyedB = case.becomeDestroyed
                pendingRunnables.forEach { it.run() }

                // Assert 2
                assertThat(ActivityWindowKeepScreenOnHelper.trackedEntryCountForTesting()).isZero()
            } finally {
                unmockkStatic(Looper::class)
            }
        }
    }

    @Test
    fun `concurrent attachActivity and FlowDebuggerController engagement transitions never leave keepScreenOn state mismatched`() {
        // Arrange
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        assertThat(callbacks).isNotNull()
        val iterations = 2_000
        val startBarrier = CyclicBarrier(3)
        val endBarrier = CyclicBarrier(3)
        val activeActivity = AtomicReference<Activity>()
        val workerError = AtomicReference<Throwable?>(null)

        val attachThread = Thread({
            try {
                for (i in 0 until iterations) {
                    startBarrier.await(5, TimeUnit.SECONDS)
                    PlatformDispatcher.attachActivity(activeActivity.get())
                    endBarrier.await(5, TimeUnit.SECONDS)
                }
            } catch (t: Throwable) {
                workerError.compareAndSet(null, t)
            }
        }, "fd-attach-race-thread")

        val controllerThread = Thread({
            try {
                for (i in 0 until iterations) {
                    startBarrier.await(5, TimeUnit.SECONDS)
                    when (i % 3) {
                        0 -> FlowDebuggerController.close()
                        1 -> FlowDebuggerController.open()
                        else -> {
                            FlowDebuggerController.open()
                            FlowDebuggerController.close()
                        }
                    }
                    endBarrier.await(5, TimeUnit.SECONDS)
                }
            } catch (t: Throwable) {
                workerError.compareAndSet(null, t)
            }
        }, "fd-controller-race-thread")

        attachThread.start()
        controllerThread.start()

        try {
            // Act & Assert per barrier-synchronized iteration
            for (i in 0 until iterations) {
                if (i % 3 == 0) {
                    FlowDebuggerController.open()
                } else {
                    FlowDebuggerController.close()
                }
                val harness = createThreadSafeKeepScreenOnHarness()
                activeActivity.set(harness.activity)

                startBarrier.await(5, TimeUnit.SECONDS)
                endBarrier.await(5, TimeUnit.SECONDS)

                val expectedEngaged = FlowDebuggerController.isEngaged.value
                assertThat(PlatformDispatcher.isKeepScreenOn)
                    .withFailMessage("Iteration %d: isKeepScreenOn mismatch", i)
                    .isEqualTo(expectedEngaged)
                assertThat(harness.hasKeepScreenOnFlag())
                    .withFailMessage("Iteration %d: FLAG_KEEP_SCREEN_ON mismatch", i)
                    .isEqualTo(expectedEngaged)
                assertThat(harness.isDecorKeepScreenOn())
                    .withFailMessage("Iteration %d: decorView.keepScreenOn mismatch", i)
                    .isEqualTo(expectedEngaged)

                ActivityWindowKeepScreenOnHelper.removeActivity(harness.activity)
            }
        } finally {
            attachThread.join(5_000)
            controllerThread.join(5_000)
        }

        assertThat(workerError.get()).isNull()
        assertThat(attachThread.isAlive).isFalse()
        assertThat(controllerThread.isAlive).isFalse()
    }
}
