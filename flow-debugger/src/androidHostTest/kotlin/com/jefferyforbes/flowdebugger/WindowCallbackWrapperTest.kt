package com.jefferyforbes.flowdebugger

import android.view.ActionMode
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.SearchEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.fixtures.FakeOpaqueWindowCallback
import com.jefferyforbes.flowdebugger.fixtures.FakeThirdPartyWindowCallback
import com.jefferyforbes.flowdebugger.ui.lifecycle.WindowCallbackWrapper
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.After
import org.junit.Before
import org.junit.Test

class WindowCallbackWrapperTest {

    internal data class ShortcutKeyCase(
        val label: String,
        val keyCode: Int,
        val isCtrlPressed: Boolean = false,
        val isMetaPressed: Boolean = false
    )

    internal data class ChainDepthCase(
        val outerWrappersCount: Int,
        val expectedFound: Boolean
    )

    internal class FakeWindowCallback : Window.Callback {
        var callCount: Int = 0
        var dispatchKeyEventCalls: Int = 0
        var lastKeyEvent: KeyEvent? = null
        var dispatchKeyEventResult: Boolean = false
        var booleanReturnValue: Boolean = true
        var lastFocusHasFocus: Boolean? = null
        var lastPointerCapture: Boolean? = null
        var lastShortcutDeviceId: Int? = null
        var panelViewResult: View? = null
        var actionModeResult: ActionMode? = null
        val invokedMethods = mutableListOf<String>()

        override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
            callCount++
            dispatchKeyEventCalls++
            lastKeyEvent = event
            invokedMethods.add("dispatchKeyEvent")
            return dispatchKeyEventResult
        }

        override fun dispatchKeyShortcutEvent(event: KeyEvent?): Boolean {
            callCount++
            invokedMethods.add("dispatchKeyShortcutEvent")
            return booleanReturnValue
        }

