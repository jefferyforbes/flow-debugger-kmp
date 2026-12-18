package com.jefferyforbes.flowdebugger.inspector

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material.Button
import androidx.compose.material.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.jefferyforbes.flowdebugger.DesktopFlowDebugger
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import java.awt.GraphicsConfiguration
import java.awt.GraphicsDevice
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.awt.geom.AffineTransform
import java.awt.image.ColorModel
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.JSpinner
import javax.swing.JTabbedPane
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopLayoutAuditorTest {

    @BeforeTest
    fun setUp() {
        DesktopFlowDebugger.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        DesktopFlowDebugger.resetForTesting()
    }

    @Test
    fun `audit inspects Swing hierarchy evaluates 24dp threshold and skips invisible subtrees`() {
        val root = JPanel(null).apply {
            name = "CheckoutPanel"
            setBounds(0, 0, 400, 300)
            border = BorderFactory.createEmptyBorder(4, 8, 12, 16)
        }

        val smallButton = JButton("Buy").apply {
            name = "small_buy_btn"
            setBounds(10, 20, 18, 20)
        }
        val nestedContainer = JPanel(null).apply {
            name = "NestedRow"
            setBounds(30, 40, 200, 120)
        }
        val accessibleOnlyInput = JTextField().apply {
            accessibleContext.accessibleName = "promo_input"
            setBounds(5, 10, 120, 28)
            isEditable = true
        }
        val hiddenButton = JButton("Hidden").apply {
            name = "hidden_btn"
            setBounds(0, 0, 12, 12)
            isVisible = false
        }
        val disabledButton = JButton("Disabled").apply {
            name = "disabled_btn"
            setBounds(0, 50, 12, 12)
            isEnabled = false
        }
        val clickableLabel = JLabel("Info").apply {
            name = "clickable_info"
            setBounds(130, 10, 24, 24)
            addMouseListener(object : MouseAdapter() {})
        }
        val combo = JComboBox(arrayOf("A", "B")).apply {
            name = "tier_combo"
            setBounds(10, 60, 80, 26)
        }
        val slider = JSlider().apply {
            name = "qty_slider"
            setBounds(10, 90, 100, 20)
        }
        val tabs = JTabbedPane().apply {
            name = "section_tabs"
            setBounds(240, 10, 120, 40)
        }
        val spinner = JSpinner().apply {
            name = "count_spinner"
            setBounds(240, 60, 60, 24)
        }

        nestedContainer.add(accessibleOnlyInput)
        nestedContainer.add(hiddenButton)
        nestedContainer.add(disabledButton)
        nestedContainer.add(clickableLabel)
        nestedContainer.add(combo)
        nestedContainer.add(slider)
        root.add(smallButton)
        root.add(nestedContainer)
        root.add(tabs)
        root.add(spinner)

        val report = DesktopLayoutAuditor.audit(root)

        assertEquals("CheckoutPanel", report.activityName)
        assertEquals(24, report.targetThresholdDp)
        assertEquals(1.0f, report.density)
        assertEquals(400, report.screenWidthDp)
        assertEquals(300, report.screenHeightDp)
        // hidden_btn is skipped, disabled_btn is inspected as view but not interactive
        assertTrue(report.views.none { it.id == "hidden_btn" })
        assertTrue(report.views.any { it.id == "disabled_btn" })
        assertTrue(report.interactiveElements.none { it.id == "disabled_btn" })
        assertTrue(report.totalViewsInspected >= 10)
        assertTrue(report.totalInteractiveElements >= 7)
        // small_buy_btn (18x20) and qty_slider (100x20) fail 24dp
        assertTrue(report.touchTargetViolationsCount >= 2)

        val rootInspection = report.views.first { it.id == "CheckoutPanel" }
        assertEquals(8, rootInspection.paddingDp.left)
        assertEquals(4, rootInspection.paddingDp.top)
        assertEquals(16, rootInspection.paddingDp.right)
        assertEquals(12, rootInspection.paddingDp.bottom)

        val smallViolation = report.interactiveElements.first { it.id == "small_buy_btn" }
        assertFalse(smallViolation.passes48dp)
        assertEquals(6, smallViolation.deficitDp?.widthDeficit)
        assertEquals(4, smallViolation.deficitDp?.heightDeficit)
        assertEquals("minimumSize = Dimension(24, 24)", smallViolation.suggestedRemediation)

        val inputInspection = report.interactiveElements.first { it.id == "promo_input" }
        assertTrue(inputInspection.passes48dp)
        assertTrue(inputInspection.isEditable)
        assertEquals(listOf("click", "edit"), inputInspection.actions)
        assertEquals(35, inputInspection.boundsDp?.left)
        assertEquals(50, inputInspection.boundsDp?.top)
        assertNull(inputInspection.deficitDp)

        val comboInspection = report.interactiveElements.first { it.id == "tier_combo" }
        assertEquals(listOf("click", "select"), comboInspection.actions)

        val labelInspection = report.interactiveElements.first { it.id == "clickable_info" }
        assertTrue(labelInspection.passes48dp)
        assertEquals(listOf("click"), labelInspection.actions)
        assertEquals("primary", labelInspection.windowLayer)
        assertEquals("primary", rootInspection.windowLayer)
        assertEquals(1, report.windows.size)
        assertEquals("CheckoutPanel", report.windows.single().title)
    }

    @Test
    fun `audit clamps minimum threshold and returns headless fallback when root is null`() {
        val btn = JButton("OK").apply {
            name = "ok_btn"
            setBounds(0, 0, 10, 10)
        }
        val clampedReport = DesktopLayoutAuditor.audit(btn, minTouchTargetDp = 0)
        assertEquals(1, clampedReport.targetThresholdDp)
        assertEquals(0, clampedReport.touchTargetViolationsCount)

        val customReport = DesktopLayoutAuditor.audit(btn, minTouchTargetDp = 32)
        assertEquals(32, customReport.targetThresholdDp)
        assertEquals(1, customReport.touchTargetViolationsCount)
        assertEquals(22, customReport.interactiveElements.single().deficitDp?.widthDeficit)

        val headlessFallback = DesktopLayoutAuditor.audit(root = null)
        assertNotNull(headlessFallback)
        assertEquals(24, headlessFallback.targetThresholdDp)
        assertEquals("DesktopHeadless", headlessFallback.activityName)
        assertTrue(headlessFallback.windows.isEmpty())

        lateinit var composeHostPanel: ComposePanel
        SwingUtilities.invokeAndWait {
            composeHostPanel = ComposePanel().apply {
                name = "compose_host_wrapper"
                setBounds(0, 0, 200, 120)
                addMouseListener(object : MouseAdapter() {})
            }
        }
        val hostContainer = JPanel(null).apply {
            name = "HybridRoot"
            setBounds(0, 0, 200, 120)
            add(composeHostPanel)
        }
        val hybridReport = DesktopLayoutAuditor.audit(hostContainer)
        assertTrue(
            hybridReport.interactiveElements.none { it.id == "compose_host_wrapper" },
            "ComposePanel host wrapper with mouseListeners must not leak into interactiveElements"
        )
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `audit keeps AWT logical dp 1 to 1 on HiDPI clamps invalid scale and converts Skia pixels`() {
        assertEquals(2.0f, DesktopLayoutAuditor.audit(scaledPanel(2.0f)).density)
        assertEquals(1.0f, DesktopLayoutAuditor.audit(scaledPanel(0f)).density)
        assertEquals(1.0f, DesktopLayoutAuditor.audit(scaledPanel(Float.NaN)).density)

        DesktopComposeUiTest(width = 1600, height = 1200, density = Density(2.0f)).runTest {
            setContent {
                Box(modifier = Modifier.fillMaxSize()) {
                    Button(
                        onClick = {},
                        modifier = Modifier
                            .offset(x = 600.dp, y = 450.dp)
                            .size(48.dp, 48.dp)
                            .testTag("skia_cta")
                    ) {
                        Text("Go")
                    }
                }
            }
            val owner = onRoot().fetchSemanticsNode().root?.semanticsOwner
                ?: error("Expected RootForTest.semanticsOwner")
            FlowDebuggerAuditAssertions.registerSemanticsOwner("hidpi_skia", owner)

            val root = scaledPanel(2.0f).apply {
                name = "RetinaHost"
                setBounds(0, 0, 800, 600)
                add(
                    JButton("Swing").apply {
                        name = "swing_btn"
                        setBounds(40, 40, 48, 48)
                    }
                )
            }
            val report = DesktopLayoutAuditor.audit(root, minTouchTargetDp = 48)
            assertEquals(2.0f, report.density)
            assertEquals(800, report.screenWidthDp)
            assertEquals(600, report.screenHeightDp)
            assertEquals(0, report.touchTargetViolationsCount)
            assertTrue(report.defects.none { it.type == LayoutDefectType.OFF_SCREEN }, "defects=${report.defects}")

            val swingBtn = report.interactiveElements.first { it.id == "swing_btn" }.boundsDp
            assertNotNull(swingBtn)
            assertEquals(48, swingBtn.width)
            assertEquals(48, swingBtn.height)

            val skiaBtn = report.interactiveElements.first { it.testTag == "skia_cta" }.boundsDp
            assertNotNull(skiaBtn)
            assertEquals(600, skiaBtn.left)
            assertEquals(450, skiaBtn.top)
            assertEquals(48, skiaBtn.width)
            assertEquals(48, skiaBtn.height)
        }
    }

    private fun scaledPanel(scale: Float): JPanel {
        val config = StubGraphicsConfiguration(scale)
        return object : JPanel(null) {
            override fun getGraphicsConfiguration(): GraphicsConfiguration = config
        }.apply {
            setBounds(0, 0, 800, 600)
        }
    }

    private class StubGraphicsConfiguration(private val scale: Float) : GraphicsConfiguration() {
        private val stubDevice = object : GraphicsDevice() {
            override fun getType(): Int = TYPE_RASTER_SCREEN
            override fun getIDstring(): String = "stub"
            override fun getConfigurations(): Array<GraphicsConfiguration> = arrayOf(this@StubGraphicsConfiguration)
            override fun getDefaultConfiguration(): GraphicsConfiguration = this@StubGraphicsConfiguration
        }

        override fun getDevice(): GraphicsDevice = stubDevice
        override fun getColorModel(): ColorModel = ColorModel.getRGBdefault()
        override fun getColorModel(transparency: Int): ColorModel = ColorModel.getRGBdefault()
        override fun getDefaultTransform(): AffineTransform =
            AffineTransform.getScaleInstance(scale.toDouble(), scale.toDouble())
        override fun getNormalizingTransform(): AffineTransform = AffineTransform()
        override fun getBounds(): Rectangle = Rectangle(0, 0, 800, 600)
    }
}
