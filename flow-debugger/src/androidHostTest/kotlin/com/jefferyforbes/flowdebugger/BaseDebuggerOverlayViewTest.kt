package com.jefferyforbes.flowdebugger

import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import com.jefferyforbes.flowdebugger.inspector.BaseDebuggerOverlayView
import com.jefferyforbes.flowdebugger.inspector.LayoutAuditor
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BaseDebuggerOverlayViewTest {

    internal class TestDebuggerOverlayView(
        context: Context,
        activity: Activity
    ) : BaseDebuggerOverlayView(context, activity) {

        var beforeRebuildCount = 0
            private set
        var hostNodesExtractedCalls = 0
            private set
        val lastExtractedHostSizes = mutableListOf<Int>()

        var fakeVisibility: Int = VISIBLE
        var fakeVto: ViewTreeObserver? = null
        var fakeResources: Resources? = null
        var fakeRootX: Int = 0
        var fakeRootY: Int = 0
        var postDelayedResult: Boolean = true
        var postInvalidateCount: Int = 0
            private set
        var removedCount: Int = 0
            private set
        val scheduledRunnables = mutableListOf<Pair<Runnable, Long>>()

        companion object {
            val lastClickableCalls = mutableListOf<Boolean>()
            val lastFocusableCalls = mutableListOf<Boolean>()
        }

        override fun setClickable(clickable: Boolean) {
            lastClickableCalls.add(clickable)
            super.setClickable(clickable)
        }

        override fun setFocusable(focusable: Boolean) {
            lastFocusableCalls.add(focusable)
            super.setFocusable(focusable)
        }

        override fun getVisibility(): Int = fakeVisibility

        override fun setVisibility(visibility: Int) {
            fakeVisibility = visibility
        }

        override fun getViewTreeObserver(): ViewTreeObserver = fakeVto ?: super.getViewTreeObserver()

        override fun getResources(): Resources? = fakeResources

        override fun getLocationInWindow(outLocation: IntArray) {
            outLocation[0] = fakeRootX
            outLocation[1] = fakeRootY
        }

        override fun postInvalidate() {
            postInvalidateCount++
        }

        override fun postDelayed(action: Runnable?, delayMillis: Long): Boolean {
            if (action != null && postDelayedResult) {
                scheduledRunnables.add(action to delayMillis)
            }
            return postDelayedResult
        }

        override fun removeCallbacks(action: Runnable?): Boolean {
            removedCount++
            return if (action != null) {
                scheduledRunnables.removeAll { it.first === action }
            } else {
                false
            }
        }

        override fun onBeforeComposeCacheRebuild() {
            beforeRebuildCount++
        }

        override fun onComposeHostNodesExtracted(hostNodes: List<LayoutAuditor.ComposeNodeSnapshot>) {
            hostNodesExtractedCalls++
            lastExtractedHostSizes.add(hostNodes.size)
        }

        fun exposedDensityFactor(): Float = densityFactor

        fun exposedResolveActiveDensity(): Float = resolveActiveDensity()

        fun exposedIsCacheValid(): Boolean = isCacheValid

        fun exposedRootLocation(): IntArray = rootLocation

        fun exposedVisibleViewsBuffer(): MutableList<View> = visibleViewsBuffer

        fun exposedCollectVisibleViews(view: View?, result: MutableList<View>) {
            collectVisibleViews(view, result)
        }

        fun triggerAttachedToWindow() = onAttachedToWindow()

        fun triggerDetachedFromWindow() = onDetachedFromWindow()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
        }
    }

    private interface SemanticsOwnerContract {
        fun getUnmergedRootSemanticsNode(): SemanticsNodeContract
    }

    private interface SemanticsNodeContract {
        fun getId(): Int
        fun getBoundsInRoot(): BoundsRectContract
        fun getTouchBoundsInRoot(): BoundsRectContract?
        fun getConfig(): Iterable<SemanticsEntryContract>
        fun getReplacedChildren(): List<SemanticsNodeContract>
    }

    private interface BoundsRectContract {
        fun getLeft(): Float
        fun getTop(): Float
        fun getRight(): Float
        fun getBottom(): Float
    }

    private interface SemanticsEntryContract {
        fun getKey(): SemanticsKeyContract
        fun getValue(): Any?
    }

    private interface SemanticsKeyContract {
        fun getName(): String
    }

    private abstract class ComposeHostViewContract(context: Context) : View(context) {
        abstract fun getSemanticsOwner(): SemanticsOwnerContract
    }

    private var currentTimeMs = 1_000L

    @Before
    fun setUp() {
        LayoutAuditor.clearCacheForTesting()
        TestDebuggerOverlayView.lastClickableCalls.clear()
        TestDebuggerOverlayView.lastFocusableCalls.clear()
        currentTimeMs = 1_000L
    }

    @After
    fun tearDown() {
        BaseDebuggerOverlayView.resetGraphicsFactoriesForTesting()
        unmockkAll()
        LayoutAuditor.clearCacheForTesting()
    }

    @Test
    fun `constructor disables clickable and focusable and exposes throttle constant`() {
        // Arrange
        val context = mockk<Context>(relaxed = true)
        val activity = mockActivityWithDecor(mockk<ViewGroup>(relaxed = true), density = 2.5f)
        TestDebuggerOverlayView.lastClickableCalls.clear()
        TestDebuggerOverlayView.lastFocusableCalls.clear()

        // Act
        val overlay = TestDebuggerOverlayView(context, activity)

        // Assert
        assertEquals(100L, BaseDebuggerOverlayView.CACHE_THROTTLE_MS)
        assertEquals(listOf(false), TestDebuggerOverlayView.lastClickableCalls)
        assertEquals(listOf(false), TestDebuggerOverlayView.lastFocusableCalls)
        assertEquals(2.5f, overlay.exposedDensityFactor(), 0.001f)
    }

    @Test
    fun `onScrollChanged performs leading rebuild and coalesces trailing refresh within 100ms window`() {
        // Arrange
        val (overlay, _) = createOverlayHarness()
        overlay.fakeVisibility = View.VISIBLE

        // Act: leading event at t = 1000ms
        currentTimeMs = 1_000L
        overlay.onScrollChanged()

        // Assert leading
        assertEquals(1, overlay.beforeRebuildCount)
        assertTrue(overlay.exposedIsCacheValid())
        assertEquals(0, overlay.scheduledRunnables.size)
        assertEquals(1, overlay.postInvalidateCount)

        // Act: throttled events at t = 1040ms and t = 1070ms
        currentTimeMs = 1_040L
        overlay.onScrollChanged()
        currentTimeMs = 1_070L
        overlay.onScrollChanged()

        // Assert single trailing Runnable scheduled with remaining 60ms
        assertEquals(1, overlay.beforeRebuildCount)
        assertEquals(1, overlay.scheduledRunnables.size)
        assertEquals(60L, overlay.scheduledRunnables.single().second)
        assertEquals(3, overlay.postInvalidateCount)

        // Act: trailing timer fires at t = 1100ms
        currentTimeMs = 1_100L
        val trailing = overlay.scheduledRunnables.removeAt(0).first
        trailing.run()

        // Assert trailing rebuild executed and refreshed window
        assertEquals(2, overlay.beforeRebuildCount)
        assertEquals(4, overlay.postInvalidateCount)
    }

    @Test
    fun `onGlobalLayout respects exact 100ms debounce boundaryCases`() {
        // Arrange
        val boundaryCases = listOf(0L, 99L, 100L, 101L)

        for (elapsed in boundaryCases) {
            currentTimeMs = 5_000L
            val (overlay, _) = createOverlayHarness()
            overlay.fakeVisibility = View.VISIBLE

            // Trigger initial leading rebuild at t = 5000ms
            overlay.onGlobalLayout()
            assertEquals(1, overlay.beforeRebuildCount)

            // Act: advance clock by exact boundary elapsed ms
            currentTimeMs = 5_000L + elapsed
            overlay.onGlobalLayout()

            // Assert
            if (elapsed >= BaseDebuggerOverlayView.CACHE_THROTTLE_MS) {
                assertEquals("elapsed=$elapsed should trigger immediate rebuild", 2, overlay.beforeRebuildCount)
                assertEquals("elapsed=$elapsed should not schedule trailing runnable", 0, overlay.scheduledRunnables.size)
            } else {
                assertEquals("elapsed=$elapsed should remain throttled", 1, overlay.beforeRebuildCount)
                assertEquals("elapsed=$elapsed should schedule trailing runnable", 1, overlay.scheduledRunnables.size)
                assertEquals((100L - elapsed).coerceAtLeast(1L), overlay.scheduledRunnables.single().second)
            }
        }
    }

    @Test
    fun `leading rebuild after throttle window cancels pending trailing runnable`() {
        // Arrange
        val (overlay, _) = createOverlayHarness()
        overlay.fakeVisibility = View.VISIBLE

        currentTimeMs = 2_000L
        overlay.onScrollChanged()
        currentTimeMs = 2_030L
        overlay.onScrollChanged()
        assertEquals(1, overlay.scheduledRunnables.size)

        // Act: scroll again at t = 2100ms before trailing runnable runs
        currentTimeMs = 2_100L
        overlay.onScrollChanged()

        // Assert
        assertEquals(2, overlay.beforeRebuildCount)
        assertEquals(0, overlay.scheduledRunnables.size)
        assertTrue(overlay.removedCount >= 1)
    }

    @Test
    fun `postDelayed returning false does not permanently suppress future trailing scheduling`() {
        // Arrange
        val (overlay, _) = createOverlayHarness(postDelayedResult = false)
        overlay.fakeVisibility = View.VISIBLE

        // Act
        currentTimeMs = 3_000L
        overlay.onScrollChanged()
        currentTimeMs = 3_040L
        overlay.onScrollChanged()
        assertEquals(0, overlay.scheduledRunnables.size)

        // Enable postDelayed and retry at t = 3060ms
        overlay.postDelayedResult = true
        currentTimeMs = 3_060L
        overlay.onScrollChanged()

        // Assert
        assertEquals(1, overlay.scheduledRunnables.size)
        assertEquals(40L, overlay.scheduledRunnables.single().second)
    }

    @Test
    fun `non-monotonic clock movement clamps trailing refresh delay to throttle window`() {
        // Arrange
        val (overlay, _) = createOverlayHarness()
        overlay.fakeVisibility = View.VISIBLE
        currentTimeMs = 5_000L
        overlay.onScrollChanged()
        assertEquals(1, overlay.beforeRebuildCount)

        // Act: simulate clock moving backwards by 250ms
        currentTimeMs = 4_750L
        overlay.onScrollChanged()

        // Assert
        assertEquals(1, overlay.scheduledRunnables.size)
        assertEquals(BaseDebuggerOverlayView.CACHE_THROTTLE_MS, overlay.scheduledRunnables.single().second)
    }

    @Test
    fun `non-visible overlay ignores scroll and layout events and stale trailing runnable`() {
        // Arrange
        val (overlay, _) = createOverlayHarness()
        overlay.fakeVisibility = View.VISIBLE

        currentTimeMs = 4_000L
        overlay.onScrollChanged()
        currentTimeMs = 4_020L
        overlay.onScrollChanged()
        val capturedTrailing = overlay.scheduledRunnables.single().first

        // Act: switch to GONE then invoke scroll/layout and stale runnable
        overlay.fakeVisibility = View.GONE
        overlay.onScrollChanged()
        overlay.onGlobalLayout()
        capturedTrailing.run()

        // Assert: no extra rebuild or postInvalidate after the initial leading + throttled calls
        assertEquals(1, overlay.beforeRebuildCount)
        assertEquals(2, overlay.postInvalidateCount)
    }

    @Test
    fun `onAttachedToWindow and onDetachedFromWindow manage tree observer and cancel pending callbacks`() {
        // Arrange
        val (overlay, vto) = createOverlayHarness()
        overlay.fakeVisibility = View.VISIBLE

        // Act: attach while VISIBLE
        overlay.triggerAttachedToWindow()

        // Assert attach
        verify(exactly = 1) { vto.addOnScrollChangedListener(overlay) }
        verify(exactly = 1) { vto.addOnGlobalLayoutListener(overlay) }
        assertEquals(1, overlay.beforeRebuildCount)
        assertTrue(overlay.exposedIsCacheValid())

        // Schedule trailing refresh then detach
        overlay.exposedVisibleViewsBuffer().add(mockk(relaxed = true))
        overlay.cachedComposeNodes.add(
            LayoutAuditor.ComposeNodeSnapshot("n1", "Box", 0, 0f, 0f, 10f, 10f, 0f, 0f, 10f, 10f, false)
        )
        currentTimeMs = 1_050L
        overlay.onScrollChanged()
        assertEquals(1, overlay.scheduledRunnables.size)

        // Act: detach
        overlay.triggerDetachedFromWindow()

        // Assert detach cleanup
        assertFalse(overlay.exposedIsCacheValid())
        assertTrue(overlay.exposedVisibleViewsBuffer().isEmpty())
        assertTrue(overlay.cachedComposeNodes.isEmpty())
        assertEquals(0, overlay.scheduledRunnables.size)
        assertTrue(overlay.removedCount >= 1)
        verify(exactly = 1) { vto.removeOnScrollChangedListener(overlay) }
        verify(exactly = 1) { vto.removeOnGlobalLayoutListener(overlay) }

        // Detaching a second time when already detached does not double-remove VTO listeners
        overlay.triggerDetachedFromWindow()
        verify(exactly = 1) { vto.removeOnScrollChangedListener(overlay) }
    }

    @Test
    fun `onAttachedToWindow skips observer and cache rebuild when overlay is not visible or vto dead`() {
        // Arrange
        val (overlay, vto) = createOverlayHarness(vtoAlive = false)
        overlay.fakeVisibility = View.GONE

        // Act
        overlay.triggerAttachedToWindow()

        // Assert
        assertEquals(0, overlay.beforeRebuildCount)
        assertFalse(overlay.exposedIsCacheValid())
        verify(exactly = 0) { vto.addOnScrollChangedListener(any()) }

        // Act: visible but dead VTO still rebuilds cache without registering dead VTO
        overlay.fakeVisibility = View.VISIBLE
        overlay.triggerAttachedToWindow()
        assertEquals(1, overlay.beforeRebuildCount)
        verify(exactly = 0) { vto.addOnScrollChangedListener(any()) }
    }

    @Test
    fun `onVisibilityChanged handles foreign view no-op, VISIBLE setup, and GONE teardown`() {
        // Arrange
        val (overlay, vto) = createOverlayHarness()
        val otherView = mockk<View>(relaxed = true)

        // Act: foreign view
        overlay.onVisibilityChanged(otherView, View.VISIBLE)

        // Assert no-op
        assertEquals(0, overlay.beforeRebuildCount)
        assertEquals(0, overlay.postInvalidateCount)
        verify(exactly = 0) { vto.addOnScrollChangedListener(any()) }

        // Act: self VISIBLE (and duplicate attach guard)
        overlay.onVisibilityChanged(overlay, View.VISIBLE)
        overlay.onVisibilityChanged(overlay, View.VISIBLE)
        assertEquals(2, overlay.beforeRebuildCount)
        assertEquals(2, overlay.postInvalidateCount)
        verify(exactly = 1) { vto.addOnScrollChangedListener(overlay) }

        // Schedule trailing callback while visible
        overlay.exposedVisibleViewsBuffer().add(mockk(relaxed = true))
        overlay.cachedComposeNodes.add(
            LayoutAuditor.ComposeNodeSnapshot("n2", "Box", 0, 0f, 0f, 10f, 10f, 0f, 0f, 10f, 10f, false)
        )
        currentTimeMs = 1_040L
        overlay.fakeVisibility = View.VISIBLE
        overlay.onScrollChanged()
        assertEquals(1, overlay.scheduledRunnables.size)

        // Act: self GONE
        overlay.onVisibilityChanged(overlay, View.GONE)

        // Assert teardown and no extra postInvalidate on GONE
        assertFalse(overlay.exposedIsCacheValid())
        assertTrue(overlay.exposedVisibleViewsBuffer().isEmpty())
        assertTrue(overlay.cachedComposeNodes.isEmpty())
        assertEquals(0, overlay.scheduledRunnables.size)
        verify(exactly = 1) { vto.removeOnScrollChangedListener(overlay) }
        verify(exactly = 1) { vto.removeOnGlobalLayoutListener(overlay) }
        assertEquals(3, overlay.postInvalidateCount)
    }

    @Test
    fun `updateComposeNodeCache clears stale nodes, skips self decor content, and applies rootLocation offset`() {
        // Arrange
        val node = mockSemanticsNode(
            id = 42,
            left = 10f,
            top = 20f,
            right = 70f,
            bottom = 80f,
            props = mapOf("TestTag" to "pill", "OnClick" to "tap")
        )
        val rootNode = mockSemanticsNode(0, 0f, 0f, 500f, 500f, emptyMap(), listOf(node))
        val owner = mockk<SemanticsOwnerContract>()
        every { owner.getUnmergedRootSemanticsNode() } returns rootNode

        val composeHost = mockk<ComposeHostViewContract>(relaxed = true)
        every { composeHost.isShown } returns true
        every { composeHost.id } returns 999
        every { composeHost.getSemanticsOwner() } returns owner
        every { composeHost.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 50
            arr[1] = 100
        }

        val contentContainer = mockk<ViewGroup>(relaxed = true)
        every { contentContainer.isShown } returns true
        every { contentContainer.id } returns android.R.id.content
        every { contentContainer.childCount } returns 1
        every { contentContainer.getChildAt(0) } returns composeHost

        val decorView = mockk<ViewGroup>(relaxed = true)
        every { decorView.isShown } returns true
        every { decorView.id } returns 1
        every { decorView.childCount } returns 1
        every { decorView.getChildAt(0) } returns contentContainer

        val (overlay, _) = createOverlayHarness(decorView = decorView, rootX = 10, rootY = 20)

        // Act: rebuild twice to verify buffers are cleared rather than accumulated
        overlay.updateComposeNodeCache()
        overlay.updateComposeNodeCache()

        // Assert
        assertEquals(2, overlay.beforeRebuildCount)
        assertEquals(2, overlay.hostNodesExtractedCalls)
        assertEquals(listOf(1, 1), overlay.lastExtractedHostSizes)
        assertEquals(1, overlay.cachedComposeNodes.size)
        val cached = overlay.cachedComposeNodes.single()
        assertEquals(50f, cached.leftPx, 0.01f)
        assertEquals(100f, cached.topPx, 0.01f)
        assertEquals(10, overlay.exposedRootLocation()[0])
        assertEquals(20, overlay.exposedRootLocation()[1])
    }

    @Test
    fun `updateComposeNodeCache returns early when decorView is null`() {
        // Arrange
        val activity = mockk<Activity>(relaxed = true)
        every { activity.window } returns null
        val overlay = TestDebuggerOverlayView(mockk(relaxed = true), activity)

        // Act
        overlay.updateComposeNodeCache()

        // Assert
        assertEquals(0, overlay.beforeRebuildCount)
        assertFalse(overlay.exposedIsCacheValid())
    }

    @Test
    fun `densityFactor and resolveActiveDensity handle positive, zero, negative, and null resources`() {
        // Arrange: valid overlay resources + distinct activity resources
        val overlayResources = mockResourcesWithDensity(3f)
        val activityResources = mockResourcesWithDensity(2f)
        val context = mockk<Context>(relaxed = true)
        every { context.resources } returns overlayResources
        val activity = mockActivityWithDecor(mockk<ViewGroup>(relaxed = true), density = 2f)
        every { activity.resources } returns activityResources

        val overlay = TestDebuggerOverlayView(context, activity).apply {
            fakeResources = overlayResources
        }

        // Act & Assert: densityFactor uses overlay resources (3f), resolveActiveDensity uses activity resources (2f)
        assertEquals(3f, overlay.exposedDensityFactor(), 0.001f)
        assertEquals(2f, overlay.exposedResolveActiveDensity(), 0.001f)

        // Zero / negative activity density falls back to overlay densityFactor
        every { activityResources.displayMetrics } returns DisplayMetrics().apply { density = 0f }
        assertEquals(3f, overlay.exposedResolveActiveDensity(), 0.001f)

        // Null overlay resources + negative activity density falls back to 1f
        overlay.fakeResources = null
        every { activityResources.displayMetrics } returns DisplayMetrics().apply { density = -1.5f }
        assertEquals(1f, overlay.exposedDensityFactor(), 0.001f)
        assertEquals(1f, overlay.exposedResolveActiveDensity(), 0.001f)

        // Null displayMetrics everywhere falls back to 1f
        every { activity.resources } returns null
        assertEquals(1f, overlay.exposedDensityFactor(), 0.001f)
        assertEquals(1f, overlay.exposedResolveActiveDensity(), 0.001f)
    }

    @Test
    fun `collectVisibleViews skips null, hidden, and debugger overlay views and respects exact childCount bound`() {
        // Arrange
        val (overlay, _) = createOverlayHarness()
        val visibleLeaf = mockk<View>(relaxed = true)
        every { visibleLeaf.isShown } returns true
        every { visibleLeaf.tag } returns "btn"

        val hiddenLeaf = mockk<View>(relaxed = true)
        every { hiddenLeaf.isShown } returns false

        val debuggerView = mockk<View>(relaxed = true)
        every { debuggerView.isShown } returns true
        every { debuggerView.tag } returns "TAG_FLOW_DEBUGGER_DRAWER"

        val parentGroup = mockk<ViewGroup>()
        every { parentGroup.isShown } returns true
        every { parentGroup.tag } returns null
        every { parentGroup.childCount } returns 4
        every { parentGroup.getChildAt(0) } returns visibleLeaf
        every { parentGroup.getChildAt(1) } returns null
        every { parentGroup.getChildAt(2) } returns hiddenLeaf
        every { parentGroup.getChildAt(3) } returns debuggerView

        val result = mutableListOf<View>()

        // Act
        overlay.exposedCollectVisibleViews(null, result)
        overlay.exposedCollectVisibleViews(parentGroup, result)

        // Assert
        assertThat(result).containsExactly(parentGroup, visibleLeaf)
        verify(exactly = 0) { parentGroup.getChildAt(4) }
    }

    private fun createOverlayHarness(
        decorView: ViewGroup = mockk(relaxed = true),
        vtoAlive: Boolean = true,
        postDelayedResult: Boolean = true,
        rootX: Int = 0,
        rootY: Int = 0
    ): Pair<TestDebuggerOverlayView, ViewTreeObserver> {
        val context = mockk<Context>(relaxed = true)
        val activity = mockActivityWithDecor(decorView, density = 2f)
        val vto = mockk<ViewTreeObserver>(relaxed = true)
        every { vto.isAlive } returns vtoAlive

        val overlay = TestDebuggerOverlayView(context, activity).apply {
            fakeVto = vto
            fakeRootX = rootX
            fakeRootY = rootY
            this.postDelayedResult = postDelayedResult
            clockMsProvider = { currentTimeMs }
        }
        return overlay to vto
    }

    private fun mockResourcesWithDensity(densityValue: Float): Resources {
        val res = mockk<Resources>()
        val dm = DisplayMetrics().apply {
            density = densityValue
            widthPixels = 1080
            heightPixels = 1920
        }
        every { res.displayMetrics } returns dm
        return res
    }

    private fun mockActivityWithDecor(decorView: ViewGroup, density: Float): Activity {
        val activity = mockk<Activity>(relaxed = true)
        val window = mockk<Window>(relaxed = true)
        val resources = mockResourcesWithDensity(density)
        every { activity.window } returns window
        every { window.decorView } returns decorView
        every { activity.resources } returns resources
        return activity
    }

    private fun mockSemanticsNode(
        id: Int,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        props: Map<String, Any?>,
        children: List<SemanticsNodeContract> = emptyList()
    ): SemanticsNodeContract {
        val rect = mockk<BoundsRectContract>()
        every { rect.getLeft() } returns left
        every { rect.getTop() } returns top
        every { rect.getRight() } returns right
        every { rect.getBottom() } returns bottom

        val entries = props.map { (k, v) ->
            val key = mockk<SemanticsKeyContract>()
            every { key.getName() } returns k
            val entry = mockk<SemanticsEntryContract>()
            every { entry.getKey() } returns key
            every { entry.getValue() } returns v
            entry
        }

        val node = mockk<SemanticsNodeContract>()
        every { node.getId() } returns id
        every { node.getBoundsInRoot() } returns rect
        every { node.getTouchBoundsInRoot() } returns rect
        every { node.getConfig() } returns entries
        every { node.getReplacedChildren() } returns children
        return node
    }
}
