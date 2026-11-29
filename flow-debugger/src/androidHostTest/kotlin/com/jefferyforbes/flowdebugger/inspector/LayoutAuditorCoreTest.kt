package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.content.res.Resources
import android.text.InputType
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.TextView
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Test

class LayoutAuditorCoreTest {

    @After
    fun tearDown() {
        LayoutAuditor.activeRootViewsProvider = null
        LayoutAuditor.clearCacheForTesting()
    }

    private fun stubView(
        id: Int,
        leftPx: Int,
        topPx: Int,
        wPx: Int,
        hPx: Int,
        clickable: Boolean = true
    ): View = mockk<View>(relaxed = true).apply {
        every { this@apply.id } returns id
        every { isShown } returns true
        every { visibility } returns View.VISIBLE
        every { width } returns wPx
        every { height } returns hPx
        every { isClickable } returns clickable
        every { tag } returns null
        every { getLocationInWindow(any()) } answers {
            val out = firstArg<IntArray>()
            out[0] = leftPx
            out[1] = topPx
        }
    }

    @Test
    fun `audit computes multi-window bounds 4-edge view clipping password redaction and deep breadcrumbs`() {
        val resources = mockk<Resources>(relaxed = true).apply {
            every { getResourceEntryName(10) } returns "clip_left"
            every { getResourceEntryName(11) } returns "clip_top"
            every { getResourceEntryName(12) } returns "clip_right"
            every { getResourceEntryName(13) } returns "clip_bottom"
            every { getResourceEntryName(14) } returns "tol_ok"
            every { getResourceEntryName(15) } returns "pw_tv"
        }

        val clipContainer = mockk<ViewGroup>(relaxed = true).apply {
            every { id } returns View.NO_ID
            every { isShown } returns true
            every { width } returns 200
            every { height } returns 200
            every { clipChildren } returns true
            every { tag } returns null
            every { getLocationInWindow(any()) } answers {
                val out = firstArg<IntArray>()
                out[0] = 100
                out[1] = 100
            }
        }
        val zeroW = stubView(20, 100, 100, 0, 50)
        val zeroH = stubView(21, 100, 100, 50, 0)
        val tolOk = stubView(14, 98, 98, 204, 204).apply { every { this@apply.resources } returns resources }
        val clipL = stubView(10, 96, 120, 50, 60).apply { every { this@apply.resources } returns resources }
        val clipT = stubView(11, 120, 96, 50, 60).apply { every { this@apply.resources } returns resources }
        val clipR = stubView(12, 260, 120, 50, 60).apply { every { this@apply.resources } returns resources }
        val clipB = stubView(13, 120, 260, 50, 60).apply { every { this@apply.resources } returns resources }
        val pwView = mockk<TextView>(relaxed = true).apply {
            every { id } returns 15
            every { this@apply.resources } returns resources
            every { isShown } returns true
            every { width } returns 120
            every { height } returns 100
            every { isClickable } returns true
            every { tag } returns null
            every { text } returns "secret"
            every { contentDescription } returns "PIN field"
            every { inputType } returns (InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            every { getLocationInWindow(any()) } answers {
                val out = firstArg<IntArray>()
                out[0] = 110
                out[1] = 110
            }
        }
        val clipChildrenList = listOf(zeroW, zeroH, tolOk, clipL, clipT, clipR, clipB, pwView)
        every { clipContainer.childCount } returns clipChildrenList.size
        every { clipContainer.getChildAt(any()) } answers { clipChildrenList[firstArg()] }

        var tailNode: View = clipContainer
        for (lvl in 7 downTo 1) {
            val child = tailNode
            tailNode = mockk<ViewGroup>(relaxed = true).apply {
                every { id } returns 100 + lvl
                every { this@apply.resources } returns mockk<Resources>(relaxed = true).apply {
                    every { getResourceEntryName(100 + lvl) } returns "Box$lvl"
                }
                every { isShown } returns true
                every { width } returns 800
                every { height } returns 1600
                every { clipChildren } returns false
                every { tag } returns null
                every { childCount } returns 1
                every { getChildAt(0) } returns child
            }
        }

        val primaryRoot = mockk<ViewGroup>(relaxed = true).apply {
            every { id } returns View.NO_ID
            every { isShown } returns true
            every { width } returns 800
            every { height } returns 1600
            every { clipChildren } returns false
            every { tag } returns null
            every { childCount } returns 1
            every { getChildAt(0) } returns tailNode
            every { getLocationOnScreen(any()) } answers {
                val out = firstArg<IntArray>()
                out[0] = 20
                out[1] = 40
            }
        }
        val dialogRoot = mockk<ViewGroup>(relaxed = true).apply {
            every { id } returns View.NO_ID
            every { isShown } returns true
            every { width } returns 0
            every { height } returns 0
            every { tag } returns null
            every { childCount } returns 0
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
        LayoutAuditor.activeRootViewsProvider = { listOf(primaryRoot, dialogRoot) }

        val jsonText = LayoutAuditor.audit(activity, publishToController = false)
        val report = Json.decodeFromString<LayoutAuditReport>(jsonText)

        assertThat(report.capabilities).containsExactlyInAnyOrder(
            HierarchyCapability.CLIP_BOUNDS,
            HierarchyCapability.PADDING_INSETS,
            HierarchyCapability.MULTI_WINDOW
        )
        assertThat(report.windows).hasSize(2)
        assertThat(report.windows[0].windowId).isEqualTo(0)
        assertThat(report.windows[0].boundsDp.left).isEqualTo(0)
        assertThat(report.windows[0].boundsDp.top).isEqualTo(0)
        assertThat(report.windows[0].boundsDp.width).isEqualTo(400)
        assertThat(report.windows[0].boundsDp.height).isEqualTo(800)
        assertThat(report.windows[0].boundsDp.right).isEqualTo(400)
        assertThat(report.windows[0].boundsDp.bottom).isEqualTo(800)
        assertThat(report.windows[1].windowId).isEqualTo(1)
        assertThat(report.windows[1].boundsDp.width).isEqualTo(400)
        assertThat(report.windows[1].boundsDp.height).isEqualTo(800)

        val clipIds = report.defects.filter { it.type == LayoutDefectType.CLIPPED }.map { it.elementId }.toSet()
        assertThat(clipIds).containsExactlyInAnyOrder("clip_left", "clip_top", "clip_right", "clip_bottom")
        assertThat(report.views.none { it.id == "no-id" && it.boundsDp.width == 0 }).isTrue()
        val pwInsp = report.views.first { it.id == "pw_tv" }
        assertThat(pwInsp.text).isEqualTo("[REDACTED]")
        assertThat(pwInsp.contentDesc).isEqualTo("[REDACTED]")
        assertThat(pwInsp.nodePath).contains("Box7").endsWith(" > pw_tv")
    }

    @Test
    fun `audit preserves plain TextView labels on single window without Compose or MULTI_WINDOW`() {
        val resources = mockk<Resources>(relaxed = true).apply {
            every { getResourceEntryName(31) } returns "btn_plain"
        }
        val plainTv = mockk<TextView>(relaxed = true).apply {
            every { id } returns 31
            every { this@apply.resources } returns resources
            every { isShown } returns true
            every { width } returns 120
            every { height } returns 60
            every { isClickable } returns true
            every { tag } returns null
            every { text } returns "  Sign In  "
            every { contentDescription } returns "  Sign in action  "
            every { inputType } returns InputType.TYPE_CLASS_TEXT
            every { getLocationInWindow(any()) } answers {
                val out = firstArg<IntArray>()
                out[0] = 20
                out[1] = 40
            }
        }
        val singleRoot = mockk<ViewGroup>(relaxed = true).apply {
            every { id } returns View.NO_ID
            every { isShown } returns true
            every { width } returns 400
            every { height } returns 800
            every { clipChildren } returns false
            every { tag } returns null
            every { childCount } returns 1
            every { getChildAt(0) } returns plainTv
        }
        val dm = DisplayMetrics().apply {
            density = 1.0f
            widthPixels = 400
            heightPixels = 800
        }
        val dmRes = mockk<Resources>(relaxed = true)
        every { dmRes.displayMetrics } returns dm
        val win = mockk<Window>(relaxed = true)
        every { win.decorView } returns singleRoot
        val activity = mockk<Activity>(relaxed = true)
        every { activity.resources } returns dmRes
        every { activity.window } returns win
        LayoutAuditor.activeRootViewsProvider = { listOf(singleRoot) }

        val report = Json.decodeFromString<LayoutAuditReport>(LayoutAuditor.audit(activity, publishToController = false))
        assertThat(report.capabilities).containsExactlyInAnyOrder(
            HierarchyCapability.CLIP_BOUNDS,
            HierarchyCapability.PADDING_INSETS
        )
        assertThat(report.windows).hasSize(1)
        val viewInsp = report.views.first { it.id == "btn_plain" }
        assertThat(viewInsp.text).isEqualTo("Sign In")
        assertThat(viewInsp.contentDesc).isEqualTo("Sign in action")
    }
}
