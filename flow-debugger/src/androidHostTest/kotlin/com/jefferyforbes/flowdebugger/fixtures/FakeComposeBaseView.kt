package com.jefferyforbes.flowdebugger.fixtures

import android.view.View
import io.mockk.mockk

/** Standalone test fixture simulating Android Compose base view hierarchy. */
open class FakeComposeBaseView : View(mockk(relaxed = true))
