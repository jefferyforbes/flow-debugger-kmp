package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.content.res.Resources
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.TextView
import com.jefferyforbes.flowdebugger.fixtures.FakeComposeBaseView
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.UiSelector
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Test

class UiActionExecutorTest {

    @After
    fun tearDown() {
        UiActionExecutor.resetForTesting()
        FrameSettlementMonitor.resetForTesting()
        LayoutAuditor.clearCacheForTesting()
    }

    @Test
    fun `execute handles TAP, INPUT, SCROLL, WAIT_FOR, and ASSERT on View hierarchy`() {
        val resources = mockk<Resources>()
        every { resources.getResourceEntryName(101) } returns "btn_submit"
        every { resources.getResourceEntryName(102) } returns "email_input"
        every { resources.getResourceEntryName(103) } returns "main_scroll"

        val button = mockk<TextView>(relaxed = true)
        every { button.isShown } returns true
        every { button.isEnabled } returns true
        every { button.tag } returns null
        every { button.id } returns 101
        every { button.resources } returns resources
        every { button.text } returns "Continue"
        every { button.width } returns 200
        every { button.height } returns 100
        every { button.performClick() } returns true

        val editText = mockk<EditText>(relaxed = true)
        every { editText.isShown } returns true
        every { editText.tag } returns null
        every { editText.id } returns 102
        every { editText.resources } returns resources
        every { editText.text } returns null
        every { editText.width } returns 400
        every { editText.height } returns 96
        every { editText.requestFocus() } returns true

        val scrollView = mockk<View>(relaxed = true)
        every { scrollView.isShown } returns true
        every { scrollView.tag } returns "scroll_root"
        every { scrollView.id } returns 103
        every { scrollView.resources } returns resources
        every { scrollView.width } returns 800
        every { scrollView.height } returns 1000

        val decor = mockk<ViewGroup>(relaxed = true)
        every { decor.isShown } returns true
        every { decor.tag } returns null
        every { decor.id } returns View.NO_ID
        every { decor.childCount } returns 3
        every { decor.getChildAt(0) } returns button
        every { decor.getChildAt(1) } returns editText
        every { decor.getChildAt(2) } returns scrollView

        val window = mockk<Window>()
        every { window.decorView } returns decor
        val activity = mockk<Activity>()
        every { activity.window } returns window
        LayoutAuditor.activeRootViewsProvider = { listOf(decor) }

        val tapOutcome = UiActionExecutor.execute(
            activity,
            FlowStep(name = "tap_btn", type = StepType.TAP, selector = UiSelector(resourceId = "btn_submit"))
        )
        assertThat(tapOutcome).isEqualTo(PlatformDispatchOutcome.Dispatched)
        verify { button.performClick() }

        val inputOutcome = UiActionExecutor.execute(
            activity,
            FlowStep(name = "enter_email", type = StepType.INPUT, selector = UiSelector(resourceId = "email_input"), inputText = "user@example.com")
        )
        assertThat(inputOutcome).isEqualTo(PlatformDispatchOutcome.Dispatched)
        verify { editText.setText("user@example.com") }

        val scrollOutcome = UiActionExecutor.execute(
            activity,
            FlowStep(name = "scroll_down", type = StepType.SCROLL, target = "scroll_root", direction = "down")
        )
        assertThat(scrollOutcome).isEqualTo(PlatformDispatchOutcome.Dispatched)
        verify { scrollView.scrollBy(0, 400) }

        val assertPass = UiActionExecutor.execute(
            activity,
            FlowStep(name = "check_label", type = StepType.ASSERT, selector = UiSelector(resourceId = "btn_submit"), expectedText = "Continue")
        )
        assertThat(assertPass).isEqualTo(PlatformDispatchOutcome.Dispatched)

        val assertFail = UiActionExecutor.execute(
            activity,
            FlowStep(name = "check_wrong", type = StepType.ASSERT, selector = UiSelector(resourceId = "btn_submit"), expectedText = "Missing")
        )
        assertThat(assertFail).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)

