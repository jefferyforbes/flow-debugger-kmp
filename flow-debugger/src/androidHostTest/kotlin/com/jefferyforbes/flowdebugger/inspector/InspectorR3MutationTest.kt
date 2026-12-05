package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.content.res.Resources
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.TextView
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeComposeHostView
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeOwner
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeRect
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeSemanticsNode
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.UiSelector
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Test

class InspectorR3MutationTest {

    @After
    fun tearDown() {
        LayoutAuditor.activeRootViewsProvider = null
        LayoutAuditor.clearCacheForTesting()
        UiActionExecutor.resetForTesting()
        FrameSettlementMonitor.resetForTesting()
    }

    @Test
    fun `LayoutAuditor covers non-primary window density scaling, zero dimensions, password transformation, and NaN Compose bounds`() {
        val res = mockk<Resources>(relaxed = true).apply {
            every { getResourceEntryName(101) } returns "zero_h"
            every { getResourceEntryName(102) } returns "zero_w"
            every { getResourceEntryName(103) } returns "pw_method"
            every { getResourceEntryName(104) } returns "not_found"
            every { getResourceEntryName(999) } throws Resources.NotFoundException("missing")
        }
        val zeroH = mockk<View>(relaxed = true).apply {
            every { id } returns 101
            every { resources } returns res
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
            every { width } returns 50
            every { height } returns 0
        }
        val zeroW = mockk<View>(relaxed = true).apply {
            every { id } returns 102
            every { resources } returns res
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
            every { width } returns 0
            every { height } returns 50
        }
        val pwMethodTv = mockk<TextView>(relaxed = true).apply {
            every { id } returns 103
            every { resources } returns res
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
            every { width } returns 200
            every { height } returns 100
            every { isClickable } returns true
            every { inputType } returns InputType.TYPE_CLASS_TEXT
            every { transformationMethod } returns mockk<PasswordTransformationMethod>(relaxed = true)
            every { text } returns "top-secret"
            every { contentDescription } returns "secret-desc"
            every { getLocationInWindow(any()) } answers {
                val loc = firstArg<IntArray>()
                loc[0] = 20
                loc[1] = 40
            }
        }
        val missingResView = mockk<TextView>(relaxed = true).apply {
            every { id } returns 999
            every { resources } returns res
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
            every { width } returns 120
            every { height } returns 100
            every { isClickable } returns true
            every { text } returns "FallbackId"
            every { getLocationInWindow(any()) } answers {
                val loc = firstArg<IntArray>()
                loc[0] = 240
                loc[1] = 40
            }
        }
        val nanLeft = FakeSemanticsNode(201, mapOf("TestTag" to "nan_left", "OnClick" to true), rootBounds = FakeRect(Float.NaN, 0f, 50f, 50f))
        val nanTop = FakeSemanticsNode(202, mapOf("TestTag" to "nan_top", "OnClick" to true), rootBounds = FakeRect(0f, Float.NaN, 50f, 50f))
        val infRight = FakeSemanticsNode(203, mapOf("TestTag" to "inf_w", "OnClick" to true), rootBounds = FakeRect(0f, 0f, Float.POSITIVE_INFINITY, 50f))
        val infBottom = FakeSemanticsNode(204, mapOf("TestTag" to "inf_h", "OnClick" to true), rootBounds = FakeRect(0f, 0f, 50f, Float.POSITIVE_INFINITY))
        val okCompose = FakeSemanticsNode(205, mapOf("TestTag" to "ok_compose", "OnClick" to true), rootBounds = FakeRect(10f, 20f, 110f, 120f))

        val composeHost = spyk(FakeComposeHostView(FakeOwner(FakeSemanticsNode(1, nodeChildren = listOf(nanLeft, nanTop, infRight, infBottom, okCompose))))).apply {
            every { id } returns View.NO_ID
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
            every { width } returns 400
            every { height } returns 400
            every { getLocationInWindow(any()) } answers {
                val loc = firstArg<IntArray>()
                loc[0] = 0
                loc[1] = 200
            }
        }

        val primaryRoot = mockk<ViewGroup>(relaxed = true).apply {
            every { id } returns View.NO_ID
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
            every { width } returns 800
            every { height } returns 1600
            every { childCount } returns 5
            every { getChildAt(0) } returns zeroH
            every { getChildAt(1) } returns zeroW
            every { getChildAt(2) } returns pwMethodTv
            every { getChildAt(3) } returns missingResView
            every { getChildAt(4) } returns composeHost
            every { getLocationOnScreen(any()) } answers {
                val loc = firstArg<IntArray>()
                loc[0] = 0
                loc[1] = 0
            }
        }
        val secondaryRoot = mockk<ViewGroup>(relaxed = true).apply {
            every { id } returns View.NO_ID
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
            every { width } returns 400
            every { height } returns 200
            every { childCount } returns 0
            every { getLocationOnScreen(any()) } answers {
                val loc = firstArg<IntArray>()
                loc[0] = 40
                loc[1] = 60
            }
        }

        val dm = DisplayMetrics().apply {
            density = 2.0f
            widthPixels = 800
            heightPixels = 1600
        }
        val dmRes = mockk<Resources>(relaxed = true)
        every { dmRes.displayMetrics } returns dm
        val win = mockk<Window>(relaxed = true)
        every { win.decorView } returns primaryRoot
        val activity = mockk<Activity>(relaxed = true)
        every { activity.resources } returns dmRes
        every { activity.window } returns win
        LayoutAuditor.activeRootViewsProvider = { listOf(primaryRoot, secondaryRoot) }

        val report = Json.decodeFromString<LayoutAuditReport>(LayoutAuditor.audit(activity, publishToController = false))
        assertThat(report.windows).hasSize(2)
        assertThat(report.windows[1].boundsDp.left).isEqualTo(20)
        assertThat(report.windows[1].boundsDp.top).isEqualTo(30)
        assertThat(report.windows[1].boundsDp.width).isEqualTo(200)
        assertThat(report.windows[1].boundsDp.height).isEqualTo(100)

        val ids = report.views.map { it.id }.toSet()
        assertThat(ids).doesNotContain("zero_h", "zero_w", "nan_left", "nan_top", "inf_w", "inf_h")
        assertThat(ids).contains("pw_method", "ok_compose")
        val pwView = report.views.first { it.id == "pw_method" }
        assertThat(pwView.text).isEqualTo("[REDACTED]")
        assertThat(pwView.contentDesc).isEqualTo("[REDACTED]")
        val missingView = report.views.first { it.text == "FallbackId" }
        assertThat(missingView.id).contains("3e7")
    }

