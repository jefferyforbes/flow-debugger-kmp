package com.jefferyforbes.flowdebugger.fixtures

import android.view.Window

internal class FakeThirdPartyWindowCallback(
    val wrapped: Window.Callback
) : Window.Callback by wrapped
