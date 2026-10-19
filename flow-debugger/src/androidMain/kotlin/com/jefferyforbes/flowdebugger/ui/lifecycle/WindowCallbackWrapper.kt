package com.jefferyforbes.flowdebugger.ui.lifecycle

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

/**
 * Window.Callback decorator that intercepts hardware and emulator keyboard shortcuts
 * (Back, Escape, Menu, F12, F2, Ctrl/Cmd+D, Ctrl/Cmd+M) to control the Flow Debugger drawer.
 */
internal class WindowCallbackWrapper(
    internal val wrapped: Window.Callback
) : Window.Callback {

    private var consumedDismissOnDown = false
    private var consumedShortcutOnDown = false

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return wrapped.dispatchKeyEvent(null)

        val isDismissKey = isDismissKeyEvent(event)
        val isShortcutKey = !isDismissKey && isShortcutKeyEvent(event)

        val consumed = when (event.action) {
            KeyEvent.ACTION_DOWN -> handleKeyDown(event.safeRepeatCount, isDismissKey, isShortcutKey)
            KeyEvent.ACTION_UP -> {
                if (event.safeIsCanceled) {
                    resetConsumedFlags()
                    false
                } else {
                    handleKeyUp(isDismissKey, isShortcutKey)
                }
            }
            else -> false
        }
        return if (consumed) true else wrapped.dispatchKeyEvent(event)
    }

    private fun isDismissKeyEvent(event: KeyEvent): Boolean {
        return event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE
    }

    private fun isShortcutKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_F12 || code == KeyEvent.KEYCODE_F2) {
            return true
        }
        val hasModifier = event.isCtrlPressed || event.isMetaPressed
        return hasModifier && (code == KeyEvent.KEYCODE_D || code == KeyEvent.KEYCODE_M)
    }

    private fun handleKeyDown(repeatCount: Int, isDismissKey: Boolean, isShortcutKey: Boolean): Boolean {
        if (isDismissKey) {
            return handleDismissKeyDown(repeatCount)
        }
        if (isShortcutKey) {
            return handleShortcutKeyDown(repeatCount)
        }
        return false
    }

    private fun handleDismissKeyDown(repeatCount: Int): Boolean {
        if (FlowDebuggerController.isOpen.value && repeatCount == 0) {
            consumedDismissOnDown = true
            FlowDebuggerController.close()
            return true
        }
        return consumedDismissOnDown
    }

    private fun handleShortcutKeyDown(repeatCount: Int): Boolean {
        if (repeatCount == 0) {
            consumedShortcutOnDown = true
            FlowDebuggerController.toggle()
            return true
        }
        return consumedShortcutOnDown
    }

    private fun handleKeyUp(isDismissKey: Boolean, isShortcutKey: Boolean): Boolean {
        if (consumedDismissOnDown && isDismissKey) {
            consumedDismissOnDown = false
            return true
        }
        if (consumedShortcutOnDown && isShortcutKey) {
            consumedShortcutOnDown = false
            return true
        }
        return false
    }

    private fun resetConsumedFlags() {
        consumedDismissOnDown = false
        consumedShortcutOnDown = false
    }

    override fun dispatchKeyShortcutEvent(event: KeyEvent?): Boolean = wrapped.dispatchKeyShortcutEvent(event)
    override fun dispatchTouchEvent(event: MotionEvent?): Boolean = wrapped.dispatchTouchEvent(event)
    override fun dispatchTrackballEvent(event: MotionEvent?): Boolean = wrapped.dispatchTrackballEvent(event)
    override fun dispatchGenericMotionEvent(event: MotionEvent?): Boolean = wrapped.dispatchGenericMotionEvent(event)
    override fun dispatchPopulateAccessibilityEvent(event: AccessibilityEvent?): Boolean = wrapped.dispatchPopulateAccessibilityEvent(event)
    override fun onCreatePanelView(featureId: Int): View? = wrapped.onCreatePanelView(featureId)
    override fun onCreatePanelMenu(featureId: Int, menu: Menu): Boolean = wrapped.onCreatePanelMenu(featureId, menu)
    override fun onPreparePanel(featureId: Int, view: View?, menu: Menu): Boolean = wrapped.onPreparePanel(featureId, view, menu)
    override fun onMenuOpened(featureId: Int, menu: Menu): Boolean = wrapped.onMenuOpened(featureId, menu)
    override fun onMenuItemSelected(featureId: Int, item: MenuItem): Boolean = wrapped.onMenuItemSelected(featureId, item)
    override fun onWindowAttributesChanged(attrs: WindowManager.LayoutParams?) = wrapped.onWindowAttributesChanged(attrs)
    override fun onContentChanged() = wrapped.onContentChanged()
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) {
            resetConsumedFlags()
        }
        wrapped.onWindowFocusChanged(hasFocus)
    }
    override fun onAttachedToWindow() = wrapped.onAttachedToWindow()
    override fun onDetachedFromWindow() = wrapped.onDetachedFromWindow()
    override fun onPanelClosed(featureId: Int, menu: Menu) = wrapped.onPanelClosed(featureId, menu)
    override fun onSearchRequested(): Boolean = wrapped.onSearchRequested()
    override fun onSearchRequested(searchEvent: SearchEvent?): Boolean = wrapped.onSearchRequested(searchEvent)
    override fun onWindowStartingActionMode(callback: ActionMode.Callback?): ActionMode? = wrapped.onWindowStartingActionMode(callback)
    override fun onWindowStartingActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? = wrapped.onWindowStartingActionMode(callback, type)
    override fun onActionModeStarted(mode: ActionMode?) = wrapped.onActionModeStarted(mode)
    override fun onActionModeFinished(mode: ActionMode?) = wrapped.onActionModeFinished(mode)
    override fun onPointerCaptureChanged(hasCapture: Boolean) = wrapped.onPointerCaptureChanged(hasCapture)
    override fun onProvideKeyboardShortcuts(
        data: MutableList<KeyboardShortcutGroup>?,
        menu: Menu?,
        deviceId: Int
    ) = wrapped.onProvideKeyboardShortcuts(data, menu, deviceId)
}

private val KeyEvent.safeRepeatCount: Int
    get() = try {
        repeatCount
    } catch (_: Throwable) {
        0
    }

private val KeyEvent.safeIsCanceled: Boolean
    get() = try {
        isCanceled
    } catch (_: Throwable) {
        false
    }