    @Test
    fun `UiActionExecutor covers performClick fallback touch events, scroll directions, tag scroll_root, and EditText input`() {
        val dispatchedEvents = mutableListOf<Pair<Int, Pair<Float, Float>>>()
        val tapFallbackView = mockk<View>(relaxed = true).apply {
            every { id } returns View.NO_ID
            every { isShown } returns true
            every { isEnabled } returns true
            every { width } returns 120
            every { height } returns 60
            every { tag } returns "tap_fallback"
            every { performClick() } returns false
            every { dispatchTouchEvent(any()) } returns true
        }
        val hiddenTapView = mockk<View>(relaxed = true).apply {
            every { id } returns View.NO_ID
            every { isShown } returns false
            every { isEnabled } returns true
            every { tag } returns "hidden_tap"
        }
        val scrollContainer = mockk<View>(relaxed = true).apply {
            every { id } returns View.NO_ID
            every { isShown } returns true
            every { isEnabled } returns true
            every { width } returns 400
            every { height } returns 400
            every { tag } returns "scroll_root"
            every { canScrollVertically(any()) } returns false
            every { canScrollHorizontally(any()) } returns false
        }
        val editText = mockk<EditText>(relaxed = true).apply {
            every { id } returns View.NO_ID
            every { isShown } returns true
            every { isEnabled } returns true
            every { width } returns 300
            every { height } returns 60
            every { tag } returns "field_email"
        }
        val root = mockk<ViewGroup>(relaxed = true).apply {
            every { id } returns View.NO_ID
            every { isShown } returns true
            every { tag } returns null
            every { childCount } returns 4
            every { getChildAt(0) } returns tapFallbackView
            every { getChildAt(1) } returns hiddenTapView
            every { getChildAt(2) } returns scrollContainer
            every { getChildAt(3) } returns editText
        }
        val activity = mockk<Activity>(relaxed = true)
        LayoutAuditor.activeRootViewsProvider = { listOf(root) }

        mockkStatic(MotionEvent::class)
        try {
            val mockDown = mockk<MotionEvent>(relaxed = true) { every { action } returns MotionEvent.ACTION_DOWN }
            val mockUp = mockk<MotionEvent>(relaxed = true) { every { action } returns MotionEvent.ACTION_UP }
            every { MotionEvent.obtain(any(), any(), eq(MotionEvent.ACTION_DOWN), any(), any(), any()) } answers {
                val x = arg<Float>(3)
                val y = arg<Float>(4)
                dispatchedEvents += MotionEvent.ACTION_DOWN to (x to y)
                mockDown
            }
            every { MotionEvent.obtain(any(), any(), eq(MotionEvent.ACTION_UP), any(), any(), any()) } answers {
                val x = arg<Float>(3)
                val y = arg<Float>(4)
                dispatchedEvents += MotionEvent.ACTION_UP to (x to y)
                mockUp
            }
            val tapRes = UiActionExecutor.execute(activity, FlowStep(name = "tap", type = StepType.TAP, selector = UiSelector(testTag = "tap_fallback")))
            assertThat(tapRes).isEqualTo(PlatformDispatchOutcome.Dispatched)
            assertThat(dispatchedEvents).containsExactly(
                MotionEvent.ACTION_DOWN to (60f to 30f),
                MotionEvent.ACTION_UP to (60f to 30f)
            )
            verify(exactly = 2) { tapFallbackView.dispatchTouchEvent(any()) }
        } finally {
            unmockkStatic(MotionEvent::class)
        }

        val hiddenRes = UiActionExecutor.execute(activity, FlowStep(name = "hidden", type = StepType.TAP, selector = UiSelector(testTag = "hidden_tap")))
        assertThat(hiddenRes).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)

