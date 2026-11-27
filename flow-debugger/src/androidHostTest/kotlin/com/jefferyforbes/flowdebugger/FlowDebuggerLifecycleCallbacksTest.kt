package com.jefferyforbes.flowdebugger

import android.app.Activity
import android.content.Context
import android.content.pm.ApplicationInfo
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
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.jefferyforbes.flowdebugger.FlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.fixtures.FakeOpaqueWindowCallback
import com.jefferyforbes.flowdebugger.fixtures.FakeThirdPartyWindowCallback
import com.jefferyforbes.flowdebugger.inspector.LayoutBoundsOverlayView
import com.jefferyforbes.flowdebugger.inspector.TouchTargetOverlayView
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.receiver.FlowDebuggerBroadcastReceiver
import com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks
import com.jefferyforbes.flowdebugger.ui.lifecycle.WindowCallbackWrapper
import com.jefferyforbes.flowdebugger.ui.window.ActivityWindowKeepScreenOnHelper
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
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

    internal data class DeferredAttachAbortCase(
        val label: String,
        val pauseBeforeAttach: Boolean = false,
        val destroyBeforeAttach: Boolean = false,
        val becomeFinishingBeforePost: Boolean = false,
        val becomeDestroyedBeforePost: Boolean = false,
        val detachBeforePost: Boolean = false
    )

    internal data class GcDisposableArtifacts(
        val activityRef: WeakReference<Activity>,
        val decorView: FakeDecorView,
        val wrapper: WindowCallbackWrapper,
        val overlay: FakeOverlayView?
    )

    internal class FakeOverlayView(context: Context) : View(context) {
        private val tagsByKey = mutableMapOf<Int, Any?>()
        private var viewTag: Any? = null

        override fun getTag(): Any? = viewTag
        override fun setTag(tag: Any?) {
            viewTag = tag
        }
        override fun getTag(key: Int): Any? = tagsByKey[key]
        override fun setTag(key: Int, tag: Any?) {
            tagsByKey[key] = tag
        }
    }

    internal open class FakeDecorView : ViewGroup(null) {
        companion object {
            fun createSpy(): FakeDecorView {
                val instance = spyk(FakeDecorView())
                every { instance.findViewWithTag<View>(any()) } answers {
                    instance.findAddedViewByTag(firstArg())
                }
                return instance
            }
        }

        private val tagsByKey = mutableMapOf<Int, Any?>()
        private var viewTag: Any? = null
        val addedViews = mutableListOf<View>()
        val removedViews = mutableListOf<View>()
        val activeAttachListeners = mutableListOf<OnAttachStateChangeListener>()
        val postedRunnables = mutableListOf<Runnable>()
        var attachedToWindow: Boolean = false
        var addViewThrows: Throwable? = null
        var addAttachListenerThrows: Throwable? = null
        var removeAttachListenerThrows: Throwable? = null
        var addViewCallCount: Int = 0
        var removeViewCallCount: Int = 0
        var callCount: Int = 0

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = Unit

        override fun isAttachedToWindow(): Boolean = attachedToWindow

        override fun getTag(): Any? = viewTag

        override fun setTag(tag: Any?) {
            viewTag = tag
        }

        override fun getTag(key: Int): Any? = tagsByKey[key]

        override fun setTag(key: Int, tag: Any?) {
            tagsByKey[key] = tag
        }

        override fun addView(child: View?) {
            synchronized(this) {
                callCount++
                addViewCallCount++
                addViewThrows?.let { throw it }
                if (child != null) {
                    addedViews.add(child)
                }
            }
        }

        override fun removeView(view: View?) {
            synchronized(this) {
                callCount++
                removeViewCallCount++
                if (view != null) {
                    addedViews.remove(view)
                    removedViews.add(view)
                }
            }
        }

        fun findAddedViewByTag(tag: Any?): View? {
            if (tag == null) return null
            synchronized(this) {
                return addedViews.firstOrNull { child ->
                    child.tag == tag || when (tag) {
                        "TAG_TOUCH_TARGET_OVERLAY" -> child is TouchTargetOverlayView
                        "TAG_LAYOUT_BOUNDS_OVERLAY" -> child is LayoutBoundsOverlayView
                        "TAG_FLOW_DEBUGGER_COMPOSE_OVERLAY" -> child is ComposeView || child is FakeOverlayView
                        else -> false
                    }
                }
            }
        }

        override fun addOnAttachStateChangeListener(listener: OnAttachStateChangeListener?) {
            synchronized(this) {
                callCount++
                addAttachListenerThrows?.let { throw it }
                if (listener != null) {
                    activeAttachListeners.add(listener)
                }
            }
        }

        override fun removeOnAttachStateChangeListener(listener: OnAttachStateChangeListener?) {
            synchronized(this) {
                callCount++
                removeAttachListenerThrows?.let { throw it }
                if (listener != null) {
                    activeAttachListeners.remove(listener)
                }
            }
        }

        override fun post(action: Runnable?): Boolean {
            synchronized(this) {
                callCount++
                if (action != null) {
                    postedRunnables.add(action)
                }
                return true
            }
        }

        fun dispatchAttachedToWindow() {
            attachedToWindow = true
            val snapshot = activeAttachListeners.toList()
            snapshot.forEach { it.onViewAttachedToWindow(this) }
        }

        fun drainPostedRunnables() {
            while (postedRunnables.isNotEmpty()) {
                val batch = postedRunnables.toList()
                postedRunnables.clear()
                batch.forEach { it.run() }
            }
        }
    }

    internal class FakeHostLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {
        private val registry = LifecycleRegistry.createUnsafe(this)
        private val savedStateController = SavedStateRegistryController.create(this)

        init {
            savedStateController.performAttach()
            savedStateController.performRestore(null)
            registry.currentState = Lifecycle.State.RESUMED
        }

        override val lifecycle: Lifecycle
            get() = registry

        override val savedStateRegistry: SavedStateRegistry
            get() = savedStateController.savedStateRegistry
    }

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

    private inline fun <reified T : Activity> createDecorActivity(
        decorView: FakeDecorView,
        crossinline isFinishingProvider: () -> Boolean = { false },
        crossinline isDestroyedProvider: () -> Boolean = { false }
    ): T {
        val activity = mockk<T>(relaxed = true)
        val window = mockk<Window>(relaxed = true)
        val resources = mockk<Resources>(relaxed = true)
        val displayMetrics = DisplayMetrics().apply {
            density = 2.0f
            widthPixels = 1080
            heightPixels = 1920
        }
        every { resources.displayMetrics } returns displayMetrics
        every { activity.resources } returns resources
        every { window.decorView } returns decorView
        every { activity.window } returns window
        every { activity.isFinishing } answers { isFinishingProvider() }
        every { activity.isDestroyed } answers { isDestroyedProvider() }
        every { activity.packageName } returns "com.example.host"
        every { activity.runOnUiThread(any()) } answers { (firstArg() as Runnable).run() }
        return activity
    }

    @Test
    fun `attached decorView immediately adds ComposeView with fallback lifecycle owners without mutating host decorView`() {
        // Arrange
        val decorView = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activity = createDecorActivity<TestActivityA>(decorView)
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        val capturedOwners = mutableListOf<Pair<View, LifecycleOwner?>>()
        val capturedSavedOwners = mutableListOf<Pair<View, SavedStateRegistryOwner?>>()
        mockkStatic("androidx.lifecycle.ViewTreeLifecycleOwner")
        mockkStatic("androidx.savedstate.ViewTreeSavedStateRegistryOwner")
        try {
            every { any<View>().findViewTreeLifecycleOwner() } answers { callOriginal() }
            every { any<View>().findViewTreeSavedStateRegistryOwner() } answers { callOriginal() }
            every { any<View>().setViewTreeLifecycleOwner(any()) } answers {
                capturedOwners.add(firstArg<View>() to secondArg())
                callOriginal()
            }
            every { any<View>().setViewTreeSavedStateRegistryOwner(any()) } answers {
                capturedSavedOwners.add(firstArg<View>() to secondArg())
                callOriginal()
            }

            // Act
            callbacks.onActivityResumed(activity)

            // Assert
            val composeOverlay = decorView.addedViews.filterIsInstance<ComposeView>().single()
            assertThat(decorView.activeAttachListeners).isEmpty()
            assertThat(decorView.findViewTreeLifecycleOwner()).isNull()
            assertThat(decorView.findViewTreeSavedStateRegistryOwner()).isNull()
            assertThat(capturedOwners).hasSize(1)
            assertThat(capturedOwners.single().first).isSameAs(composeOverlay)
            assertThat(capturedOwners.single().second)
                .isInstanceOf(FlowDebuggerLifecycleCallbacks.FallbackActivityLifecycleOwner::class.java)
            assertThat(capturedOwners.single().second!!.lifecycle.currentState)
                .isEqualTo(Lifecycle.State.RESUMED)
            assertThat(capturedSavedOwners).hasSize(1)
            assertThat(capturedSavedOwners.single().first).isSameAs(composeOverlay)
            assertThat(capturedSavedOwners.single().second).isSameAs(capturedOwners.single().second)
        } finally {
            unmockkStatic("androidx.lifecycle.ViewTreeLifecycleOwner")
            unmockkStatic("androidx.savedstate.ViewTreeSavedStateRegistryOwner")
        }
    }

    @Test
    fun `cold start unattached decorView defers ComposeView creation until window attach and post`() {
        // Arrange
        val decorView = FakeDecorView.createSpy().apply { attachedToWindow = false }
        val activity = createDecorActivity<TestActivityA>(decorView)
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        val capturedOwners = mutableListOf<Pair<View, LifecycleOwner?>>()
        val capturedSavedOwners = mutableListOf<Pair<View, SavedStateRegistryOwner?>>()
        mockkStatic("androidx.lifecycle.ViewTreeLifecycleOwner")
        mockkStatic("androidx.savedstate.ViewTreeSavedStateRegistryOwner")
        try {
            every { any<View>().findViewTreeLifecycleOwner() } answers { callOriginal() }
            every { any<View>().findViewTreeSavedStateRegistryOwner() } answers { callOriginal() }
            every { any<View>().setViewTreeLifecycleOwner(any()) } answers {
                capturedOwners.add(firstArg<View>() to secondArg())
                callOriginal()
            }
            every { any<View>().setViewTreeSavedStateRegistryOwner(any()) } answers {
                capturedSavedOwners.add(firstArg<View>() to secondArg())
                callOriginal()
            }

            // Act 1: resume while unattached registers listener only
            callbacks.onActivityResumed(activity)
            assertThat(decorView.addedViews.filterIsInstance<ComposeView>()).isEmpty()
            assertThat(decorView.activeAttachListeners).hasSize(1)
            assertThat(decorView.postedRunnables).isEmpty()

            // Act 2: window attaches -> listener removes itself and posts attach runnable
            decorView.dispatchAttachedToWindow()
            assertThat(decorView.activeAttachListeners).isEmpty()
            assertThat(decorView.postedRunnables).hasSize(1)
            assertThat(decorView.addedViews.filterIsInstance<ComposeView>()).isEmpty()

            // Act 3: posted runnable attaches ComposeView BEFORE second resume
            decorView.drainPostedRunnables()
            val composeOverlays = decorView.addedViews.filterIsInstance<ComposeView>()
            assertThat(composeOverlays).hasSize(1)
            val composeOverlay = composeOverlays.single()
            assertThat(decorView.findViewTreeLifecycleOwner()).isNull()
            assertThat(decorView.findViewTreeSavedStateRegistryOwner()).isNull()
            assertThat(capturedOwners).hasSize(1)
            assertThat(capturedOwners.single().first).isSameAs(composeOverlay)
            assertThat(capturedOwners.single().second)
                .isInstanceOf(FlowDebuggerLifecycleCallbacks.FallbackActivityLifecycleOwner::class.java)
            assertThat(capturedOwners.single().second!!.lifecycle.currentState)
                .isEqualTo(Lifecycle.State.RESUMED)
            assertThat(capturedSavedOwners).hasSize(1)
            assertThat(capturedSavedOwners.single().first).isSameAs(composeOverlay)
            assertThat(capturedSavedOwners.single().second).isSameAs(capturedOwners.single().second)

            // Act 4: second resume does not duplicate
            callbacks.onActivityResumed(activity)
            assertThat(decorView.addedViews.filterIsInstance<ComposeView>()).hasSize(1)
            assertThat(decorView.activeAttachListeners).isEmpty()
            assertThat(decorView.callCount).isGreaterThan(0)
        } finally {
            unmockkStatic("androidx.lifecycle.ViewTreeLifecycleOwner")
            unmockkStatic("androidx.savedstate.ViewTreeSavedStateRegistryOwner")
        }
    }

    @Test
    fun `existing host ViewTreeLifecycleOwner and SavedStateRegistryOwner are preserved and not set on composeOverlay`() {
        // Arrange
        val decorView = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val hostOwner = FakeHostLifecycleOwner()
        decorView.setViewTreeLifecycleOwner(hostOwner)
        decorView.setViewTreeSavedStateRegistryOwner(hostOwner)
        val activity = createDecorActivity<TestActivityA>(decorView)
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        val createdOverlays = mutableListOf<FakeOverlayView>()
        callbacks.composeOverlayFactory = { ctx ->
            FakeOverlayView(ctx).apply { tag = "TAG_FLOW_DEBUGGER_COMPOSE_OVERLAY" }.also(createdOverlays::add)
        }

        // Act
        callbacks.onActivityResumed(activity)

        // Assert
        val overlay = createdOverlays.single()
        assertThat(decorView.addedViews).contains(overlay)
        assertThat(overlay.findViewTreeLifecycleOwner()).isNull()
        assertThat(overlay.findViewTreeSavedStateRegistryOwner()).isNull()
        assertThat(decorView.findViewTreeLifecycleOwner()).isSameAs(hostOwner)
        assertThat(decorView.findViewTreeSavedStateRegistryOwner()).isSameAs(hostOwner)
    }

    @Test
    fun `FallbackActivityLifecycleOwner tracks lifecycle states without Looper and handles INITIALIZED to DESTROYED`() {
        // Arrange
        assertThat(Looper.getMainLooper()).isNull()
        val decorView = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activity = createDecorActivity<TestActivityA>(decorView)
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        val createdOverlays = mutableListOf<FakeOverlayView>()
        callbacks.composeOverlayFactory = { ctx ->
            FakeOverlayView(ctx).apply { tag = "TAG_FLOW_DEBUGGER_COMPOSE_OVERLAY" }.also(createdOverlays::add)
        }

        // Act & Assert lifecycle transitions
        callbacks.onActivityCreated(activity, null)
        callbacks.onActivityStarted(activity)
        callbacks.onActivityResumed(activity)
        val overlay = createdOverlays.single()
        val fallbackOwner = overlay.findViewTreeLifecycleOwner()!!
        val fallbackSavedOwner = overlay.findViewTreeSavedStateRegistryOwner()!!
        assertThat(fallbackOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.RESUMED)
        assertThat(fallbackSavedOwner.savedStateRegistry.isRestored).isTrue()
        assertThat(decorView.findViewTreeLifecycleOwner()).isNull()

        callbacks.onActivityPaused(activity)
        assertThat(fallbackOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.STARTED)

        callbacks.onActivityStopped(activity)
        assertThat(fallbackOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.CREATED)

        callbacks.onActivityStarted(activity)
        assertThat(fallbackOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.STARTED)

        callbacks.onActivityResumed(activity)
        assertThat(fallbackOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.RESUMED)
        assertThat(createdOverlays).hasSize(1)

        callbacks.onActivityDestroyed(activity)
        assertThat(fallbackOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.DESTROYED)
        assertThat(decorView.addedViews).isEmpty()

        // Direct INITIALIZED -> DESTROYED and post-DESTROYED no-op idempotency
        val directOwner = FlowDebuggerLifecycleCallbacks.FallbackActivityLifecycleOwner()
        assertThat(directOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.INITIALIZED)
        directOwner.moveToState(Lifecycle.State.DESTROYED)
        assertThat(directOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.DESTROYED)
        directOwner.moveToState(Lifecycle.State.RESUMED)
        assertThat(directOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.DESTROYED)
    }

    @Test
    fun `deferred compose overlay attachment aborts cleanly across pause destroy finishing and detach races`() {
        val abortCases = listOf(
            DeferredAttachAbortCase("pauseBeforeAttach", pauseBeforeAttach = true),
            DeferredAttachAbortCase("destroyBeforeAttach", destroyBeforeAttach = true),
            DeferredAttachAbortCase("finishingBeforePostRuns", becomeFinishingBeforePost = true),
            DeferredAttachAbortCase("destroyedBeforePostRuns", becomeDestroyedBeforePost = true),
            DeferredAttachAbortCase("detachedBeforePostRuns", detachBeforePost = true)
        )

        for (case in abortCases) {
            // Arrange
            FlowDebuggerController.resetForTesting()
            var isFinishingFlag = false
            var isDestroyedFlag = false
            val decorView = FakeDecorView.createSpy().apply { attachedToWindow = false }
            val activity = createDecorActivity<TestActivityA>(
                decorView = decorView,
                isFinishingProvider = { isFinishingFlag },
                isDestroyedProvider = { isDestroyedFlag }
            )
            val callbacks = FlowDebuggerLifecycleCallbacks()

            // Act
            callbacks.onActivityResumed(activity)
            assertThat(decorView.activeAttachListeners).hasSize(1)
            val countBeforeCompose = decorView.addedViews.count { it is ComposeView }
            assertThat(countBeforeCompose).isZero()

            when {
                case.pauseBeforeAttach -> callbacks.onActivityPaused(activity)
                case.destroyBeforeAttach -> callbacks.onActivityDestroyed(activity)
                else -> {
                    decorView.dispatchAttachedToWindow()
                    if (case.becomeFinishingBeforePost) isFinishingFlag = true
                    if (case.becomeDestroyedBeforePost) isDestroyedFlag = true
                    if (case.detachBeforePost) decorView.attachedToWindow = false
                    decorView.drainPostedRunnables()
                }
            }

            // Assert
            assertThat(decorView.activeAttachListeners)
                .withFailMessage("Case %s should leave 0 active attach listeners", case.label)
                .isEmpty()
            assertThat(decorView.addedViews.filterIsInstance<ComposeView>())
                .withFailMessage("Case %s must not attach ComposeView", case.label)
                .isEmpty()
            callbacks.cancelScopeForTesting()
        }

        // Re-resuming while listener is still pending replaces prior listener without leaking
        val decorView = FakeDecorView.createSpy().apply { attachedToWindow = false }
        val activity = createDecorActivity<TestActivityA>(decorView)
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activity)
        val firstListener = decorView.activeAttachListeners.single()
        callbacks.onActivityResumed(activity)
        assertThat(decorView.activeAttachListeners).hasSize(1)
        assertThat(decorView.activeAttachListeners.single()).isNotSameAs(firstListener)
    }

    @Test
    fun `attachComposeOverlayNow catches RuntimeException but rethrows CancellationException and VirtualMachineError`() {
        // Arrange — RuntimeException is swallowed safely
        val runtimeDecor = FakeDecorView.createSpy().apply {
            attachedToWindow = true
            addViewThrows = IllegalStateException("window token invalid")
        }
        val runtimeActivity = createDecorActivity<TestActivityA>(runtimeDecor)
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.composeOverlayFactory = { ctx -> FakeOverlayView(ctx) }

        // Act & Assert 1
        callbacks.onActivityResumed(runtimeActivity)
        assertThat(runtimeDecor.addedViews).isEmpty()

        // Arrange & Act & Assert 2 — CancellationException rethrown
        val cancelDecor = FakeDecorView.createSpy().apply {
            attachedToWindow = true
            addViewThrows = CancellationException("cancelled")
        }
        val cancelActivity = createDecorActivity<TestActivityA>(cancelDecor)
        assertThatThrownBy { callbacks.onActivityResumed(cancelActivity) }
            .isInstanceOf(CancellationException::class.java)

        // Arrange & Act & Assert 3 — VirtualMachineError rethrown
        val vmErrorDecor = FakeDecorView.createSpy().apply {
            attachedToWindow = true
            addViewThrows = OutOfMemoryError("oom")
        }
        val vmErrorActivity = createDecorActivity<TestActivityA>(vmErrorDecor)
        assertThatThrownBy { callbacks.onActivityResumed(vmErrorActivity) }
            .isInstanceOf(OutOfMemoryError::class.java)
    }

    @Test
    fun `multi-activity ActivitySession scopes overlayObserverJob to stopped and backCallbackHelper to paused`() {
        // Arrange
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = Build.VERSION_CODES.TIRAMISU
        val decorA = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val decorB = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activityA = createDecorActivity<TestActivityA>(decorA)
        val activityB = createDecorActivity<TestActivityB>(decorB)
        val dispatcherA = mockk<OnBackInvokedDispatcher>(relaxed = true)
        val dispatcherB = mockk<OnBackInvokedDispatcher>(relaxed = true)
        every { activityA.onBackInvokedDispatcher } returns dispatcherA
        every { activityB.onBackInvokedDispatcher } returns dispatcherB

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        FlowDebuggerController.open()

        // Act 1: Resume A, then Pause A (still visible/not stopped), then Resume B
        callbacks.onActivityResumed(activityA)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 1) { dispatcherA.registerOnBackInvokedCallback(any(), any()) }

        callbacks.onActivityPaused(activityA)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 1) { dispatcherA.unregisterOnBackInvokedCallback(any()) }

        callbacks.onActivityResumed(activityB)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 1) { dispatcherB.registerOnBackInvokedCallback(any(), any()) }

        // Toggle close() -> open() while A is paused and B is active:
        // A's backJob must already be cancelled so dispatcherA receives 0 new registrations.
        FlowDebuggerController.close()
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 1) { dispatcherB.unregisterOnBackInvokedCallback(any()) }
        FlowDebuggerController.open()
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 1) { dispatcherA.registerOnBackInvokedCallback(any(), any()) }
        verify(exactly = 1) { dispatcherA.unregisterOnBackInvokedCallback(any()) }
        verify(exactly = 2) { dispatcherB.registerOnBackInvokedCallback(any(), any()) }

        // Assert 1: While A is paused (!stopped), A's overlayObserverJob STILL updates alongside B
        FlowDebuggerController.setMinTouchTargetDp(52)
        testDispatcher.scheduler.advanceUntilIdle()
        val touchOverlayA = decorA.addedViews.filterIsInstance<TouchTargetOverlayView>().single()
        val touchOverlayB = decorB.addedViews.filterIsInstance<TouchTargetOverlayView>().single()
        assertThat(touchOverlayA.minTouchTargetDp).isEqualTo(52)
        assertThat(touchOverlayB.minTouchTargetDp).isEqualTo(52)

        // Act 2: Stop A -> A's overlayObserverJob cancels while B's stays active
        callbacks.onActivityStopped(activityA)
        FlowDebuggerController.setMinTouchTargetDp(60)
        testDispatcher.scheduler.advanceUntilIdle()

        // Assert 2
        assertThat(touchOverlayA.minTouchTargetDp).isEqualTo(52)
        assertThat(touchOverlayB.minTouchTargetDp).isEqualTo(60)
        verify(exactly = 1) { dispatcherB.unregisterOnBackInvokedCallback(any()) }

        // Act 3: Destroy B cleans up B's overlays and session
        callbacks.onActivityPaused(activityB)
        callbacks.onActivityStopped(activityB)
        callbacks.onActivityDestroyed(activityB)
        callbacks.onActivityDestroyed(activityA)
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(decorB.addedViews).isEmpty()
        assertThat(decorA.addedViews).isEmpty()
        assertThat(callbacks.sessionCountForTesting()).isZero()
    }

    @Test
    fun `out-of-order resume B before pause A and identityHashCode collisions preserve B session`() {
        // Arrange
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = Build.VERSION_CODES.TIRAMISU
        val decorA = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val decorB = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activityA = createDecorActivity<TestActivityA>(decorA)
        val activityB = createDecorActivity<TestActivityB>(decorB)
        val dispatcherB = mockk<OnBackInvokedDispatcher>(relaxed = true)
        every { activityB.onBackInvokedDispatcher } returns dispatcherB

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.identityHashProvider = { 42 }
        FlowDebuggerController.open()

        // Act: Resume A, Resume B (same hash bucket 42!), then Pause/Stop/Destroy A
        callbacks.onActivityResumed(activityA)
        callbacks.onActivityResumed(activityB)
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(callbacks.sessionCountForTesting()).isEqualTo(2)

        callbacks.onActivityPaused(activityA)
        callbacks.onActivityStopped(activityA)
        callbacks.onActivityDestroyed(activityA)
        testDispatcher.scheduler.advanceUntilIdle()

        // Assert: B's session, back callback, and overlay observer remain untouched
        assertThat(callbacks.sessionCountForTesting()).isEqualTo(1)
        verify(exactly = 1) { dispatcherB.registerOnBackInvokedCallback(any(), any()) }
        verify(exactly = 0) { dispatcherB.unregisterOnBackInvokedCallback(any()) }
        FlowDebuggerController.setMinTouchTargetDp(56)
        testDispatcher.scheduler.advanceUntilIdle()
        val touchOverlayB = decorB.addedViews.filterIsInstance<TouchTargetOverlayView>().single()
        assertThat(touchOverlayB.minTouchTargetDp).isEqualTo(56)
    }

    private fun resumeDisposableActivity(
        callbacks: FlowDebuggerLifecycleCallbacks,
        attached: Boolean = true
    ): GcDisposableArtifacts {
        val decorView = FakeDecorView.createSpy().apply { attachedToWindow = attached }
        val resources = mockk<Resources>(relaxed = true)
        val displayMetrics = DisplayMetrics().apply {
            density = 2.0f
            widthPixels = 1080
            heightPixels = 1920
        }
        every { resources.displayMetrics } returns displayMetrics
        val originalCallback = mockk<Window.Callback>(relaxed = true)
        var currentCallback: Window.Callback? = originalCallback
        val window = mockk<Window>(relaxed = true)
        every { window.decorView } returns decorView
        every { window.callback } answers { currentCallback }
        every { window.callback = any() } answers { currentCallback = firstArg() }

        var capturedOverlay: FakeOverlayView? = null
        val previousFactory = callbacks.composeOverlayFactory
        callbacks.composeOverlayFactory = { ctx ->
            FakeOverlayView(ctx).apply { tag = "TAG_FLOW_DEBUGGER_COMPOSE_OVERLAY" }
                .also { capturedOverlay = it }
        }
        val activity = object : Activity() {
            override fun getWindow(): Window = window
            override fun getResources(): Resources = resources
            override fun isFinishing(): Boolean = false
            override fun isDestroyed(): Boolean = false
            override fun getPackageName(): String = "com.example.gc"
        }
        try {
            callbacks.onActivityResumed(activity)
        } finally {
            callbacks.composeOverlayFactory = previousFactory
        }
        return GcDisposableArtifacts(
            activityRef = WeakReference(activity),
            decorView = decorView,
            wrapper = currentCallback as WindowCallbackWrapper,
            overlay = capturedOverlay
        )
    }

    @Test
    fun `dead Activity sessions are pruned when WeakReference is garbage collected and runCleanups executes`() {
        // Arrange — Part A: prune via sessionCountForTesting() (kills L577, L697, L699, L700, L701)
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        val attachedArtifacts = resumeDisposableActivity(callbacks, attached = true)
        val unattachedArtifacts = resumeDisposableActivity(callbacks, attached = false)
        assertThat(callbacks.sessionCountForTesting()).isEqualTo(2)
        assertThat(attachedArtifacts.wrapper.isDetached).isFalse()
        assertThat(unattachedArtifacts.wrapper.isDetached).isFalse()
        assertThat(unattachedArtifacts.decorView.activeAttachListeners).hasSize(1)
        val fallbackOwner = attachedArtifacts.overlay!!.findViewTreeLifecycleOwner()!!
        assertThat(fallbackOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.RESUMED)
        val touchOverlay = attachedArtifacts.decorView.addedViews.filterIsInstance<TouchTargetOverlayView>().single()

        // Act A
        awaitGarbageCollection(attachedArtifacts.activityRef)
        awaitGarbageCollection(unattachedArtifacts.activityRef)

        // Assert A
        assertThat(callbacks.sessionCountForTesting()).isZero()
        assertThat(attachedArtifacts.wrapper.isDetached).isTrue()
        assertThat(unattachedArtifacts.wrapper.isDetached).isTrue()
        assertThat(unattachedArtifacts.decorView.activeAttachListeners).isEmpty()
        assertThat(fallbackOwner.lifecycle.currentState).isEqualTo(Lifecycle.State.DESTROYED)
        FlowDebuggerController.setMinTouchTargetDp(73)
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(touchOverlay.minTouchTargetDp).isNotEqualTo(73)

        // Arrange & Act B1: prune via getOrCreateSession() (kills L601, L606)
        val gcForGetOrCreate = resumeDisposableActivity(callbacks, attached = false)
        awaitGarbageCollection(gcForGetOrCreate.activityRef)
        val liveActivity = createDecorActivity<TestActivityA>(FakeDecorView.createSpy().apply { attachedToWindow = true })
        callbacks.onActivityResumed(liveActivity)
        assertThat(gcForGetOrCreate.wrapper.isDetached).isTrue()
        assertThat(gcForGetOrCreate.decorView.activeAttachListeners).isEmpty()
        assertThat(callbacks.sessionCountForTesting()).isEqualTo(1)

        // Arrange & Act B2: prune via findSession() (kills L614, L617)
        val gcForFind = resumeDisposableActivity(callbacks, attached = false)
        awaitGarbageCollection(gcForFind.activityRef)
        val untrackedActivity = createDecorActivity<TestActivityB>(FakeDecorView.createSpy())
        callbacks.onActivityPaused(untrackedActivity)
        assertThat(gcForFind.wrapper.isDetached).isTrue()
        assertThat(gcForFind.decorView.activeAttachListeners).isEmpty()

        // Arrange & Act B3: prune via removeSession() (kills L626, L639)
        val gcForRemove = resumeDisposableActivity(callbacks, attached = false)
        awaitGarbageCollection(gcForRemove.activityRef)
        callbacks.onActivityDestroyed(untrackedActivity)
        assertThat(gcForRemove.wrapper.isDetached).isTrue()
        assertThat(gcForRemove.decorView.activeAttachListeners).isEmpty()
    }

    @Test
    fun `onActivityDestroyed without prior pause or stop cancels backJob overlayJob and unregisters backCallback immediately`() {
        // Arrange (kills L696, L697, L698)
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = Build.VERSION_CODES.TIRAMISU
        val decorView = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activity = createDecorActivity<TestActivityA>(decorView)
        val dispatcher = mockk<OnBackInvokedDispatcher>(relaxed = true)
        every { activity.onBackInvokedDispatcher } returns dispatcher
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        FlowDebuggerController.open()

        callbacks.onActivityResumed(activity)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 1) { dispatcher.registerOnBackInvokedCallback(any(), any()) }
        val touchOverlay = decorView.addedViews.filterIsInstance<TouchTargetOverlayView>().single()

        // Act: destroy directly without onActivityPaused or onActivityStopped
        callbacks.onActivityDestroyed(activity)

        // Assert 1: helper.unregister() (L698) executes synchronously before advanceUntilIdle()
        verify(exactly = 1) { dispatcher.unregisterOnBackInvokedCallback(any()) }

        // Assert 2: backJob (L696) and overlayObserverJob (L697) are cancelled
        testDispatcher.scheduler.advanceUntilIdle()
        FlowDebuggerController.close()
        testDispatcher.scheduler.advanceUntilIdle()
        FlowDebuggerController.open()
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 1) { dispatcher.registerOnBackInvokedCallback(any(), any()) }

        FlowDebuggerController.setMinTouchTargetDp(77)
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(touchOverlay.minTouchTargetDp).isNotEqualTo(77)
    }

    @Test
    fun `FallbackActivityLifecycleOwner ignores INITIALIZED target and enforces moveToStateIfAtLeast`() {
        // Arrange
        val owner = FlowDebuggerLifecycleCallbacks.FallbackActivityLifecycleOwner()
        owner.moveToState(Lifecycle.State.STARTED)
        assertThat(owner.lifecycle.currentState).isEqualTo(Lifecycle.State.STARTED)

        // Act & Assert: INITIALIZED is ignored and never corrupts state to DESTROYED
        owner.moveToState(Lifecycle.State.INITIALIZED)
        assertThat(owner.lifecycle.currentState).isEqualTo(Lifecycle.State.STARTED)
        owner.moveToState(Lifecycle.State.RESUMED)
        assertThat(owner.lifecycle.currentState).isEqualTo(Lifecycle.State.RESUMED)

        // moveToStateIfAtLeast respects minState threshold
        owner.moveToStateIfAtLeast(minState = Lifecycle.State.RESUMED, target = Lifecycle.State.STARTED)
        assertThat(owner.lifecycle.currentState).isEqualTo(Lifecycle.State.STARTED)
        owner.moveToStateIfAtLeast(minState = Lifecycle.State.RESUMED, target = Lifecycle.State.CREATED)
        assertThat(owner.lifecycle.currentState).isEqualTo(Lifecycle.State.STARTED)
        owner.moveToStateIfAtLeast(minState = Lifecycle.State.STARTED, target = Lifecycle.State.CREATED)
        assertThat(owner.lifecycle.currentState).isEqualTo(Lifecycle.State.CREATED)
        owner.moveToStateIfAtLeast(minState = Lifecycle.State.STARTED, target = Lifecycle.State.DESTROYED)
        assertThat(owner.lifecycle.currentState).isEqualTo(Lifecycle.State.CREATED)

        // onActivityPaused while CREATED leaves fallback owner in CREATED
        val decorView = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activity = createDecorActivity<TestActivityA>(decorView)
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityCreated(activity, null)
        callbacks.onActivityPaused(activity)
        callbacks.onActivityResumed(activity)
        assertThat(callbacks.sessionCountForTesting()).isEqualTo(1)
    }

    @Test
    fun `concurrent FallbackActivityLifecycleOwner and FlowDebuggerLifecycleCallbacks lifecycle stress produces zero errors`() {
        // Part 1: 4 threads racing moveToState/moveToStateIfAtLeast vs DESTROYED with LifecycleEventObserver attached
        val firstError = AtomicReference<Throwable?>(null)
        repeat(150) {
            val owner = FlowDebuggerLifecycleCallbacks.FallbackActivityLifecycleOwner()
            owner.lifecycle.addObserver(LifecycleEventObserver { _, _ -> })
            val startGate = CountDownLatch(1)
            val threads = listOf(
                Thread {
                    try {
                        startGate.await()
                        owner.moveToState(Lifecycle.State.CREATED)
                        owner.moveToState(Lifecycle.State.STARTED)
                        owner.moveToState(Lifecycle.State.RESUMED)
                    } catch (t: Throwable) {
                        firstError.compareAndSet(null, t)
                    }
                },
                Thread {
                    try {
                        startGate.await()
                        owner.moveToState(Lifecycle.State.INITIALIZED)
                        owner.moveToStateIfAtLeast(Lifecycle.State.RESUMED, Lifecycle.State.STARTED)
                        owner.moveToStateIfAtLeast(Lifecycle.State.STARTED, Lifecycle.State.CREATED)
                    } catch (t: Throwable) {
                        firstError.compareAndSet(null, t)
                    }
                },
                Thread {
                    try {
                        startGate.await()
                        owner.moveToState(Lifecycle.State.DESTROYED)
                    } catch (t: Throwable) {
                        firstError.compareAndSet(null, t)
                    }
                }
            )
            threads.forEach { it.start() }
            startGate.countDown()
            threads.forEach { it.join(5_000) }
            assertThat(threads.none { it.isAlive }).isTrue()
            assertThat(firstError.get()).isNull()
            assertThat(owner.lifecycle.currentState).isEqualTo(Lifecycle.State.DESTROYED)
        }

        // Part 2: 6 threads hammering FlowDebuggerLifecycleCallbacks lifecycle transitions + cancelScopeForTesting()
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        val poolSize = 6
        val activities = (0 until poolSize).map { idx ->
            val decor = FakeDecorView.createSpy().apply { attachedToWindow = (idx % 2 == 0) }
            val resources = mockk<Resources>(relaxed = true)
            val displayMetrics = DisplayMetrics().apply {
                density = 2.0f
                widthPixels = 1080
                heightPixels = 1920
            }
            every { resources.displayMetrics } returns displayMetrics
            val window = mockk<Window>(relaxed = true)
            val cbRef = AtomicReference<Window.Callback?>(mockk(relaxed = true))
            every { window.decorView } returns decor
            every { window.callback } answers { cbRef.get() }
            every { window.callback = any() } answers { cbRef.set(firstArg()) }
            object : Activity() {
                override fun getWindow(): Window = window
                override fun getResources(): Resources = resources
                override fun isFinishing(): Boolean = false
                override fun isDestroyed(): Boolean = false
                override fun getPackageName(): String = "com.example.stress"
            }
        }

        val workerCount = 6
        val barrier = CyclicBarrier(workerCount)
        val stressWorkers = (0 until workerCount).map { workerIdx ->
            Thread({
                try {
                    barrier.await(5, TimeUnit.SECONDS)
                    for (step in 0 until 60) {
                        val target = activities[(workerIdx + step) % poolSize]
                        when (step % 8) {
                            0 -> callbacks.onActivityCreated(target, null)
                            1 -> callbacks.onActivityStarted(target)
                            2 -> callbacks.onActivityResumed(target)
                            3 -> callbacks.onActivityPaused(target)
                            4 -> callbacks.onActivityStopped(target)
                            5 -> callbacks.onActivityDestroyed(target)
                            6 -> callbacks.sessionCountForTesting()
                            else -> if (workerIdx == 0) callbacks.cancelScopeForTesting()
                        }
                    }
                } catch (t: Throwable) {
                    firstError.compareAndSet(null, t)
                }
            }, "fd-lifecycle-stress-$workerIdx")
        }
        stressWorkers.forEach { it.start() }
        stressWorkers.forEach { it.join(10_000) }

        assertThat(stressWorkers.none { it.isAlive }).isTrue()
        assertThat(firstError.get()).isNull()
        callbacks.cancelScopeForTesting()
        assertThat(callbacks.sessionCountForTesting()).isZero()
    }

    @Test
    fun `consecutive onActivityResumed on API 33 cancels prior backJob and unregisters prior callback`() {
        // Arrange (kills L207-208)
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = Build.VERSION_CODES.TIRAMISU
        val decorView = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activity = createDecorActivity<TestActivityA>(decorView)
        val dispatcher = mockk<OnBackInvokedDispatcher>(relaxed = true)
        every { activity.onBackInvokedDispatcher } returns dispatcher
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        FlowDebuggerController.open()

        // Act 1: First resume registers callback
        callbacks.onActivityResumed(activity)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 1) { dispatcher.registerOnBackInvokedCallback(any(), any()) }

        // Act 2: Consecutive resume without intervening onActivityPaused unregisters oldHelper synchronously (L208)
        callbacks.onActivityResumed(activity)
        verify(exactly = 1) { dispatcher.unregisterOnBackInvokedCallback(any()) }

        // Act 3: Old backJob was cancelled (L207), so close/open only toggles the new single backJob
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 2) { dispatcher.registerOnBackInvokedCallback(any(), any()) }
        FlowDebuggerController.close()
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 2) { dispatcher.unregisterOnBackInvokedCallback(any()) }
        FlowDebuggerController.open()
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 3) { dispatcher.registerOnBackInvokedCallback(any(), any()) }
    }

    @Test
    fun `re-resume re-wraps when detached existingWrapper remains in window callback chain`() {
        // Arrange (kills L167)
        val decorView = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activity = createDecorActivity<TestActivityA>(decorView)
        val original = mockk<Window.Callback>(relaxed = true)
        var currentCallback: Window.Callback? = original
        every { activity.window.callback } answers { currentCallback }
        every { activity.window.callback = any() } answers { currentCallback = firstArg() }

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activity)
        val firstWrapper = currentCallback as WindowCallbackWrapper
        assertThat(firstWrapper.isDetached).isFalse()

        // Act: mark existingWrapper detached while still in window callback chain, then re-resume
        firstWrapper.isDetached = true
        callbacks.onActivityResumed(activity)

        // Assert: a fresh active wrapper wraps the chain and handles shortcuts
        val replacement = currentCallback as WindowCallbackWrapper
        assertThat(replacement).isNotSameAs(firstWrapper)
        assertThat(replacement.isDetached).isFalse()
        val menuDown = mockk<KeyEvent>()
        every { menuDown.action } returns KeyEvent.ACTION_DOWN
        every { menuDown.keyCode } returns KeyEvent.KEYCODE_MENU
        every { menuDown.repeatCount } returns 0
        assertThat(replacement.dispatchKeyEvent(menuDown)).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()
    }

    @Test
    fun `ensureComposeOverlayAttached clears pending attach listener when decorView attaches before re-resume`() {
        // Arrange (kills L337)
        val decorView = FakeDecorView.createSpy().apply { attachedToWindow = false }
        val activity = createDecorActivity<TestActivityA>(decorView)
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }

        callbacks.onActivityResumed(activity)
        assertThat(decorView.activeAttachListeners).hasSize(1)
        assertThat(decorView.addedViews.filterIsInstance<ComposeView>()).isEmpty()

        // Act: decorView becomes attached directly without firing onViewAttachedToWindow, then re-resume
        decorView.attachedToWindow = true
        callbacks.onActivityResumed(activity)

        // Assert: stale attach listener is cleared and ComposeView attaches immediately
        assertThat(decorView.activeAttachListeners).isEmpty()
        assertThat(decorView.addedViews.filterIsInstance<ComposeView>()).hasSize(1)
    }

    @Test
    fun `WindowCallbackWrapper behind third-party and opaque decorators never double-toggles and detaches on destroy`() {
        // Arrange 1: Transparent third-party decorator exposing getWrapped()
        val decorA = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activityA = createDecorActivity<TestActivityA>(decorA)
        val originalA = mockk<Window.Callback>(relaxed = true)
        var callbackA: Window.Callback? = originalA
        every { activityA.window.callback } answers { callbackA }
        every { activityA.window.callback = any() } answers { callbackA = firstArg() }

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activityA)
        val wrapperA = callbackA as WindowCallbackWrapper
        val thirdPartyA = FakeThirdPartyWindowCallback(wrapperA)
        callbackA = thirdPartyA

        // Act 1: Re-resuming must detect wrapperA behind thirdPartyA and NOT double-wrap
        callbacks.onActivityResumed(activityA)
        assertThat(callbackA).isSameAs(thirdPartyA)

        val menuDown = mockk<KeyEvent>()
        every { menuDown.action } returns KeyEvent.ACTION_DOWN
        every { menuDown.keyCode } returns KeyEvent.KEYCODE_MENU
        every { menuDown.repeatCount } returns 0
        assertThat(callbackA!!.dispatchKeyEvent(menuDown)).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()

        // Destroy detaches wrapperA inside thirdPartyA so subsequent keys pass straight to originalA
        callbacks.onActivityDestroyed(activityA)
        assertThat(wrapperA.isDetached).isTrue()
        FlowDebuggerController.close()
        callbackA!!.dispatchKeyEvent(menuDown)
        assertThat(FlowDebuggerController.isOpen.value).isFalse()
        verify(exactly = 1) { originalA.dispatchKeyEvent(menuDown) }

        // Arrange 2: Opaque third-party decorator hiding inner wrapper
        val decorB = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activityB = createDecorActivity<TestActivityB>(decorB)
        val originalB = mockk<Window.Callback>(relaxed = true)
        var callbackB: Window.Callback? = originalB
        every { activityB.window.callback } answers { callbackB }
        every { activityB.window.callback = any() } answers { callbackB = firstArg() }

        callbacks.onActivityResumed(activityB)
        val firstWrapperB = callbackB as WindowCallbackWrapper
        val opaqueB = FakeOpaqueWindowCallback(firstWrapperB)
        callbackB = opaqueB

        // Act 2: Re-resume marks buried firstWrapperB detached and wraps opaqueB once
        callbacks.onActivityResumed(activityB)
        val outerWrapperB = callbackB as WindowCallbackWrapper
        assertThat(firstWrapperB.isDetached).isTrue()
        assertThat(outerWrapperB.isDetached).isFalse()
        assertThat(outerWrapperB.dispatchKeyEvent(menuDown)).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()

        // Destroy detaches outerWrapperB and restores opaqueB
        callbacks.onActivityDestroyed(activityB)
        assertThat(outerWrapperB.isDetached).isTrue()
        assertThat(callbackB).isSameAs(opaqueB)
    }

    @Test
    fun `onActivityDestroyed detaches extra WindowCallbackWrapper behind third-party outer decorator`() {
        // Arrange (kills L561: detachAllInChain on destroy)
        val decorView = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activity = createDecorActivity<TestActivityA>(decorView)
        val original = mockk<Window.Callback>(relaxed = true)
        var currentCallback: Window.Callback? = original
        every { activity.window.callback } answers { currentCallback }
        every { activity.window.callback = any() } answers { currentCallback = firstArg() }

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityResumed(activity)
        val sessionWrapper = currentCallback as WindowCallbackWrapper
        val extraWrapper = WindowCallbackWrapper(sessionWrapper)
        val outerThirdParty = FakeThirdPartyWindowCallback(extraWrapper)
        currentCallback = outerThirdParty

        // Act
        callbacks.onActivityDestroyed(activity)

        // Assert: L561 detaches extraWrapper (not tracked by session) and sessionWrapper
        assertThat(extraWrapper.isDetached).isTrue()
        assertThat(sessionWrapper.isDetached).isTrue()
        assertThat(currentCallback).isSameAs(outerThirdParty)
    }

    @Test
    fun `companion state accessors and resetCompanionStateForTesting restore default metadata`() {
        FlowDebuggerLifecycleCallbacks.lastResumedActivityClass = "TestScreen"
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = 33
        FlowDebuggerLifecycleCallbacks.lastRejectedModifiedMs = 4242L

        assertThat(FlowDebuggerLifecycleCallbacks.lastResumedActivityClass).isEqualTo("TestScreen")
        assertThat(FlowDebuggerLifecycleCallbacks.sdkIntOverride).isEqualTo(33)
        assertThat(FlowDebuggerLifecycleCallbacks.lastRejectedModifiedMs).isEqualTo(4242L)

        FlowDebuggerLifecycleCallbacks.resetCompanionStateForTesting()

        assertThat(FlowDebuggerLifecycleCallbacks.lastResumedActivityClass).isNull()
        assertThat(FlowDebuggerLifecycleCallbacks.sdkIntOverride).isNull()
        assertThat(FlowDebuggerLifecycleCallbacks.lastRejectedModifiedMs).isEqualTo(-1L)
    }

    @Test
    fun `overlay creation configures properties and visibility, reuses existing overlays, and updates visibility safely`() {
        mockkConstructor(TouchTargetOverlayView::class, LayoutBoundsOverlayView::class)
        every { anyConstructed<TouchTargetOverlayView>().tag } returns null
        every { anyConstructed<TouchTargetOverlayView>().tag = any() } just Runs
        every { anyConstructed<TouchTargetOverlayView>().elevation = any() } just Runs
        every { anyConstructed<TouchTargetOverlayView>().translationZ = any() } just Runs
        every { anyConstructed<TouchTargetOverlayView>().minTouchTargetDp = any() } just Runs
        every { anyConstructed<TouchTargetOverlayView>().layoutParams = any() } just Runs
        every { anyConstructed<TouchTargetOverlayView>().visibility = any() } just Runs
        every { anyConstructed<TouchTargetOverlayView>().invalidate() } just Runs

        every { anyConstructed<LayoutBoundsOverlayView>().tag } returns null
        every { anyConstructed<LayoutBoundsOverlayView>().tag = any() } just Runs
        every { anyConstructed<LayoutBoundsOverlayView>().elevation = any() } just Runs
        every { anyConstructed<LayoutBoundsOverlayView>().translationZ = any() } just Runs
        every { anyConstructed<LayoutBoundsOverlayView>().layoutParams = any() } just Runs
        every { anyConstructed<LayoutBoundsOverlayView>().visibility = any() } just Runs
        every { anyConstructed<LayoutBoundsOverlayView>().invalidate() } just Runs

        FlowDebuggerController.setMinTouchTargetDp(36)
        FlowDebuggerController.setTouchTargetOverlayEnabled(false)
        FlowDebuggerController.setLayoutBoundsEnabled(false)

        val decorA = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activityA = createDecorActivity<TestActivityA>(decorA)
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }

        callbacks.onActivityResumed(activityA)
        verify(exactly = 1) {
            anyConstructed<TouchTargetOverlayView>().tag = "TAG_TOUCH_TARGET_OVERLAY"
            anyConstructed<TouchTargetOverlayView>().elevation = 999f
            anyConstructed<TouchTargetOverlayView>().translationZ = 999f
            anyConstructed<TouchTargetOverlayView>().minTouchTargetDp = 36
            anyConstructed<TouchTargetOverlayView>().layoutParams = any()
            anyConstructed<TouchTargetOverlayView>().visibility = View.GONE

            anyConstructed<LayoutBoundsOverlayView>().tag = "TAG_LAYOUT_BOUNDS_OVERLAY"
            anyConstructed<LayoutBoundsOverlayView>().elevation = 999f
            anyConstructed<LayoutBoundsOverlayView>().translationZ = 999f
            anyConstructed<LayoutBoundsOverlayView>().layoutParams = any()
            anyConstructed<LayoutBoundsOverlayView>().visibility = View.GONE
        }
        testDispatcher.scheduler.advanceUntilIdle()

        // Toggle visibility on and off while observer job is active
        FlowDebuggerController.setTouchTargetOverlayEnabled(true)
        FlowDebuggerController.setLayoutBoundsEnabled(true)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(atLeast = 1) {
            anyConstructed<TouchTargetOverlayView>().visibility = View.VISIBLE
            anyConstructed<TouchTargetOverlayView>().invalidate()
            anyConstructed<LayoutBoundsOverlayView>().visibility = View.VISIBLE
            anyConstructed<LayoutBoundsOverlayView>().invalidate()
        }

        // Re-resuming same activity cancels previous observer job and reuses existing overlays
        callbacks.onActivityResumed(activityA)
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(decorA.addedViews.count { it is TouchTargetOverlayView }).isEqualTo(1)
        assertThat(decorA.addedViews.count { it is LayoutBoundsOverlayView }).isEqualTo(1)
        FlowDebuggerController.setMinTouchTargetDp(42)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 1) {
            anyConstructed<TouchTargetOverlayView>().minTouchTargetDp = 42
        }

        // New activity while overlays are enabled starts with View.VISIBLE immediately before observer ticks
        val decorB = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activityB = createDecorActivity<TestActivityB>(decorB)
        callbacks.onActivityResumed(activityB)
        verify(exactly = 3) {
            anyConstructed<TouchTargetOverlayView>().visibility = View.VISIBLE
            anyConstructed<LayoutBoundsOverlayView>().visibility = View.VISIBLE
        }
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(decorB.addedViews.count { it is TouchTargetOverlayView }).isEqualTo(1)
        assertThat(decorB.addedViews.count { it is LayoutBoundsOverlayView }).isEqualTo(1)
    }

    @Test
    fun `onActivityCreated, onActivityPaused, onActivityStopped, and onActivityDestroyed manage session cleanup once`() {
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = Build.VERSION_CODES.TIRAMISU
        val decorView = FakeDecorView.createSpy().apply { attachedToWindow = false }
        val activity = createDecorActivity<TestActivityA>(decorView)
        val backDispatcher = mockk<OnBackInvokedDispatcher>(relaxed = true)
        every { activity.onBackInvokedDispatcher } returns backDispatcher

        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.onActivityCreated(activity, null)

        FlowDebuggerController.open()
        callbacks.onActivityResumed(activity)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 1) {
            backDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, any())
        }
        assertThat(decorView.activeAttachListeners).hasSize(1)

        // When window becomes attached on re-resume, clearPendingAttachListener detaches listener once
        decorView.attachedToWindow = true
        callbacks.onActivityResumed(activity)
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(decorView.activeAttachListeners).isEmpty()
        verify(exactly = 1) { decorView.removeOnAttachStateChangeListener(any()) }

        // Pause unregisters back callback once and does not re-detach already-cleared attach listener
        callbacks.onActivityPaused(activity)
        verify(exactly = 2) { backDispatcher.unregisterOnBackInvokedCallback(any()) }
        verify(exactly = 1) { decorView.removeOnAttachStateChangeListener(any()) }

        // Second pause must not double-unregister
        callbacks.onActivityPaused(activity)
        verify(exactly = 2) { backDispatcher.unregisterOnBackInvokedCallback(any()) }

        // Resume again, open, stop, and destroy -> cleanup runs once and marks session destroyed
        callbacks.onActivityResumed(activity)
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 3) {
            backDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, any())
        }
        callbacks.onActivityStopped(activity)
        callbacks.onActivityDestroyed(activity)
        verify(exactly = 3) { backDispatcher.unregisterOnBackInvokedCallback(any()) }

        // Post-destroy pause/stop/destroy are no-ops
        callbacks.onActivityPaused(activity)
        callbacks.onActivityStopped(activity)
        callbacks.onActivityDestroyed(activity)
        verify(exactly = 3) { backDispatcher.unregisterOnBackInvokedCallback(any()) }

        // cancelScopeForTesting runs session cleanups and cancels active coroutine jobs
        val decorC = FakeDecorView.createSpy().apply { attachedToWindow = false }
        val activityC = createDecorActivity<TestActivityB>(decorC)
        every { activityC.onBackInvokedDispatcher } returns backDispatcher
        callbacks.onActivityResumed(activityC)
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(decorC.activeAttachListeners).hasSize(1)
        val touchOverlayC = decorC.addedViews.filterIsInstance<TouchTargetOverlayView>().single()
        assertThat(touchOverlayC.minTouchTargetDp).isEqualTo(48)
        callbacks.cancelScopeForTesting()
        assertThat(decorC.activeAttachListeners).isEmpty()
        verify(exactly = 4) { backDispatcher.unregisterOnBackInvokedCallback(any()) }
        FlowDebuggerController.setMinTouchTargetDp(52)
        testDispatcher.scheduler.advanceUntilIdle()
        assertThat(touchOverlayC.minTouchTargetDp).isEqualTo(48)
    }

    @Test
    fun `default ComposeView creation configures elevation, tags, strategy, and handles attach listener and back errors`() {
        mockkConstructor(ComposeView::class)
        every { anyConstructed<ComposeView>().tag } returns null
        every { anyConstructed<ComposeView>().tag = any() } just Runs
        every { anyConstructed<ComposeView>().setTag(any(), any()) } just Runs
        every { anyConstructed<ComposeView>().elevation = any() } just Runs
        every { anyConstructed<ComposeView>().translationZ = any() } just Runs
        every { anyConstructed<ComposeView>().layoutParams = any() } just Runs
        every { anyConstructed<ComposeView>().setViewCompositionStrategy(any()) } just Runs
        every { anyConstructed<ComposeView>().setContent(any()) } just Runs

        val decorA = FakeDecorView.createSpy().apply { attachedToWindow = true }
        val activityA = createDecorActivity<TestActivityA>(decorA)
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }

        callbacks.onActivityResumed(activityA)
        verify(exactly = 1) {
            anyConstructed<ComposeView>().tag = "TAG_FLOW_DEBUGGER_COMPOSE_OVERLAY"
            anyConstructed<ComposeView>().elevation = 1000f
            anyConstructed<ComposeView>().translationZ = 1000f
            anyConstructed<ComposeView>().layoutParams = any()
            anyConstructed<ComposeView>().setViewCompositionStrategy(
                ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool
            )
            anyConstructed<ComposeView>().setContent(any())
        }

        // addOnAttachStateChangeListener throwing clears pendingAttachListener so retry succeeds
        val decorB = FakeDecorView.createSpy().apply {
            attachedToWindow = false
            addAttachListenerThrows = RuntimeException("attach failed")
        }
        val activityB = createDecorActivity<TestActivityB>(decorB)
        callbacks.onActivityResumed(activityB)
        assertThat(decorB.activeAttachListeners).isEmpty()

        decorB.addAttachListenerThrows = null
        callbacks.onActivityResumed(activityB)
        assertThat(decorB.activeAttachListeners).hasSize(1)

        // Api33BackCallbackHelper swallows non-fatal RuntimeExceptions on register and unregister
        FlowDebuggerLifecycleCallbacks.sdkIntOverride = Build.VERSION_CODES.TIRAMISU
        val failRegDispatcher = mockk<OnBackInvokedDispatcher>(relaxed = true)
        every { failRegDispatcher.registerOnBackInvokedCallback(any(), any()) } throws RuntimeException("reg fail")
        every { activityA.onBackInvokedDispatcher } returns failRegDispatcher
        callbacks.onActivityResumed(activityA)
        FlowDebuggerController.open()
        testDispatcher.scheduler.advanceUntilIdle()
        FlowDebuggerController.close()
        testDispatcher.scheduler.advanceUntilIdle()

        val failUnregDispatcher = mockk<OnBackInvokedDispatcher>(relaxed = true)
        every { failUnregDispatcher.unregisterOnBackInvokedCallback(any()) } throws RuntimeException("unreg fail")
        every { activityA.onBackInvokedDispatcher } returns failUnregDispatcher
        callbacks.onActivityResumed(activityA)
        FlowDebuggerController.open()
        testDispatcher.scheduler.advanceUntilIdle()
        FlowDebuggerController.close()
        testDispatcher.scheduler.advanceUntilIdle()
        verify(exactly = 1) { failUnregDispatcher.unregisterOnBackInvokedCallback(any()) }
    }

    @Test
    fun `device manifest auto-reload enforces release flags, auth token, app_id, canonical bounds, and size limits`() {
        val tempRoot = Files.createTempDirectory("fd_lifecycle_reload").toFile()
        val allowedDir = File(tempRoot, "allowed").apply { mkdirs() }
        val outsideDir = File(tempRoot, "outside").apply { mkdirs() }
        val callbacks = FlowDebuggerLifecycleCallbacks().also {
            it.ioDispatcher = testDispatcher
            currentCallbacks = it
        }

        fun createResumableActivity(pkgName: String?, flagsValue: Int?): Activity {
            val decor = FakeDecorView.createSpy().apply { attachedToWindow = true }
            return createDecorActivity<TestActivityA>(decor).apply {
                every { packageName } returns pkgName
                every { applicationInfo } returns flagsValue?.let { v -> ApplicationInfo().apply { flags = v } }
            }
        }

        try {
            val noIdJson = """{"flows":[{"id":"no_id_flow","name":"NoId","steps":[]}]}"""
            val matchingJson = """{"app_id":"com.example.lc","flows":[{"id":"matched_flow","name":"Matched","steps":[]}]}"""
            val wrongIdJson = """{"app_id":"com.other.app","flows":[{"id":"wrong_flow","name":"Wrong","steps":[]}]}"""

            FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = allowedDir
            val sharedDefault = File(allowedDir, "flows.json")
            FlowDebuggerBroadcastReceiver.defaultHotReloadPath = sharedDefault.absolutePath

            // 1. Non-debuggable release with !isEnabledInRelease or !allowExternalBroadcastsInRelease is blocked
            sharedDefault.writeText(matchingJson)
            sharedDefault.setLastModified(10_000L)
            FlowDebuggerController.setTargetAppId("com.example.lc")
            FlowDebugger.isEnabledInRelease = false
            FlowDebugger.allowExternalBroadcastsInRelease = false
            FlowDebugger.broadcastAuthToken = null
            callbacks.onActivityResumed(createResumableActivity("com.example.lc", 0))
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")

            FlowDebugger.isEnabledInRelease = true
            FlowDebugger.allowExternalBroadcastsInRelease = false
            callbacks.onActivityResumed(createResumableActivity("com.example.lc", 0))
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")

            // Missing applicationInfo defaults to non-debuggable and stays blocked
            callbacks.onActivityResumed(createResumableActivity("com.example.lc", null))
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")

            // 2. Any non-null broadcastAuthToken (non-blank or blank) blocks auto-reload in release & debuggable
            FlowDebugger.allowExternalBroadcastsInRelease = true
            for (token in listOf("secret-token", "   ", "")) {
                FlowDebugger.broadcastAuthToken = token
                callbacks.onActivityResumed(createResumableActivity("com.example.lc", 0))
                testDispatcher.scheduler.advanceUntilIdle()
                assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")

                callbacks.onActivityResumed(createResumableActivity("com.example.lc", ApplicationInfo.FLAG_DEBUGGABLE))
                testDispatcher.scheduler.advanceUntilIdle()
                assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")
            }

            // 3. Shared default flows.json without app_id is rejected even in debuggable; matching app_id is accepted
            FlowDebugger.broadcastAuthToken = null
            sharedDefault.writeText(noIdJson)
            sharedDefault.setLastModified(20_000L)
            callbacks.onActivityResumed(createResumableActivity("com.example.lc", ApplicationInfo.FLAG_DEBUGGABLE))
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")
            assertThat(FlowDebuggerLifecycleCallbacks.lastRejectedModifiedMs).isEqualTo(20_000L)

            sharedDefault.writeText(matchingJson)
            sharedDefault.setLastModified(30_000L)
            callbacks.onActivityResumed(createResumableActivity("com.example.lc", 0))
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("matched_flow")

            // 4. Package-specific file in release mode requires explicit matching app_id; in debuggable allows omitted app_id
            FlowDebuggerController.resetForTesting()
            FlowDebuggerLifecycleCallbacks.resetCompanionStateForTesting()
            FlowDebuggerController.setTargetAppId("com.example.lc")
            sharedDefault.delete()
            val pkgFile = File(allowedDir, "flows_com.example.lc.json")
            pkgFile.writeText(noIdJson)
            pkgFile.setLastModified(40_000L)
            callbacks.onActivityResumed(createResumableActivity("com.example.lc", 0))
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")
            assertThat(FlowDebuggerLifecycleCallbacks.lastRejectedModifiedMs).isEqualTo(40_000L)

            // Same timestamp is not re-attempted; newer timestamp in debuggable succeeds without app_id
            pkgFile.setLastModified(50_000L)
            callbacks.onActivityResumed(createResumableActivity("com.example.lc", ApplicationInfo.FLAG_DEBUGGABLE))
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("no_id_flow")

            // Package-specific file in release with matching app_id succeeds, wrong app_id rejected
            FlowDebuggerController.resetForTesting()
            FlowDebuggerLifecycleCallbacks.resetCompanionStateForTesting()
            FlowDebuggerController.setTargetAppId("com.example.lc")
            pkgFile.writeText(wrongIdJson)
            pkgFile.setLastModified(60_000L)
            callbacks.onActivityResumed(createResumableActivity("com.example.lc", 0))
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")

            pkgFile.writeText(matchingJson)
            pkgFile.setLastModified(70_000L)
            callbacks.onActivityResumed(createResumableActivity("com.example.lc", 0))
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("matched_flow")

            // 5. Size boundary: 1_048_577 bytes rejected, 1_048_576 bytes accepted
            FlowDebuggerController.resetForTesting()
            FlowDebuggerLifecycleCallbacks.resetCompanionStateForTesting()
            FlowDebuggerController.setTargetAppId("com.example.lc")
            pkgFile.writeBytes(ByteArray(1_048_577) { ' '.code.toByte() })
            pkgFile.setLastModified(80_000L)
            callbacks.onActivityResumed(createResumableActivity("com.example.lc", ApplicationInfo.FLAG_DEBUGGABLE))
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")

            val exactMaxPayload = """{"app_id":"com.example.lc","flows":[{"id":"exact_max_lc","name":"Max","steps":[]}]}"""
                .padEnd(1_048_576, ' ')
            pkgFile.writeText(exactMaxPayload)
            pkgFile.setLastModified(90_000L)
            callbacks.onActivityResumed(createResumableActivity("com.example.lc", ApplicationInfo.FLAG_DEBUGGABLE))
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("exact_max_lc")

            // 6. Symlink outside allowedHotReloadDirectory is blocked; symlink to shared flows.json enforces app_id
            FlowDebuggerController.resetForTesting()
            FlowDebuggerLifecycleCallbacks.resetCompanionStateForTesting()
            FlowDebuggerController.setTargetAppId("com.example.lc")
            pkgFile.delete()
            val outsideFile = File(outsideDir, "evil.json").apply {
                writeText("""{"app_id":"com.example.lc","flows":[{"id":"escaped_symlink","name":"Evil","steps":[]}]}""")
                setLastModified(100_000L)
            }
            Files.createSymbolicLink(pkgFile.toPath(), outsideFile.toPath())
            callbacks.onActivityResumed(createResumableActivity("com.example.lc", ApplicationInfo.FLAG_DEBUGGABLE))
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")

            pkgFile.delete()
            sharedDefault.writeText(noIdJson)
            sharedDefault.setLastModified(110_000L)
            Files.createSymbolicLink(pkgFile.toPath(), sharedDefault.toPath())
            callbacks.onActivityResumed(createResumableActivity("com.example.lc", ApplicationInfo.FLAG_DEBUGGABLE))
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("default_empty")
        } finally {
            FlowDebugger.resetForTesting()
            FlowDebuggerBroadcastReceiver.resetForTesting()
            FlowDebuggerLifecycleCallbacks.resetCompanionStateForTesting()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `checkAndApplyDeviceManifest dispatches manifest application through injected mainDispatcher`() {
        val tempRoot = Files.createTempDirectory("fd_main_disp_").toFile()
        val allowedDir = File(tempRoot, "allowed").apply { mkdirs() }
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.ioDispatcher = testDispatcher
        callbacks.mainDispatcher = testDispatcher
        val prevAllowedDir = FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory
        try {
            FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = allowedDir
            FlowDebuggerController.resetForTesting()
            FlowDebuggerLifecycleCallbacks.resetCompanionStateForTesting()
            FlowDebuggerController.setTargetAppId("com.example.maindisp")
            val pkgFile = File(allowedDir, "flows_com.example.maindisp.json").apply {
                writeText("""{"app_id":"com.example.maindisp","flows":[{"id":"main_disp_flow","name":"Main","steps":[]}]}""")
                setLastModified(50_000L)
            }
            assertThat(pkgFile.exists()).isTrue()

            val decor = FakeDecorView.createSpy().apply { attachedToWindow = true }
            val activity = createDecorActivity<TestActivityA>(decor).apply {
                every { packageName } returns "com.example.maindisp"
                every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
            }
            callbacks.onActivityResumed(activity)
            testDispatcher.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("main_disp_flow")
        } finally {
            callbacks.mainDispatcher = Dispatchers.Main
            FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = prevAllowedDir
            FlowDebugger.resetForTesting()
            FlowDebuggerBroadcastReceiver.resetForTesting()
            FlowDebuggerLifecycleCallbacks.resetCompanionStateForTesting()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `checkAndApplyDeviceManifest does not overwrite newer explicit reload when epoch advances mid-flight`() {
        val tempRoot = Files.createTempDirectory("fd_epoch_race_").toFile()
        val allowedDir = File(tempRoot, "allowed").apply { mkdirs() }
        val ioDisp = StandardTestDispatcher()
        val mainDisp = StandardTestDispatcher(ioDisp.scheduler)
        val callbacks = FlowDebuggerLifecycleCallbacks().also { currentCallbacks = it }
        callbacks.ioDispatcher = ioDisp
        callbacks.mainDispatcher = mainDisp
        val prevAllowedDir = FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory
        try {
            FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = allowedDir
            FlowDebuggerController.resetForTesting()
            FlowDebuggerLifecycleCallbacks.resetCompanionStateForTesting()
            FlowDebuggerController.setTargetAppId("com.example.epoch")
            File(allowedDir, "flows_com.example.epoch.json").apply {
                writeText("""{"app_id":"com.example.epoch","flows":[{"id":"stale_disk","name":"Stale","steps":[]}]}""")
                setLastModified(60_000L)
            }

            val decor = FakeDecorView.createSpy().apply { attachedToWindow = true }
            val activity = createDecorActivity<TestActivityA>(decor).apply {
                every { packageName } returns "com.example.epoch"
                every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
            }
            callbacks.onActivityResumed(activity)
            ioDisp.scheduler.runCurrent()

            assertThat(
                FlowDebuggerController.loadManifestJson(
                    """{"app_id":"com.example.epoch","flows":[{"id":"newer_inline","name":"Newer","steps":[]}]}""",
                    validateAppId = true
                )
            ).isTrue()
            FlowDebuggerController.recordInlineHotReload()

            ioDisp.scheduler.advanceUntilIdle()
            assertThat(FlowDebuggerController.activePreset.value.id).isEqualTo("newer_inline")
        } finally {
            callbacks.mainDispatcher = Dispatchers.Main
            FlowDebuggerBroadcastReceiver.allowedHotReloadDirectory = prevAllowedDir
            FlowDebugger.resetForTesting()
            FlowDebuggerBroadcastReceiver.resetForTesting()
            FlowDebuggerLifecycleCallbacks.resetCompanionStateForTesting()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `cancelForTesting dispatches UI cleanups on mainDispatcher even when invoked off main thread`() {
        val mainDisp = StandardTestDispatcher()
        val ioDisp = StandardTestDispatcher(mainDisp.scheduler)
        val callbacks = FlowDebuggerLifecycleCallbacks().apply {
            ioDispatcher = ioDisp
            mainDispatcher = mainDisp
        }.also { currentCallbacks = it }
        val capturedOwners = mutableListOf<Pair<View, LifecycleOwner?>>()
        mockkStatic("androidx.lifecycle.ViewTreeLifecycleOwner")
        try {
            every { any<View>().findViewTreeLifecycleOwner() } answers { callOriginal() }
            every { any<View>().setViewTreeLifecycleOwner(any()) } answers {
                capturedOwners.add(firstArg<View>() to secondArg())
                callOriginal()
            }
            val decor = FakeDecorView.createSpy().apply { attachedToWindow = true }
            val activity = createDecorActivity<TestActivityA>(decor)
            callbacks.onActivityResumed(activity)
            ioDisp.scheduler.runCurrent()

            val owner = capturedOwners.single().second!!
            assertThat(owner.lifecycle.currentState).isEqualTo(Lifecycle.State.RESUMED)

            val worker = Thread {
                callbacks.cancelForTesting()
            }
            worker.start()
            worker.join(3_000L)
            assertThat(worker.isAlive).isFalse()

            mainDisp.scheduler.advanceUntilIdle()
            assertThat(owner.lifecycle.currentState).isEqualTo(Lifecycle.State.DESTROYED)
        } finally {
            unmockkAll()
        }
    }
}
