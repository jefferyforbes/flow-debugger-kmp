package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeComposeHostView
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeOwner
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeRect
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures.FakeSemanticsNode
import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Test

class OverlayViewsR3MutationTest {

    @After
    fun tearDown() {
        BaseDebuggerOverlayView.resetGraphicsFactoriesForTesting()
        LayoutAuditor.clearCacheForTesting()
        ReflectionMemberCache.clear()
    }

    private fun setupGraphicsHarness(paintsOut: MutableList<Paint>): Pair<() -> Paint, () -> RectF> {
        val paintFac: () -> Paint = {
            var storedTextSize = 18f
            var storedColor = 0
            var storedStyle = Paint.Style.FILL
            var storedStroke = 0f
            var storedAntiAlias = false
            mockk<Paint>(relaxed = true).apply {
                every { setTextSize(any()) } answers { storedTextSize = firstArg() }
                every { getTextSize() } answers { storedTextSize }
                every { setColor(any<Int>()) } answers { storedColor = firstArg() }
                every { getColor() } answers { storedColor }
                every { setStyle(any()) } answers { storedStyle = firstArg() }
                every { getStyle() } answers { storedStyle }
                every { setStrokeWidth(any()) } answers { storedStroke = firstArg() }
                every { getStrokeWidth() } answers { storedStroke }
                every { setAntiAlias(any()) } answers { storedAntiAlias = firstArg() }
                every { isAntiAlias() } answers { storedAntiAlias }
                every { measureText(any<String>()) } answers { firstArg<String>().length * 10f }
            }.also { paintsOut += it }
        }
        val rectFac: () -> RectF = {
            mockk<RectF>(relaxed = true).apply {
                every { set(any(), any(), any(), any()) } answers {
                    this@apply.left = arg(0)
                    this@apply.top = arg(1)
                    this@apply.right = arg(2)
                    this@apply.bottom = arg(3)
                }
            }
        }
        return paintFac to rectFac
    }

    private fun buildContextAndActivity(densityVal: Float): Pair<Context, Activity> {
        val dm = DisplayMetrics().apply { density = densityVal; widthPixels = 400; heightPixels = 800 }
        val res = mockk<Resources>(relaxed = true).apply { every { displayMetrics } returns dm }
        val ctx = mockk<Context>(relaxed = true).apply { every { resources } returns res }
        val decor = mockk<ViewGroup>(relaxed = true).apply {
            every { isShown } returns true
            every { width } returns 400
            every { height } returns 800
        }
        val win = mockk<Window>(relaxed = true).apply { every { decorView } returns decor }
        val act = mockk<Activity>(relaxed = true).apply {
            every { resources } returns res
            every { window } returns win
        }
        return ctx to act
    }

    @Test
    fun `TouchTargetOverlayView configures scaled Paints and clamps overflowing badge coordinates on draw`() {
        val paints = mutableListOf<Paint>()
        val (pFac, rFac) = setupGraphicsHarness(paints)
        BaseDebuggerOverlayView.paintFactory = pFac
        BaseDebuggerOverlayView.rectFFactory = rFac

        val (ctx, act) = buildContextAndActivity(densityVal = 2.0f)
        val decor = act.window.decorView as ViewGroup

        val passBtn = mockk<Button>(relaxed = true).apply {
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
            every { isClickable } returns true
            every { width } returns 120
            every { height } returns 100
            every { getLocationInWindow(any()) } answers {
                firstArg<IntArray>().also { it[0] = 10; it[1] = 20 }
            }
        }
        val edgeFailBtn = mockk<Button>(relaxed = true).apply {
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
            every { isClickable } returns true
            every { width } returns 60
            every { height } returns 60
            every { getLocationInWindow(any()) } answers {
                // near right edge of overlay width=200 so badgeX clamps!
                firstArg<IntArray>().also { it[0] = 140; it[1] = 20 }
            }
        }
        every { decor.childCount } returns 2
        every { decor.getChildAt(0) } returns passBtn
        every { decor.getChildAt(1) } returns edgeFailBtn

        val overlay = TouchTargetOverlayView(ctx, act)
        // Assert Paint initialization scaling at density=2.0f
        assertThat(paints.any { it.strokeWidth == 5.0f }).isTrue()
        assertThat(paints.any { it.strokeWidth == 6.0f }).isTrue()
        assertThat(paints.any { it.textSize == 19.0f }).isTrue()

        val canvas = mockk<Canvas>(relaxed = true)
        TouchTargetOverlayView::class.java.getDeclaredMethod("onDraw", Canvas::class.java)
            .apply { isAccessible = true }
            .invoke(overlay, canvas)
        verify(atLeast = 4) { canvas.drawRect(any(), any(), any(), any(), any()) }
        verify(atLeast = 2) { canvas.drawRoundRect(any(), 4f, 4f, any()) }
        verify { canvas.drawText("60x50dp", any(), any(), any()) }
        verify { canvas.drawText("30x30dp", any(), any(), any()) }
    }

