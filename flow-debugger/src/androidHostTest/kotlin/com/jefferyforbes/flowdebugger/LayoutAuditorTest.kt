package com.jefferyforbes.flowdebugger

import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Paint
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.view.Window
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.inspector.LayoutAuditor
import com.jefferyforbes.flowdebugger.inspector.LayoutBoundsOverlayView
import com.jefferyforbes.flowdebugger.inspector.TouchTargetOverlayView
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

class LayoutAuditorTest {

    interface SemanticsOwnerContract {
        fun getUnmergedRootSemanticsNode(): SemanticsNodeContract
    }

    interface SemanticsNodeContract {
        fun getId(): Int
        fun getBoundsInRoot(): BoundsRectContract
        fun getTouchBoundsInRoot(): BoundsRectContract?
        fun getConfig(): Iterable<SemanticsEntryContract>
        fun getReplacedChildren(): List<SemanticsNodeContract>
    }

    interface BoundsRectContract {
        fun getLeft(): Float
        fun getTop(): Float
        fun getRight(): Float
        fun getBottom(): Float
    }

    interface SemanticsEntryContract {
        fun getKey(): SemanticsKeyContract
        fun getValue(): Any?
    }

    interface SemanticsKeyContract {
        fun getName(): String
    }

    abstract class ComposeHostViewContract(context: Context) : View(context) {
        abstract fun getSemanticsOwner(): SemanticsOwnerContract
    }

    @Before
    fun setUp() {
        FlowDebuggerController.resetForTesting()
    }

    @After
    fun tearDown() {
        FlowDebuggerController.resetForTesting()
    }

    @Test
    fun `hasOrthogonalOverlap rejects diagonally separated views and accepts overlapping spans`() {
        // Overlapping spans: [10, 100] and [50, 140] -> overlap [50, 100]
        assertThat(LayoutBoundsOverlayView.hasOrthogonalOverlap(10f, 100f, 50f, 140f)).isTrue()
        // Diagonally separated spans: [10, 100] and [120, 200] -> no overlap
        assertThat(LayoutBoundsOverlayView.hasOrthogonalOverlap(10f, 100f, 120f, 200f)).isFalse()
        // Touching edge spans: [10, 100] and [100, 180] -> zero overlap
        assertThat(LayoutBoundsOverlayView.hasOrthogonalOverlap(10f, 100f, 100f, 180f)).isFalse()
    }

    @Test
    fun `audit returns error json when decorView is not a viewGroup`() {
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val view = mockk<View>()

        every { activity.window } returns window
        every { window.decorView } returns view

        val jsonResult = LayoutAuditor.audit(activity)
        val json = JSONObject(jsonResult)

        assertThat(json.has("error")).isTrue()
    }

