@file:OptIn(ExperimentalForeignApi::class, InternalComposeUiApi::class)

package com.jefferyforbes.flowdebugger.inspector

import androidx.compose.material.Text; import androidx.compose.ui.InternalComposeUiApi; import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.PlatformContext; import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.SemanticsOwner; import androidx.compose.ui.unit.*
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import platform.CoreGraphics.CGRectMake
import platform.UIKit.UIView

class PlatformScreenCaptureIosTest {

    @AfterTest
    fun tearDown() {
        PlatformScreenCapture.captureOverride = null
        PlatformDispatcher.resetForTesting()
    }

    @Test
    fun `capturePng and settlement monitor succeed on main thread with active UIView`() {
        val root = UIView(frame = CGRectMake(0.0, 0.0, 120.0, 120.0))
        root.addSubview(UIView(frame = CGRectMake(8.0, 8.0, 40.0, 40.0)))
        PlatformDispatcher.setRootView(root)

        val sig = PlatformSettlementMonitor.captureLayoutSignature()
        val outcome = PlatformScreenCapture.capturePng()

        assertNotNull(sig)
        val captured = assertIs<ScreenCaptureOutcome.Captured>(outcome)
        assertTrue(captured.pngBytes.isNotEmpty())
    }

    @Test
    fun `capturePng and settlement monitor avoid UIKit crash or deadlock off main thread in standalone test host`() {
        runBlocking {
            val root = UIView(frame = CGRectMake(0.0, 0.0, 120.0, 120.0))
            PlatformDispatcher.setRootView(root)

            val (outcome, sig) = withContext(Dispatchers.IO) {
                PlatformScreenCapture.capturePng() to PlatformSettlementMonitor.captureLayoutSignature()
            }

            assertNull(sig)
            assertIs<ScreenCaptureOutcome.Unsupported>(outcome)
        }
    }

    @Test
    fun `settlement monitor marshals onto main queue when forced and returns null on wedged queue`() = runBlocking {
        var owner: SemanticsOwner? = null
        val ctx = object : PlatformContext.Empty() {
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owner = semanticsOwner }
                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) = Unit
                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit; override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) = Unit
            }
        }
        val scene = CanvasLayersComposeScene(density = Density(2f), size = IntSize(120, 120), platformContext = ctx)
        try {
            scene.setContent { Text("Ready") }; scene.render(Canvas(ImageBitmap(120, 120)), 0L)
            ComposeSemanticsRegistry.registerOwner("ios_main", owner!!)
            PlatformDispatcher.setRootView(UIView(frame = CGRectMake(0.0, 0.0, 120.0, 120.0)).apply { addSubview(UIView(frame = CGRectMake(4.0, 4.0, 20.0, 20.0))) })
            PlatformDispatcher.forceMainQueueSyncForTesting = true; var dispatches = 0
            PlatformDispatcher.mainQueueAsyncDispatcher = { block -> dispatches++; block() }
            assertNotNull(withContext(Dispatchers.IO) { PlatformSettlementMonitor.captureLayoutSignature() }); assertTrue(dispatches >= 1)
            PlatformDispatcher.uiSyncTimeoutMs = 100L; PlatformDispatcher.mainQueueAsyncDispatcher = {}; val mark = TimeSource.Monotonic.markNow()
            assertNull(withContext(Dispatchers.IO) { PlatformSettlementMonitor.captureLayoutSignature() }); assertTrue(mark.elapsedNow().inWholeMilliseconds <= 300L)
        } finally { scene.close() }
    }
}
