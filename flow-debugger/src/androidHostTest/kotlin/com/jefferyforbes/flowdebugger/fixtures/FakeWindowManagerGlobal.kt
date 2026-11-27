package com.jefferyforbes.flowdebugger.fixtures

import android.view.View
import android.view.WindowManager

/** Standalone fake mirroring `android.view.WindowManagerGlobal` reflection fields. */
class FakeWindowManagerGlobal(
    val mLock: Any = Any(),
    val mViews: List<View> = emptyList(),
    val mParams: List<WindowManager.LayoutParams?> = emptyList()
)
