@file:OptIn(ExperimentalForeignApi::class, InternalComposeUiApi::class)

package com.jefferyforbes.flowdebugger.inspector

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material.Button
import androidx.compose.material.Text
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import com.jefferyforbes.flowdebugger.IosFlowDebugger
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.WindowLayerInfo
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGRectMake
import platform.Foundation.setValue
import platform.UIKit.UIButton
import platform.UIKit.UIEdgeInsetsMake
import platform.UIKit.UITapGestureRecognizer
import platform.UIKit.UITextField
import platform.UIKit.UIView
import platform.UIKit.setAccessibilityLabel

private fun UIView.withTestId(id: String): UIView = apply {
    setValue(id, forKey = "accessibilityIdentifier")
}

class IosLayoutAuditorTest {

    @BeforeTest
    fun setUp() {
        IosFlowDebugger.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        IosFlowDebugger.resetForTesting()
    }

    @Test
    fun `audit inspects UIView hierarchy evaluates 44pt HIG threshold and skips hidden views`() {
        val root = UIView(frame = CGRectMake(0.0, 0.0, 390.0, 844.0)).apply {
            withTestId("CheckoutScreen")
            layoutMargins = UIEdgeInsetsMake(8.0, 16.0, 12.0, 20.0)
        }

        val smallButton = UIButton(frame = CGRectMake(16.0, 24.0, 30.0, 24.0)).apply {
            withTestId("close_icon")
        }
        val nestedRow = UIView(frame = CGRectMake(20.0, 80.0, 300.0, 100.0)).apply {
            withTestId("FormContainer")
        }
        val emailField = UITextField(frame = CGRectMake(10.0, 12.0, 220.0, 46.0)).apply {
            setAccessibilityLabel("email_input")
        }
        val hiddenButton = UIButton(frame = CGRectMake(0.0, 0.0, 10.0, 10.0)).apply {
            withTestId("hidden_btn")
            hidden = true
        }
        val transparentButton = UIButton(frame = CGRectMake(0.0, 30.0, 10.0, 10.0)).apply {
            withTestId("alpha_zero_btn")
            alpha = 0.0
        }
        val disabledButton = UIButton(frame = CGRectMake(0.0, 60.0, 20.0, 20.0)).apply {
            withTestId("disabled_btn")
            enabled = false
        }
        val gestureCard = UIView(frame = CGRectMake(20.0, 200.0, 120.0, 48.0)).apply {
            withTestId("promo_card")
            userInteractionEnabled = true
            addGestureRecognizer(UITapGestureRecognizer())
        }

        nestedRow.addSubview(emailField)
        root.addSubview(smallButton)
        root.addSubview(nestedRow)
        root.addSubview(hiddenButton)
        root.addSubview(transparentButton)
        root.addSubview(disabledButton)
        root.addSubview(gestureCard)

        val report = IosLayoutAuditor.audit(root)

        assertEquals("CheckoutScreen", report.activityName)
        assertEquals(44, report.targetThresholdDp)
        assertEquals(390, report.screenWidthDp)
        assertEquals(844, report.screenHeightDp)
        assertTrue(report.views.none { it.id == "hidden_btn" })
        assertTrue(report.views.none { it.id == "alpha_zero_btn" })
        assertTrue(report.views.any { it.id == "disabled_btn" })
        assertTrue(report.interactiveElements.none { it.id == "disabled_btn" })
        assertEquals(1, report.touchTargetViolationsCount)

        val rootInspection = report.views.first { it.id == "CheckoutScreen" }
        assertEquals(16, rootInspection.paddingDp.left)
        assertEquals(8, rootInspection.paddingDp.top)
        assertEquals(20, rootInspection.paddingDp.right)
        assertEquals(12, rootInspection.paddingDp.bottom)

        val closeViolation = report.interactiveElements.first { it.id == "close_icon" }
        assertFalse(closeViolation.passes48dp)
        assertEquals(14, closeViolation.deficitDp?.widthDeficit)
        assertEquals(20, closeViolation.deficitDp?.heightDeficit)
        assertEquals("frame(minWidth: 44, minHeight: 44)", closeViolation.suggestedRemediation)

        val emailInspection = report.interactiveElements.first { it.id == "email_input" }
        assertTrue(emailInspection.passes48dp)
        assertTrue(emailInspection.isEditable)
        assertEquals(listOf("tap", "edit"), emailInspection.actions)
        assertEquals(30, emailInspection.boundsDp?.left)
        assertEquals(92, emailInspection.boundsDp?.top)
        assertNull(emailInspection.deficitDp)

        val cardInspection = report.interactiveElements.first { it.id == "promo_card" }
        assertTrue(cardInspection.passes48dp)
        assertEquals(listOf("gesture"), cardInspection.actions)
        assertEquals("primary", cardInspection.windowLayer)
        assertEquals("primary", rootInspection.windowLayer)
        assertEquals(1, report.windows.size)
        assertEquals("CheckoutScreen", report.windows.single().title)
    }

    @Test
    fun `audit clamps threshold and returns no-root fallback when rootView is null`() {
        val btn = UIButton(frame = CGRectMake(0.0, 0.0, 20.0, 20.0)).apply {
            withTestId("mini_btn")
        }
        val clamped = IosLayoutAuditor.audit(btn, minTouchTargetDp = 0)
        assertEquals(1, clamped.targetThresholdDp)
        assertEquals(0, clamped.touchTargetViolationsCount)

        val noRoot = IosLayoutAuditor.audit(rootView = null)
        assertEquals(44, noRoot.targetThresholdDp)
        assertTrue(noRoot.activityName.isNotBlank())
    }

