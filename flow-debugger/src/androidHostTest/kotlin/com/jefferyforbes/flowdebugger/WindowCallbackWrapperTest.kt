package com.jefferyforbes.flowdebugger

import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.Window
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.ui.lifecycle.WindowCallbackWrapper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test

class WindowCallbackWrapperTest {

    private val wrapped = mockk<Window.Callback>(relaxed = true)
    private val wrapper = WindowCallbackWrapper(wrapped)

    @Before
    fun setUp() {
        FlowDebuggerController.resetForTesting()
    }

    @After
    fun tearDown() {
        FlowDebuggerController.resetForTesting()
    }

    @Test
    fun `onPointerCaptureChanged delegates to wrapped`() {
        wrapper.onPointerCaptureChanged(true)
        verify(exactly = 1) { wrapped.onPointerCaptureChanged(true) }

        wrapper.onPointerCaptureChanged(false)
        verify(exactly = 1) { wrapped.onPointerCaptureChanged(false) }
    }

    @Test
    fun `onProvideKeyboardShortcuts delegates to wrapped`() {
        val groups = mutableListOf<KeyboardShortcutGroup>()
        val menu = mockk<Menu>()

        wrapper.onProvideKeyboardShortcuts(groups, menu, 42)
        verify(exactly = 1) { wrapped.onProvideKeyboardShortcuts(groups, menu, 42) }
    }

    @Test
    fun `back press closes drawer when open and consumes ACTION_UP`() {
        FlowDebuggerController.open()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()

        val backDown = mockk<KeyEvent>()
        every { backDown.action } returns KeyEvent.ACTION_DOWN
        every { backDown.keyCode } returns KeyEvent.KEYCODE_BACK

        val handledDown = wrapper.dispatchKeyEvent(backDown)
        assertThat(handledDown).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        val backUp = mockk<KeyEvent>()
        every { backUp.action } returns KeyEvent.ACTION_UP
        every { backUp.keyCode } returns KeyEvent.KEYCODE_BACK

        val handledUp = wrapper.dispatchKeyEvent(backUp)
        assertThat(handledUp).isTrue()
        verify(exactly = 0) { wrapped.dispatchKeyEvent(any()) }
    }

    @Test
    fun `escape press closes drawer when open and consumes ACTION_UP`() {
        FlowDebuggerController.open()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()

        val escDown = mockk<KeyEvent>()
        every { escDown.action } returns KeyEvent.ACTION_DOWN
        every { escDown.keyCode } returns KeyEvent.KEYCODE_ESCAPE

        val handledDown = wrapper.dispatchKeyEvent(escDown)
        assertThat(handledDown).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        val escUp = mockk<KeyEvent>()
        every { escUp.action } returns KeyEvent.ACTION_UP
        every { escUp.keyCode } returns KeyEvent.KEYCODE_ESCAPE

        val handledUp = wrapper.dispatchKeyEvent(escUp)
        assertThat(handledUp).isTrue()
        verify(exactly = 0) { wrapped.dispatchKeyEvent(any()) }
    }

    @Test
    fun `menu shortcut toggles drawer and consumes ACTION_UP`() {
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        val menuDown = mockk<KeyEvent>()
        every { menuDown.action } returns KeyEvent.ACTION_DOWN
        every { menuDown.keyCode } returns KeyEvent.KEYCODE_MENU

        val handledDown = wrapper.dispatchKeyEvent(menuDown)
        assertThat(handledDown).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()

        val menuUp = mockk<KeyEvent>()
        every { menuUp.action } returns KeyEvent.ACTION_UP
        every { menuUp.keyCode } returns KeyEvent.KEYCODE_MENU

        val handledUp = wrapper.dispatchKeyEvent(menuUp)
        assertThat(handledUp).isTrue()
        verify(exactly = 0) { wrapped.dispatchKeyEvent(any()) }
    }

    @Test
    fun `unhandled key event delegates to wrapped`() {
        val event = mockk<KeyEvent>()
        every { event.action } returns KeyEvent.ACTION_DOWN
        every { event.keyCode } returns KeyEvent.KEYCODE_A
        every { event.isCtrlPressed } returns false
        every { event.isMetaPressed } returns false

        wrapper.dispatchKeyEvent(event)

        verify(exactly = 1) { wrapped.dispatchKeyEvent(event) }
    }