    @Test
    fun `audit correctly identifies touch target violations below 48dp and updates lastAuditReport`() {
        val tempDir = Files.createTempDirectory("layout_audit_test").toFile()
        try {
            val activity = mockk<Activity>()
            val window = mockk<Window>()
            val decorView = mockk<ViewGroup>()
            val resources = mockk<Resources>()
            val displayMetrics = DisplayMetrics().apply {
                density = 2f
                widthPixels = 720
                heightPixels = 1280
            }

            every { activity.window } returns window
            every { window.decorView } returns decorView
            every { activity.resources } returns resources
            every { activity.filesDir } returns tempDir
            every { activity.getExternalFilesDir(null) } returns null
            every { resources.displayMetrics } returns displayMetrics
            every { decorView.isShown } returns true
            every { decorView.tag } returns null
            every { decorView.getLocationInWindow(any()) } answers {
                val arr = firstArg<IntArray>()
                arr[0] = 0
                arr[1] = 0
            }

            // Subview 1: Non-compliant button: 30dp x 30dp (60px x 60px)
            val smallButton = mockk<View>()
            every { smallButton.isShown } returns true
            every { smallButton.tag } returns null
            every { smallButton.id } returns 101
            every { smallButton.isClickable } returns true
            every { smallButton.isLongClickable } returns false
            every { smallButton.isFocusable } returns false
            every { smallButton.hasOnClickListeners() } returns false
            every { smallButton.width } returns 60
            every { smallButton.height } returns 60
            every { smallButton.paddingLeft } returns 0
            every { smallButton.paddingTop } returns 0
            every { smallButton.paddingRight } returns 0
            every { smallButton.paddingBottom } returns 0
            every { smallButton.layoutParams } returns null
            every { smallButton.resources } returns resources
            every { resources.getResourceEntryName(101) } returns "btn_small"
            every { smallButton.getLocationInWindow(any()) } answers {
                val arr = firstArg<IntArray>()
                arr[0] = 20
                arr[1] = 40
            }

            // Subview 2: Compliant button via hasOnClickListeners(): 50dp x 50dp (100px x 100px)
            val largeButton = mockk<View>()
            every { largeButton.isShown } returns true
            every { largeButton.tag } returns null
            every { largeButton.id } returns 102
            every { largeButton.isClickable } returns false
            every { largeButton.isLongClickable } returns false
            every { largeButton.isFocusable } returns false
            every { largeButton.hasOnClickListeners() } returns true
            every { largeButton.width } returns 100
            every { largeButton.height } returns 100
            every { largeButton.paddingLeft } returns 0
            every { largeButton.paddingTop } returns 0
            every { largeButton.paddingRight } returns 0
            every { largeButton.paddingBottom } returns 0
            every { largeButton.layoutParams } returns null
            every { largeButton.resources } returns resources
            every { resources.getResourceEntryName(102) } returns "btn_large"
            every { largeButton.getLocationInWindow(any()) } answers {
                val arr = firstArg<IntArray>()
                arr[0] = 20
                arr[1] = 120
            }

            every { decorView.childCount } returns 2
            every { decorView.getChildAt(0) } returns smallButton
            every { decorView.getChildAt(1) } returns largeButton
            every { decorView.width } returns 720
            every { decorView.height } returns 1280
            every { decorView.id } returns 0
            every { decorView.isClickable } returns false
            every { decorView.isLongClickable } returns false
            every { decorView.isFocusable } returns false
            every { decorView.hasOnClickListeners() } returns false
            every { decorView.paddingLeft } returns 0
            every { decorView.paddingTop } returns 0
            every { decorView.paddingRight } returns 0
            every { decorView.paddingBottom } returns 0
            every { decorView.layoutParams } returns null

            val jsonResult = LayoutAuditor.audit(activity)
            val json = JSONObject(jsonResult)

            assertThat(json.getInt("touch_target_violations_count")).isEqualTo(1)
            assertThat(json.getInt("total_interactive_elements")).isEqualTo(2)

            val interactive = json.getJSONArray("interactive_elements")
            val item0 = interactive.getJSONObject(0)
            assertThat(item0.getString("id")).isEqualTo("btn_small")
            assertThat(item0.getBoolean("passes_48dp")).isFalse()
            assertThat(item0.getInt("width_dp")).isEqualTo(30)
            assertThat(item0.getInt("height_dp")).isEqualTo(30)
            assertThat(item0.getString("suggested_remediation")).isEqualTo("android:minWidth=\"48dp\" android:minHeight=\"48dp\"")

            val item1 = interactive.getJSONObject(1)
            assertThat(item1.getString("id")).isEqualTo("btn_large")
            assertThat(item1.getBoolean("passes_48dp")).isTrue()
            assertThat(item1.getInt("width_dp")).isEqualTo(50)
            assertThat(item1.getInt("height_dp")).isEqualTo(50)
            assertThat(item1.isNull("suggested_remediation")).isTrue()

            // Verify live report is published to FlowDebuggerController
            val liveReport = FlowDebuggerController.lastAuditReport.value
            assertThat(liveReport).isNotNull()
            assertThat(liveReport?.touchTargetViolationsCount).isEqualTo(1)
            assertThat(liveReport?.totalInteractiveElements).isEqualTo(2)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `audit correctly rounds subpixel dimensions on fractional display densities avoiding false positive violations for 48dp controls`() {
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val decorView = mockk<ViewGroup>()
        val resources = mockk<Resources>()
        val displayMetrics = DisplayMetrics().apply {
            density = 2.625f // Fractional density e.g. Pixel 7 / Pixel 8
            widthPixels = 1080
            heightPixels = 2400
        }

        every { activity.window } returns window
        every { window.decorView } returns decorView
        every { activity.resources } returns resources
        every { activity.filesDir } returns null
        every { activity.getExternalFilesDir(null) } returns null
        every { resources.displayMetrics } returns displayMetrics

        every { decorView.isShown } returns true
        every { decorView.tag } returns null
        every { decorView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }
        every { decorView.width } returns 1080
        every { decorView.height } returns 2400
        every { decorView.id } returns 0
        every { decorView.isClickable } returns false
        every { decorView.isLongClickable } returns false
        every { decorView.isFocusable } returns false
        every { decorView.hasOnClickListeners() } returns false
        every { decorView.paddingLeft } returns 0
        every { decorView.paddingTop } returns 0
        every { decorView.paddingRight } returns 0
        every { decorView.paddingBottom } returns 0
        every { decorView.layoutParams } returns null

        // Compose node with fractional subpixel dimensions:
        // 48dp * 2.625 = 126px. Float layout bounds: 125.998px x 125.998px
        // 125.998 / 2.625 = 47.9992dp. Without roundToInt(), .toInt() would truncate to 47dp and fail!
        val subpixelButton = mockSemanticsNode(
            id = 55,
            left = 10f,
            top = 10f,
            right = 135.998f, // width = 125.998px
            bottom = 135.998f, // height = 125.998px
            props = mapOf(
                "TestTag" to "subpixel_btn",
                "Role" to "Button",
                "OnClick" to "action"
            )
        )
        val rootNode = mockSemanticsNode(
            id = 1,
            left = 0f,
            top = 0f,
            right = 1080f,
            bottom = 2400f,
            props = emptyMap(),
            children = listOf(subpixelButton)
        )
        val semanticsOwner = mockk<SemanticsOwnerContract>()
        every { semanticsOwner.getUnmergedRootSemanticsNode() } returns rootNode

        val composeHostView = mockk<ComposeHostViewContract>(relaxed = true)
        every { composeHostView.isShown } returns true
        every { composeHostView.tag } returns null
        every { composeHostView.id } returns -1
        every { composeHostView.width } returns 1080
        every { composeHostView.height } returns 600
        every { composeHostView.isClickable } returns false
        every { composeHostView.isLongClickable } returns false
        every { composeHostView.isFocusable } returns false
        every { composeHostView.hasOnClickListeners() } returns false
        every { composeHostView.getSemanticsOwner() } returns semanticsOwner
        every { composeHostView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        every { decorView.childCount } returns 1
        every { decorView.getChildAt(0) } returns composeHostView

        val jsonResult = LayoutAuditor.audit(activity)
        val json = JSONObject(jsonResult)

        // Must NOT be flagged as a violation!
        assertThat(json.getInt("touch_target_violations_count")).isEqualTo(0)
        assertThat(json.getInt("total_interactive_elements")).isEqualTo(1)

        val interactive = json.getJSONArray("interactive_elements")
        val btn = interactive.getJSONObject(0)
        assertThat(btn.getString("id")).isEqualTo("subpixel_btn")
        assertThat(btn.getInt("width_dp")).isEqualTo(48)
        assertThat(btn.getInt("height_dp")).isEqualTo(48)
        assertThat(btn.getBoolean("passes_48dp")).isTrue()
    }

    @Test
    fun `extractComposeNodes bails out instantly for non-Compose views without reflection`() {
        val nonComposeView = mockk<View>()
        val result = LayoutAuditor.extractComposeNodes(nonComposeView, IntArray(2))
        assertThat(result).isEmpty()
        verify(exactly = 0) { nonComposeView.getLocationInWindow(any()) }
    }

    @Test
    fun `extractComposeNodes reuses cached reflection lookups`() {
        LayoutAuditor.clearCacheForTesting()
        val composeHost = mockk<ComposeHostViewContract>(relaxed = true)
        val semanticsOwner = mockk<SemanticsOwnerContract>()
        val rootNode = mockSemanticsNode(
            id = 1,
            left = 0f,
            top = 0f,
            right = 100f,
            bottom = 100f,
            props = emptyMap<String, Any?>()
        )
        every { composeHost.getSemanticsOwner() } returns semanticsOwner
        every { semanticsOwner.getUnmergedRootSemanticsNode() } returns rootNode

        val loc = IntArray(2)
        val firstResult = LayoutAuditor.extractComposeNodes(composeHost, loc)
        val secondResult = LayoutAuditor.extractComposeNodes(composeHost, loc)

        assertThat(firstResult).isNotNull()
        assertThat(secondResult).isNotNull()
        verify(atLeast = 2) { composeHost.getSemanticsOwner() }
    }

    @Test
    fun `audit inspects Compose SemanticsOwner nodes and detects 48dp violations inside Compose hierarchies`() {
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val decorView = mockk<ViewGroup>()
        val resources = mockk<Resources>()
        val displayMetrics = DisplayMetrics().apply {
            density = 2f
            widthPixels = 720
            heightPixels = 1280
        }

        every { activity.window } returns window
        every { window.decorView } returns decorView
        every { activity.resources } returns resources
        every { activity.filesDir } returns null
        every { activity.getExternalFilesDir(null) } returns null
        every { resources.displayMetrics } returns displayMetrics

        every { decorView.isShown } returns true
        every { decorView.tag } returns null
        every { decorView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }
        every { decorView.width } returns 720
        every { decorView.height } returns 1280
        every { decorView.id } returns 0
        every { decorView.isClickable } returns false
        every { decorView.isLongClickable } returns false
        every { decorView.isFocusable } returns false
        every { decorView.hasOnClickListeners() } returns false
        every { decorView.paddingLeft } returns 0
        every { decorView.paddingTop } returns 0
        every { decorView.paddingRight } returns 0
        every { decorView.paddingBottom } returns 0
        every { decorView.layoutParams } returns null

        // Host view exposing a SemanticsOwner with 3 child nodes:
        // 1. Small interactive chip: 36dp x 32dp (72px x 64px) -> violation
        // 2. Compliant button with Text fallback ID: 60dp x 48dp (120px x 96px) -> passes
        // 3. Icon button with visual bounds 24dp x 24dp (48px x 48px) but expanded touchBoundsInRoot 48dp x 48dp (96px x 96px)
        val smallChipNode = mockSemanticsNode(
            id = 11,
            left = 10f,
            top = 20f,
            right = 82f,
            bottom = 84f,
            props = mapOf(
                "TestTag" to "chip_filter",
                "Role" to "Button",
                "OnClick" to "action"
            )
        )
        val compliantButtonNode = mockSemanticsNode(
            id = 12,
            left = 10f,
            top = 100f,
            right = 130f,
            bottom = 196f,
            props = mapOf(
                "Text" to listOf("Checkout"),
                "OnClick" to "action"
            )
        )
        val expandedTouchIconNode = mockSemanticsNode(
            id = 13,
            left = 24f,
            top = 224f,
            right = 72f, // visual width = 48px (24dp)
            bottom = 272f, // visual height = 48px (24dp)
            touchLeft = 0f,
            touchTop = 200f,
            touchRight = 96f, // touch width = 96px (48dp)
            touchBottom = 296f, // touch height = 96px (48dp)
            props = mapOf(
                "ContentDescription" to listOf("Close dialog"),
                "OnClick" to "action"
            )
        )
        val rootSemanticsNode = mockSemanticsNode(
            id = 1,
            left = 0f,
            top = 0f,
            right = 720f,
            bottom = 1280f,
            props = emptyMap(),
            children = listOf(smallChipNode, compliantButtonNode, expandedTouchIconNode)
        )
        val semanticsOwner = mockk<SemanticsOwnerContract>()
        every { semanticsOwner.getUnmergedRootSemanticsNode() } returns rootSemanticsNode

        val composeHostView = mockk<ComposeHostViewContract>(relaxed = true)
        every { composeHostView.isShown } returns true
        every { composeHostView.tag } returns null
        every { composeHostView.id } returns -1
        every { composeHostView.width } returns 720
        every { composeHostView.height } returns 600
        every { composeHostView.isClickable } returns false
        every { composeHostView.isLongClickable } returns false
        every { composeHostView.isFocusable } returns false
        every { composeHostView.hasOnClickListeners() } returns false
        every { composeHostView.getSemanticsOwner() } returns semanticsOwner
        every { composeHostView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        every { decorView.childCount } returns 1
        every { decorView.getChildAt(0) } returns composeHostView

        val jsonResult = LayoutAuditor.audit(activity)
        val json = JSONObject(jsonResult)

        assertThat(json.getInt("touch_target_violations_count")).isEqualTo(1)
        assertThat(json.getInt("total_interactive_elements")).isEqualTo(3)
        // Views inspected: decorView + composeHostView + 3 Compose SemanticsNodes = 5
        assertThat(json.getInt("total_views_inspected")).isEqualTo(5)

        val interactive = json.getJSONArray("interactive_elements")
        val chip = interactive.getJSONObject(0)
        assertThat(chip.getString("id")).isEqualTo("chip_filter")
        assertThat(chip.getString("class")).isEqualTo("ComposeSemanticsNode(Button)")
        assertThat(chip.getInt("width_dp")).isEqualTo(36)
        assertThat(chip.getInt("height_dp")).isEqualTo(32)
        assertThat(chip.getBoolean("passes_48dp")).isFalse()
        assertThat(chip.getString("suggested_remediation")).isEqualTo("Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)")

        val checkout = interactive.getJSONObject(1)
        assertThat(checkout.getString("id")).isEqualTo("Checkout")
        assertThat(checkout.getBoolean("passes_48dp")).isTrue()
        assertThat(checkout.isNull("suggested_remediation")).isTrue()

        val closeIcon = interactive.getJSONObject(2)
        assertThat(closeIcon.getString("id")).isEqualTo("Close dialog")
        assertThat(closeIcon.getInt("width_dp")).isEqualTo(48)
        assertThat(closeIcon.getInt("height_dp")).isEqualTo(48)
        assertThat(closeIcon.getBoolean("passes_48dp")).isTrue()

        // Visual bounds for Close dialog in views array should still reflect visual 24x24dp
        val views = json.getJSONArray("views")
        val closeIconView = views.getJSONObject(4)
        assertThat(closeIconView.getString("id")).isEqualTo("Close dialog")
        assertThat(closeIconView.getJSONObject("bounds_dp").getInt("width")).isEqualTo(24)
        assertThat(closeIconView.getJSONObject("bounds_dp").getInt("height")).isEqualTo(24)
    }

    @Test
    fun `TouchTargetOverlayView onDraw renders green and red rects and badges onto canvas`() {
        val context = mockk<Context>(relaxed = true)
        val activity = mockk<Activity>(relaxed = true)
        val window = mockk<Window>(relaxed = true)
        val decorView = mockk<ViewGroup>(relaxed = true)
        val resources = mockk<Resources>(relaxed = true)
        val displayMetrics = DisplayMetrics().apply {
            density = 2f
            widthPixels = 720
            heightPixels = 1280
        }

        every { context.resources } returns resources
        every { activity.resources } returns resources
        every { resources.displayMetrics } returns displayMetrics
        every { activity.window } returns window
        every { window.decorView } returns decorView

        val smallBtn = mockk<View>(relaxed = true)
        every { smallBtn.isShown } returns true
        every { smallBtn.tag } returns null
        every { smallBtn.id } returns 201
        every { smallBtn.isClickable } returns true
        every { smallBtn.width } returns 60 // 30dp (< 48dp -> red)
        every { smallBtn.height } returns 60
        every { smallBtn.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 10
            arr[1] = 20
        }

        val largeBtn = mockk<View>(relaxed = true)
        every { largeBtn.isShown } returns true
        every { largeBtn.tag } returns null
        every { largeBtn.id } returns 202
        every { largeBtn.isClickable } returns true
        every { largeBtn.width } returns 120 // 60dp (>= 48dp -> green)
        every { largeBtn.height } returns 100
        every { largeBtn.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 10
            arr[1] = 100
        }

        every { decorView.isShown } returns true
        every { decorView.tag } returns null
        every { decorView.childCount } returns 2
        every { decorView.getChildAt(0) } returns smallBtn
        every { decorView.getChildAt(1) } returns largeBtn

        val overlay = TouchTargetOverlayView(context, activity)
        val canvas = mockk<Canvas>(relaxed = true)

        overlay.onDraw(canvas)

        // Each interactive button draws a fill rect + stroke rect (2 buttons * 2 = 4 drawRect calls)
        verify(atLeast = 2) { canvas.drawRect(10f, 20f, 70f, 80f, any<Paint>()) }
        verify(atLeast = 2) { canvas.drawRect(10f, 100f, 130f, 200f, any<Paint>()) }
        verify(atLeast = 2) { canvas.drawRoundRect(any(), 4f, 4f, any<Paint>()) }
        verify(atLeast = 2) { canvas.drawText(any<String>(), any(), any(), any<Paint>()) }
    }

    @Test
    fun `LayoutBoundsOverlayView onDraw renders outer bounds, padding inset, and sibling spacing lines onto canvas`() {
        val context = mockk<Context>(relaxed = true)
        val activity = mockk<Activity>(relaxed = true)
        val window = mockk<Window>(relaxed = true)
        val decorView = mockk<ViewGroup>(relaxed = true)
        val resources = mockk<Resources>(relaxed = true)
        val displayMetrics = DisplayMetrics().apply {
            density = 2f
            widthPixels = 720
            heightPixels = 1280
        }

        every { context.resources } returns resources
        every { activity.resources } returns resources
        every { resources.displayMetrics } returns displayMetrics
        every { activity.window } returns window
        every { window.decorView } returns decorView

        // Sibling 1 with padding at y=[20, 100], x=[10, 210]
        val child1 = mockk<View>(relaxed = true)
        every { child1.isShown } returns true
        every { child1.visibility } returns View.VISIBLE
        every { child1.tag } returns null
        every { child1.id } returns 301
        every { child1.width } returns 200
        every { child1.height } returns 80
        every { child1.paddingLeft } returns 8
        every { child1.paddingTop } returns 8
        every { child1.paddingRight } returns 8
        every { child1.paddingBottom } returns 8
        every { child1.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 10
            arr[1] = 20
        }

        // Sibling 2 vertically below child1 at y=[116, 196], x=[10, 210] -> vertical gap = 16px (8dp)
        val child2 = mockk<View>(relaxed = true)
        every { child2.isShown } returns true
        every { child2.visibility } returns View.VISIBLE
        every { child2.tag } returns null
        every { child2.id } returns 302
        every { child2.width } returns 200
        every { child2.height } returns 80
        every { child2.paddingLeft } returns 0
        every { child2.paddingTop } returns 0
        every { child2.paddingRight } returns 0
        every { child2.paddingBottom } returns 0
        every { child2.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 10
            arr[1] = 116
        }

        every { decorView.isShown } returns true
        every { decorView.visibility } returns View.VISIBLE
        every { decorView.tag } returns null
        every { decorView.width } returns 720
        every { decorView.height } returns 1280
        every { decorView.childCount } returns 2
        every { decorView.getChildAt(0) } returns child1
        every { decorView.getChildAt(1) } returns child2

        val overlay = LayoutBoundsOverlayView(context, activity)
        val canvas = mockk<Canvas>(relaxed = true)

        overlay.onDraw(canvas)

        // Verify outer bounding box for child1 (10, 20, 210, 100) and padding inset (18, 28, 202, 92)
        verify(atLeast = 1) { canvas.drawRect(10f, 20f, 210f, 100f, any<Paint>()) }
        verify(atLeast = 1) { canvas.drawRect(18f, 28f, 202f, 92f, any<Paint>()) }
        // Verify outer bounding box for child2 (10, 116, 210, 196)
        verify(atLeast = 1) { canvas.drawRect(10f, 116f, 210f, 196f, any<Paint>()) }
        // Verify vertical sibling spacing line from bottom1 (100f) to top2 (116f) at midX (110f)
        verify(atLeast = 1) { canvas.drawLine(110f, 100f, 110f, 116f, any<Paint>()) }
    }

    @Test
    fun `overlays render Compose SemanticsNode bounds, touch targets, and horizontal spacing onto canvas`() {
        val context = mockk<Context>(relaxed = true)
        val activity = mockk<Activity>(relaxed = true)
        val window = mockk<Window>(relaxed = true)
        val decorView = mockk<ViewGroup>(relaxed = true)
        val resources = mockk<Resources>(relaxed = true)
        val displayMetrics = DisplayMetrics().apply {
            density = 2f
            widthPixels = 720
            heightPixels = 1280
        }

        every { context.resources } returns resources
        every { activity.resources } returns resources
        every { resources.displayMetrics } returns displayMetrics
        every { activity.window } returns window
        every { window.decorView } returns decorView

        // Two horizontally adjacent Compose sibling nodes at y=[30, 110], plus a nested child inside node1:
        // Node 1: x=[10, 80] (70px = 35dp -> touch target violation), contains nestedIcon at x=[20, 40]
        // Node 2: x=[100, 220] (120px = 60dp -> compliant, horizontal gap from sibling Node 1 = 20px = 10dp)
        val nestedIcon = mockSemanticsNode(
            id = 210,
            left = 20f,
            top = 40f,
            right = 40f,
            bottom = 60f,
            props = mapOf("TestTag" to "icon_prev")
        )
        val node1 = mockSemanticsNode(
            id = 21,
            left = 10f,
            top = 30f,
            right = 80f,
            bottom = 110f,
            props = mapOf("TestTag" to "btn_prev", "OnClick" to "action"),
            children = listOf(nestedIcon)
        )
        val node2 = mockSemanticsNode(
            id = 22,
            left = 100f,
            top = 30f,
            right = 220f,
            bottom = 110f,
            props = mapOf("TestTag" to "btn_next", "OnClick" to "action")
        )
        val rootSemanticsNode = mockSemanticsNode(
            id = 1,
            left = 0f,
            top = 0f,
            right = 720f,
            bottom = 1280f,
            props = emptyMap(),
            children = listOf(node1, node2)
        )
        val semanticsOwner = mockk<SemanticsOwnerContract>()
        every { semanticsOwner.getUnmergedRootSemanticsNode() } returns rootSemanticsNode

        val composeHostView = mockk<ComposeHostViewContract>(relaxed = true)
        every { composeHostView.isShown } returns true
        every { composeHostView.visibility } returns View.VISIBLE
        every { composeHostView.tag } returns null
        every { composeHostView.id } returns 501
        every { composeHostView.width } returns 720
        every { composeHostView.height } returns 400
        every { composeHostView.getSemanticsOwner() } returns semanticsOwner
        every { composeHostView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        // Also include FlowDebugger's own overlay view to ensure it is skipped
        val debuggerOverlay = mockk<View>(relaxed = true)
        every { debuggerOverlay.isShown } returns true
        every { debuggerOverlay.tag } returns "TAG_FLOW_DEBUGGER_COMPOSE_OVERLAY"

        every { decorView.isShown } returns true
        every { decorView.visibility } returns View.VISIBLE
        every { decorView.tag } returns null
        every { decorView.width } returns 720
        every { decorView.height } returns 1280
        every { decorView.childCount } returns 2
        every { decorView.getChildAt(0) } returns composeHostView
        every { decorView.getChildAt(1) } returns debuggerOverlay

        val touchOverlay = TouchTargetOverlayView(context, activity)
        val touchCanvas = mockk<Canvas>(relaxed = true)
        touchOverlay.onDraw(touchCanvas)

        // Both interactive Compose nodes are rendered on TouchTargetOverlayView
        verify(atLeast = 2) { touchCanvas.drawRect(10f, 30f, 80f, 110f, any<Paint>()) }
        verify(atLeast = 2) { touchCanvas.drawRect(100f, 30f, 220f, 110f, any<Paint>()) }

        val boundsOverlay = LayoutBoundsOverlayView(context, activity)
        val boundsCanvas = mockk<Canvas>(relaxed = true)
        boundsOverlay.onDraw(boundsCanvas)

        // Outer bounds + horizontal spacing line from sibling node1 right (80f) to sibling node2 left (100f) at midY (70f)
        // (even though nestedIcon was traversed in between node1 and node2!)
        verify(atLeast = 1) { boundsCanvas.drawRect(10f, 30f, 80f, 110f, any<Paint>()) }
        verify(atLeast = 1) { boundsCanvas.drawRect(20f, 40f, 40f, 60f, any<Paint>()) }
        verify(atLeast = 1) { boundsCanvas.drawRect(100f, 30f, 220f, 110f, any<Paint>()) }
        verify(atLeast = 1) { boundsCanvas.drawLine(80f, 70f, 100f, 70f, any<Paint>()) }
    }

    private fun mockSemanticsNode(
        id: Int,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        touchLeft: Float = left,
        touchTop: Float = top,
        touchRight: Float = right,
        touchBottom: Float = bottom,
        props: Map<String, Any?>,
        children: List<SemanticsNodeContract> = emptyList()
    ): SemanticsNodeContract {
        val rect = mockk<BoundsRectContract>()
        every { rect.getLeft() } returns left
        every { rect.getTop() } returns top
        every { rect.getRight() } returns right
        every { rect.getBottom() } returns bottom

        val touchRect = mockk<BoundsRectContract>()
        every { touchRect.getLeft() } returns touchLeft
        every { touchRect.getTop() } returns touchTop
        every { touchRect.getRight() } returns touchRight
        every { touchRect.getBottom() } returns touchBottom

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
        every { node.getTouchBoundsInRoot() } returns touchRect
        every { node.getConfig() } returns entries
        every { node.getReplacedChildren() } returns children
        return node
    }

    open class FakeComposeBaseView : View(mockk(relaxed = true))
    class CustomStoreSubclassView : FakeComposeBaseView()

    @Test
    fun `isComposeView identifies direct compose classes and custom subclasses`() {
        LayoutAuditor.clearCacheForTesting()
        assertThat(LayoutAuditor.isComposeView(CustomStoreSubclassView::class.java)).isTrue()
        assertThat(LayoutAuditor.isComposeView(View::class.java)).isFalse()
        assertThat(LayoutAuditor.isComposeView(ViewGroup::class.java)).isFalse()
    }

    @Test
    fun `audit skips zero dimension views avoiding false positive touch target violations`() {
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val decorView = mockk<ViewGroup>()
        val resources = mockk<Resources>()
        val displayMetrics = DisplayMetrics().apply {
            density = 2f
            widthPixels = 720
            heightPixels = 1280
        }

        every { activity.window } returns window
        every { window.decorView } returns decorView
        every { activity.resources } returns resources
        every { activity.filesDir } returns null
        every { activity.getExternalFilesDir(null) } returns null
        every { resources.displayMetrics } returns displayMetrics

        every { decorView.isShown } returns true
        every { decorView.tag } returns null
        every { decorView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }
        every { decorView.width } returns 720
        every { decorView.height } returns 1280
        every { decorView.id } returns 0
        every { decorView.isClickable } returns false
        every { decorView.isLongClickable } returns false
        every { decorView.isFocusable } returns false
        every { decorView.hasOnClickListeners() } returns false
        every { decorView.paddingLeft } returns 0
        every { decorView.paddingTop } returns 0
        every { decorView.paddingRight } returns 0
        every { decorView.paddingBottom } returns 0
        every { decorView.layoutParams } returns null

        // Subview with 0x0 dimension (unmeasured / stub)
        val zeroView = mockk<View>()
        every { zeroView.isShown } returns true
        every { zeroView.tag } returns null
        every { zeroView.id } returns 999
        every { zeroView.isClickable } returns true
        every { zeroView.isLongClickable } returns false
        every { zeroView.isFocusable } returns false
        every { zeroView.hasOnClickListeners() } returns false
        every { zeroView.width } returns 0
        every { zeroView.height } returns 0

        every { decorView.childCount } returns 1
        every { decorView.getChildAt(0) } returns zeroView

        val jsonResult = LayoutAuditor.audit(activity)
        val json = JSONObject(jsonResult)

        // 0x0 view must be ignored, avoiding false positive touch target violations
        assertThat(json.getInt("touch_target_violations_count")).isEqualTo(0)
        assertThat(json.getInt("total_interactive_elements")).isEqualTo(0)
    }

    @Test
    fun `audit handles null child gracefully when getChildAt returns null`() {
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val decorView = mockk<ViewGroup>()
        val validButton = mockk<View>()
        val metrics = DisplayMetrics().apply {
            density = 2.0f
            widthPixels = 1080
            heightPixels = 2400
        }

        every { activity.window } returns window
        every { activity.resources.displayMetrics } returns metrics
        every { activity.localClassName } returns "NullChildActivity"
        every { activity.filesDir } returns null
        every { activity.getExternalFilesDir(null) } returns null

        every { window.decorView } returns decorView
        every { decorView.isShown } returns true
        every { decorView.tag } returns null
        every { decorView.id } returns 100
        every { decorView.isClickable } returns false
        every { decorView.isLongClickable } returns false
        every { decorView.isFocusable } returns false
        every { decorView.hasOnClickListeners() } returns false
        every { decorView.width } returns 1080
        every { decorView.height } returns 2400
        every { decorView.layoutParams } returns null
        every { decorView.paddingLeft } returns 0
        every { decorView.paddingTop } returns 0
        every { decorView.paddingRight } returns 0
        every { decorView.paddingBottom } returns 0
        every { decorView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        every { validButton.isShown } returns true
        every { validButton.tag } returns null
        every { validButton.id } returns 101
        every { validButton.isClickable } returns true
        every { validButton.isLongClickable } returns false
        every { validButton.isFocusable } returns false
        every { validButton.hasOnClickListeners() } returns false
        every { validButton.width } returns 96 // 48dp at 2.0x
        every { validButton.height } returns 96
        every { validButton.layoutParams } returns null
        every { validButton.paddingLeft } returns 0
        every { validButton.paddingTop } returns 0
        every { validButton.paddingRight } returns 0
        every { validButton.paddingBottom } returns 0
        every { validButton.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 100
            arr[1] = 100
        }

        // Child 0 is null (e.g. concurrent mutation / detachment), Child 1 is valid
        every { decorView.childCount } returns 2
        every { decorView.getChildAt(0) } returns null
        every { decorView.getChildAt(1) } returns validButton

        val jsonResult = LayoutAuditor.audit(activity)
        val json = JSONObject(jsonResult)

        assertThat(json.getInt("total_interactive_elements")).isEqualTo(1)
        assertThat(json.getInt("touch_target_violations_count")).isEqualTo(0)
    }

    @Test
    fun `LayoutBoundsOverlayView draws sibling spacing only between adjacent Compose items for 3 or more children`() {
        val context = mockk<Context>(relaxed = true)
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val decorView = mockk<ViewGroup>(relaxed = true)
        val resources = mockk<Resources>()
        val displayMetrics = DisplayMetrics().apply {
            density = 1.0f
            widthPixels = 1080
            heightPixels = 2400
        }

        every { activity.window } returns window
        every { window.decorView } returns decorView
        every { activity.resources } returns resources
        every { resources.displayMetrics } returns displayMetrics
        every { decorView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        // 3 items in a row: item1 at x=[10, 30], item2 at x=[40, 60], item3 at x=[70, 90], all at y=[20, 50]
        val item1 = mockSemanticsNode(1, 10f, 20f, 30f, 50f, props = mapOf("TestTag" to "item1"), children = emptyList())
        val item2 = mockSemanticsNode(2, 40f, 20f, 60f, 50f, props = mapOf("TestTag" to "item2"), children = emptyList())
        val item3 = mockSemanticsNode(3, 70f, 20f, 90f, 50f, props = mapOf("TestTag" to "item3"), children = emptyList())

        val parentOwner = mockk<SemanticsOwnerContract>()
        val parentRoot = mockSemanticsNode(0, 0f, 0f, 200f, 100f, props = emptyMap(), children = listOf(item1, item2, item3))
        every { parentOwner.getUnmergedRootSemanticsNode() } returns parentRoot

        val composeHost = mockk<ComposeHostViewContract>(relaxed = true)
        every { composeHost.isShown } returns true
        every { composeHost.visibility } returns View.VISIBLE
        every { composeHost.tag } returns null
        every { composeHost.width } returns 200
        every { composeHost.height } returns 100
        every { composeHost.getSemanticsOwner() } returns parentOwner
        every { composeHost.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        every { decorView.isShown } returns true
        every { decorView.visibility } returns View.VISIBLE
        every { decorView.tag } returns null
        every { decorView.childCount } returns 1
        every { decorView.getChildAt(0) } returns composeHost
        every { decorView.width } returns 1080
        every { decorView.height } returns 2400

        val boundsOverlay = LayoutBoundsOverlayView(context, activity)
        val canvas = mockk<Canvas>(relaxed = true)
        boundsOverlay.onDraw(canvas)

        // Mid-Y for y=[20, 50] is (20+50)/2 = 35f
        // Spacing between item1 and item2: right1=30f to left2=40f at midY=35f
        verify(atLeast = 1) { canvas.drawLine(30f, 35f, 40f, 35f, any<Paint>()) }
        // Spacing between item2 and item3: right2=60f to left3=70f at midY=35f
        verify(atLeast = 1) { canvas.drawLine(60f, 35f, 70f, 35f, any<Paint>()) }
        // Verify spacing is NOT drawn across item2 (i.e. from item1 right=30f to item3 left=70f)
        verify(exactly = 0) { canvas.drawLine(30f, 35f, 70f, 35f, any<Paint>()) }
    }

    @Test
    fun `TouchTargetOverlayView and LayoutBoundsOverlayView do not re-extract Compose nodes on subsequent draw frames`() {
        val context = mockk<Context>(relaxed = true)
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val decorView = mockk<ViewGroup>(relaxed = true)
        val resources = mockk<Resources>()
        val displayMetrics = DisplayMetrics().apply {
            density = 1.0f
            widthPixels = 720
            heightPixels = 1280
        }

        every { activity.window } returns window
        every { window.decorView } returns decorView
        every { activity.resources } returns resources
        every { resources.displayMetrics } returns displayMetrics
        every { decorView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        val parentOwner = mockk<SemanticsOwnerContract>()
        val parentRoot = mockSemanticsNode(1, 10f, 20f, 50f, 60f, props = emptyMap(), children = emptyList())
        every { parentOwner.getUnmergedRootSemanticsNode() } returns parentRoot

        val composeHost = mockk<ComposeHostViewContract>(relaxed = true)
        every { composeHost.isShown } returns true
        every { composeHost.visibility } returns View.VISIBLE
        every { composeHost.getSemanticsOwner() } returns parentOwner
        every { composeHost.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        every { decorView.isShown } returns true
        every { decorView.visibility } returns View.VISIBLE
        every { decorView.childCount } returns 1
        every { decorView.getChildAt(0) } returns composeHost
        every { decorView.width } returns 720
        every { decorView.height } returns 1280

        val touchOverlay = TouchTargetOverlayView(context, activity)
        val canvas = mockk<Canvas>(relaxed = true)

        // First draw frame populates cache
        touchOverlay.onDraw(canvas)
        // Subsequent frames should reuse cached snapshot without calling getSemanticsOwner again
        touchOverlay.onDraw(canvas)
        touchOverlay.onDraw(canvas)

        verify(exactly = 1) { composeHost.getSemanticsOwner() }
    }

    @Test
    fun `extractComposeNodes guards against cyclic SemanticsNode graphs via visitedIds`() {
        val nodeA = mockk<SemanticsNodeContract>()
        val nodeB = mockk<SemanticsNodeContract>()
        val rect = mockk<BoundsRectContract>()
        every { rect.getLeft() } returns 0f
        every { rect.getTop() } returns 0f
        every { rect.getRight() } returns 100f
        every { rect.getBottom() } returns 100f

        val tagKey = mockk<SemanticsKeyContract>()
        every { tagKey.getName() } returns "TestTag"
        val tagEntry = mockk<SemanticsEntryContract>()
        every { tagEntry.getKey() } returns tagKey
        every { tagEntry.getValue() } returns "cyclic_node"

        every { nodeA.getId() } returns 10
        every { nodeA.getBoundsInRoot() } returns rect
        every { nodeA.getTouchBoundsInRoot() } returns rect
        every { nodeA.getConfig() } returns listOf(tagEntry)
        every { nodeA.getReplacedChildren() } returns listOf(nodeB)

        every { nodeB.getId() } returns 20
        every { nodeB.getBoundsInRoot() } returns rect
        every { nodeB.getTouchBoundsInRoot() } returns rect
        every { nodeB.getConfig() } returns listOf(tagEntry)
        // Cycle: nodeB points back to nodeA
        every { nodeB.getReplacedChildren() } returns listOf(nodeA)

        val owner = mockk<SemanticsOwnerContract>()
        every { owner.getUnmergedRootSemanticsNode() } returns nodeA

        val composeHost = mockk<ComposeHostViewContract>(relaxed = true)
        every { composeHost.getSemanticsOwner() } returns owner

        val result = LayoutAuditor.extractComposeNodes(composeHost, IntArray(2))
        assertThat(result).hasSize(1)
    }

    @Test
    fun `writeAtomicallySafely writes content via temporary file and removes temp file`() {
        val tempDir = Files.createTempDirectory("atomic_audit_test").toFile()
        try {
            val targetFile = java.io.File(tempDir, "layout_audit.json")
            LayoutAuditor.writeAtomicallySafely(targetFile, """{"ok":true}""")
            assertThat(targetFile.exists()).isTrue()
            assertThat(targetFile.readText()).isEqualTo("""{"ok":true}""")
            assertThat(java.io.File(tempDir, "layout_audit.json.tmp").exists()).isFalse()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    class FallbackSemanticsKey(private val nameString: String) {
        override fun toString(): String = "SemanticsPropertyKey: $nameString"
    }

    class NullGetNameSemanticsKey(private val nameString: String) {
        fun getName(): String? = null
        override fun toString(): String = "SemanticsPropertyKey: $nameString"
    }

    class FieldOnlySemanticsKey(@JvmField val name: String) {
        override fun toString(): String = "SemanticsPropertyKey: $name"
    }

    open class BaseKeyWithField(@JvmField val name: String)
    class NullMethodFieldSemanticsKey(name: String) : BaseKeyWithField(name) {
        fun getName(): String? = null
        override fun toString(): String = "SemanticsPropertyKey: FallbackFromToString"
    }

    class RawSemanticsEntry(
        private val key: Any,
        private val value: Any?
    ) {
        fun getKey(): Any = key
        fun getValue(): Any? = value
    }

    private fun mockSemanticsNodeWithRawEntries(
        id: Int,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        touchLeft: Float = left,
        touchTop: Float = top,
        touchRight: Float = right,
        touchBottom: Float = bottom,
        entries: List<Any>,
        children: List<SemanticsNodeContract> = emptyList()
    ): SemanticsNodeContract {
        val rect = mockk<BoundsRectContract>()
        every { rect.getLeft() } returns left
        every { rect.getTop() } returns top
        every { rect.getRight() } returns right
        every { rect.getBottom() } returns bottom

        val touchRect = mockk<BoundsRectContract>()
        every { touchRect.getLeft() } returns touchLeft
        every { touchRect.getTop() } returns touchTop
        every { touchRect.getRight() } returns touchRight
        every { touchRect.getBottom() } returns touchBottom

        val node = mockk<SemanticsNodeContract>()
        every { node.getId() } returns id
        every { node.getBoundsInRoot() } returns rect
        every { node.getTouchBoundsInRoot() } returns touchRect
        @Suppress("UNCHECKED_CAST")
        every { node.getConfig() } returns (entries as Iterable<SemanticsEntryContract>)
        every { node.getReplacedChildren() } returns children
        return node
    }

    @Test
    fun `resolveSemanticsKeyName strips SemanticsPropertyKey prefix when getName is missing or returns null`() {
        val noMethodKey = FallbackSemanticsKey("OnClick")
        val nullMethodKey = NullGetNameSemanticsKey("TestTag")
        val fieldOnlyKey = FieldOnlySemanticsKey("ContentDescription")
        val normalMethodKey = object {
            fun getName(): String = "Text"
            override fun toString(): String = "SemanticsPropertyKey: Text"
        }
        val anonymousKey = object {
            override fun toString(): String = "SemanticsPropertyKey: ScrollBy"
        }

        assertThat(LayoutAuditor.resolveSemanticsKeyName(noMethodKey)).isEqualTo("OnClick")
        assertThat(LayoutAuditor.resolveSemanticsKeyName(nullMethodKey)).isEqualTo("TestTag")
        assertThat(LayoutAuditor.resolveSemanticsKeyName(fieldOnlyKey)).isEqualTo("ContentDescription")
        assertThat(LayoutAuditor.resolveSemanticsKeyName(normalMethodKey)).isEqualTo("Text")
        assertThat(LayoutAuditor.resolveSemanticsKeyName(anonymousKey)).isEqualTo("ScrollBy")
    }

    @Test
    fun `extractSemanticsProperties strips SemanticsPropertyKey prefix preserving TestTag, ContentDescription, Text, and interactive keys`() {
        val entries = listOf(
            RawSemanticsEntry(FallbackSemanticsKey("TestTag"), "action_button"),
            RawSemanticsEntry(NullGetNameSemanticsKey("OnClick"), "click_action"),
            RawSemanticsEntry(FallbackSemanticsKey("ContentDescription"), listOf("Submit form")),
            RawSemanticsEntry(NullGetNameSemanticsKey("Text"), listOf("Submit")),
            RawSemanticsEntry(FallbackSemanticsKey("Role"), "Button")
        )

        val props = LayoutAuditor.extractSemanticsProperties(entries)

        assertThat(props).containsKeys("TestTag", "OnClick", "ContentDescription", "Text", "Role")
        assertThat(props["TestTag"]).isEqualTo("action_button")
        assertThat(props["OnClick"]).isEqualTo("click_action")
        assertThat(props["ContentDescription"]).isEqualTo(listOf("Submit form"))
        assertThat(props["Text"]).isEqualTo(listOf("Submit"))
        assertThat(props["Role"]).isEqualTo("Button")
    }

    @Test
    fun `audit and extractComposeNodes detect interactive elements and 48dp violations when semantics keys fallback to prefixed toString`() {
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val decorView = mockk<ViewGroup>()
        val resources = mockk<Resources>()
        val displayMetrics = DisplayMetrics().apply {
            density = 2f
            widthPixels = 720
            heightPixels = 1280
        }

        every { activity.window } returns window
        every { window.decorView } returns decorView
        every { activity.resources } returns resources
        every { activity.filesDir } returns null
        every { activity.getExternalFilesDir(null) } returns null
        every { resources.displayMetrics } returns displayMetrics

        every { decorView.isShown } returns true
        every { decorView.tag } returns null
        every { decorView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }
        every { decorView.width } returns 720
        every { decorView.height } returns 1280
        every { decorView.id } returns 0
        every { decorView.isClickable } returns false
        every { decorView.isLongClickable } returns false
        every { decorView.isFocusable } returns false
        every { decorView.hasOnClickListeners() } returns false
        every { decorView.paddingLeft } returns 0
        every { decorView.paddingTop } returns 0
        every { decorView.paddingRight } returns 0
        every { decorView.paddingBottom } returns 0
        every { decorView.layoutParams } returns null

        val buttonEntries = listOf(
            RawSemanticsEntry(FallbackSemanticsKey("TestTag"), "fallback_interactive_btn"),
            RawSemanticsEntry(FallbackSemanticsKey("OnClick"), "click_handler")
        )
        val buttonNode = mockSemanticsNodeWithRawEntries(
            id = 42,
            left = 20f,
            top = 20f,
            right = 84f, // 64px = 32dp (< 48dp violation)
            bottom = 84f, // 64px = 32dp (< 48dp violation)
            entries = buttonEntries
        )
        val rootNode = mockSemanticsNodeWithRawEntries(
            id = 1,
            left = 0f,
            top = 0f,
            right = 720f,
            bottom = 1280f,
            entries = emptyList(),
            children = listOf(buttonNode)
        )
        val semanticsOwner = mockk<SemanticsOwnerContract>()
        every { semanticsOwner.getUnmergedRootSemanticsNode() } returns rootNode

        val composeHostView = mockk<ComposeHostViewContract>(relaxed = true)
        every { composeHostView.isShown } returns true
        every { composeHostView.tag } returns null
        every { composeHostView.id } returns -1
        every { composeHostView.width } returns 720
        every { composeHostView.height } returns 600
        every { composeHostView.isClickable } returns false
        every { composeHostView.isLongClickable } returns false
        every { composeHostView.isFocusable } returns false
        every { composeHostView.hasOnClickListeners() } returns false
        every { composeHostView.getSemanticsOwner() } returns semanticsOwner
        every { composeHostView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        val snapshots = LayoutAuditor.extractComposeNodes(composeHostView, IntArray(2))
        assertThat(snapshots).hasSize(1)
        val snapshot = snapshots.first()
        assertThat(snapshot.id).isEqualTo("fallback_interactive_btn")
        assertThat(snapshot.isInteractive).isTrue()

        every { decorView.childCount } returns 1
        every { decorView.getChildAt(0) } returns composeHostView

        val jsonResult = LayoutAuditor.audit(activity)
        val json = JSONObject(jsonResult)

        assertThat(json.getInt("total_interactive_elements")).isEqualTo(1)
        assertThat(json.getInt("touch_target_violations_count")).isEqualTo(1)

        val interactive = json.getJSONArray("interactive_elements")
        val item = interactive.getJSONObject(0)
        assertThat(item.getString("id")).isEqualTo("fallback_interactive_btn")
        assertThat(item.getInt("width_dp")).isEqualTo(32)
        assertThat(item.getInt("height_dp")).isEqualTo(32)
        assertThat(item.getBoolean("passes_48dp")).isFalse()
        assertThat(item.getString("suggested_remediation")).isEqualTo("Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)")
    }

    @Test
    fun `extractComposeNodes resolves ContentDescription and Text node IDs when semantics keys fallback to prefixed toString`() {
        val cdEntries = listOf(
            RawSemanticsEntry(NullGetNameSemanticsKey("ContentDescription"), listOf("Add to favorites")),
            RawSemanticsEntry(NullGetNameSemanticsKey("OnClick"), "click")
        )
        val cdNode = mockSemanticsNodeWithRawEntries(
            id = 50,
            left = 0f,
            top = 0f,
            right = 100f,
            bottom = 100f,
            entries = cdEntries
        )

        val textEntries = listOf(
            RawSemanticsEntry(FallbackSemanticsKey("Text"), listOf("Sign in with Google")),
            RawSemanticsEntry(FallbackSemanticsKey("OnClick"), "click")
        )
        val textNode = mockSemanticsNodeWithRawEntries(
            id = 51,
            left = 0f,
            top = 100f,
            right = 100f,
            bottom = 200f,
            entries = textEntries
        )

        val rootNode = mockSemanticsNodeWithRawEntries(
            id = 1,
            left = 0f,
            top = 0f,
            right = 500f,
            bottom = 500f,
            entries = emptyList(),
            children = listOf(cdNode, textNode)
        )
        val semanticsOwner = mockk<SemanticsOwnerContract>()
        every { semanticsOwner.getUnmergedRootSemanticsNode() } returns rootNode

        val composeHostView = mockk<ComposeHostViewContract>(relaxed = true)
        every { composeHostView.getSemanticsOwner() } returns semanticsOwner
        every { composeHostView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        val snapshots = LayoutAuditor.extractComposeNodes(composeHostView, IntArray(2))
        assertThat(snapshots).hasSize(2)
        assertThat(snapshots[0].id).isEqualTo("Add to favorites")
        assertThat(snapshots[0].isInteractive).isTrue()
        assertThat(snapshots[1].id).isEqualTo("Sign in with Google")
        assertThat(snapshots[1].isInteractive).isTrue()
    }

    @Test
    fun `stripSemanticsKeyPrefix handles leading whitespace, casing, missing space, and empty names`() {
        assertThat(LayoutAuditor.stripSemanticsKeyPrefix("  SemanticsPropertyKey: TestTag  ")).isEqualTo("TestTag")
        assertThat(LayoutAuditor.stripSemanticsKeyPrefix("SemanticsPropertyKey:OnClick")).isEqualTo("OnClick")
        assertThat(LayoutAuditor.stripSemanticsKeyPrefix("SemanticsPropertyKey:   ContentDescription")).isEqualTo("ContentDescription")
        assertThat(LayoutAuditor.stripSemanticsKeyPrefix("semanticsPropertyKey: Text")).isEqualTo("Text")
        assertThat(LayoutAuditor.stripSemanticsKeyPrefix("SemanticsPropertyKey: ")).isEqualTo("")
        assertThat(LayoutAuditor.stripSemanticsKeyPrefix("CustomKey")).isEqualTo("CustomKey")
    }

    @Test
    fun `resolveSemanticsKeyName handles throwing toString and blank fallback names gracefully`() {
        val throwingKey = object {
            override fun toString(): String = throw RuntimeException("corrupt toString")
        }
        assertThat(LayoutAuditor.resolveSemanticsKeyName(throwingKey)).isEqualTo("")

        val nullMethodWithField = NullMethodFieldSemanticsKey("ResolvedFromField")
        assertThat(LayoutAuditor.resolveSemanticsKeyName(nullMethodWithField)).isEqualTo("ResolvedFromField")

        val blankFieldKey = object {
            val name: String = "   "
            override fun toString(): String = "SemanticsPropertyKey: ResolvedFromToString"
        }
        assertThat(LayoutAuditor.resolveSemanticsKeyName(blankFieldKey)).isEqualTo("ResolvedFromToString")
    }

    @Test
    fun `extractSemanticsProperties supports standard Map Entry objects and all interactive keys`() {
        val allInteractiveKeys = listOf(
            "OnClick", "OnLongClick", "SetText", "OnImeAction",
            "RequestFocus", "ToggleableState", "Selected", "ScrollBy"
        )

        val mapEntries = allInteractiveKeys.map { keyName ->
            java.util.AbstractMap.SimpleEntry(FallbackSemanticsKey(keyName), "handler_$keyName")
        }

        val extracted = LayoutAuditor.extractSemanticsProperties(mapEntries)
        assertThat(extracted).hasSize(8)
        allInteractiveKeys.forEach { keyName ->
            assertThat(extracted).containsKey(keyName)
            assertThat(extracted[keyName]).isEqualTo("handler_$keyName")
        }
    }

    @Test
    fun `audit with custom minTouchTargetDp evaluates elements against specified threshold`() {
        val tempDir = Files.createTempDirectory("layout_audit_threshold_test").toFile()
        try {
            val activity = mockk<Activity>()
            val window = mockk<Window>()
            val decorView = mockk<ViewGroup>()
            val resources = mockk<Resources>()
            val displayMetrics = DisplayMetrics().apply {
                density = 2f
                widthPixels = 720
                heightPixels = 1280
            }

            every { activity.window } returns window
            every { window.decorView } returns decorView
            every { activity.resources } returns resources
            every { activity.filesDir } returns tempDir
            every { activity.getExternalFilesDir(null) } returns null
            every { resources.displayMetrics } returns displayMetrics
            every { decorView.isShown } returns true
            every { decorView.tag } returns null
            every { decorView.getLocationInWindow(any()) } answers {
                val arr = firstArg<IntArray>()
                arr[0] = 0
                arr[1] = 0
            }

            // Subview 1: 44dp x 44dp control (88px x 88px)
            val iosButton = mockk<View>()
            every { iosButton.isShown } returns true
            every { iosButton.tag } returns null
            every { iosButton.id } returns 101
            every { iosButton.isClickable } returns true
            every { iosButton.isLongClickable } returns false
            every { iosButton.isFocusable } returns false
            every { iosButton.hasOnClickListeners() } returns false
            every { iosButton.width } returns 88
            every { iosButton.height } returns 88
            every { iosButton.paddingLeft } returns 0
            every { iosButton.paddingTop } returns 0
            every { iosButton.paddingRight } returns 0
            every { iosButton.paddingBottom } returns 0
            every { iosButton.layoutParams } returns null
            every { iosButton.resources } returns resources
            every { resources.getResourceEntryName(101) } returns "btn_ios_compact"
            every { iosButton.getLocationInWindow(any()) } answers {
                val arr = firstArg<IntArray>()
                arr[0] = 20
                arr[1] = 40
            }

            every { decorView.childCount } returns 1
            every { decorView.getChildAt(0) } returns iosButton
            every { decorView.id } returns -1
            every { decorView.width } returns 720
            every { decorView.height } returns 1280
            every { decorView.isClickable } returns false
            every { decorView.isLongClickable } returns false
            every { decorView.isFocusable } returns false
            every { decorView.hasOnClickListeners() } returns false
            every { decorView.paddingLeft } returns 0
            every { decorView.paddingTop } returns 0
            every { decorView.paddingRight } returns 0
            every { decorView.paddingBottom } returns 0
            every { decorView.layoutParams } returns null

            // 1. Audit under default 48dp threshold -> fails (44dp < 48dp)
            val jsonDefault = JSONObject(LayoutAuditor.audit(activity, minTouchTargetDp = 48))
            assertThat(jsonDefault.getInt("target_threshold_dp")).isEqualTo(48)
            assertThat(jsonDefault.getInt("touch_target_violations_count")).isEqualTo(1)
            val defaultItem = jsonDefault.getJSONArray("interactive_elements").getJSONObject(0)
            assertThat(defaultItem.getBoolean("passes_48dp")).isFalse()
            assertThat(defaultItem.getInt("target_threshold_dp")).isEqualTo(48)
            assertThat(defaultItem.getJSONObject("deficit_dp").getInt("width_deficit")).isEqualTo(4)

            // 2. Audit under iOS 44dp threshold -> passes! (44dp >= 44dp)
            val jsonIos = JSONObject(LayoutAuditor.audit(activity, minTouchTargetDp = 44))
            assertThat(jsonIos.getInt("target_threshold_dp")).isEqualTo(44)
            assertThat(jsonIos.getInt("touch_target_violations_count")).isEqualTo(0)
            val iosItem = jsonIos.getJSONArray("interactive_elements").getJSONObject(0)
            assertThat(iosItem.getBoolean("passes_48dp")).isTrue()
            assertThat(iosItem.getInt("target_threshold_dp")).isEqualTo(44)
            assertThat(iosItem.isNull("deficit_dp")).isTrue()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `TouchTargetOverlayView minTouchTargetDp property dynamically controls violation boundary`() {
        val context = mockk<Context>(relaxed = true)
        val activity = mockk<Activity>(relaxed = true)
        val window = mockk<Window>(relaxed = true)
        val decorView = mockk<ViewGroup>(relaxed = true)
        val resources = mockk<Resources>(relaxed = true)
        val displayMetrics = DisplayMetrics().apply {
            density = 1f
            widthPixels = 720
            heightPixels = 1280
        }

        every { context.resources } returns resources
        every { activity.resources } returns resources
        every { resources.displayMetrics } returns displayMetrics
        every { activity.window } returns window
        every { window.decorView } returns decorView

        val overlay = TouchTargetOverlayView(context, activity)
        assertThat(overlay.minTouchTargetDp).isEqualTo(48)

        overlay.minTouchTargetDp = 44
        assertThat(overlay.minTouchTargetDp).isEqualTo(44)

        overlay.minTouchTargetDp = 24
        assertThat(overlay.minTouchTargetDp).isEqualTo(24)

        // Negative or zero values ignored
        overlay.minTouchTargetDp = -5
        assertThat(overlay.minTouchTargetDp).isEqualTo(24)
    }
}

