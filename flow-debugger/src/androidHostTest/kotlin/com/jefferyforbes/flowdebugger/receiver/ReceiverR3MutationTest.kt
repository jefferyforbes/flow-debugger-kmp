package com.jefferyforbes.flowdebugger.receiver

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import com.jefferyforbes.flowdebugger.FlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReceiverR3MutationTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        FlowDebugger.isInitialized = true
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.clearActivityForTesting()
        mockkObject(FlowDebuggerController)
    }

    @After
    fun tearDown() {
        unmockkAll()
        FlowDebugger.resetForTesting()
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.clearActivityForTesting()
        Dispatchers.resetMain()
    }

    private fun debuggableContext(): Context {
        val context = mockk<Context>(relaxed = true)
        val appInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        every { context.applicationInfo } returns appInfo
        every { context.packageName } returns "com.example.test"
        return context
    }

    @Test
    fun `SUPPRESS_UI and RESTORE_UI cover ordered choreographer settlement, fallback, and non-ordered early return`() {
        val context = debuggableContext()
        val spyReceiver = spyk(FlowDebuggerBroadcastReceiver())
        mockkStatic(Looper::class)
        mockkStatic(Choreographer::class)
        mockkConstructor(Handler::class)

        // 1. Non-ordered SUPPRESS_UI: uses default_capture token, does NOT call goAsync()
        every { spyReceiver.isOrderedBroadcast } returns false
        val suppressBlankIntent = mockk<Intent>(relaxed = true)
        every { suppressBlankIntent.action } returns "com.jefferyforbes.flowdebugger.SUPPRESS_UI"
        every { suppressBlankIntent.getStringExtra("token") } returns "   "
        every { suppressBlankIntent.getLongExtra("ttl_ms", any()) } returns 5_000L
        spyReceiver.onReceive(context, suppressBlankIntent)
        verify(exactly = 1) { FlowDebuggerController.beginPullTabSuppression("default_capture", 5_000L) }
        verify(exactly = 0) { spyReceiver.goAsync() }

        // 2. Ordered SUPPRESS_UI with null Looper -> synchronous completeOnce()
        every { spyReceiver.isOrderedBroadcast } returns true
        every { Looper.getMainLooper() } returns null
        val pendingNullLooper = mockk<BroadcastReceiver.PendingResult>(relaxed = true)
        every { spyReceiver.goAsync() } returns pendingNullLooper
        val suppressIntent = mockk<Intent>(relaxed = true)
        every { suppressIntent.action } returns "com.jefferyforbes.flowdebugger.SUPPRESS_UI"
        every { suppressIntent.getStringExtra("token") } returns "cap_tok"
        every { suppressIntent.getLongExtra("ttl_ms", any()) } returns 2_000L
        spyReceiver.onReceive(context, suppressIntent)
        verify(exactly = 1) { FlowDebuggerController.beginPullTabSuppression("cap_tok", 2_000L) }
        verify(exactly = 1) { pendingNullLooper.setResultCode(Activity.RESULT_OK) }
        verify(exactly = 1) { pendingNullLooper.setResultData(match { it.contains("\"suppressed\":true") && it.contains("\"cap_tok\"") }) }
        verify(exactly = 1) { pendingNullLooper.finish() }

        // 3. Ordered SUPPRESS_UI with Handler + Choreographer 2-frame callback -> removes fallback runnable and finishes once
        val mainLooper = mockk<Looper>(relaxed = true)
        every { Looper.getMainLooper() } returns mainLooper
        val fallbackSlot = slot<Runnable>()
        val postSlot = slot<Runnable>()
        every { anyConstructed<Handler>().postDelayed(capture(fallbackSlot), 350L) } returns true
        every { anyConstructed<Handler>().post(capture(postSlot)) } answers {
            postSlot.captured.run()
            true
        }
        every { anyConstructed<Handler>().removeCallbacks(any()) } just runs
        val choreographer = mockk<Choreographer>()
        every { Choreographer.getInstance() } returns choreographer
        val cbSlot = slot<Choreographer.FrameCallback>()
        every { choreographer.postFrameCallback(capture(cbSlot)) } answers {
            cbSlot.captured.doFrame(1L)
        }
        val pendingFrame = mockk<BroadcastReceiver.PendingResult>(relaxed = true)
        every { spyReceiver.goAsync() } returns pendingFrame
        spyReceiver.onReceive(context, suppressIntent)
        verify(exactly = 1) { anyConstructed<Handler>().removeCallbacks(fallbackSlot.captured) }
        verify(exactly = 1) { pendingFrame.setResultCode(Activity.RESULT_OK) }
        verify(exactly = 1) { pendingFrame.finish() }
        // Running fallback runnable after already finished must be idempotent
        fallbackSlot.captured.run()
        verify(exactly = 1) { pendingFrame.finish() }

        // 4. Choreographer throws -> (!scheduled) triggers completeOnce()
        every { Choreographer.getInstance() } throws IllegalStateException("no choreographer")
        val pendingThrow = mockk<BroadcastReceiver.PendingResult>(relaxed = true)
        every { spyReceiver.goAsync() } returns pendingThrow
        spyReceiver.onReceive(context, suppressIntent)
        verify(exactly = 1) { pendingThrow.finish() }

        // 5. post & postDelayed both return false -> immediate completeOnce()
        every { anyConstructed<Handler>().postDelayed(any(), 350L) } returns false
        every { anyConstructed<Handler>().post(any()) } returns false
        val pendingBothFalse = mockk<BroadcastReceiver.PendingResult>(relaxed = true)
        every { spyReceiver.goAsync() } returns pendingBothFalse
        spyReceiver.onReceive(context, suppressIntent)
        verify(exactly = 1) { pendingBothFalse.finish() }

        // 6. RESTORE_UI non-ordered vs ordered
        every { spyReceiver.isOrderedBroadcast } returns false
        val restoreIntent = mockk<Intent>(relaxed = true)
        every { restoreIntent.action } returns "com.jefferyforbes.flowdebugger.RESTORE_UI"
        every { restoreIntent.getStringExtra("token") } returns "cap_tok"
        spyReceiver.onReceive(context, restoreIntent)
        verify(exactly = 1) { FlowDebuggerController.endPullTabSuppression("cap_tok") }
        verify(exactly = 0) { spyReceiver.setResult(any(), any(), any()) }

        every { spyReceiver.isOrderedBroadcast } returns true
        every { spyReceiver.setResult(any(), any(), any()) } just runs
        spyReceiver.onReceive(context, restoreIntent)
        verify(exactly = 1) {
            spyReceiver.setResult(
                Activity.RESULT_OK,
                match { it.contains("\"suppressed\":false") && it.contains("\"cap_tok\"") },
                null
            )
        }
    }

    @Test
    fun `HOT_RELOAD rejects oversized inline manifest and intent filter includes suppress and restore`() {
        val context = debuggableContext()
        val receiver = FlowDebuggerBroadcastReceiver()
        mockkObject(ReceiverIntentParser)

        val oversized = "a".repeat(FlowDebuggerBroadcastReceiver.MAX_HOT_RELOAD_BYTES.toInt() + 1)
        val intent = mockk<Intent>(relaxed = true)
        every { intent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
        every { intent.getStringExtra("manifest") } returns oversized
        receiver.onReceive(context, intent)

        verify(exactly = 1) { ReceiverIntentParser.reportSanitizedError(match { it.contains("exceeds maximum") }) }
        assertThat(FlowDebuggerBroadcastReceiver.SUPPORTED_ACTIONS)
            .contains("com.jefferyforbes.flowdebugger.SUPPRESS_UI", "com.jefferyforbes.flowdebugger.RESTORE_UI")
    }
}