    @Test
    fun `audit classifies multi-owner iOS Compose Popup and Dialog layers with Retina density and host leaf isolation`() {
        val capturedOwners = LinkedHashSet<SemanticsOwner>()
        val trackingContext = object : PlatformContext.Empty() {
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { capturedOwners.add(semanticsOwner) }
                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { capturedOwners.remove(semanticsOwner) }
                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit
                override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) = Unit
            }
        }
        val scene = CanvasLayersComposeScene(density = Density(3f), size = IntSize(1170, 2532), platformContext = trackingContext)
        try {
            scene.setContent {
                Box(modifier = Modifier.size(390.dp, 844.dp)) {
                    Button(onClick = {}, modifier = Modifier.offset(34.dp, 64.dp).size(96.dp, 48.dp).testTag("ios_primary_under_popup")) {
                        Text("Behind")
                    }
                    Button(onClick = {}, modifier = Modifier.offset(240.dp, 680.dp).size(120.dp, 48.dp).testTag("ios_primary_cta")) {
                        Text("Pay")
                    }
                    Popup(offset = IntOffset(90, 180)) {
                        Box(modifier = Modifier.size(110.dp, 64.dp)) {
                            Button(onClick = {}, modifier = Modifier.size(96.dp, 48.dp).testTag("ios_popup_action")) { Text("Filter") }
                        }
                    }
                    Dialog(onDismissRequest = {}) {
                        Box(modifier = Modifier.size(180.dp, 120.dp)) {
                            Button(onClick = {}, modifier = Modifier.size(100.dp, 48.dp).testTag("ios_dialog_confirm")) { Text("Confirm") }
                        }
                    }
                }
            }
            val renderCanvas = Canvas(ImageBitmap(1170, 2532))
            scene.render(renderCanvas, 0L)
            scene.render(renderCanvas, 16_000_000L)

            val primaryOwner = capturedOwners.first { containsTestTag(it.unmergedRootSemanticsNode, "ios_primary_cta") }
            val popupOwner = capturedOwners.first { containsTestTag(it.unmergedRootSemanticsNode, "ios_popup_action") }
            val dialogOwner = capturedOwners.first { containsTestTag(it.unmergedRootSemanticsNode, "ios_dialog_confirm") }
            IosFlowDebugger.registerSemanticsOwner("popup_layer", popupOwner)
            IosFlowDebugger.registerSemanticsOwner("dialog_layer", dialogOwner)
            IosFlowDebugger.registerSemanticsOwner("primary_layer", primaryOwner)

            val hostRoot = UIView(frame = CGRectMake(0.0, 0.0, 390.0, 844.0)).apply {
                withTestId("IosComposeScreen")
                addSubview(UIView(frame = CGRectMake(0.0, 0.0, 390.0, 844.0)).withTestId("MtkCanvasLeaf"))
            }
            val report = IosLayoutAuditor.audit(hostRoot)
            val expectedHostLayers = listOf(
                WindowLayerInfo.WindowLayer.PRIMARY,
                WindowLayerInfo.WindowLayer.POPUP,
                WindowLayerInfo.WindowLayer.DIALOG
            )
            assertEquals("flow-debugger-ios-compose", report.auditSource)
            assertTrue(HierarchyCapability.COMPOSE_SEMANTICS in report.capabilities)
            assertTrue(HierarchyCapability.MULTI_WINDOW in report.capabilities)
            assertEquals(listOf(0, 1, 2), report.windows.map { it.windowId })
            assertEquals(expectedHostLayers, report.windows.map { it.layer })
            assertTrue(report.windows[1].boundsDp.width < report.screenWidthDp)

            val primaryCta = report.interactiveElements.first { it.testTag == "ios_primary_cta" }
            assertEquals(120, primaryCta.widthDp, "Retina 3x Compose scene density must not be overridden by 1.0f fallback scale")
            assertEquals("primary", primaryCta.windowLayer)
            assertEquals("popup", report.interactiveElements.first { it.testTag == "ios_popup_action" }.windowLayer)
            assertEquals("dialog", report.interactiveElements.first { it.testTag == "ios_dialog_confirm" }.windowLayer)
            assertTrue(report.defects.none { it.type == LayoutDefectType.OVERLAP }, "Unexpected OVERLAP: ${report.defects}")
            assertTrue(report.defects.none { it.type == LayoutDefectType.OFF_SCREEN }, "Unexpected OFF_SCREEN: ${report.defects}")

            val headlessComposeReport = IosLayoutAuditor.audit(rootView = null)
            val expectedHeadlessLayers = listOf(
                WindowLayerInfo.WindowLayer.POPUP,
                WindowLayerInfo.WindowLayer.DIALOG,
                WindowLayerInfo.WindowLayer.PRIMARY
            )
            assertEquals("IosComposeHost", headlessComposeReport.activityName)
            assertEquals(3.0f, headlessComposeReport.density)
            assertEquals(390, headlessComposeReport.screenWidthDp)
            assertEquals(844, headlessComposeReport.screenHeightDp)
            assertTrue(HierarchyCapability.MULTI_WINDOW in headlessComposeReport.capabilities)
            assertEquals(expectedHeadlessLayers, headlessComposeReport.windows.map { it.layer })
        } finally {
            scene.close()
        }
    }

    private fun containsTestTag(node: SemanticsNode, tag: String): Boolean {
        if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return true
        return node.children.any { containsTestTag(it, tag) }
    }
}
