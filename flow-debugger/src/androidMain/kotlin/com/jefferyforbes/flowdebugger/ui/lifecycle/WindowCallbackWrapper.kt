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

internal class WindowCallbackWrapper(
    internal val wrapped: Window.Callback
) : Window.Callback {

    private var consumedDismissOnDown = false
    private var consumedShortcutOnDown = false

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return wrapped.dispatchKeyEvent(null)

        val isBack = event.keyCode == KeyEvent.KEYCODE_BACK
        val isEscape = event.keyCode == KeyEvent.KEYCODE_ESCAPE
        val isDismissKey = isBack || isEscape

        val isMenuKey = event.keyCode == KeyEvent.KEYCODE_MENU
        val isF12 = event.keyCode == KeyEvent.KEYCODE_F12
        val isF2 = event.keyCode == KeyEvent.KEYCODE_F2
        val isCtrlD = event.keyCode == KeyEvent.KEYCODE_D && (event.isCtrlPressed || event.isMetaPressed)
        val isCtrlM = event.keyCode == KeyEvent.KEYCODE_M && (event.isCtrlPressed || event.isMetaPressed)
        val isShortcutKey = isMenuKey || isF12 || isF2 || isCtrlD || isCtrlM

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                val repeat = event.safeRepeatCount
                if (isDismissKey) {
                    if (FlowDebuggerController.isOpen.value && repeat == 0) {
                        consumedDismissOnDown = true
                        FlowDebuggerController.close()
                        return true
                    } else if (consumedDismissOnDown) {
                        return true
                    }
                }
                if (isShortcutKey) {
                    if (repeat == 0) {
                        consumedShortcutOnDown = true
                        FlowDebuggerController.toggle()
                        return true
                    } else if (consumedShortcutOnDown) {
                        return true
                    }
                }
            }
            KeyEvent.ACTION_UP -> {
                if (consumedDismissOnDown && isDismissKey) {
                    consumedDismissOnDown = false
                    return true
                }
                if (consumedShortcutOnDown && isShortcutKey) {
                    consumedShortcutOnDown = false
                    return true
                }
            }
        }
        return wrapped.dispatchKeyEvent(event)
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
    override fun onWindowFocusChanged(hasFocus: Boolean) = wrapped.onWindowFocusChanged(hasFocus)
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
