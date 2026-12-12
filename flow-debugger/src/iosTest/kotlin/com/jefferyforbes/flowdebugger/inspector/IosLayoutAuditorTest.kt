@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.inspector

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
}
