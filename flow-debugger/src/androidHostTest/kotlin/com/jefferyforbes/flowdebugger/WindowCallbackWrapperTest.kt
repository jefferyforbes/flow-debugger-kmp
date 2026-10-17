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
    fun `back press closes drawer when open`() {
        FlowDebuggerController.open()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()

        val backEvent = mockk<KeyEvent>()
        every { backEvent.action } returns KeyEvent.ACTION_DOWN
        every { backEvent.keyCode } returns KeyEvent.KEYCODE_BACK

        val handled = wrapper.dispatchKeyEvent(backEvent)

        assertThat(handled).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isFalse()
        verify(exactly = 0) { wrapped.dispatchKeyEvent(any()) }
    }

    @Test
    fun `menu shortcut toggles drawer`() {
        assertThat(FlowDebuggerController.isOpen.value).isFalse()

        val menuEvent = mockk<KeyEvent>()
        every { menuEvent.action } returns KeyEvent.ACTION_DOWN
        every { menuEvent.keyCode } returns KeyEvent.KEYCODE_MENU

        val handled = wrapper.dispatchKeyEvent(menuEvent)

        assertThat(handled).isTrue()
        assertThat(FlowDebuggerController.isOpen.value).isTrue()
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
}
