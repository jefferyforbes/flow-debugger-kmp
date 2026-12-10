@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
}
