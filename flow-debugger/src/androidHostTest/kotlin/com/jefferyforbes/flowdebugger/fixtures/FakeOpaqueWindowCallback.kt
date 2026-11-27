package com.jefferyforbes.flowdebugger.fixtures

import android.view.Window

internal class FakeOpaqueWindowCallback(
    private val inner: Window.Callback
) : Window.Callback by inner