        assertThat(UiActionExecutor.execute(activity, FlowStep(name = "sc_up", type = StepType.SCROLL, direction = "UP"))).isEqualTo(PlatformDispatchOutcome.Dispatched)
        verify { scrollContainer.scrollBy(0, -400) }
        assertThat(UiActionExecutor.execute(activity, FlowStep(name = "sc_left", type = StepType.SCROLL, direction = "left"))).isEqualTo(PlatformDispatchOutcome.Dispatched)
        verify { scrollContainer.scrollBy(-400, 0) }
        assertThat(UiActionExecutor.execute(activity, FlowStep(name = "sc_right", type = StepType.SCROLL, direction = "right"))).isEqualTo(PlatformDispatchOutcome.Dispatched)
        verify { scrollContainer.scrollBy(400, 0) }
        assertThat(UiActionExecutor.execute(activity, FlowStep(name = "sc_down", type = StepType.SCROLL, direction = "down"))).isEqualTo(PlatformDispatchOutcome.Dispatched)
        verify { scrollContainer.scrollBy(0, 400) }

        val inputRes = UiActionExecutor.execute(
            activity,
            FlowStep(name = "in", type = StepType.INPUT, selector = UiSelector(testTag = "field_email"), inputText = null, extras = mapOf("text" to "a@b.c"))
        )
        assertThat(inputRes).isEqualTo(PlatformDispatchOutcome.Dispatched)
        verify { editText.requestFocus() }
        verify { editText.setText("a@b.c") }

        val badInput = UiActionExecutor.execute(
            activity,
            FlowStep(name = "bad_in", type = StepType.INPUT, selector = UiSelector(testTag = "tap_fallback"), inputText = "x")
        )
        assertThat(badInput).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)
    }

    @Test
    fun `FrameSettlementMonitor enforces exact quiet frame count, resets streak on change, bounds tick delay, and times out`(): Unit = runBlocking {
        val activity = mockk<Activity>(relaxed = true)
        val seq = ArrayDeque(listOf(10L, 10L, 20L, 20L, 20L))
        val delays = mutableListOf<Long>()
        FrameSettlementMonitor.signatureProviderOverride = { seq.removeFirstOrNull() ?: 20L }
        FrameSettlementMonitor.tickDelayFn = { ms -> delays += ms }

        val settled = FrameSettlementMonitor.awaitSettled(activity, timeoutMs = 500L, minQuietFrames = 2)
        assertThat(settled).isTrue()
        // Initial=10; tick1->10 (quiet=1), tick2->20 (reset quiet=0), tick3->20 (quiet=1), tick4->20 (quiet=2 -> return true)
        assertThat(delays).hasSize(4)
        assertThat(delays).allMatch { it in 1L..16L }

        var counter = 0L
        FrameSettlementMonitor.signatureProviderOverride = { ++counter }
        FrameSettlementMonitor.tickDelayFn = { Thread.sleep(8) }
        val timedOut = FrameSettlementMonitor.awaitSettled(activity, timeoutMs = 16L, minQuietFrames = 2)
        assertThat(timedOut).isFalse()
    }
}
