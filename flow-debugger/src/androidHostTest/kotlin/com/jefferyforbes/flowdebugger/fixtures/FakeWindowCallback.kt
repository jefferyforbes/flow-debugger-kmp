package com.jefferyforbes.flowdebugger.fixtures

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

/** Standalone fake [Window.Callback] recording all lifecycle and input invocations. */
class FakeWindowCallback : Window.Callback {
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