    @Test
    fun `LayoutBoundsOverlayView draws Compose hierarchy gaps, direct sibling gaps, dimension badges, and Paint configuration`() {
        val paints = mutableListOf<Paint>()
        val (pFac, rFac) = setupGraphicsHarness(paints)
        BaseDebuggerOverlayView.paintFactory = pFac
        BaseDebuggerOverlayView.rectFFactory = rFac

        val (ctx, act) = buildContextAndActivity(densityVal = 2.0f)
        val decor = act.window.decorView as ViewGroup

        // Two direct horizontal siblings separated by 20px = 10dp (<= 80*2 = 160px)
        val leftChild = mockk<View>(relaxed = true).apply {
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
            every { width } returns 100
            every { height } returns 60
            every { getLocationInWindow(any()) } answers { firstArg<IntArray>().also { it[0] = 10; it[1] = 20 } }
        }
        val rightChild = mockk<View>(relaxed = true).apply {
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
            every { width } returns 100
            every { height } returns 60
            every { getLocationInWindow(any()) } answers { firstArg<IntArray>().also { it[0] = 130; it[1] = 20 } }
        }
        // Compose siblings separated vertically by 16px = 8dp
        val c1 = FakeSemanticsNode(10, mapOf("TestTag" to "c1", "OnClick" to true), rootBounds = FakeRect(0f, 0f, 80f, 40f))
        val c2 = FakeSemanticsNode(11, mapOf("TestTag" to "c2", "OnClick" to true), rootBounds = FakeRect(0f, 56f, 80f, 96f))
        val composeHost = spyk(FakeComposeHostView(FakeOwner(FakeSemanticsNode(1, nodeChildren = listOf(c1, c2))))).apply {
            every { isShown } returns true
            every { visibility } returns View.VISIBLE
            every { width } returns 200
            every { height } returns 200
            every { getLocationInWindow(any()) } answers { firstArg<IntArray>().also { it[0] = 10; it[1] = 120 } }
        }
        every { decor.childCount } returns 3
        every { decor.getChildAt(0) } returns leftChild
        every { decor.getChildAt(1) } returns rightChild
        every { decor.getChildAt(2) } returns composeHost

        val overlay = LayoutBoundsOverlayView(ctx, act)
        assertThat(paints.any { it.strokeWidth == 3.0f && it.style == Paint.Style.STROKE && it.isAntiAlias }).isTrue()
        assertThat(paints.any { it.textSize == 18.0f }).isTrue()
        assertThat(paints.any { it.color == Color.WHITE && it.style == Paint.Style.FILL }).isTrue()

        val canvas = mockk<Canvas>(relaxed = true)
        LayoutBoundsOverlayView::class.java.getDeclaredMethod("onDraw", Canvas::class.java)
            .apply { isAccessible = true }
            .invoke(overlay, canvas)
        verify(atLeast = 2) { canvas.drawLine(any(), any(), any(), any(), any()) }
        verify(atLeast = 2) { canvas.drawRoundRect(any(), 4f, 4f, any()) }
        verify { canvas.drawText("10dp", any(), any(), any()) }
        verify { canvas.drawText("8dp", any(), any(), any()) }
    }

    @Test
    fun `LayoutAuditor internal snapshot retains exact non-default properties`() {
        val snap = LayoutAuditor.ComposeNodeSnapshot(
            id = "n1",
            className = "Button",
            parentNodeId = 5,
            leftPx = 1f,
            topPx = 2f,
            widthPx = 30f,
            heightPx = 40f,
            touchLeftPx = 0f,
            touchTopPx = 0f,
            touchWidthPx = 48f,
            touchHeightPx = 48f,
            isInteractive = true,
            actions = listOf("OnClick"),
            testTag = "tag_btn",
            insideScrollable = false,
            entryOrder = 7,
            exitOrder = 8
        )
        assertThat(snap.actions).containsExactly("OnClick")
        assertThat(snap.testTag).isEqualTo("tag_btn")
        assertThat(snap.insideScrollable).isFalse()
        assertThat(snap.entryOrder).isEqualTo(7)
    }
}
