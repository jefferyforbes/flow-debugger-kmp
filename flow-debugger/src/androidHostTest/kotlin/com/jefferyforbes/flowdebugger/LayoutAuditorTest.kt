package com.jefferyforbes.flowdebugger

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Paint
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.MultiAutoCompleteTextView
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.fixtures.AppCompatEditText
import com.jefferyforbes.flowdebugger.fixtures.CustomStoreField
import com.jefferyforbes.flowdebugger.fixtures.CustomStoreSubclassView
import com.jefferyforbes.flowdebugger.fixtures.TextInputEditText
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
        LayoutAuditor.activeRootViewsProvider = null
    }

    @After
    fun tearDown() {
        FlowDebuggerController.resetForTesting()
        LayoutAuditor.activeRootViewsProvider = null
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
    fun `LayoutBoundsOverlayView draws sibling spacing exclusively between true siblings sharing parentNodeId`() {
        // Group A (parentNodeId = 10): two siblings with horizontal gap = 20px at y=[20, 60]
        val childA1 = mockSemanticsNode(11, 10f, 20f, 50f, 60f, props = mapOf("TestTag" to "a1"))
        val childA2 = mockSemanticsNode(12, 70f, 20f, 110f, 60f, props = mapOf("TestTag" to "a2"))
        val groupA = mockSemanticsNode(10, 10f, 20f, 110f, 60f, props = emptyMap(), children = listOf(childA1, childA2))

        // Group B (parentNodeId = 20): two siblings with horizontal gap = 20px at y=[100, 140]
        val childB1 = mockSemanticsNode(21, 10f, 100f, 50f, 140f, props = mapOf("TestTag" to "b1"))
        val childB2 = mockSemanticsNode(22, 70f, 100f, 110f, 140f, props = mapOf("TestTag" to "b2"))
        val groupB = mockSemanticsNode(20, 10f, 100f, 110f, 140f, props = emptyMap(), children = listOf(childB1, childB2))

        // Root semantics node (id = 0) holds groupA and groupB
        val rootNode = mockSemanticsNode(0, 0f, 0f, 500f, 500f, props = emptyMap(), children = listOf(groupA, groupB))

        val (_, canvas) = createBoundsOverlayWithComposeRoot(rootNode)

        // Horizontal spacing lines within Group A (at midY = 40f) and Group B (at midY = 120f) ARE drawn
        verify(atLeast = 1) { canvas.drawLine(50f, 40f, 70f, 40f, any<Paint>()) }
        verify(atLeast = 1) { canvas.drawLine(50f, 120f, 70f, 120f, any<Paint>()) }
        verify(atLeast = 2) { canvas.drawText("20dp", any(), any(), any<Paint>()) }

        // Cross-parent vertical spacing lines between Group A and Group B (y: 60f to 100f, verticalGap = 40px) MUST NOT be drawn
        verify(exactly = 0) { canvas.drawLine(30f, 60f, 30f, 100f, any<Paint>()) }
        verify(exactly = 0) { canvas.drawLine(90f, 60f, 90f, 100f, any<Paint>()) }
        verify(exactly = 0) { canvas.drawText("40dp", any(), any(), any<Paint>()) }
    }

    @Test
    fun `LayoutBoundsOverlayView does not draw sibling spacing between parent and child nodes`() {
        // Child node (parentNodeId = 10) positioned vertically adjacent to its parent
        val childNode = mockSemanticsNode(11, 10f, 90f, 100f, 130f, props = mapOf("TestTag" to "child_item"))
        // Parent node (id = 10, parentNodeId = 1) containing childNode
        val parentNode = mockSemanticsNode(10, 10f, 20f, 100f, 80f, props = mapOf("TestTag" to "parent_card"), children = listOf(childNode))
        val rootNode = mockSemanticsNode(1, 0f, 0f, 500f, 500f, props = emptyMap(), children = listOf(parentNode))

        val (_, canvas) = createBoundsOverlayWithComposeRoot(rootNode)

        // Mid-X is (10+100)/2 = 55f, vertical gap is 90f - 80f = 10px. Spacing line MUST NOT be drawn between parent and child
        verify(exactly = 0) { canvas.drawLine(55f, 80f, 55f, 90f, any<Paint>()) }
        verify(exactly = 0) { canvas.drawLine(any(), any(), any(), any(), any<Paint>()) }
        verify(exactly = 0) { canvas.drawText("10dp", any(), any(), any<Paint>()) }
    }

    @Test
    fun `LayoutBoundsOverlayView ignores unparented nodes with negative parentNodeId`() {
        // Two adjacent nodes placed within a root whose id is -1 (yielding parentNodeId = -1 for direct children)
        val node1 = mockSemanticsNode(101, 10f, 20f, 50f, 60f, props = mapOf("TestTag" to "unparented1"))
        val node2 = mockSemanticsNode(102, 70f, 20f, 110f, 60f, props = mapOf("TestTag" to "unparented2"))
        val rootNode = mockSemanticsNode(-1, 0f, 0f, 500f, 500f, props = emptyMap(), children = listOf(node1, node2))

        val (_, canvas) = createBoundsOverlayWithComposeRoot(rootNode)

        // Horizontal gap is 20px, but parentNodeId is -1 (< 0), so no spacing lines or badges should be drawn
        verify(exactly = 0) { canvas.drawLine(any(), any(), any(), any(), any<Paint>()) }
        verify(exactly = 0) { canvas.drawText("20dp", any(), any(), any<Paint>()) }
    }

    @Test
    fun `LayoutBoundsOverlayView does not draw sibling spacing across separate ComposeView hosts even with colliding parentNodeIds`() {
        // Host 1: direct child of root1 (id = 0) -> parentNodeId = 0
        val nodeInHost1 = mockSemanticsNode(11, 10f, 20f, 50f, 60f, props = mapOf("TestTag" to "host1_node"))
        val root1 = mockSemanticsNode(0, 0f, 0f, 500f, 500f, props = emptyMap(), children = listOf(nodeInHost1))

        // Host 2: direct child of root2 (id = 0) -> colliding parentNodeId = 0, placed adjacent with 20px vertical gap
        val nodeInHost2 = mockSemanticsNode(21, 10f, 80f, 50f, 120f, props = mapOf("TestTag" to "host2_node"))
        val root2 = mockSemanticsNode(0, 0f, 0f, 500f, 500f, props = emptyMap(), children = listOf(nodeInHost2))

        val (_, canvas) = createBoundsOverlayWithComposeRoots(listOf(root1, root2))

        // Despite identical parentNodeId = 0, 20px gap, and orthogonal X overlap, nodes belong to separate ComposeView hosts
        verify(exactly = 0) { canvas.drawLine(any(), any(), any(), any(), any<Paint>()) }
        verify(exactly = 0) { canvas.drawText("20dp", any(), any(), any<Paint>()) }
    }

    @Test
    fun `LayoutBoundsOverlayView draws sibling spacing regardless of RTL or zIndex semantics traversal order`() {
        // Horizontal siblings listed right-to-left (x=[70..110] before x=[10..50]) with 20px gap at midY = 40f
        val rightSibling = mockSemanticsNode(11, 70f, 20f, 110f, 60f, props = mapOf("TestTag" to "right_first"))
        val leftSibling = mockSemanticsNode(12, 10f, 20f, 50f, 60f, props = mapOf("TestTag" to "left_second"))
        // Vertical sibling listed bottom-to-top below leftSibling (y=[85..125], gap = 25px at midX = 30f)
        val bottomSibling = mockSemanticsNode(13, 10f, 85f, 50f, 125f, props = mapOf("TestTag" to "bottom_first"))
        val parent = mockSemanticsNode(
            10,
            0f,
            0f,
            200f,
            200f,
            props = emptyMap(),
            children = listOf(rightSibling, bottomSibling, leftSibling)
        )
        val root = mockSemanticsNode(0, 0f, 0f, 500f, 500f, props = emptyMap(), children = listOf(parent))

        val (_, canvas) = createBoundsOverlayWithComposeRoot(root)

        verify(atLeast = 1) { canvas.drawLine(50f, 40f, 70f, 40f, any<Paint>()) }
        verify(atLeast = 1) { canvas.drawText("20dp", any(), any(), any<Paint>()) }
        verify(atLeast = 1) { canvas.drawLine(30f, 60f, 30f, 85f, any<Paint>()) }
        verify(atLeast = 1) { canvas.drawText("25dp", any(), any(), any<Paint>()) }
    }

    @Test
    fun `LayoutBoundsOverlayView skips touching overlapping and strictly diagonal Compose siblings`() {
        val anchor = mockSemanticsNode(11, 10f, 20f, 50f, 60f, props = mapOf("TestTag" to "anchor"))
        // Touching right edge (x = 50f, hGap = 0px)
        val touching = mockSemanticsNode(12, 50f, 20f, 90f, 60f, props = mapOf("TestTag" to "touching"))
        // Overlapping horizontally (x = 30f..70f, hGap = -20px)
        val overlapping = mockSemanticsNode(13, 30f, 20f, 70f, 60f, props = mapOf("TestTag" to "overlapping"))
        // Strictly diagonal / corner-touching (x = 50f..90f, y = 60f..100f -> zero orthogonal overlap)
        val diagonal = mockSemanticsNode(14, 50f, 60f, 90f, 100f, props = mapOf("TestTag" to "diagonal"))
        val parent = mockSemanticsNode(
            10,
            0f,
            0f,
            200f,
            200f,
            props = emptyMap(),
            children = listOf(anchor, touching, overlapping, diagonal)
        )
        val root = mockSemanticsNode(0, 0f, 0f, 500f, 500f, props = emptyMap(), children = listOf(parent))

        val (_, canvas) = createBoundsOverlayWithComposeRoot(root)

        verify(exactly = 0) { canvas.drawLine(any(), any(), any(), any(), any<Paint>()) }
    }

    private fun createBoundsOverlayWithComposeRoots(
        roots: List<SemanticsNodeContract>,
        densityVal: Float = 1.0f
    ): Pair<LayoutBoundsOverlayView, Canvas> {
        val context = mockk<Context>(relaxed = true)
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val decorView = mockk<ViewGroup>(relaxed = true)
        val resources = mockk<Resources>()
        val displayMetrics = DisplayMetrics().apply {
            density = densityVal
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

        val hosts = roots.map { root ->
            val owner = mockk<SemanticsOwnerContract>()
            every { owner.getUnmergedRootSemanticsNode() } returns root
            val host = mockk<ComposeHostViewContract>(relaxed = true)
            every { host.isShown } returns true
            every { host.visibility } returns View.VISIBLE
            every { host.tag } returns null
            every { host.width } returns 1080
            every { host.height } returns 2400
            every { host.getSemanticsOwner() } returns owner
            every { host.getLocationInWindow(any()) } answers {
                val arr = firstArg<IntArray>()
                arr[0] = 0
                arr[1] = 0
            }
            host
        }

        every { decorView.isShown } returns true
        every { decorView.visibility } returns View.VISIBLE
        every { decorView.tag } returns null
        every { decorView.childCount } returns hosts.size
        hosts.forEachIndexed { index, host ->
            every { decorView.getChildAt(index) } returns host
        }
        every { decorView.width } returns 1080
        every { decorView.height } returns 2400

        val boundsOverlay = LayoutBoundsOverlayView(context, activity)
        val canvas = mockk<Canvas>(relaxed = true)
        boundsOverlay.onDraw(canvas)
        return Pair(boundsOverlay, canvas)
    }

    private fun createBoundsOverlayWithComposeRoot(
        rootSemanticsNode: SemanticsNodeContract,
        densityVal: Float = 1.0f
    ): Pair<LayoutBoundsOverlayView, Canvas> =
        createBoundsOverlayWithComposeRoots(listOf(rootSemanticsNode), densityVal)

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

    private fun createComposeAuditActivity(
        rootNode: SemanticsNodeContract,
        density: Float = 2f
    ): Activity {
        val semanticsOwner = mockk<SemanticsOwnerContract>()
        every { semanticsOwner.getUnmergedRootSemanticsNode() } returns rootNode

        val composeHostView = mockk<ComposeHostViewContract>(relaxed = true)
        every { composeHostView.isShown } returns true
        every { composeHostView.tag } returns null
        every { composeHostView.id } returns -1
        every { composeHostView.width } returns 720
        every { composeHostView.height } returns 1280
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

        return createDecorAuditActivity(listOf(composeHostView), density)
    }

    private fun createDecorAuditActivity(
        children: List<View>,
        density: Float = 2f
    ): Activity {
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val decorView = mockk<ViewGroup>()
        val resources = mockk<Resources>()
        val displayMetrics = DisplayMetrics()
        displayMetrics.density = density
        displayMetrics.widthPixels = 720
        displayMetrics.heightPixels = 1280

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
        every { decorView.childCount } returns children.size
        children.forEachIndexed { index, child ->
            every { decorView.getChildAt(index) } returns child
        }
        return activity
    }

    private fun mockStrictAuditView(
        view: View,
        id: Int,
        leftPx: Int,
        topPx: Int,
        widthPx: Int,
        heightPx: Int,
        resources: Resources,
        idName: String
    ) {
        every { view.isShown } returns true
        every { view.tag } returns null
        every { view.id } returns id
        every { view.isClickable } returns false
        every { view.isLongClickable } returns false
        every { view.isFocusable } returns false
        every { view.hasOnClickListeners() } returns false
        every { view.width } returns widthPx
        every { view.height } returns heightPx
        every { view.paddingLeft } returns 0
        every { view.paddingTop } returns 0
        every { view.paddingRight } returns 0
        every { view.paddingBottom } returns 0
        every { view.layoutParams } returns null
        every { view.resources } returns resources
        every { resources.getResourceEntryName(id) } returns idName
        every { view.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = leftPx
            arr[1] = topPx
        }
    }

    @Test
    fun `extractComposeNodes and audit detect isEditable across Compose editable keys and IsEditable`() {
        val setTextNode = mockSemanticsNode(
            id = 10,
            left = 0f,
            top = 0f,
            right = 200f,
            bottom = 100f,
            props = mapOf("TestTag" to "field_set_text", "SetText" to "action")
        )
        val editableTextNode = mockSemanticsNode(
            id = 11,
            left = 0f,
            top = 100f,
            right = 200f,
            bottom = 200f,
            props = mapOf("TestTag" to "field_editable_text", "EditableText" to listOf("abc"))
        )
        val insertTextNode = mockSemanticsNode(
            id = 12,
            left = 0f,
            top = 200f,
            right = 200f,
            bottom = 300f,
            props = mapOf("TestTag" to "field_insert_text", "InsertTextAtCursor" to "action")
        )
        val imeActionNode = mockSemanticsNode(
            id = 13,
            left = 0f,
            top = 300f,
            right = 200f,
            bottom = 400f,
            props = mapOf("TestTag" to "field_ime", "OnImeAction" to "action")
        )
        val isEditableTrueNode = mockSemanticsNode(
            id = 14,
            left = 0f,
            top = 400f,
            right = 200f,
            bottom = 500f,
            props = mapOf("TestTag" to "field_is_editable", "IsEditable" to true)
        )
        val nonEditableButton = mockSemanticsNode(
            id = 15,
            left = 0f,
            top = 500f,
            right = 200f,
            bottom = 600f,
            props = mapOf("TestTag" to "btn_regular", "OnClick" to "click", "IsEditable" to false)
        )
        val readOnlyLabel = mockSemanticsNode(
            id = 16,
            left = 0f,
            top = 600f,
            right = 200f,
            bottom = 700f,
            props = mapOf("Text" to listOf("Static"), "IsEditable" to false)
        )
        val rootNode = mockSemanticsNode(
            id = 1,
            left = 0f,
            top = 0f,
            right = 720f,
            bottom = 1280f,
            props = emptyMap(),
            children = listOf(
                setTextNode,
                editableTextNode,
                insertTextNode,
                imeActionNode,
                isEditableTrueNode,
                nonEditableButton,
                readOnlyLabel
            )
        )
        val activity = createComposeAuditActivity(rootNode)
        val json = JSONObject(LayoutAuditor.audit(activity))
        val interactive = json.getJSONArray("interactive_elements")

        assertThat(json.getInt("total_interactive_elements")).isEqualTo(6)
        assertThat(interactive.getJSONObject(0).getString("id")).isEqualTo("field_set_text")
        assertThat(interactive.getJSONObject(0).getBoolean("is_editable")).isTrue()
        assertThat(interactive.getJSONObject(1).getString("id")).isEqualTo("field_editable_text")
        assertThat(interactive.getJSONObject(1).getBoolean("is_editable")).isTrue()
        assertThat(interactive.getJSONObject(2).getString("id")).isEqualTo("field_insert_text")
        assertThat(interactive.getJSONObject(2).getBoolean("is_editable")).isTrue()
        assertThat(interactive.getJSONObject(3).getString("id")).isEqualTo("field_ime")
        assertThat(interactive.getJSONObject(3).getBoolean("is_editable")).isTrue()
        assertThat(interactive.getJSONObject(4).getString("id")).isEqualTo("field_is_editable")
        assertThat(interactive.getJSONObject(4).getBoolean("is_editable")).isTrue()
        assertThat(interactive.getJSONObject(5).getString("id")).isEqualTo("btn_regular")
        assertThat(interactive.getJSONObject(5).getBoolean("is_editable")).isFalse()
    }

    @Test
    fun `resolveDescendantLabel extracts deduplicated child labels and enforces depth, node, and char bounds`() {
        val childIcon = mockSemanticsNode(
            id = 21,
            left = 10f,
            top = 10f,
            right = 40f,
            bottom = 40f,
            props = mapOf("ContentDescription" to listOf("Cart"))
        )
        val childText = mockSemanticsNode(
            id = 22,
            left = 50f,
            top = 10f,
            right = 150f,
            bottom = 40f,
            props = mapOf("Text" to listOf("Add", "Cart", "Item"))
        )
        val containerButton = mockSemanticsNode(
            id = 20,
            left = 0f,
            top = 0f,
            right = 200f,
            bottom = 100f,
            props = mapOf("TestTag" to "   ", "Role" to "Button", "OnClick" to "click"),
            children = listOf(childIcon, childText)
        )

        val depth7Leaf = mockSemanticsNode(
            id = 37,
            left = 0f,
            top = 200f,
            right = 100f,
            bottom = 300f,
            props = mapOf("Text" to listOf("TooDeep"))
        )
        val depth6Leaf = mockSemanticsNode(
            id = 36,
            left = 0f,
            top = 200f,
            right = 100f,
            bottom = 300f,
            props = mapOf("Text" to listOf("AtDepth6")),
            children = listOf(depth7Leaf)
        )
        var wrapped = depth6Leaf
        for (depth in 5 downTo 1) {
            wrapped = mockSemanticsNode(
                id = 30 + depth,
                left = 0f,
                top = 200f,
                right = 100f,
                bottom = 300f,
                props = emptyMap(),
                children = listOf(wrapped)
            )
        }
        val deepButton = mockSemanticsNode(
            id = 30,
            left = 0f,
            top = 200f,
            right = 200f,
            bottom = 300f,
            props = mapOf("OnClick" to "click"),
            children = listOf(wrapped)
        )

        val longPartA = "A".repeat(120)
        val longPartB = "B".repeat(20)
        val longButton = mockSemanticsNode(
            id = 40,
            left = 0f,
            top = 320f,
            right = 200f,
            bottom = 420f,
            props = mapOf("OnClick" to "click"),
            children = listOf(
                mockSemanticsNode(41, 0f, 320f, 100f, 420f, props = mapOf("Text" to listOf(longPartA))),
                mockSemanticsNode(42, 100f, 320f, 200f, 420f, props = mapOf("Text" to listOf(longPartB)))
            )
        )

        val manyChildren = (0 until 40).map { idx ->
            mockSemanticsNode(
                id = 100 + idx,
                left = 0f,
                top = 440f,
                right = 100f,
                bottom = 540f,
                props = mapOf("Text" to listOf("N$idx"))
            )
        }
        val crowdedButton = mockSemanticsNode(
            id = 50,
            left = 0f,
            top = 440f,
            right = 200f,
            bottom = 540f,
            props = mapOf("OnClick" to "click"),
            children = manyChildren
        )

        val rootNode = mockSemanticsNode(
            id = 1,
            left = 0f,
            top = 0f,
            right = 720f,
            bottom = 1280f,
            props = emptyMap(),
            children = listOf(containerButton, deepButton, longButton, crowdedButton)
        )
        val activity = createComposeAuditActivity(rootNode)
        val interactive = JSONObject(LayoutAuditor.audit(activity)).getJSONArray("interactive_elements")

        assertThat(interactive.getJSONObject(0).getString("id")).isEqualTo("Cart Add Item")
        assertThat(interactive.getJSONObject(1).getString("id")).isEqualTo("AtDepth6")

        val truncatedId = interactive.getJSONObject(2).getString("id")
        assertThat(truncatedId.length).isEqualTo(128)
        assertThat(truncatedId).startsWith(longPartA)

        val crowdedId = interactive.getJSONObject(3).getString("id")
        assertThat(crowdedId).contains("N0")
        assertThat(crowdedId).contains("N31")
        assertThat(crowdedId).doesNotContain("N32")
    }

    @Test
    fun `resolveDescendantLabel stops at interactive child barriers and prevents text leakage`() {
        val grandchildPromo = mockSemanticsNode(
            id = 64,
            left = 10f,
            top = 10f,
            right = 90f,
            bottom = 50f,
            props = mapOf("Text" to listOf("Promo"))
        )
        val nestedButton = mockSemanticsNode(
            id = 62,
            left = 10f,
            top = 10f,
            right = 110f,
            bottom = 60f,
            props = mapOf("OnClick" to "click", "Text" to listOf("Apply Coupon")),
            children = listOf(grandchildPromo)
        )
        val nestedEditable = mockSemanticsNode(
            id = 63,
            left = 120f,
            top = 10f,
            right = 220f,
            bottom = 60f,
            props = mapOf("IsEditable" to true, "Text" to listOf("Inner Input"))
        )
        val parentText = mockSemanticsNode(
            id = 61,
            left = 10f,
            top = 70f,
            right = 150f,
            bottom = 110f,
            props = mapOf("Text" to listOf("Checkout"))
        )
        val parentCard = mockSemanticsNode(
            id = 60,
            left = 0f,
            top = 0f,
            right = 300f,
            bottom = 120f,
            props = mapOf("OnClick" to "card_click"),
            children = listOf(nestedButton, nestedEditable, parentText)
        )
        val rootNode = mockSemanticsNode(
            id = 1,
            left = 0f,
            top = 0f,
            right = 720f,
            bottom = 1280f,
            props = emptyMap(),
            children = listOf(parentCard)
        )
        val activity = createComposeAuditActivity(rootNode)
        val interactive = JSONObject(LayoutAuditor.audit(activity)).getJSONArray("interactive_elements")

        assertThat(interactive.length()).isEqualTo(3)
        assertThat(interactive.getJSONObject(0).getString("id")).isEqualTo("Checkout")
        assertThat(interactive.getJSONObject(1).getString("id")).isEqualTo("Apply Coupon")
        assertThat(interactive.getJSONObject(2).getString("id")).isEqualTo("Inner Input")
    }

    @Test
    fun `resolveDescendantLabel skips InvisibleToUser and HideFromAccessibility subtrees`() {
        val invisibleNode = mockSemanticsNode(
            id = 71,
            left = 0f,
            top = 0f,
            right = 100f,
            bottom = 50f,
            props = mapOf("InvisibleToUser" to Unit, "Text" to listOf("HiddenA")),
            children = listOf(
                mockSemanticsNode(72, 0f, 0f, 100f, 50f, props = mapOf("Text" to listOf("HiddenGrandchildA")))
            )
        )
        val hiddenA11yNode = mockSemanticsNode(
            id = 73,
            left = 0f,
            top = 0f,
            right = 100f,
            bottom = 50f,
            props = mapOf("HideFromAccessibility" to Unit, "ContentDescription" to listOf("HiddenB")),
            children = listOf(
                mockSemanticsNode(74, 0f, 0f, 100f, 50f, props = mapOf("Text" to listOf("HiddenGrandchildB")))
            )
        )
        val visibleLabel = mockSemanticsNode(
            id = 75,
            left = 0f,
            top = 0f,
            right = 100f,
            bottom = 50f,
            props = mapOf("Text" to listOf("Confirm"))
        )
        val button = mockSemanticsNode(
            id = 70,
            left = 0f,
            top = 0f,
            right = 200f,
            bottom = 100f,
            props = mapOf("OnClick" to "click"),
            children = listOf(invisibleNode, hiddenA11yNode, visibleLabel)
        )
        val rootNode = mockSemanticsNode(
            id = 1,
            left = 0f,
            top = 0f,
            right = 720f,
            bottom = 1280f,
            props = emptyMap(),
            children = listOf(button)
        )
        val activity = createComposeAuditActivity(rootNode)
        val interactive = JSONObject(LayoutAuditor.audit(activity)).getJSONArray("interactive_elements")

        assertThat(interactive.length()).isEqualTo(1)
        assertThat(interactive.getJSONObject(0).getString("id")).isEqualTo("Confirm")
    }

    @Test
    fun `EditableText changes never mutate Compose text field node ID`() {
        val labelChild = mockSemanticsNode(
            id = 81,
            left = 0f,
            top = 0f,
            right = 200f,
            bottom = 40f,
            props = mapOf("Text" to listOf("Email"))
        )
        val editableChild = mockSemanticsNode(
            id = 82,
            left = 0f,
            top = 40f,
            right = 200f,
            bottom = 80f,
            props = mapOf("EditableText" to listOf("secret_input"))
        )
        val firstField = mockSemanticsNode(
            id = 80,
            left = 0f,
            top = 0f,
            right = 300f,
            bottom = 100f,
            props = mapOf(
                "SetText" to "set_text",
                "IsEditable" to true,
                "EditableText" to listOf("alice@example.com")
            ),
            children = listOf(labelChild, editableChild)
        )
        val unlabeledEditableField = mockSemanticsNode(
            id = 88,
            left = 0f,
            top = 120f,
            right = 300f,
            bottom = 220f,
            props = mapOf(
                "SetText" to "set_text",
                "EditableText" to listOf("typed_secret")
            )
        )
        val rootBefore = mockSemanticsNode(
            id = 1,
            left = 0f,
            top = 0f,
            right = 720f,
            bottom = 1280f,
            props = emptyMap(),
            children = listOf(firstField, unlabeledEditableField)
        )
        val idsBefore = JSONObject(LayoutAuditor.audit(createComposeAuditActivity(rootBefore)))
            .getJSONArray("interactive_elements")

        val updatedField = mockSemanticsNode(
            id = 80,
            left = 0f,
            top = 0f,
            right = 300f,
            bottom = 100f,
            props = mapOf(
                "SetText" to "set_text",
                "IsEditable" to true,
                "EditableText" to listOf("bob@example.com")
            ),
            children = listOf(labelChild, editableChild)
        )
        val rootAfter = mockSemanticsNode(
            id = 1,
            left = 0f,
            top = 0f,
            right = 720f,
            bottom = 1280f,
            props = emptyMap(),
            children = listOf(updatedField, unlabeledEditableField)
        )
        val idsAfter = JSONObject(LayoutAuditor.audit(createComposeAuditActivity(rootAfter)))
            .getJSONArray("interactive_elements")

        assertThat(idsBefore.getJSONObject(0).getString("id")).isEqualTo("Email")
        assertThat(idsAfter.getJSONObject(0).getString("id")).isEqualTo("Email")
        assertThat(idsBefore.getJSONObject(0).getBoolean("is_editable")).isTrue()
        assertThat(idsBefore.getJSONObject(1).getString("id")).isEqualTo("compose_node_82")
        assertThat(idsBefore.getJSONObject(2).getString("id")).isEqualTo("compose_node_88")
        assertThat(idsAfter.getJSONObject(2).getString("id")).isEqualTo("compose_node_88")
    }

    @Test
    fun `extractComposeNodes and resolveDescendantLabel keep unkeyed id == 0 siblings while blocking cycles`() {
        val rect = mockk<BoundsRectContract>()
        every { rect.getLeft() } returns 0f
        every { rect.getTop() } returns 0f
        every { rect.getRight() } returns 200f
        every { rect.getBottom() } returns 100f

        val textKey = mockk<SemanticsKeyContract>()
        every { textKey.getName() } returns "Text"
        val clickKey = mockk<SemanticsKeyContract>()
        every { clickKey.getName() } returns "OnClick"

        fun entry(key: SemanticsKeyContract, value: Any?): SemanticsEntryContract {
            val e = mockk<SemanticsEntryContract>()
            every { e.getKey() } returns key
            every { e.getValue() } returns value
            return e
        }

        val siblingAlpha = mockk<SemanticsNodeContract>()
        every { siblingAlpha.getId() } returns 0
        every { siblingAlpha.getBoundsInRoot() } returns rect
        every { siblingAlpha.getTouchBoundsInRoot() } returns rect
        every { siblingAlpha.getConfig() } returns listOf(entry(textKey, listOf("Alpha")))
        every { siblingAlpha.getReplacedChildren() } returns listOf(siblingAlpha)

        val zeroChildPay = mockk<SemanticsNodeContract>()
        val zeroChildNow = mockk<SemanticsNodeContract>()
        val siblingButton = mockk<SemanticsNodeContract>()

        every { zeroChildPay.getId() } returns 0
        every { zeroChildPay.getBoundsInRoot() } returns rect
        every { zeroChildPay.getTouchBoundsInRoot() } returns rect
        every { zeroChildPay.getConfig() } returns listOf(entry(textKey, listOf("Pay")))
        every { zeroChildPay.getReplacedChildren() } returns listOf(siblingButton)

        every { zeroChildNow.getId() } returns 0
        every { zeroChildNow.getBoundsInRoot() } returns rect
        every { zeroChildNow.getTouchBoundsInRoot() } returns rect
        every { zeroChildNow.getConfig() } returns listOf(entry(textKey, listOf("Now")))
        every { zeroChildNow.getReplacedChildren() } returns emptyList()

        every { siblingButton.getId() } returns 0
        every { siblingButton.getBoundsInRoot() } returns rect
        every { siblingButton.getTouchBoundsInRoot() } returns rect
        every { siblingButton.getConfig() } returns listOf(entry(clickKey, "click"))
        every { siblingButton.getReplacedChildren() } returns listOf(zeroChildPay, zeroChildNow)

        val rootZero = mockSemanticsNode(
            id = 0,
            left = 0f,
            top = 0f,
            right = 720f,
            bottom = 1280f,
            props = emptyMap(),
            children = listOf(siblingAlpha, siblingButton)
        )
        val activity = createComposeAuditActivity(rootZero)
        val json = JSONObject(LayoutAuditor.audit(activity))
        val interactive = json.getJSONArray("interactive_elements")

        // Both id == 0 siblings and both id == 0 grandchildren were visited (4 Compose nodes + decor + host)
        assertThat(json.getInt("total_views_inspected")).isEqualTo(6)
        assertThat(interactive.length()).isEqualTo(1)
        assertThat(interactive.getJSONObject(0).getString("id")).isEqualTo("Pay Now")
    }

    @Test
    fun `audit emits bounds_dp and is_editable for EditText, subclasses, strict View mocks, and Compose touch bounds fallback`() {
        val resources = mockk<Resources>()
        val editTextView = mockk<EditText>()
        mockStrictAuditView(
            view = editTextView,
            id = 501,
            leftPx = 20,
            topPx = 40,
            widthPx = 200,
            heightPx = 80,
            resources = resources,
            idName = "input_email"
        )

        val strictClickableView = mockk<View>()
        mockStrictAuditView(
            view = strictClickableView,
            id = 502,
            leftPx = 20,
            topPx = 140,
            widthPx = 120,
            heightPx = 96,
            resources = resources,
            idName = "btn_strict"
        )
        every { strictClickableView.isClickable } returns true

        val customAppCompatView = mockk<CustomStoreField>()
        mockStrictAuditView(
            view = customAppCompatView,
            id = 503,
            leftPx = 20,
            topPx = 260,
            widthPx = 160,
            heightPx = 96,
            resources = resources,
            idName = "input_appcompat_subclass"
        )

        val textInputView = mockk<TextInputEditText>()
        mockStrictAuditView(
            view = textInputView,
            id = 504,
            leftPx = 20,
            topPx = 380,
            widthPx = 160,
            heightPx = 96,
            resources = resources,
            idName = "input_material"
        )

        val autoCompleteView = mockk<AutoCompleteTextView>()
        val multiAutoCompleteView = mockk<MultiAutoCompleteTextView>()
        every { autoCompleteView.isClickable } returns false
        every { autoCompleteView.isLongClickable } returns false
        every { autoCompleteView.isFocusable } returns false
        every { autoCompleteView.hasOnClickListeners() } returns false
        every { multiAutoCompleteView.isClickable } returns false
        every { multiAutoCompleteView.isLongClickable } returns false
        every { multiAutoCompleteView.isFocusable } returns false
        every { multiAutoCompleteView.hasOnClickListeners() } returns false
        assertThat(LayoutAuditor.isInteractiveView(autoCompleteView)).isTrue()
        assertThat(LayoutAuditor.isInteractiveView(multiAutoCompleteView)).isTrue()

        val expandedTouchNode = mockSemanticsNode(
            id = 91,
            left = 24f,
            top = 500f,
            right = 72f,
            bottom = 548f,
            touchLeft = 0f,
            touchTop = 476f,
            touchRight = 96f,
            touchBottom = 572f,
            props = mapOf("TestTag" to "compose_expanded_icon", "OnClick" to "click")
        )
        val degenerateTouchNode = mockSemanticsNode(
            id = 92,
            left = 100f,
            top = 500f,
            right = 200f,
            bottom = 600f,
            touchLeft = 0f,
            touchTop = 0f,
            touchRight = 0f,
            touchBottom = 0f,
            props = mapOf("TestTag" to "compose_fallback_bounds", "OnClick" to "click")
        )
        val composeRoot = mockSemanticsNode(
            id = 1,
            left = 0f,
            top = 0f,
            right = 720f,
            bottom = 1280f,
            props = emptyMap(),
            children = listOf(expandedTouchNode, degenerateTouchNode)
        )
        val semanticsOwner = mockk<SemanticsOwnerContract>()
        every { semanticsOwner.getUnmergedRootSemanticsNode() } returns composeRoot

        val composeHostView = mockk<ComposeHostViewContract>(relaxed = true)
        every { composeHostView.isShown } returns true
        every { composeHostView.tag } returns null
        every { composeHostView.id } returns -1
        every { composeHostView.width } returns 720
        every { composeHostView.height } returns 1280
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

        val activity = createDecorAuditActivity(
            listOf(editTextView, strictClickableView, customAppCompatView, textInputView, composeHostView),
            density = 2f
        )
        val json = JSONObject(LayoutAuditor.audit(activity))
        val interactive = json.getJSONArray("interactive_elements")

        assertThat(interactive.length()).isEqualTo(6)

        val itemEdit = interactive.getJSONObject(0)
        assertThat(itemEdit.getString("id")).isEqualTo("input_email")
        assertThat(itemEdit.getBoolean("is_editable")).isTrue()
        val editBounds = itemEdit.getJSONObject("bounds_dp")
        assertThat(editBounds.getInt("left")).isEqualTo(10)
        assertThat(editBounds.getInt("top")).isEqualTo(20)
        assertThat(editBounds.getInt("right")).isEqualTo(110)
        assertThat(editBounds.getInt("bottom")).isEqualTo(60)
        assertThat(editBounds.getInt("width")).isEqualTo(100)
        assertThat(editBounds.getInt("height")).isEqualTo(40)

        val itemStrict = interactive.getJSONObject(1)
        assertThat(itemStrict.getString("id")).isEqualTo("btn_strict")
        assertThat(itemStrict.getBoolean("is_editable")).isFalse()
        assertThat(itemStrict.getJSONObject("bounds_dp").getInt("width")).isEqualTo(60)

        val itemCustomAppCompat = interactive.getJSONObject(2)
        assertThat(itemCustomAppCompat.getString("id")).isEqualTo("input_appcompat_subclass")
        assertThat(itemCustomAppCompat.getBoolean("is_editable")).isTrue()

        val itemMaterial = interactive.getJSONObject(3)
        assertThat(itemMaterial.getString("id")).isEqualTo("input_material")
        assertThat(itemMaterial.getBoolean("is_editable")).isTrue()

        val itemExpandedCompose = interactive.getJSONObject(4)
        assertThat(itemExpandedCompose.getString("id")).isEqualTo("compose_expanded_icon")
        assertThat(itemExpandedCompose.getBoolean("is_editable")).isFalse()
        val expandedBounds = itemExpandedCompose.getJSONObject("bounds_dp")
        assertThat(expandedBounds.getInt("left")).isEqualTo(0)
        assertThat(expandedBounds.getInt("top")).isEqualTo(238)
        assertThat(expandedBounds.getInt("width")).isEqualTo(48)
        assertThat(expandedBounds.getInt("height")).isEqualTo(48)

        val itemFallbackCompose = interactive.getJSONObject(5)
        assertThat(itemFallbackCompose.getString("id")).isEqualTo("compose_fallback_bounds")
        val fallbackBounds = itemFallbackCompose.getJSONObject("bounds_dp")
        assertThat(fallbackBounds.getInt("left")).isEqualTo(50)
        assertThat(fallbackBounds.getInt("top")).isEqualTo(250)
        assertThat(fallbackBounds.getInt("width")).isEqualTo(50)
        assertThat(fallbackBounds.getInt("height")).isEqualTo(50)
    }

    @Test
    fun `explicit IsEditable false overrides EditableText and hidden nodes skip descendants`() {
        val hiddenInteractiveChild = mockSemanticsNode(
            id = 201,
            left = 0f,
            top = 0f,
            right = 40f,
            bottom = 40f,
            props = mapOf("TestTag" to "hidden_cta", "OnClick" to "click")
        )
        val invisibleContainer = mockSemanticsNode(
            id = 200,
            left = 0f,
            top = 0f,
            right = 200f,
            bottom = 200f,
            props = mapOf("TestTag" to "invisible_wrapper", "InvisibleToUser" to Unit),
            children = listOf(hiddenInteractiveChild)
        )
        val readOnlyTextField = mockSemanticsNode(
            id = 202,
            left = 0f,
            top = 200f,
            right = 200f,
            bottom = 300f,
            props = mapOf("TestTag" to "readonly_value", "EditableText" to listOf("locked"), "IsEditable" to false)
        )
        val disabledClickable = mockSemanticsNode(
            id = 203,
            left = 0f,
            top = 320f,
            right = 200f,
            bottom = 420f,
            props = mapOf(
                "TestTag" to "clickable_non_editable",
                "OnClick" to "click",
                "EditableText" to listOf("label"),
                "IsEditable" to false
            )
        )
        val rootNode = mockSemanticsNode(
            id = 1,
            left = 0f,
            top = 0f,
            right = 720f,
            bottom = 1280f,
            props = emptyMap(),
            children = listOf(invisibleContainer, readOnlyTextField, disabledClickable)
        )

        val json = JSONObject(LayoutAuditor.audit(createComposeAuditActivity(rootNode)))
        val interactive = json.getJSONArray("interactive_elements")
        assertThat(interactive.length()).isEqualTo(1)
        assertThat(interactive.getJSONObject(0).getString("id")).isEqualTo("clickable_non_editable")
        assertThat(interactive.getJSONObject(0).getBoolean("is_editable")).isFalse()

        val viewIds = (0 until json.getJSONArray("views").length()).map {
            json.getJSONArray("views").getJSONObject(it).getString("id")
        }
        assertThat(viewIds).doesNotContain("invisible_wrapper", "hidden_cta")
        assertThat(viewIds).contains("readonly_value", "clickable_non_editable")
    }

    @Test
    fun `zero visual or single-axis touch span and shared SemanticsOwner deduplicate safely`() {
        val zeroVisualInteractive = mockSemanticsNode(
            id = 301,
            left = 0f,
            top = 0f,
            right = 0f,
            bottom = 0f,
            touchLeft = 20f,
            touchTop = 20f,
            touchRight = 80f,
            touchBottom = 80f,
            props = mapOf("TestTag" to "touch_only_target", "OnClick" to "click")
        )
        val singleAxisTouchSliver = mockSemanticsNode(
            id = 302,
            left = 0f,
            top = 100f,
            right = 120f,
            bottom = 220f,
            touchLeft = 0f,
            touchTop = 100f,
            touchRight = 120f,
            touchBottom = 100f,
            props = mapOf("TestTag" to "sliver_target", "OnClick" to "click")
        )
        val rootNode = mockSemanticsNode(
            id = 1,
            left = 0f,
            top = 0f,
            right = 720f,
            bottom = 1280f,
            props = emptyMap(),
            children = listOf(zeroVisualInteractive, singleAxisTouchSliver)
        )
        val sharedOwner = mockk<SemanticsOwnerContract>()
        every { sharedOwner.getUnmergedRootSemanticsNode() } returns rootNode

        val composeA = mockk<ComposeHostViewContract>(relaxed = true)
        val composeB = mockk<ComposeHostViewContract>(relaxed = true)
        listOf(composeA, composeB).forEach { host ->
            every { host.isShown } returns true
            every { host.width } returns 720
            every { host.height } returns 1280
            every { host.getSemanticsOwner() } returns sharedOwner
            every { host.getLocationInWindow(any()) } answers {
                val arr = firstArg<IntArray>()
                arr[0] = 0
                arr[1] = 0
            }
        }

        val activity = createDecorAuditActivity(listOf(composeA, composeB), density = 0f)
        val json = JSONObject(LayoutAuditor.audit(activity))
        assertThat(json.getDouble("density")).isEqualTo(1.0)
        val interactive = json.getJSONArray("interactive_elements")
        assertThat(interactive.length()).isEqualTo(2)
        val first = interactive.getJSONObject(0)
        assertThat(first.getString("id")).isEqualTo("touch_only_target")
        assertThat(first.getInt("width_dp")).isEqualTo(60)
        assertThat(first.getInt("height_dp")).isEqualTo(60)
        val second = interactive.getJSONObject(1)
        assertThat(second.getString("id")).isEqualTo("sliver_target")
        assertThat(second.getBoolean("passes_48dp")).isFalse()
        assertThat(second.getInt("height_dp")).isEqualTo(0)
    }

    @Test
    fun `getActiveRootViews falls back to primary decor view when WindowManagerGlobal is absent or fails`() {
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val decor = mockk<ViewGroup>()
        every { activity.window } returns window
        every { window.decorView } returns decor

        val roots = LayoutAuditor.getActiveRootViews(activity)
        assertThat(roots).containsExactly(decor)
    }

    class FakeWindowManagerGlobal(
        val mLock: Any = Any(),
        val mViews: List<View> = emptyList(),
        val mParams: List<WindowManager.LayoutParams?> = emptyList()
    )

    @Test
    fun `getActiveRootViews enumerates and filters root views via custom WindowManagerGlobal seam`() {
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val primaryDecor = mockk<ViewGroup>()
        val appToken = mockk<IBinder>()
        val windowToken = mockk<IBinder>()
        every { activity.window } returns window
        every { window.decorView } returns primaryDecor
        every { primaryDecor.applicationWindowToken } returns appToken
        every { primaryDecor.windowToken } returns windowToken
        every { primaryDecor.isShown } returns true
        every { primaryDecor.visibility } returns View.VISIBLE
        every { primaryDecor.tag } returns null

        val dialogContext = mockk<ContextWrapper>()
        every { dialogContext.baseContext } returns activity
        val dialogDecor = mockk<ViewGroup>()
        every { dialogDecor.context } returns dialogContext
        every { dialogDecor.applicationWindowToken } returns null
        every { dialogDecor.isShown } returns true
        every { dialogDecor.visibility } returns View.VISIBLE
        every { dialogDecor.tag } returns null

        val foreignContext = mockk<Context>()
        val foreignDecor = mockk<ViewGroup>()
        every { foreignDecor.context } returns foreignContext
        every { foreignDecor.applicationWindowToken } returns mockk<IBinder>()
        every { foreignDecor.isShown } returns true
        every { foreignDecor.visibility } returns View.VISIBLE
        every { foreignDecor.tag } returns null

        val fakeWmg = FakeWindowManagerGlobal(
            mViews = listOf(primaryDecor, dialogDecor, foreignDecor),
            mParams = listOf(null, null, null)
        )

        val roots = LayoutAuditor.getActiveRootViews(
            activity = activity,
            customWmgClass = FakeWindowManagerGlobal::class.java,
            customWmgInstance = fakeWmg
        )

        assertThat(roots).containsExactly(primaryDecor, dialogDecor)
    }

    @Test
    fun `resolveWindowOffset returns zero for primary decor and calculates delta for secondary root`() {
        val primaryDecor = mockk<ViewGroup>()
        val offset = LayoutAuditor.resolveWindowOffset(primaryDecor, primaryDecor)
        assertThat(offset).isEqualTo(0 to 0)

        val secondaryDecor = mockk<ViewGroup>()
        every { primaryDecor.getLocationOnScreen(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 50
            arr[1] = 100
        }
        every { secondaryDecor.getLocationOnScreen(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 70
            arr[1] = 250
        }

        val secondaryOffset = LayoutAuditor.resolveWindowOffset(secondaryDecor, primaryDecor)
        assertThat(secondaryOffset).isEqualTo(20 to 150)
    }

    @Test
    fun `audit inspects multiple root views and includes dialog interactive elements with offset`() {
        val primaryDecor = mockk<ViewGroup>(relaxed = true)
        val primaryButton = mockk<View>(relaxed = true)
        every { primaryDecor.isShown } returns true
        every { primaryDecor.tag } returns null
        every { primaryDecor.width } returns 720
        every { primaryDecor.height } returns 1280
        every { primaryDecor.id } returns -1
        every { primaryDecor.childCount } returns 1
        every { primaryDecor.getChildAt(0) } returns primaryButton
        every { primaryDecor.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }
        every { primaryDecor.getLocationOnScreen(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        every { primaryButton.isShown } returns true
        every { primaryButton.visibility } returns View.VISIBLE
        every { primaryButton.tag } returns null
        every { primaryButton.id } returns 101
        every { primaryButton.resources } returns null
        every { primaryButton.width } returns 100
        every { primaryButton.height } returns 100
        every { primaryButton.paddingLeft } returns 0
        every { primaryButton.paddingTop } returns 0
        every { primaryButton.paddingRight } returns 0
        every { primaryButton.paddingBottom } returns 0
        every { primaryButton.layoutParams } returns null
        every { primaryButton.isClickable } returns true
        every { primaryButton.isFocusable } returns false
        every { primaryButton.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 20
            arr[1] = 50
        }

        val dialogDecor = mockk<ViewGroup>(relaxed = true)
        val dialogButton = mockk<View>(relaxed = true)
        every { dialogDecor.isShown } returns true
        every { dialogDecor.tag } returns null
        every { dialogDecor.width } returns 500
        every { dialogDecor.height } returns 400
        every { dialogDecor.id } returns -1
        every { dialogDecor.childCount } returns 1
        every { dialogDecor.getChildAt(0) } returns dialogButton
        every { dialogDecor.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }
        every { dialogDecor.getLocationOnScreen(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 50
            arr[1] = 200
        }

        every { dialogButton.isShown } returns true
        every { dialogButton.visibility } returns View.VISIBLE
        every { dialogButton.tag } returns null
        every { dialogButton.id } returns 102
        every { dialogButton.resources } returns null
        every { dialogButton.width } returns 80
        every { dialogButton.height } returns 80
        every { dialogButton.paddingLeft } returns 0
        every { dialogButton.paddingTop } returns 0
        every { dialogButton.paddingRight } returns 0
        every { dialogButton.paddingBottom } returns 0
        every { dialogButton.layoutParams } returns null
        every { dialogButton.isClickable } returns true
        every { dialogButton.isFocusable } returns false
        every { dialogButton.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 30
            arr[1] = 40
        }

        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val resources = mockk<Resources>()
        val displayMetrics = DisplayMetrics().apply {
            density = 2f
            widthPixels = 720
            heightPixels = 1280
        }
        every { activity.window } returns window
        every { window.decorView } returns primaryDecor
        every { activity.resources } returns resources
        every { activity.filesDir } returns null
        every { activity.getExternalFilesDir(null) } returns null
        every { resources.displayMetrics } returns displayMetrics

        LayoutAuditor.activeRootViewsProvider = { listOf(primaryDecor, dialogDecor) }

        val json = JSONObject(LayoutAuditor.audit(activity, minTouchTargetDp = 48))
        val interactive = json.getJSONArray("interactive_elements")

        // Should include both buttons, and neither primaryDecor nor dialogDecor
        assertThat(interactive.length()).isEqualTo(2)

        val first = interactive.getJSONObject(0)
        assertThat(first.getString("id")).isEqualTo("0x65")
        val second = interactive.getJSONObject(1)
        assertThat(second.getString("id")).isEqualTo("0x66")

        // Dialog button should have window offset (50, 200) applied in dp (25, 100) -> left: (30 + 50)/2 = 40dp, top: (40 + 200)/2 = 120dp
        val secondBounds = second.getJSONObject("bounds_dp")
        assertThat(secondBounds.getInt("left")).isEqualTo(40)
        assertThat(secondBounds.getInt("top")).isEqualTo(120)
    }

    @Test
    fun `getActiveRootViews matches LayoutParams token and terminates on self-referential ContextWrapper`() {
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val primaryDecor = mockk<ViewGroup>()
        val appToken = mockk<IBinder>()
        val windowToken = mockk<IBinder>()
        every { activity.window } returns window
        every { window.decorView } returns primaryDecor
        every { primaryDecor.applicationWindowToken } returns appToken
        every { primaryDecor.windowToken } returns windowToken
        every { primaryDecor.isShown } returns true
        every { primaryDecor.visibility } returns View.VISIBLE
        every { primaryDecor.tag } returns null

        val cyclicContext = mockk<ContextWrapper>()
        every { cyclicContext.baseContext } returns cyclicContext

        val tokenMatchedDecor = mockk<ViewGroup>()
        every { tokenMatchedDecor.context } returns cyclicContext
        every { tokenMatchedDecor.applicationWindowToken } returns null
        every { tokenMatchedDecor.isShown } returns true
        every { tokenMatchedDecor.visibility } returns View.VISIBLE
        every { tokenMatchedDecor.tag } returns null
        val tokenMatchedParams = WindowManager.LayoutParams().apply { token = windowToken }

        val unrelatedDecor = mockk<ViewGroup>()
        every { unrelatedDecor.context } returns cyclicContext
        every { unrelatedDecor.applicationWindowToken } returns mockk<IBinder>()
        every { unrelatedDecor.isShown } returns true
        every { unrelatedDecor.visibility } returns View.VISIBLE
        every { unrelatedDecor.tag } returns null
        val unrelatedParams = WindowManager.LayoutParams().apply { token = mockk<IBinder>() }

        val fakeWmg = FakeWindowManagerGlobal(
            mViews = listOf(primaryDecor, tokenMatchedDecor, unrelatedDecor),
            mParams = listOf(null, tokenMatchedParams, unrelatedParams)
        )

        val roots = LayoutAuditor.getActiveRootViews(
            activity = activity,
            customWmgClass = FakeWindowManagerGlobal::class.java,
            customWmgInstance = fakeWmg
        )

        assertThat(roots).containsExactly(primaryDecor, tokenMatchedDecor)
    }

    @Test
    fun `audit applies secondary window screen offset to Compose SemanticsNode bounds in dialog decor`() {
        val dialogCta = mockSemanticsNode(
            id = 501,
            left = 20f,
            top = 30f,
            right = 80f,
            bottom = 90f,
            props = mapOf("TestTag" to "dialog_confirm_cta", "OnClick" to "confirm")
        )
        val dialogRootSemantics = mockSemanticsNode(
            id = 500,
            left = 0f,
            top = 0f,
            right = 400f,
            bottom = 300f,
            props = emptyMap(),
            children = listOf(dialogCta)
        )
        val semanticsOwner = mockk<SemanticsOwnerContract>()
        every { semanticsOwner.getUnmergedRootSemanticsNode() } returns dialogRootSemantics

        val composeHostView = mockk<ComposeHostViewContract>(relaxed = true)
        every { composeHostView.isShown } returns true
        every { composeHostView.visibility } returns View.VISIBLE
        every { composeHostView.tag } returns null
        every { composeHostView.id } returns -1
        every { composeHostView.width } returns 400
        every { composeHostView.height } returns 300
        every { composeHostView.getSemanticsOwner() } returns semanticsOwner
        every { composeHostView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        val primaryDecor = mockk<ViewGroup>(relaxed = true)
        every { primaryDecor.isShown } returns true
        every { primaryDecor.tag } returns null
        every { primaryDecor.width } returns 720
        every { primaryDecor.height } returns 1280
        every { primaryDecor.id } returns 0
        every { primaryDecor.childCount } returns 0
        every { primaryDecor.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }
        every { primaryDecor.getLocationOnScreen(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        val dialogDecor = mockk<ViewGroup>(relaxed = true)
        every { dialogDecor.isShown } returns true
        every { dialogDecor.visibility } returns View.VISIBLE
        every { dialogDecor.tag } returns null
        every { dialogDecor.width } returns 400
        every { dialogDecor.height } returns 300
        every { dialogDecor.id } returns -1
        every { dialogDecor.childCount } returns 1
        every { dialogDecor.getChildAt(0) } returns composeHostView
        every { dialogDecor.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }
        every { dialogDecor.getLocationOnScreen(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 100
            arr[1] = 300
        }

        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val resources = mockk<Resources>()
        val displayMetrics = DisplayMetrics().apply {
            density = 2f
            widthPixels = 720
            heightPixels = 1280
        }
        every { activity.window } returns window
        every { window.decorView } returns primaryDecor
        every { activity.resources } returns resources
        every { activity.filesDir } returns null
        every { activity.getExternalFilesDir(null) } returns null
        every { resources.displayMetrics } returns displayMetrics

        LayoutAuditor.activeRootViewsProvider = { listOf(primaryDecor, dialogDecor) }

        val json = JSONObject(LayoutAuditor.audit(activity, minTouchTargetDp = 48))
        val interactive = json.getJSONArray("interactive_elements")
        assertThat(interactive.length()).isEqualTo(1)
        val element = interactive.getJSONObject(0)
        assertThat(element.getString("id")).isEqualTo("dialog_confirm_cta")

        // (20 + 100) / 2 = 60dp, (30 + 300) / 2 = 165dp, 60px / 2 = 30dp
        val bounds = element.getJSONObject("bounds_dp")
        assertThat(bounds.getInt("left")).isEqualTo(60)
        assertThat(bounds.getInt("top")).isEqualTo(165)
        assertThat(bounds.getInt("width")).isEqualTo(30)
        assertThat(bounds.getInt("height")).isEqualTo(30)
    }

    @Test
    fun `audit subtracts each root own window origin when primary and secondary roots have non-zero getLocationInWindow`() {
        val primaryDecor = mockk<ViewGroup>(relaxed = true)
        val primaryButton = mockk<View>(relaxed = true)
        every { primaryDecor.isShown } returns true
        every { primaryDecor.tag } returns null
        every { primaryDecor.width } returns 720
        every { primaryDecor.height } returns 1280
        every { primaryDecor.id } returns 0
        every { primaryDecor.childCount } returns 1
        every { primaryDecor.getChildAt(0) } returns primaryButton
        every { primaryDecor.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 10
            arr[1] = 20
        }
        every { primaryDecor.getLocationOnScreen(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 100
            arr[1] = 200
        }

        every { primaryButton.isShown } returns true
        every { primaryButton.visibility } returns View.VISIBLE
        every { primaryButton.tag } returns null
        every { primaryButton.id } returns 201
        every { primaryButton.resources } returns null
        every { primaryButton.width } returns 80
        every { primaryButton.height } returns 80
        every { primaryButton.isClickable } returns true
        every { primaryButton.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 30
            arr[1] = 60
        }

        val dialogDecor = mockk<ViewGroup>(relaxed = true)
        val dialogButton = mockk<View>(relaxed = true)
        every { dialogDecor.isShown } returns true
        every { dialogDecor.visibility } returns View.VISIBLE
        every { dialogDecor.tag } returns null
        every { dialogDecor.width } returns 400
        every { dialogDecor.height } returns 300
        every { dialogDecor.id } returns -1
        every { dialogDecor.childCount } returns 1
        every { dialogDecor.getChildAt(0) } returns dialogButton
        every { dialogDecor.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 40
            arr[1] = 80
        }
        every { dialogDecor.getLocationOnScreen(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 160
            arr[1] = 300
        }

        every { dialogButton.isShown } returns true
        every { dialogButton.visibility } returns View.VISIBLE
        every { dialogButton.tag } returns null
        every { dialogButton.id } returns 202
        every { dialogButton.resources } returns null
        every { dialogButton.width } returns 80
        every { dialogButton.height } returns 80
        every { dialogButton.isClickable } returns true
        every { dialogButton.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 50
            arr[1] = 120
        }

        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val resources = mockk<Resources>()
        val displayMetrics = DisplayMetrics().apply {
            density = 2f
            widthPixels = 720
            heightPixels = 1280
        }
        every { activity.window } returns window
        every { window.decorView } returns primaryDecor
        every { activity.resources } returns resources
        every { activity.filesDir } returns null
        every { activity.getExternalFilesDir(null) } returns null
        every { resources.displayMetrics } returns displayMetrics

        LayoutAuditor.activeRootViewsProvider = { listOf(primaryDecor, dialogDecor) }

        val json = JSONObject(LayoutAuditor.audit(activity, minTouchTargetDp = 48))
        val interactive = json.getJSONArray("interactive_elements")
        assertThat(interactive.length()).isEqualTo(2)

        // Primary button: ((30 - 10) + 0) / 2 = 10dp, ((60 - 20) + 0) / 2 = 20dp
        val firstBounds = interactive.getJSONObject(0).getJSONObject("bounds_dp")
        assertThat(firstBounds.getInt("left")).isEqualTo(10)
        assertThat(firstBounds.getInt("top")).isEqualTo(20)

        // Dialog button: ((50 - 40) + (160 - 100)) / 2 = 35dp, ((120 - 80) + (300 - 200)) / 2 = 70dp
        val secondBounds = interactive.getJSONObject(1).getJSONObject("bounds_dp")
        assertThat(secondBounds.getInt("left")).isEqualTo(35)
        assertThat(secondBounds.getInt("top")).isEqualTo(70)
    }

    @Test
    fun `getActiveRootViews filters overlays hidden views token mismatches and resolves appToken and 2-hop cycles safely`() {
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val primaryDecor = mockk<ViewGroup>()
        val appToken = mockk<IBinder>()
        val windowToken = mockk<IBinder>()
        every { activity.window } returns window
        every { window.decorView } returns primaryDecor
        every { primaryDecor.applicationWindowToken } returns appToken
        every { primaryDecor.windowToken } returns windowToken
        every { primaryDecor.isShown } returns true
        every { primaryDecor.visibility } returns View.VISIBLE
        every { primaryDecor.tag } returns null

        // Hidden and debugger-overlay views must be skipped
        val hiddenView = mockk<View>(relaxed = true)
        every { hiddenView.isShown } returns false
        every { hiddenView.visibility } returns View.VISIBLE

        val invisibleView = mockk<View>(relaxed = true)
        every { invisibleView.isShown } returns true
        every { invisibleView.visibility } returns View.INVISIBLE

        val debuggerOverlay = mockk<View>(relaxed = true)
        every { debuggerOverlay.isShown } returns true
        every { debuggerOverlay.visibility } returns View.VISIBLE
        every { debuggerOverlay.tag } returns "TAG_TOUCH_TARGET"

        // Mismatched applicationWindowToken must fail fast even if ContextWrapper wraps activity
        val activityContext = mockk<ContextWrapper>()
        every { activityContext.baseContext } returns activity
        val mismatchedTokenView = mockk<View>(relaxed = true)
        every { mismatchedTokenView.isShown } returns true
        every { mismatchedTokenView.visibility } returns View.VISIBLE
        every { mismatchedTokenView.tag } returns null
        every { mismatchedTokenView.context } returns activityContext
        every { mismatchedTokenView.applicationWindowToken } returns mockk<IBinder>()

        // 2-hop ContextWrapper cycle terminates cleanly without match
        val hopA = mockk<ContextWrapper>()
        val hopB = mockk<ContextWrapper>()
        every { hopA.baseContext } returns hopB
        every { hopB.baseContext } returns hopA
        val cyclicView = mockk<View>(relaxed = true)
        every { cyclicView.isShown } returns true
        every { cyclicView.visibility } returns View.VISIBLE
        every { cyclicView.tag } returns null
        every { cyclicView.context } returns hopA
        every { cyclicView.applicationWindowToken } returns null

        // Standalone match via view.applicationWindowToken == appToken (without ContextWrapper)
        val appTokenView = mockk<View>(relaxed = true)
        every { appTokenView.isShown } returns true
        every { appTokenView.visibility } returns View.VISIBLE
        every { appTokenView.tag } returns null
        every { appTokenView.context } returns mockk<Context>()
        every { appTokenView.applicationWindowToken } returns appToken

        // Match via params.token == appToken (with mParams shorter than mViews below? Put this inside mParams range)
        val paramsAppTokenView = mockk<View>(relaxed = true)
        every { paramsAppTokenView.isShown } returns true
        every { paramsAppTokenView.visibility } returns View.VISIBLE
        every { paramsAppTokenView.tag } returns null
        every { paramsAppTokenView.context } returns mockk<Context>()
        every { paramsAppTokenView.applicationWindowToken } returns null
        val appTokenParams = WindowManager.LayoutParams().apply { token = appToken }

        val fakeWmg = FakeWindowManagerGlobal(
            mViews = listOf(
                primaryDecor,
                hiddenView,
                invisibleView,
                debuggerOverlay,
                mismatchedTokenView,
                paramsAppTokenView,
                cyclicView,
                appTokenView
            ),
            // Shorter mParams list than mViews to verify bounds safety
            mParams = listOf(null, null, null, null, null, appTokenParams)
        )

        val roots = LayoutAuditor.getActiveRootViews(
            activity = activity,
            customWmgClass = FakeWindowManagerGlobal::class.java,
            customWmgInstance = fakeWmg
        )

        assertThat(roots).containsExactly(primaryDecor, paramsAppTokenView, appTokenView)
    }

    @Test
    fun `resolveWindowOffset handles null primary decor and getLocationOnScreen exceptions gracefully`() {
        val rootView = mockk<View>()
        assertThat(LayoutAuditor.resolveWindowOffset(rootView, null)).isEqualTo(0 to 0)

        val primaryDecor = mockk<View>()
        every { rootView.getLocationOnScreen(any()) } throws IllegalStateException("detached")
        assertThat(LayoutAuditor.resolveWindowOffset(rootView, primaryDecor)).isEqualTo(0 to 0)
    }
}