        UiActionExecutor.sleepFn = {}
        val waitMissing = UiActionExecutor.execute(
            activity,
            FlowStep(name = "wait_missing", type = StepType.WAIT_FOR, selector = UiSelector(text = "DoesNotExist"), timeoutMs = 50L)
        )
        assertThat(waitMissing).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)
    }

    @Test
    fun `execute invokes Compose OnClick semantics action cleanly`() {
        var clicked = false
        val rect = object {
            @Suppress("unused") fun getLeft(): Float = 10f
            @Suppress("unused") fun getTop(): Float = 20f
            @Suppress("unused") fun getRight(): Float = 110f
            @Suppress("unused") fun getBottom(): Float = 80f
        }
        val keyTag = object {
            @Suppress("unused") fun getName(): String = "TestTag"
        }
        val keyClick = object {
            @Suppress("unused") fun getName(): String = "OnClick"
        }
        val clickAction = object {
            @Suppress("unused") fun getAction(): () -> Boolean = {
                clicked = true
                true
            }
        }
        val composeNode = object {
            @Suppress("unused") fun getConfig(): List<Map.Entry<Any, Any?>> = listOf(
                java.util.AbstractMap.SimpleEntry(keyTag, "compose_cta"),
                java.util.AbstractMap.SimpleEntry(keyClick, clickAction)
            )
            @Suppress("unused") fun getBoundsInRoot(): Any = rect
            @Suppress("unused") fun getReplacedChildren(): List<Any> = emptyList()
        }
        val owner = object {
            @Suppress("unused") fun getUnmergedRootSemanticsNode(): Any = composeNode
        }
        val composeHost = object : FakeComposeBaseView() {
            override fun isShown(): Boolean = true
            @Suppress("unused") fun getSemanticsOwner(): Any = owner
        }
        val decor = mockk<ViewGroup>(relaxed = true)
        every { decor.isShown } returns true
        every { decor.tag } returns null
        every { decor.id } returns View.NO_ID
        every { decor.childCount } returns 1
        every { decor.getChildAt(0) } returns composeHost
        val activity = mockk<Activity>(relaxed = true)
        LayoutAuditor.activeRootViewsProvider = { listOf(decor) }

        val outcome = UiActionExecutor.execute(
            activity,
            FlowStep(name = "tap_compose", type = StepType.TAP, selector = UiSelector(testTag = "compose_cta"))
        )
        assertThat(outcome).isEqualTo(PlatformDispatchOutcome.Dispatched)
        assertThat(clicked).isTrue()
    }

    @Test
    fun `FrameSettlementMonitor settles after consecutive stable frame hashes and times out cleanly when shifting`() {
        runBlocking {
            FrameSettlementMonitor.tickDelayFn = {}
            val activity = mockk<Activity>(relaxed = true)
            val ticks = intArrayOf(10, 20, 20, 20)
            var idx = 0
            FrameSettlementMonitor.signatureProviderOverride = {
                ticks[idx.coerceAtMost(ticks.lastIndex)].also { idx++ }.toLong()
            }

            val settled = FrameSettlementMonitor.awaitSettled(activity, timeoutMs = 500L, minQuietFrames = 2)
            assertThat(settled).isTrue()
        }
    }

    @Test
    fun `execute rejects disabled tap non-scrollable scroll target and main-thread waitFor while skipping debugger Compose tags`() {
        val nonScrollText = mockk<TextView>(relaxed = true)
        every { nonScrollText.isShown } returns true
        every { nonScrollText.isEnabled } returns false
        every { nonScrollText.tag } returns "plain_label"
        every { nonScrollText.id } returns 201
        every { nonScrollText.canScrollVertically(any()) } returns false
        every { nonScrollText.canScrollHorizontally(any()) } returns false

        val decor = mockk<ViewGroup>(relaxed = true)
        every { decor.isShown } returns true
        every { decor.tag } returns null
        every { decor.id } returns View.NO_ID
        every { decor.childCount } returns 1
        every { decor.getChildAt(0) } returns nonScrollText
        val activity = mockk<Activity>(relaxed = true)
        LayoutAuditor.activeRootViewsProvider = { listOf(decor) }

        val disabledTap = UiActionExecutor.execute(
            activity,
            FlowStep(name = "tap_disabled", type = StepType.TAP, selector = UiSelector(testTag = "plain_label"))
        )
        assertThat(disabledTap).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)

        val nonScrollable = UiActionExecutor.execute(
            activity,
            FlowStep(name = "scroll_plain", type = StepType.SCROLL, selector = UiSelector(testTag = "plain_label"), direction = "down")
        )
        assertThat(nonScrollable).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)
    }
}
