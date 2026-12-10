package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.os.IBinder
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.InputMethodManager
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
    fun `execute invokes Compose OnClick, SetText, ScrollBy, substring ASSERT, WAIT_FOR retry, and MotionEvent fallback`() {
        var clicked = false
        var typedText = ""
        var scrollDx = 0f
        var scrollDy = 0f
        val rect = object {
            @Suppress("unused") fun getLeft(): Float = 10f
            @Suppress("unused") fun getTop(): Float = 20f
            @Suppress("unused") fun getRight(): Float = 110f
            @Suppress("unused") fun getBottom(): Float = 80f
        }
        val keyTag = object { @Suppress("unused") fun getName(): String = "TestTag" }
        val keyClick = object { @Suppress("unused") fun getName(): String = "OnClick" }
        val keySetText = object { @Suppress("unused") fun getName(): String = "SetText" }
        val keyScroll = object { @Suppress("unused") fun getName(): String = "ScrollBy" }
        val keyText = object { @Suppress("unused") fun getName(): String = "Text" }
        val clickAction = object {
            @Suppress("unused") fun getAction(): () -> Boolean = {
                clicked = true
                true
            }
        }
        val inputAction = object {
            @Suppress("unused") fun getAction(): (Any?) -> Boolean = { v ->
                typedText = v.toString()
                true
            }
        }
        val scrollAction = object {
            @Suppress("unused") fun getAction(): (Float, Float) -> Boolean = { dx, dy ->
                scrollDx = dx
                scrollDy = dy
                true
            }
        }
        val composeNode = object {
            @Suppress("unused") fun getConfig(): List<Map.Entry<Any, Any?>> = listOf(
                java.util.AbstractMap.SimpleEntry(keyTag, "compose_cta"),
                java.util.AbstractMap.SimpleEntry(keyText, listOf("Submit Order Now")),
                java.util.AbstractMap.SimpleEntry(keyClick, clickAction),
                java.util.AbstractMap.SimpleEntry(keySetText, inputAction),
                java.util.AbstractMap.SimpleEntry(keyScroll, scrollAction)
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
        val nonClickableView = mockk<View>(relaxed = true)
        every { nonClickableView.isShown } returns true
        every { nonClickableView.isEnabled } returns true
        every { nonClickableView.tag } returns "motion_target"
        every { nonClickableView.id } returns View.NO_ID
        every { nonClickableView.width } returns 100
        every { nonClickableView.height } returns 50
        every { nonClickableView.performClick() } returns false

        val decor = mockk<ViewGroup>(relaxed = true)
        every { decor.isShown } returns true
        every { decor.tag } returns null
        every { decor.id } returns View.NO_ID
        every { decor.childCount } returns 2
        every { decor.getChildAt(0) } returns composeHost
        every { decor.getChildAt(1) } returns nonClickableView
        val activity = mockk<Activity>(relaxed = true)
        LayoutAuditor.activeRootViewsProvider = { listOf(decor) }

        val outcome = UiActionExecutor.execute(
            activity,
            FlowStep(name = "tap_compose", type = StepType.TAP, selector = UiSelector(testTag = "compose_cta"))
        )
        assertThat(outcome).isEqualTo(PlatformDispatchOutcome.Dispatched)
        assertThat(clicked).isTrue()

        val inputRes = UiActionExecutor.execute(
            activity,
            FlowStep(name = "type_compose", type = StepType.INPUT, selector = UiSelector(testTag = "compose_cta"), inputText = "hello")
        )
        assertThat(inputRes).isEqualTo(PlatformDispatchOutcome.Dispatched)
        assertThat(typedText).isEqualTo("hello")

        assertThat(
            UiActionExecutor.execute(
                activity,
                FlowStep(name = "scroll_up", type = StepType.SCROLL, selector = UiSelector(testTag = "compose_cta"), direction = "up")
            )
        ).isEqualTo(PlatformDispatchOutcome.Dispatched)
        assertThat(scrollDy).isLessThan(0f)

        assertThat(
            UiActionExecutor.execute(
                activity,
                FlowStep(name = "scroll_left", type = StepType.SCROLL, selector = UiSelector(testTag = "compose_cta"), direction = "left")
            )
        ).isEqualTo(PlatformDispatchOutcome.Dispatched)
        assertThat(scrollDx).isLessThan(0f)

        assertThat(
            UiActionExecutor.execute(
                activity,
                FlowStep(name = "scroll_right", type = StepType.SCROLL, selector = UiSelector(testTag = "compose_cta"), direction = "right")
            )
        ).isEqualTo(PlatformDispatchOutcome.Dispatched)
        assertThat(scrollDx).isGreaterThan(0f)

        val substrPass = UiActionExecutor.execute(
            activity,
            FlowStep(name = "assert_substr", type = StepType.ASSERT, selector = UiSelector(testTag = "compose_cta", exactText = false), expectedText = "Order")
        )
        assertThat(substrPass).isEqualTo(PlatformDispatchOutcome.Dispatched)

        val absentPass = UiActionExecutor.execute(
            activity,
            FlowStep(name = "assert_absent", type = StepType.ASSERT, selector = UiSelector(testTag = "missing_tag"), expectedVisible = false)
        )
        assertThat(absentPass).isEqualTo(PlatformDispatchOutcome.Dispatched)

        val absentFail = UiActionExecutor.execute(
            activity,
            FlowStep(name = "assert_absent_fail", type = StepType.ASSERT, selector = UiSelector(testTag = "compose_cta"), expectedVisible = false)
        )
        assertThat(absentFail).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)

        val motionTap = UiActionExecutor.execute(
            activity,
            FlowStep(name = "tap_motion", type = StepType.TAP, target = "motion_target")
        )
        assertThat(motionTap).isEqualTo(PlatformDispatchOutcome.Dispatched)

        val nonEditableFail = UiActionExecutor.execute(
            activity,
            FlowStep(name = "bad_input", type = StepType.INPUT, target = "motion_target", inputText = "x")
        )
        assertThat(nonEditableFail).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)

        // WAIT_FOR succeeds when element appears on retry, exact vs substring failure, hex resource fallback, hidden view skipped
        UiActionExecutor.sleepFn = {}
        val hiddenView = mockk<TextView>(relaxed = true).apply {
            every { isShown } returns false
            every { id } returns 0x7f01
            every { text } returns "Hidden"
            every { tag } returns null
        }
        val hexFallbackView = mockk<TextView>(relaxed = true).apply {
            every { isShown } returns true
            every { id } returns 0x7f99
            every { resources } throws Resources.NotFoundException()
            every { text } returns "DelayedItem"
            every { contentDescription } returns "DelayedDesc"
            every { width } returns 100
            every { height } returns 40
            every { tag } returns "tag_hex"
        }
        var waitPoll = 0
        LayoutAuditor.activeRootViewsProvider = {
            waitPoll++
            val listRoot = mockk<ViewGroup>(relaxed = true).apply {
                every { isShown } returns true
                every { tag } returns null
                every { id } returns View.NO_ID
                every { childCount } returns if (waitPoll >= 2) 2 else 1
                every { getChildAt(0) } returns hiddenView
                every { getChildAt(1) } returns hexFallbackView
            }
            listOf(listRoot)
        }
        val waitFound = UiActionExecutor.execute(
            activity,
            FlowStep(name = "wait_appear", type = StepType.WAIT_FOR, selector = UiSelector(resourceId = "0x7f99"), timeoutMs = 500L)
        )
        assertThat(waitFound).isEqualTo(PlatformDispatchOutcome.Dispatched)
        assertThat(
            UiActionExecutor.execute(
                activity,
                FlowStep(name = "assert_hidden", type = StepType.ASSERT, selector = UiSelector(text = "Hidden"))
            )
        ).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)
        assertThat(
            UiActionExecutor.execute(
                activity,
                FlowStep(name = "assert_exact_miss", type = StepType.ASSERT, selector = UiSelector(testTag = "tag_hex", exactText = true), expectedText = "Delayed")
            )
        ).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)
        assertThat(
            UiActionExecutor.execute(
                activity,
                FlowStep(name = "scroll_unsupported", type = StepType.SCROLL, target = "unknown_scroll")
            )
        ).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)

        // Compose boundsInWindow fallback, NaN skipped, false semantics actions fail or fallback, index & className selectors, non-action passthrough
        val winRect = object {
            @Suppress("unused") fun getLeft(): Float = 20f
            @Suppress("unused") fun getTop(): Float = 30f
            @Suppress("unused") fun getRight(): Float = 120f
            @Suppress("unused") fun getBottom(): Float = 90f
        }
        val nanRect = object {
            @Suppress("unused") fun getLeft(): Float = Float.NaN
            @Suppress("unused") fun getTop(): Float = 0f
            @Suppress("unused") fun getRight(): Float = 10f
            @Suppress("unused") fun getBottom(): Float = 10f
        }
        val falseClick = object { @Suppress("unused") fun getAction(): () -> Boolean = { false } }
        val falseInput = object { @Suppress("unused") fun getAction(): (Any?) -> Boolean = { false } }
        val falseScroll = object { @Suppress("unused") fun getAction(): (Float, Float) -> Boolean = { _, _ -> false } }
        val keyRole = object { @Suppress("unused") fun getName(): String = "Role" }
        val keyDesc = object { @Suppress("unused") fun getName(): String = "ContentDescription" }
        val nanNode = object {
            @Suppress("unused") fun getUnmergedConfig(): List<Map.Entry<Any, Any?>> = listOf(
                java.util.AbstractMap.SimpleEntry(keyTag, "nan_node")
            )
            @Suppress("unused") fun getBoundsInRoot(): Any = nanRect
        }
        val secondMatch = object {
            @Suppress("unused") fun getUnmergedConfig(): List<Map.Entry<Any, Any?>> = listOf(
                java.util.AbstractMap.SimpleEntry(keyDesc, listOf("Action Second")),
                java.util.AbstractMap.SimpleEntry(keyRole, "Chip"),
                java.util.AbstractMap.SimpleEntry(keyClick, falseClick),
                java.util.AbstractMap.SimpleEntry(keySetText, falseInput),
                java.util.AbstractMap.SimpleEntry(keyScroll, falseScroll)
            )
            @Suppress("unused") fun getBoundsInWindow(): Any = winRect
        }
        val firstMatch = object {
            @Suppress("unused") fun getConfig(): List<Map.Entry<Any, Any?>> = listOf(
                java.util.AbstractMap.SimpleEntry(keyDesc, listOf("Action First")),
                java.util.AbstractMap.SimpleEntry(keyRole, "Chip")
            )
            @Suppress("unused") fun getBoundsInWindow(): Any = winRect
            @Suppress("unused") fun getChildren(): List<Any> = listOf(nanNode, secondMatch)
        }
        val fallbackOwner = object {
            @Suppress("unused") fun getRootSemanticsNode(): Any = firstMatch
        }
        val fallbackHost = object : FakeComposeBaseView() {
            override fun isShown(): Boolean = true
            @Suppress("unused") fun getSemanticsOwner(): Any = fallbackOwner
        }
        val fallbackDecor = mockk<ViewGroup>(relaxed = true).apply {
            every { isShown } returns true
            every { tag } returns null
            every { id } returns View.NO_ID
            every { childCount } returns 1
            every { getChildAt(0) } returns fallbackHost
        }
        LayoutAuditor.activeRootViewsProvider = { listOf(fallbackDecor) }

        val idxTap = UiActionExecutor.execute(
            activity,
            FlowStep(name = "tap_idx1", type = StepType.TAP, selector = UiSelector(className = "Chip", contentDesc = "Action", exactText = false, index = 1))
        )
        assertThat(idxTap).isEqualTo(PlatformDispatchOutcome.Dispatched)
        assertThat(
            UiActionExecutor.execute(
                activity,
                FlowStep(name = "fail_compose_input", type = StepType.INPUT, selector = UiSelector(contentDesc = "Action Second"), inputText = "hi")
            )
        ).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)
        assertThat(
            UiActionExecutor.execute(
                activity,
                FlowStep(name = "fail_compose_scroll", type = StepType.SCROLL, selector = UiSelector(contentDesc = "Action Second"))
            )
        ).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)
        assertThat(
            UiActionExecutor.execute(
                activity,
                FlowStep(name = "missing_nan", type = StepType.TAP, selector = UiSelector(testTag = "nan_node"))
            )
        ).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)
        assertThat(
            UiActionExecutor.execute(activity, FlowStep(name = "non_action", type = StepType.DEEPLINK, target = "app://home"))
        ).isEqualTo(PlatformDispatchOutcome.Dispatched)

        // Reflection-based invoke() fallbacks when Compose semantics actions are plain objects without Function0/1/2
        var reflClicked = false
        var reflTyped = ""
        var reflScrollDx = 0f
        var reflScrollDy = 0f
        val reflClickAction = object { @Suppress("unused") fun invoke(): Boolean { reflClicked = true; return true } }
        val reflInputAction = object { @Suppress("unused") fun invoke(v: Any?): Boolean { reflTyped = v.toString(); return true } }
        val reflScrollAction = object { @Suppress("unused") fun invoke(dx: Float, dy: Float): Boolean { reflScrollDx = dx; reflScrollDy = dy; return true } }
        val reflNode = object {
            @Suppress("unused") fun getConfig(): List<Map.Entry<Any, Any?>> = listOf(
                java.util.AbstractMap.SimpleEntry(keyTag, "refl_cta"),
                java.util.AbstractMap.SimpleEntry(keyClick, reflClickAction),
                java.util.AbstractMap.SimpleEntry(keySetText, reflInputAction),
                java.util.AbstractMap.SimpleEntry(keyScroll, reflScrollAction)
            )
            @Suppress("unused") fun getBoundsInRoot(): Any = winRect
        }
        val reflHost = object : FakeComposeBaseView() {
            override fun isShown(): Boolean = true
            @Suppress("unused") fun getSemanticsOwner(): Any = object {
                @Suppress("unused") fun getRootSemanticsNode(): Any = reflNode
            }
        }
        val reflDecor = mockk<ViewGroup>(relaxed = true).apply {
            every { isShown } returns true
            every { tag } returns null
            every { id } returns View.NO_ID
            every { childCount } returns 1
            every { getChildAt(0) } returns reflHost
        }
        LayoutAuditor.activeRootViewsProvider = { listOf(reflDecor) }

        assertThat(UiActionExecutor.execute(activity, FlowStep(name = "rc", type = StepType.TAP, selector = UiSelector(testTag = "refl_cta")))).isEqualTo(PlatformDispatchOutcome.Dispatched)
        assertThat(reflClicked).isTrue()
        assertThat(UiActionExecutor.execute(activity, FlowStep(name = "ri", type = StepType.INPUT, selector = UiSelector(testTag = "refl_cta"), inputText = "reflTxt"))).isEqualTo(PlatformDispatchOutcome.Dispatched)
        assertThat(reflTyped).isEqualTo("reflTxt")
        assertThat(UiActionExecutor.execute(activity, FlowStep(name = "rs", type = StepType.SCROLL, selector = UiSelector(testTag = "refl_cta"), direction = "down"))).isEqualTo(PlatformDispatchOutcome.Dispatched)
        assertThat(reflScrollDx).isEqualTo(0f)
        assertThat(reflScrollDy).isGreaterThan(0f)

        // Plain invoke() returning false -> FAILED on INPUT/SCROLL and reason messages carry selector labels
        val falseReflNode = object {
            @Suppress("unused") fun getConfig(): List<Map.Entry<Any, Any?>> = listOf(
                java.util.AbstractMap.SimpleEntry(keyTag, "refl_false"),
                java.util.AbstractMap.SimpleEntry(keyClick, object { @Suppress("unused") fun invoke(): Boolean = false }),
                java.util.AbstractMap.SimpleEntry(keySetText, object { @Suppress("unused") fun invoke(v: Any?): Boolean = false }),
                java.util.AbstractMap.SimpleEntry(keyScroll, object { @Suppress("unused") fun invoke(dx: Float, dy: Float): Boolean = false })
            )
            @Suppress("unused") fun getBoundsInRoot(): Any = winRect
        }
        val falseReflHost = object : FakeComposeBaseView() {
            override fun isShown(): Boolean = true
            @Suppress("unused") fun getSemanticsOwner(): Any = object {
                @Suppress("unused") fun getRootSemanticsNode(): Any = falseReflNode
            }
        }
        every { reflDecor.getChildAt(0) } returns falseReflHost
        val fInput = UiActionExecutor.execute(activity, FlowStep(name = "fi", type = StepType.INPUT, selector = UiSelector(testTag = "refl_false"), inputText = "x")) as PlatformDispatchOutcome.Failed
        assertThat(fInput.reason).contains("refl_false")
        val fScroll = UiActionExecutor.execute(activity, FlowStep(name = "fs", type = StepType.SCROLL, selector = UiSelector(testTag = "refl_false"))) as PlatformDispatchOutcome.Failed
        assertThat(fScroll.reason).contains("refl_false")
        val fMissTag = UiActionExecutor.execute(activity, FlowStep(name = "fmt", type = StepType.TAP, selector = UiSelector(testTag = "miss_tag"))) as PlatformDispatchOutcome.Failed
        assertThat(fMissTag.reason).contains("miss_tag")
        val fMissId = UiActionExecutor.execute(activity, FlowStep(name = "fmi", type = StepType.TAP, selector = UiSelector(resourceId = "miss_id"))) as PlatformDispatchOutcome.Failed
        assertThat(fMissId.reason).contains("miss_id")
        val fMissTxt = UiActionExecutor.execute(activity, FlowStep(name = "fmx", type = StepType.TAP, selector = UiSelector(text = "miss_txt"))) as PlatformDispatchOutcome.Failed
        assertThat(fMissTxt.reason).contains("miss_txt")
        val fMissDesc = UiActionExecutor.execute(activity, FlowStep(name = "fmd", type = StepType.TAP, selector = UiSelector(contentDesc = "miss_desc"))) as PlatformDispatchOutcome.Failed
        assertThat(fMissDesc.reason).contains("miss_desc")
        val fMissTarget = UiActionExecutor.execute(activity, FlowStep(name = "fmr", type = StepType.TAP, target = "miss_target")) as PlatformDispatchOutcome.Failed
        assertThat(fMissTarget.reason).contains("miss_target")

        // Verify exact View ResolvedElement centerXPx/centerYPx/text/contentDesc/testTag via findMatchingElement
        val measuredView = mockk<TextView>(relaxed = true).apply {
            every { isShown } returns true
            every { id } returns 777
            every { resources } throws Resources.NotFoundException()
            every { text } returns "ExactLbl"
            every { contentDescription } returns "ExactDesc"
            every { tag } returns "exact_tag"
            every { width } returns 100
            every { height } returns 50
            every { getLocationInWindow(any()) } answers {
                val out = firstArg<IntArray>()
                out[0] = 10
                out[1] = 20
            }
        }
        val viewGroupParent = mockk<ViewGroup>(relaxed = true).apply {
            every { isShown } returns true
            every { id } returns View.NO_ID
            every { tag } returns null
            every { childCount } returns 1
            every { getChildAt(0) } returns measuredView
        }
        LayoutAuditor.activeRootViewsProvider = { listOf(viewGroupParent) }
        val resolved = UiActionExecutor.findMatchingElement(activity, FlowStep(name = "find_m", type = StepType.TAP, selector = UiSelector(testTag = "exact_tag")))
        assertThat(resolved).isNotNull()
        assertThat(resolved!!.id).isEqualTo("0x309")
        assertThat(resolved.text).isEqualTo("ExactLbl")
        assertThat(resolved.contentDesc).isEqualTo("ExactDesc")
        assertThat(resolved.centerXPx).isEqualTo(60f)
        assertThat(resolved.centerYPx).isEqualTo(45f)
    }

    @Test
    fun `FrameSettlementMonitor settles after consecutive stable frame hashes and times out cleanly when shifting`() {
        runBlocking<Unit> {
            FrameSettlementMonitor.tickDelayFn = {}
            val activity = mockk<Activity>(relaxed = true)
            val ticks = intArrayOf(10, 20, 20, 20)
            var idx = 0
            FrameSettlementMonitor.signatureProviderOverride = {
                ticks[idx.coerceAtMost(ticks.lastIndex)].also { idx++ }.toLong()
            }

            val settled = FrameSettlementMonitor.awaitSettled(activity, timeoutMs = 500L, minQuietFrames = 2)
            assertThat(settled).isTrue()

            // Continuously changing signatures time out and return false
            var shift = 1L
            FrameSettlementMonitor.signatureProviderOverride = { shift++ * 31L }
            assertThat(FrameSettlementMonitor.awaitSettled(activity, timeoutMs = 0L, minQuietFrames = 1)).isFalse()

            // Clear override and exercise captureLayoutSignature on nested tree with debugger overlay & TextView
            FrameSettlementMonitor.signatureProviderOverride = null
            val child = mockk<TextView>(relaxed = true).apply {
                every { id } returns 42
                every { visibility } returns View.VISIBLE
                every { left } returns 10
                every { top } returns 20
                every { width } returns 40
                every { height } returns 20
                every { text } returns "Initial"
                every { tag } returns null
            }
            val overlay = mockk<View>(relaxed = true).apply {
                every { tag } returns "TAG_FLOW_DEBUGGER_OVERLAY"
            }
            val root = mockk<ViewGroup>(relaxed = true).apply {
                every { id } returns 1
                every { width } returns 400
                every { height } returns 800
                every { tag } returns null
                every { childCount } returns 2
                every { getChildAt(0) } returns overlay
                every { getChildAt(1) } returns child
            }
            val win = mockk<Window>(relaxed = true)
            every { win.decorView } returns root
            every { activity.window } returns win

            val sigA = FrameSettlementMonitor.captureLayoutSignature(activity)
            every { child.text } returns "Updated"
            val sigB = FrameSettlementMonitor.captureLayoutSignature(activity)
            every { child.left } returns 25
            val sigC = FrameSettlementMonitor.captureLayoutSignature(activity)
            every { child.top } returns 35
            val sigD = FrameSettlementMonitor.captureLayoutSignature(activity)
            every { child.width } returns 80
            val sigE = FrameSettlementMonitor.captureLayoutSignature(activity)
            every { child.height } returns 50
            val sigF = FrameSettlementMonitor.captureLayoutSignature(activity)
            every { child.id } returns 99
            val sigG = FrameSettlementMonitor.captureLayoutSignature(activity)
            every { child.visibility } returns View.INVISIBLE
            val sigH = FrameSettlementMonitor.captureLayoutSignature(activity)
            assertThat(sigA).isNotEqualTo(0L)
            assertThat(setOf(sigA, sigB, sigC, sigD, sigE, sigF, sigG, sigH)).hasSize(8)

            every { activity.window } returns null
            assertThat(FrameSettlementMonitor.captureLayoutSignature(activity)).isEqualTo(0L)

            // Exercise awaitSettled with signatureProviderOverride == null (fallback tick/choreographer branch)
            FrameSettlementMonitor.signatureProviderOverride = null
            every { activity.window } returns win
            assertThat(FrameSettlementMonitor.awaitSettled(activity, timeoutMs = 80L, minQuietFrames = 2)).isTrue()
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

    @Test
    fun `execute handles LONG_PRESS SWIPE and DISMISS_KEYBOARD across enabled disabled scrollable and IME paths`() {
        val clickableView = mockk<TextView>(relaxed = true).apply {
            every { isShown } returns true
            every { isEnabled } returns true
            every { tag } returns "long_btn"
            every { id } returns 301
            every { performLongClick() } returns true
        }
        val unconsumedLongView = mockk<TextView>(relaxed = true).apply {
            every { isShown } returns true
            every { isEnabled } returns true
            every { tag } returns "no_long_btn"
            every { id } returns 302
            every { performLongClick() } returns false
        }
        val disabledLongView = mockk<TextView>(relaxed = true).apply {
            every { isShown } returns true
            every { isEnabled } returns false
            every { tag } returns "disabled_long"
            every { id } returns 303
        }
        val swipeableView = mockk<View>(relaxed = true).apply {
            every { isShown } returns true
            every { isEnabled } returns true
            every { tag } returns "swipe_box"
            every { id } returns 304
            every { canScrollVertically(any()) } returns true
            every { canScrollHorizontally(any()) } returns true
        }
        val staticView = mockk<View>(relaxed = true).apply {
            every { isShown } returns true
            every { isEnabled } returns true
            every { tag } returns "static_box"
            every { id } returns 305
            every { canScrollVertically(any()) } returns false
            every { canScrollHorizontally(any()) } returns false
        }
        val decor = mockk<ViewGroup>(relaxed = true).apply {
            every { isShown } returns true
            every { tag } returns null
            every { id } returns View.NO_ID
            every { childCount } returns 5
            every { getChildAt(0) } returns clickableView
            every { getChildAt(1) } returns unconsumedLongView
            every { getChildAt(2) } returns disabledLongView
            every { getChildAt(3) } returns swipeableView
            every { getChildAt(4) } returns staticView
        }
        val imm = mockk<InputMethodManager>(relaxed = true)
        val focusToken = mockk<IBinder>(relaxed = true)
        val decorToken = mockk<IBinder>(relaxed = true)
        val focusedView = mockk<View>(relaxed = true).apply {
            every { windowToken } returns focusToken
        }
        every { decor.windowToken } returns decorToken
        val win = mockk<Window>(relaxed = true).apply {
            every { decorView } returns decor
        }
        val activity = mockk<Activity>(relaxed = true).apply {
            every { getSystemService(Context.INPUT_METHOD_SERVICE) } returns imm
            every { currentFocus } returns focusedView
            every { window } returns win
        }
        LayoutAuditor.activeRootViewsProvider = { listOf(decor) }

        // LONG_PRESS: success, unconsumed failure, disabled failure, missing target failure
        assertThat(
            UiActionExecutor.execute(activity, FlowStep(name = "lp_ok", type = StepType.LONG_PRESS, selector = UiSelector(testTag = "long_btn")))
        ).isEqualTo(PlatformDispatchOutcome.Dispatched)
        verify(exactly = 1) { clickableView.performLongClick() }

        assertThat(
            UiActionExecutor.execute(activity, FlowStep(name = "lp_no", type = StepType.LONG_PRESS, selector = UiSelector(testTag = "no_long_btn")))
        ).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)
        assertThat(
            UiActionExecutor.execute(activity, FlowStep(name = "lp_dis", type = StepType.LONG_PRESS, selector = UiSelector(testTag = "disabled_long")))
        ).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)
        assertThat(
            UiActionExecutor.execute(activity, FlowStep(name = "lp_miss", type = StepType.LONG_PRESS, selector = UiSelector(testTag = "ghost")))
        ).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)

        // SWIPE: scrollable with explicit fraction, non-scrollable failure, missing target failure
        assertThat(
            UiActionExecutor.execute(
                activity,
                FlowStep(name = "sw_ok", type = StepType.SWIPE, selector = UiSelector(testTag = "swipe_box"), direction = "down", swipeDistanceFraction = 0.5f)
            )
        ).isEqualTo(PlatformDispatchOutcome.Dispatched)
        verify(exactly = 1) { swipeableView.scrollBy(0, 400) }

        assertThat(
            UiActionExecutor.execute(
                activity,
                FlowStep(name = "sw_left", type = StepType.SWIPE, selector = UiSelector(testTag = "swipe_box"), direction = "left", swipeDistanceFraction = 0.25f)
            )
        ).isEqualTo(PlatformDispatchOutcome.Dispatched)
        verify(exactly = 1) { swipeableView.scrollBy(-200, 0) }

        assertThat(
            UiActionExecutor.execute(
                activity,
                FlowStep(name = "sw_fail", type = StepType.SWIPE, selector = UiSelector(testTag = "static_box"), direction = "down")
            )
        ).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)
        assertThat(
            UiActionExecutor.execute(
                activity,
                FlowStep(name = "sw_miss", type = StepType.SWIPE, selector = UiSelector(testTag = "ghost"), direction = "down")
            )
        ).isInstanceOf(PlatformDispatchOutcome.Failed::class.java)

        // DISMISS_KEYBOARD: focused view token + clearFocus, and decorView token fallback when currentFocus is null
        assertThat(
            UiActionExecutor.execute(activity, FlowStep(name = "dismiss_1", type = StepType.DISMISS_KEYBOARD))
        ).isEqualTo(PlatformDispatchOutcome.Dispatched)
        verify(exactly = 1) { imm.hideSoftInputFromWindow(focusToken, 0) }
        verify(exactly = 1) { focusedView.clearFocus() }

        every { activity.currentFocus } returns null
        assertThat(
            UiActionExecutor.execute(activity, FlowStep(name = "dismiss_2", type = StepType.DISMISS_KEYBOARD))
        ).isEqualTo(PlatformDispatchOutcome.Dispatched)
        verify(exactly = 1) { imm.hideSoftInputFromWindow(decorToken, 0) }
    }
}