        override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
            callCount++
            invokedMethods.add("dispatchTouchEvent")
            return booleanReturnValue
        }

        override fun dispatchTrackballEvent(event: MotionEvent?): Boolean {
            callCount++
            invokedMethods.add("dispatchTrackballEvent")
            return booleanReturnValue
        }

        override fun dispatchGenericMotionEvent(event: MotionEvent?): Boolean {
            callCount++
            invokedMethods.add("dispatchGenericMotionEvent")
            return booleanReturnValue
        }

        override fun dispatchPopulateAccessibilityEvent(event: AccessibilityEvent?): Boolean {
            callCount++
            invokedMethods.add("dispatchPopulateAccessibilityEvent")
            return booleanReturnValue
        }

        override fun onCreatePanelView(featureId: Int): View? {
            callCount++
            invokedMethods.add("onCreatePanelView:$featureId")
            return panelViewResult
        }

        override fun onCreatePanelMenu(featureId: Int, menu: Menu): Boolean {
            callCount++
            invokedMethods.add("onCreatePanelMenu:$featureId")
            return booleanReturnValue
        }

        override fun onPreparePanel(featureId: Int, view: View?, menu: Menu): Boolean {
            callCount++
            invokedMethods.add("onPreparePanel:$featureId")
            return booleanReturnValue
        }

        override fun onMenuOpened(featureId: Int, menu: Menu): Boolean {
            callCount++
            invokedMethods.add("onMenuOpened:$featureId")
            return booleanReturnValue
        }

        override fun onMenuItemSelected(featureId: Int, item: MenuItem): Boolean {
            callCount++
            invokedMethods.add("onMenuItemSelected:$featureId")
            return booleanReturnValue
        }

        override fun onWindowAttributesChanged(attrs: WindowManager.LayoutParams?) {
            callCount++
            invokedMethods.add("onWindowAttributesChanged")
        }

        override fun onContentChanged() {
            callCount++
            invokedMethods.add("onContentChanged")
        }

        override fun onWindowFocusChanged(hasFocus: Boolean) {
            callCount++
            lastFocusHasFocus = hasFocus
            invokedMethods.add("onWindowFocusChanged:$hasFocus")
        }

        override fun onAttachedToWindow() {
            callCount++
            invokedMethods.add("onAttachedToWindow")
        }

        override fun onDetachedFromWindow() {
            callCount++
            invokedMethods.add("onDetachedFromWindow")
        }

        override fun onPanelClosed(featureId: Int, menu: Menu) {
            callCount++
            invokedMethods.add("onPanelClosed:$featureId")
        }

        override fun onSearchRequested(): Boolean {
            callCount++
            invokedMethods.add("onSearchRequested")
            return booleanReturnValue
        }

        override fun onSearchRequested(searchEvent: SearchEvent?): Boolean {
            callCount++
            invokedMethods.add("onSearchRequestedEvent")
            return booleanReturnValue
        }

        override fun onWindowStartingActionMode(callback: ActionMode.Callback?): ActionMode? {
            callCount++
            invokedMethods.add("onWindowStartingActionMode")
            return actionModeResult
        }

        override fun onWindowStartingActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? {
            callCount++
            invokedMethods.add("onWindowStartingActionMode:$type")
            return actionModeResult
        }

        override fun onActionModeStarted(mode: ActionMode?) {
            callCount++
            invokedMethods.add("onActionModeStarted")
        }

        override fun onActionModeFinished(mode: ActionMode?) {
            callCount++
            invokedMethods.add("onActionModeFinished")
        }

        override fun onPointerCaptureChanged(hasCapture: Boolean) {
            callCount++
            lastPointerCapture = hasCapture
            invokedMethods.add("onPointerCaptureChanged:$hasCapture")
        }

        override fun onProvideKeyboardShortcuts(
            data: MutableList<KeyboardShortcutGroup>?,
            menu: Menu?,
            deviceId: Int
        ) {
            callCount++
            lastShortcutDeviceId = deviceId
            invokedMethods.add("onProvideKeyboardShortcuts:$deviceId")
        }
    }

    internal class FakeCyclicWindowCallback : Window.Callback by FakeWindowCallback() {
        var next: Window.Callback? = null
        fun getWrapped(): Window.Callback? = next
    }

    internal class FakeThrowingWrappedCallback(
        private val failure: Throwable = IllegalStateException("broken decorator")
    ) : Window.Callback by FakeWindowCallback() {
        fun getWrapped(): Window.Callback? = throw failure
    }

    private lateinit var wrapped: FakeWindowCallback
    private lateinit var wrapper: WindowCallbackWrapper

    @Before
    fun setUp() {
        FlowDebuggerController.resetForTesting()
        wrapped = FakeWindowCallback()
        wrapper = WindowCallbackWrapper(wrapped)
    }

    @After
    fun tearDown() {
        FlowDebuggerController.resetForTesting()
    }

    private fun createKeyEvent(
        action: Int,
        keyCode: Int,
        repeatCount: Int = 0,
        isCtrlPressed: Boolean = false,
        isMetaPressed: Boolean = false,
        isCanceled: Boolean = false
    ): KeyEvent {
        return mockk<KeyEvent>().also { event ->
            every { event.action } returns action
            every { event.keyCode } returns keyCode
            every { event.repeatCount } returns repeatCount
            every { event.isCtrlPressed } returns isCtrlPressed
            every { event.isMetaPressed } returns isMetaPressed
            every { event.isCanceled } returns isCanceled
        }
    }

    @Test
    fun `all delegating Window Callback methods forward arguments and preserve return values`() {
        // Arrange
        val keyEvent = createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)
        val motionEvent = mockk<MotionEvent>()
        val accessEvent = mockk<AccessibilityEvent>()
        val panelView = mockk<View>()
        val menu = mockk<Menu>()
        val menuItem = mockk<MenuItem>()
        val layoutParams = WindowManager.LayoutParams()
        val searchEvent = mockk<SearchEvent>()
        val actionModeCallback = mockk<ActionMode.Callback>()
        val actionMode = mockk<ActionMode>()
        val shortcutGroups = mutableListOf<KeyboardShortcutGroup>()
        wrapped.booleanReturnValue = true
        wrapped.panelViewResult = panelView
        wrapped.actionModeResult = actionMode

        // Act & Assert
        assertThat(wrapper.dispatchKeyShortcutEvent(keyEvent)).isTrue()
        assertThat(wrapper.dispatchTouchEvent(motionEvent)).isTrue()
        assertThat(wrapper.dispatchTrackballEvent(motionEvent)).isTrue()
        assertThat(wrapper.dispatchGenericMotionEvent(motionEvent)).isTrue()
        assertThat(wrapper.dispatchPopulateAccessibilityEvent(accessEvent)).isTrue()
        assertThat(wrapper.onCreatePanelView(1)).isSameAs(panelView)
        assertThat(wrapper.onCreatePanelMenu(2, menu)).isTrue()
        assertThat(wrapper.onPreparePanel(3, panelView, menu)).isTrue()
        assertThat(wrapper.onMenuOpened(4, menu)).isTrue()
        assertThat(wrapper.onMenuItemSelected(5, menuItem)).isTrue()
        wrapper.onWindowAttributesChanged(layoutParams)
        wrapper.onContentChanged()
        wrapper.onAttachedToWindow()
        wrapper.onDetachedFromWindow()
        wrapper.onPanelClosed(6, menu)
        assertThat(wrapper.onSearchRequested()).isTrue()
        assertThat(wrapper.onSearchRequested(searchEvent)).isTrue()
        assertThat(wrapper.onWindowStartingActionMode(actionModeCallback)).isSameAs(actionMode)
        assertThat(wrapper.onWindowStartingActionMode(actionModeCallback, 7)).isSameAs(actionMode)
        wrapper.onActionModeStarted(actionMode)
        wrapper.onActionModeFinished(actionMode)
        wrapper.onPointerCaptureChanged(true)
        wrapper.onPointerCaptureChanged(false)
        wrapper.onProvideKeyboardShortcuts(shortcutGroups, menu, 42)

        assertThat(wrapped.callCount).isEqualTo(24)
        assertThat(wrapped.lastPointerCapture).isFalse()
        assertThat(wrapped.lastShortcutDeviceId).isEqualTo(42)
        assertThat(wrapped.invokedMethods).containsExactly(
            "dispatchKeyShortcutEvent",
            "dispatchTouchEvent",
            "dispatchTrackballEvent",
            "dispatchGenericMotionEvent",
            "dispatchPopulateAccessibilityEvent",
            "onCreatePanelView:1",
            "onCreatePanelMenu:2",
            "onPreparePanel:3",
            "onMenuOpened:4",
            "onMenuItemSelected:5",
            "onWindowAttributesChanged",
            "onContentChanged",
            "onAttachedToWindow",
            "onDetachedFromWindow",
            "onPanelClosed:6",
            "onSearchRequested",
            "onSearchRequestedEvent",
            "onWindowStartingActionMode",
            "onWindowStartingActionMode:7",
            "onActionModeStarted",
            "onActionModeFinished",
            "onPointerCaptureChanged:true",
            "onPointerCaptureChanged:false",
            "onProvideKeyboardShortcuts:42"
        )

        wrapped.booleanReturnValue = false
        assertThat(wrapper.dispatchKeyShortcutEvent(keyEvent)).isFalse()
        assertThat(wrapper.dispatchTouchEvent(motionEvent)).isFalse()
        assertThat(wrapper.dispatchTrackballEvent(motionEvent)).isFalse()
        assertThat(wrapper.dispatchGenericMotionEvent(motionEvent)).isFalse()
        assertThat(wrapper.dispatchPopulateAccessibilityEvent(accessEvent)).isFalse()
        assertThat(wrapper.onCreatePanelMenu(2, menu)).isFalse()
        assertThat(wrapper.onPreparePanel(3, panelView, menu)).isFalse()
        assertThat(wrapper.onMenuOpened(4, menu)).isFalse()
        assertThat(wrapper.onMenuItemSelected(5, menuItem)).isFalse()
        assertThat(wrapper.onSearchRequested()).isFalse()
        assertThat(wrapper.onSearchRequested(searchEvent)).isFalse()
    }

    @Test
    fun `null key event delegates directly to wrapped and preserves return value`() {
        // Arrange
        wrapped.dispatchKeyEventResult = true

        // Act
        val handledTrue = wrapper.dispatchKeyEvent(null)
        wrapped.dispatchKeyEventResult = false
        val handledFalse = wrapper.dispatchKeyEvent(null)

        // Assert
        assertThat(handledTrue).isTrue()
        assertThat(handledFalse).isFalse()
        assertThat(wrapped.dispatchKeyEventCalls).isEqualTo(2)
        assertThat(wrapped.lastKeyEvent).isNull()
    }

    @Test
    fun `back and escape dismiss drawer when open and consume matching ACTION_UP`() {
        val dismissKeys = listOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE)
        for (keyCode in dismissKeys) {
            // Arrange
            FlowDebuggerController.open()
            assertThat(FlowDebuggerController.isOpen.value).isTrue()
            val downEvent = createKeyEvent(KeyEvent.ACTION_DOWN, keyCode, repeatCount = 0)
            val upEvent = createKeyEvent(KeyEvent.ACTION_UP, keyCode)

            // Act
            val handledDown = wrapper.dispatchKeyEvent(downEvent)
            val handledUp = wrapper.dispatchKeyEvent(upEvent)

            // Assert
            assertThat(handledDown).isTrue()
            assertThat(handledUp).isTrue()
            assertThat(FlowDebuggerController.isOpen.value).isFalse()
            assertThat(wrapped.dispatchKeyEventCalls).isZero()
        }
    }

    @Test
    fun `back and escape delegate to wrapped when drawer is closed`() {
        // Arrange
        assertThat(FlowDebuggerController.isOpen.value).isFalse()
        wrapped.dispatchKeyEventResult = true
        val backDown = createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, repeatCount = 0)
        val escDown = createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, repeatCount = 0)

        // Act
        val backHandled = wrapper.dispatchKeyEvent(backDown)
        wrapped.dispatchKeyEventResult = false
        val escHandled = wrapper.dispatchKeyEvent(escDown)

        // Assert
        assertThat(backHandled).isTrue()
        assertThat(escHandled).isFalse()
        assertThat(wrapped.dispatchKeyEventCalls).isEqualTo(2)
    }

    @Test
    fun `all configured shortcut keys toggle drawer and consume ACTION_UP`() {
        val shortcutCases = listOf(
            ShortcutKeyCase("MENU", KeyEvent.KEYCODE_MENU),
            ShortcutKeyCase("F12", KeyEvent.KEYCODE_F12),
            ShortcutKeyCase("F2", KeyEvent.KEYCODE_F2),
            ShortcutKeyCase("Ctrl+D", KeyEvent.KEYCODE_D, isCtrlPressed = true),
            ShortcutKeyCase("Ctrl+M", KeyEvent.KEYCODE_M, isCtrlPressed = true),
            ShortcutKeyCase("Meta+D", KeyEvent.KEYCODE_D, isMetaPressed = true),
            ShortcutKeyCase("Meta+M", KeyEvent.KEYCODE_M, isMetaPressed = true)
        )

        for (case in shortcutCases) {
            // Arrange
            FlowDebuggerController.resetForTesting()
            assertThat(FlowDebuggerController.isOpen.value).isFalse()
            val downEvent = createKeyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = case.keyCode,
                repeatCount = 0,
                isCtrlPressed = case.isCtrlPressed,
                isMetaPressed = case.isMetaPressed
            )
            val upEvent = createKeyEvent(
                action = KeyEvent.ACTION_UP,
                keyCode = case.keyCode,
                isCtrlPressed = case.isCtrlPressed,
                isMetaPressed = case.isMetaPressed
            )

            // Act
            val handledDown = wrapper.dispatchKeyEvent(downEvent)
            val isOpenAfterDown = FlowDebuggerController.isOpen.value
            val handledUp = wrapper.dispatchKeyEvent(upEvent)

            // Assert
            assertThat(handledDown).withFailMessage("Case %s down", case.label).isTrue()
            assertThat(isOpenAfterDown).withFailMessage("Case %s open", case.label).isTrue()
            assertThat(handledUp).withFailMessage("Case %s up", case.label).isTrue()
            assertThat(wrapped.dispatchKeyEventCalls).isZero()
        }
    }

    @Test
    fun `unhandled keys and unmodified D or M and non-shortcut actions delegate to wrapped`() {
        // Arrange
        val nonShortcutEvents = listOf(
            createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, isCtrlPressed = true),
            createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_D, isCtrlPressed = false, isMetaPressed = false),
            createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_M, isCtrlPressed = false, isMetaPressed = false),
            createKeyEvent(99, KeyEvent.KEYCODE_MENU),
            createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU, repeatCount = 1)
        )
        wrapped.dispatchKeyEventResult = true

        // Act
        val results = nonShortcutEvents.map { wrapper.dispatchKeyEvent(it) }

        // Assert
        assertThat(results).containsExactly(true, true, true, true, true)
        assertThat(FlowDebuggerController.isOpen.value).isFalse()
        assertThat(wrapped.dispatchKeyEventCalls).isEqualTo(nonShortcutEvents.size)

        // Also verify false return propagation
        wrapped.dispatchKeyEventResult = false
        assertThat(wrapper.dispatchKeyEvent(nonShortcutEvents.first())).isFalse()
    }

    @Test
    fun `repeated key down after initial press consumes without double toggle or dismiss`() {
        // Arrange
        FlowDebuggerController.open()
        val escDown0 = createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, repeatCount = 0)
        val escDown1 = createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, repeatCount = 1)
        val escUp = createKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE)

        // Act & Assert dismiss repeat
        assertThat(wrapper.dispatchKeyEvent(escDown0)).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isFalse()
        assertThat(wrapper.dispatchKeyEvent(escDown1)).isTrue()
        assertThat(wrapper.dispatchKeyEvent(escUp)).isTrue()
        assertThat(wrapped.dispatchKeyEventCalls).isZero()

        // Act & Assert shortcut repeat
        val menuDown0 = createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU, repeatCount = 0)
        val menuDown1 = createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU, repeatCount = 1)
        val menuUp = createKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU)
        assertThat(wrapper.dispatchKeyEvent(menuDown0)).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()
        assertThat(wrapper.dispatchKeyEvent(menuDown1)).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()
        assertThat(wrapper.dispatchKeyEvent(menuUp)).isTrue()
        assertThat(wrapped.dispatchKeyEventCalls).isZero()
    }

    @Test
    fun `onWindowFocusChanged and canceled ACTION_UP manage consumed key state accurately`() {
        // Arrange
        val menuDown = createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU, repeatCount = 0)
        val menuUp = createKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU, isCanceled = false)
        wrapped.dispatchKeyEventResult = false

        // Act 1: focus retained (hasFocus = true) preserves consumed flag
        assertThat(wrapper.dispatchKeyEvent(menuDown)).isTrue()
        wrapper.onWindowFocusChanged(true)
        assertThat(wrapped.lastFocusHasFocus).isTrue()
        assertThat(wrapper.dispatchKeyEvent(menuUp)).isTrue()
        assertThat(wrapped.dispatchKeyEventCalls).isZero()

        // Act 2: focus lost (hasFocus = false) clears consumed flag
        assertThat(wrapper.dispatchKeyEvent(menuDown)).isTrue()
        wrapper.onWindowFocusChanged(false)
        assertThat(wrapped.lastFocusHasFocus).isFalse()
        assertThat(wrapper.dispatchKeyEvent(menuUp)).isFalse()
        assertThat(wrapped.dispatchKeyEventCalls).isEqualTo(1)

        // Act 3: canceled ACTION_UP clears consumed flag
        assertThat(wrapper.dispatchKeyEvent(menuDown)).isTrue()
        val canceledUp = createKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU, isCanceled = true)
        assertThat(wrapper.dispatchKeyEvent(canceledUp)).isFalse()
        assertThat(wrapper.dispatchKeyEvent(menuUp)).isFalse()
        assertThat(wrapped.dispatchKeyEventCalls).isEqualTo(3)
    }

    @Test
    fun `safeRepeatCount and safeIsCanceled recover gracefully when KeyEvent getters throw`() {
        // Arrange
        val brokenDown = mockk<KeyEvent>()
        every { brokenDown.action } returns KeyEvent.ACTION_DOWN
        every { brokenDown.keyCode } returns KeyEvent.KEYCODE_MENU
        every { brokenDown.repeatCount } throws IllegalStateException("uninitialized repeatCount")

        val brokenUp = mockk<KeyEvent>()
        every { brokenUp.action } returns KeyEvent.ACTION_UP
        every { brokenUp.keyCode } returns KeyEvent.KEYCODE_MENU
        every { brokenUp.isCanceled } throws IllegalStateException("uninitialized isCanceled")

        // Act
        val handledDown = wrapper.dispatchKeyEvent(brokenDown)
        val handledUp = wrapper.dispatchKeyEvent(brokenUp)

        // Assert — fallback repeatCount=0 toggles drawer and fallback isCanceled=false consumes UP
        assertThat(handledDown).isTrue()
        assertThat(handledUp).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()
        assertThat(wrapped.dispatchKeyEventCalls).isZero()
    }

    @Test
    fun `detached wrapper passes all shortcut and dismiss keys directly to wrapped without side effects`() {
        // Arrange
        FlowDebuggerController.open()
        val pendingMenuDown = createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU, repeatCount = 0)
        assertThat(wrapper.dispatchKeyEvent(pendingMenuDown)).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        wrapper.isDetached = true
        FlowDebuggerController.open()
        wrapped.dispatchKeyEventResult = true
        val eventsWhileDetached = listOf(
            createKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU),
            createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, repeatCount = 0),
            createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, repeatCount = 0),
            createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F12, repeatCount = 0),
            createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_M, isCtrlPressed = true)
        )

        // Act
        val results = eventsWhileDetached.map { wrapper.dispatchKeyEvent(it) }

        // Assert — drawer stays open and every key reached wrapped untouched
        assertThat(results).containsOnly(true)
        assertThat(FlowDebuggerController.isOpen.value).isTrue()
        assertThat(wrapped.dispatchKeyEventCalls).isEqualTo(eventsWhileDetached.size)

        // Also verify false return propagation and consumed-flag reset in dispatchKeyEvent while detached
        wrapped.dispatchKeyEventResult = false
        assertThat(wrapper.dispatchKeyEvent(createKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU))).isFalse()
        wrapper.isDetached = false
        val orphanUpAfterDispatch = createKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU)
        assertThat(wrapper.dispatchKeyEvent(orphanUpAfterDispatch)).isFalse()
        assertThat(wrapped.dispatchKeyEventCalls).isEqualTo(eventsWhileDetached.size + 2)

        // Focus change while detached also clears any prior consumed flag even when hasFocus=true
        assertThat(wrapper.dispatchKeyEvent(pendingMenuDown)).isTrue()
        wrapper.isDetached = true
        wrapper.onWindowFocusChanged(true)
        wrapper.isDetached = false
        wrapped.dispatchKeyEventResult = false
        val orphanUp = createKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU)
        assertThat(wrapper.dispatchKeyEvent(orphanUp)).isFalse()
        assertThat(wrapped.dispatchKeyEventCalls).isEqualTo(eventsWhileDetached.size + 3)
    }

    @Test
    fun `chain inspection enforces MAX_WRAPPER_CHAIN_DEPTH and skips opaque decorators`() {
        val depthCases = listOf(
            ChainDepthCase(outerWrappersCount = 0, expectedFound = true),
            ChainDepthCase(outerWrappersCount = 1, expectedFound = true),
            ChainDepthCase(outerWrappersCount = 14, expectedFound = true),
            ChainDepthCase(outerWrappersCount = 15, expectedFound = true),
            ChainDepthCase(outerWrappersCount = 16, expectedFound = false)
        )

        for (case in depthCases) {
            // Arrange
            var head: Window.Callback = wrapper
            repeat(case.outerWrappersCount) {
                head = FakeThirdPartyWindowCallback(head)
            }

            // Act
            val found = WindowCallbackWrapper.isWrapperInChain(head, wrapper)
            val hasActive = WindowCallbackWrapper.hasActiveWrapperInChain(head)

            // Assert
            assertThat(found)
                .withFailMessage("Depth %d should return %s", case.outerWrappersCount, case.expectedFound)
                .isEqualTo(case.expectedFound)
            assertThat(hasActive).isEqualTo(case.expectedFound)
        }

        // Null, plain, and opaque wrappers return false
        assertThat(WindowCallbackWrapper.isWrapperInChain(null, wrapper)).isFalse()
        assertThat(WindowCallbackWrapper.hasActiveWrapperInChain(null)).isFalse()
        assertThat(WindowCallbackWrapper.isWrapperInChain(wrapped, wrapper)).isFalse()
        assertThat(WindowCallbackWrapper.hasActiveWrapperInChain(wrapped)).isFalse()
        val opaque = FakeOpaqueWindowCallback(wrapper)
        assertThat(WindowCallbackWrapper.isWrapperInChain(opaque, wrapper)).isFalse()
        assertThat(WindowCallbackWrapper.hasActiveWrapperInChain(opaque)).isFalse()
        assertThat(WindowCallbackWrapper.isWrapperInChain(FakeThrowingWrappedCallback(), wrapper)).isFalse()
    }

    @Test
    fun `chain inspection handles cycles and detachAllInChain detaches active wrappers safely`() {
        // Arrange — 2-node cycle A -> B -> A and active-behind-detached chain
        val nodeA = FakeCyclicWindowCallback()
        val nodeB = FakeCyclicWindowCallback()
        nodeA.next = nodeB
        nodeB.next = nodeA

        val innerWrapper = WindowCallbackWrapper(wrapped)
        val middleThirdParty = FakeThirdPartyWindowCallback(innerWrapper)
        val outerWrapper = WindowCallbackWrapper(middleThirdParty)
        outerWrapper.isDetached = true

        // Act
        val cycleFoundMissing = WindowCallbackWrapper.isWrapperInChain(nodeA, wrapper)
        val hasActiveBehindDetached = WindowCallbackWrapper.hasActiveWrapperInChain(outerWrapper)
        WindowCallbackWrapper.detachAllInChain(outerWrapper)
        WindowCallbackWrapper.detachAllInChain(nodeA)
        WindowCallbackWrapper.detachAllInChain(null)

        // Assert
        assertThat(cycleFoundMissing).isFalse()
        assertThat(hasActiveBehindDetached).isTrue()
        assertThat(innerWrapper.isDetached).isTrue()
        assertThat(WindowCallbackWrapper.hasActiveWrapperInChain(outerWrapper)).isFalse()
    }

    @Test
    fun `chain inspection recovers from invalid decorator and rethrows CancellationException and VirtualMachineError`() {
        // Arrange
        val invalidDecorator = FakeThrowingWrappedCallback(IllegalStateException("invalid decorator"))
        val cancelCallback = FakeThrowingWrappedCallback(CancellationException("cancelled"))
        val oomCallback = FakeThrowingWrappedCallback(OutOfMemoryError("oom"))

        // Act & Assert
        assertThat(WindowCallbackWrapper.isWrapperInChain(invalidDecorator, wrapper)).isFalse()
        assertThat(wrapped.callCount == 0).isTrue()
        assertThatThrownBy { WindowCallbackWrapper.isWrapperInChain(cancelCallback, wrapper) }
            .isInstanceOf(CancellationException::class.java)
        assertThatThrownBy { WindowCallbackWrapper.isWrapperInChain(oomCallback, wrapper) }
            .isInstanceOf(OutOfMemoryError::class.java)
    }

    @Test
    fun `shortcut ACTION_UP is still consumed when Ctrl or Meta modifier is released before letter key`() {
        val keyDown = mockk<KeyEvent>(relaxed = true).apply {
            every { action } returns KeyEvent.ACTION_DOWN
            every { keyCode } returns KeyEvent.KEYCODE_D
            every { isCtrlPressed } returns true
            every { isMetaPressed } returns false
            every { repeatCount } returns 0
        }
        val keyUpModifierReleased = mockk<KeyEvent>(relaxed = true).apply {
            every { action } returns KeyEvent.ACTION_UP
            every { keyCode } returns KeyEvent.KEYCODE_D
            every { isCtrlPressed } returns false
            every { isMetaPressed } returns false
        }

        assertThat(wrapper.dispatchKeyEvent(keyDown)).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()
        assertThat(wrapper.dispatchKeyEvent(keyUpModifierReleased)).isTrue()
        assertThat(wrapped.callCount).isEqualTo(0)
    }
}