    @Test
    fun `repeated key events while consuming are consumed without double trigger`() {
        FlowDebuggerController.open()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()

        val escDown1 = mockk<KeyEvent>()
        every { escDown1.action } returns KeyEvent.ACTION_DOWN
        every { escDown1.keyCode } returns KeyEvent.KEYCODE_ESCAPE
        every { escDown1.repeatCount } returns 0

        assertThat(wrapper.dispatchKeyEvent(escDown1)).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        val escDown2 = mockk<KeyEvent>()
        every { escDown2.action } returns KeyEvent.ACTION_DOWN
        every { escDown2.keyCode } returns KeyEvent.KEYCODE_ESCAPE
        every { escDown2.repeatCount } returns 1

        assertThat(wrapper.dispatchKeyEvent(escDown2)).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        val escUp = mockk<KeyEvent>()
        every { escUp.action } returns KeyEvent.ACTION_UP
        every { escUp.keyCode } returns KeyEvent.KEYCODE_ESCAPE

        assertThat(wrapper.dispatchKeyEvent(escUp)).isTrue()
        verify(exactly = 0) { wrapped.dispatchKeyEvent(any()) }
    }

    @Test
    fun `ctrl m shortcut toggles drawer and consumes ACTION_UP`() {
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        val ctrlMDown = mockk<KeyEvent>()
        every { ctrlMDown.action } returns KeyEvent.ACTION_DOWN
        every { ctrlMDown.keyCode } returns KeyEvent.KEYCODE_M
        every { ctrlMDown.isCtrlPressed } returns true
        every { ctrlMDown.isMetaPressed } returns false
        every { ctrlMDown.repeatCount } returns 0

        val handledDown = wrapper.dispatchKeyEvent(ctrlMDown)
        assertThat(handledDown).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()

        val ctrlMUp = mockk<KeyEvent>()
        every { ctrlMUp.action } returns KeyEvent.ACTION_UP
        every { ctrlMUp.keyCode } returns KeyEvent.KEYCODE_M
        every { ctrlMUp.isCtrlPressed } returns true
        every { ctrlMUp.isMetaPressed } returns false

        val handledUp = wrapper.dispatchKeyEvent(ctrlMUp)
        assertThat(handledUp).isTrue()
        verify(exactly = 0) { wrapped.dispatchKeyEvent(any()) }
    }

    @Test
    fun `meta m shortcut toggles drawer and consumes ACTION_UP`() {
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        val metaMDown = mockk<KeyEvent>()
        every { metaMDown.action } returns KeyEvent.ACTION_DOWN
        every { metaMDown.keyCode } returns KeyEvent.KEYCODE_M
        every { metaMDown.isCtrlPressed } returns false
        every { metaMDown.isMetaPressed } returns true
        every { metaMDown.repeatCount } returns 0

        val handledDown = wrapper.dispatchKeyEvent(metaMDown)
        assertThat(handledDown).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()

        val metaMUp = mockk<KeyEvent>()
        every { metaMUp.action } returns KeyEvent.ACTION_UP
        every { metaMUp.keyCode } returns KeyEvent.KEYCODE_M
        every { metaMUp.isCtrlPressed } returns false
        every { metaMUp.isMetaPressed } returns true

        val handledUp = wrapper.dispatchKeyEvent(metaMUp)
        assertThat(handledUp).isTrue()
        verify(exactly = 0) { wrapped.dispatchKeyEvent(any()) }
    }

    @Test
    fun `onWindowFocusChanged false and canceled ACTION_UP reset consumed key flags`() {
        val menuDown = mockk<KeyEvent>()
        every { menuDown.action } returns KeyEvent.ACTION_DOWN
        every { menuDown.keyCode } returns KeyEvent.KEYCODE_MENU
        every { menuDown.repeatCount } returns 0

        assertThat(wrapper.dispatchKeyEvent(menuDown)).isTrue()

        // Losing focus resets the consumed flag so a subsequent orphan ACTION_UP delegates to wrapped
        wrapper.onWindowFocusChanged(false)

        val menuUp = mockk<KeyEvent>()
        every { menuUp.action } returns KeyEvent.ACTION_UP
        every { menuUp.keyCode } returns KeyEvent.KEYCODE_MENU
        every { menuUp.isCanceled } returns false

        wrapper.dispatchKeyEvent(menuUp)
        verify(exactly = 1) { wrapped.dispatchKeyEvent(menuUp) }

        // Canceled ACTION_UP also resets the consumed flag
        assertThat(wrapper.dispatchKeyEvent(menuDown)).isTrue()
        val menuCancel = mockk<KeyEvent>()
        every { menuCancel.action } returns KeyEvent.ACTION_UP
        every { menuCancel.keyCode } returns KeyEvent.KEYCODE_MENU
        every { menuCancel.isCanceled } returns true
        wrapper.dispatchKeyEvent(menuCancel)

        wrapper.dispatchKeyEvent(menuUp)
        verify(exactly = 2) { wrapped.dispatchKeyEvent(menuUp) }
    }
}

