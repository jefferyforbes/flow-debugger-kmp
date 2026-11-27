package com.jefferyforbes.flowdebugger.fixtures

import android.view.Window

/** Standalone fake [Window.Callback] whose `getWrapped()` throws [failure]. */
class FakeThrowingWrappedCallback(
    private val failure: Throwable = IllegalStateException("broken decorator")
) : Window.Callback by FakeWindowCallback() {
    fun getWrapped(): Window.Callback? = throw failure
}
