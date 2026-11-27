package com.jefferyforbes.flowdebugger.fixtures

import android.view.Window

/** Standalone fake [Window.Callback] exposing `getWrapped()` for cycle detection tests. */
class FakeCyclicWindowCallback : Window.Callback by FakeWindowCallback() {
    var next: Window.Callback? = null
    fun getWrapped(): Window.Callback? = next
}
