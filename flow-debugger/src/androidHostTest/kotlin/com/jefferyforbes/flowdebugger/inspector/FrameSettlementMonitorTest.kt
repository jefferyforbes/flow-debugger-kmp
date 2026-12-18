package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity; import android.os.*; import android.view.*; import android.widget.TextView
import androidx.compose.ui.semantics.*
import com.jefferyforbes.flowdebugger.FlowDebugger; import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.fixtures.ComposeSemanticsFixtures as Fix
import io.mockk.*; import java.util.concurrent.*; import kotlin.concurrent.thread; import kotlin.system.measureTimeMillis
import org.assertj.core.api.Assertions.assertThat; import org.junit.*

class FrameSettlementMonitorTest {
    @Before fun setUp() = resetAll()
    @After fun tearDown() = resetAll()
    private fun resetAll() {
        FrameSettlementMonitor.resetForTesting(); WindowRootResolver.resetForTesting(); PlatformDispatcher.clearActivityForTesting()
        FlowDebugger.resetForTesting(); ReflectionMemberCache.clear(); ComposeSemanticsRegistry.clear(); unmockkAll()
    }

    @Test
    fun `compose semantics NaN bounds and dialog root mutations alter captureLayoutSignature`() {
        val rect = Fix.FakeRect(0f, 0f, 100f, 40f); val host = Fix.FakeComposeHostView(composeOwner("Initial", 0f, rect))
        val token = mockk<IBinder>(); val decor = mockGroup(token, listOf(host)); val activity = mockActivity(decor)
        val dialogText = mockk<TextView>(relaxed = true).apply { every { text } returns "Confirm"; every { visibility } returns View.VISIBLE }
        val roots = mutableListOf<View>(decor); WindowRootResolver.sdkIntProvider = { 29 }; WindowRootResolver.windowInspectorViewsProvider = { roots }
        val sigs = mutableSetOf(FrameSettlementMonitor.captureLayoutSignature(activity))
        setOwner(host, composeOwner("Changed", 0f, Fix.FakeRect(Float.NaN, 0f, 0f, 0f))); sigs += FrameSettlementMonitor.captureLayoutSignature(activity)
        setOwner(host, composeOwner("Changed", 42f, Fix.FakeRect(0f, 10f, 100f, 50f))); sigs += FrameSettlementMonitor.captureLayoutSignature(activity)
        roots.add(mockGroup(token, listOf(dialogText))); sigs += FrameSettlementMonitor.captureLayoutSignature(activity)
        every { dialogText.text } returns "Updated"; sigs += FrameSettlementMonitor.captureLayoutSignature(activity)
        assertThat(sigs).hasSize(5)
    }

    @Test
    fun `off-main calls marshal onto main looper and wedged looper returns null within 300ms`() {
        mockkStatic(Looper::class); mockkConstructor(Handler::class)
        every { Looper.getMainLooper() } returns mockk(); every { Looper.myLooper() } returns mockk()
        every { anyConstructed<Handler>().post(any()) } answers { firstArg<Runnable>().run(); true }
        val activity = mockActivity(mockGroup(mockk(), emptyList()))
        ComposeSemanticsRegistry.registerOwner("o", mockk<SemanticsOwner>(relaxed = true).apply { every { unmergedRootSemanticsNode } returns mockk(relaxed = true) })
        PlatformDispatcher.attachActivity(activity); assertThat(PlatformSettlementMonitor.captureLayoutSignature()).isNotNull()
        verify(atLeast = 2) { anyConstructed<Handler>().post(any()) }
        every { anyConstructed<Handler>().post(any()) } returns true
        var fNull: Long? = 1L; var pNull: Long? = 1L; var fMs = 0L; var pMs = 0L; val done = CountDownLatch(1)
        thread { try { fMs = measureTimeMillis { fNull = FrameSettlementMonitor.captureLayoutSignature(activity) }; PlatformDispatcher.clearActivityForTesting(); pMs = measureTimeMillis { pNull = PlatformSettlementMonitor.captureLayoutSignature() } } finally { done.countDown() } }
        assertThat(done.await(2, TimeUnit.SECONDS)).isTrue(); assertThat(fNull).isNull(); assertThat(pNull).isNull()
        assertThat(fMs).isLessThanOrEqualTo(300L); assertThat(pMs).isLessThanOrEqualTo(300L)
    }

    private fun composeOwner(t: String, s: Float, r: Fix.FakeRect) = Fix.FakeOwner(Fix.FakeSemanticsNode(7, mapOf(Fix.FakeKeyWithField("Text") to listOf(t), Fix.FakeKeyWithField("ScrollAxisRange") to object { @Suppress("unused") fun getValue(): () -> Float = { s } }), r))
    private fun setOwner(h: Fix.FakeComposeHostView, o: Any) = Fix.FakeComposeHostView::class.java.getDeclaredField("owner").apply { isAccessible = true }.set(h, o)
    private fun mockActivity(d: View): Activity = mockk<Activity>(relaxed = true).apply { every { window } returns mockk<Window>(relaxed = true).apply { every { decorView } returns d } }
    private fun mockGroup(t: IBinder, ch: List<View>): ViewGroup = mockk<ViewGroup>(relaxed = true).apply { every { isShown } returns true; every { visibility } returns View.VISIBLE; every { applicationWindowToken } returns t; every { childCount } returns ch.size; ch.forEachIndexed { i, c -> every { getChildAt(i) } returns c } }
}
