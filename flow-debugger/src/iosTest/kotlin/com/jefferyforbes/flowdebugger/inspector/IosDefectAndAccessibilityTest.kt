@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.IosFlowDebugger
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGRectMake
import platform.Foundation.setValue
import platform.UIKit.UIAccessibilityElement
import platform.UIKit.UIAccessibilityTraitButton
import platform.UIKit.UIButton
import platform.UIKit.UIView
import platform.UIKit.accessibilityElements
import platform.UIKit.accessibilityFrame
import platform.UIKit.accessibilityLabel
import platform.UIKit.accessibilityTraits
import platform.UIKit.isAccessibilityElement

class IosDefectAndAccessibilityTest {

    @BeforeTest
    fun setUp() {
        IosFlowDebugger.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        IosFlowDebugger.resetForTesting()
    }

    @Test
    fun `IosLayoutAuditor detects UIView overlaps crowding off-screen and missing labels`() {
        val root = UIView(frame = CGRectMake(0.0, 0.0, 390.0, 844.0)).apply {
            setValue("DefectScreen", forKey = "accessibilityIdentifier")
        }
        val btnA = UIButton(frame = CGRectMake(16.0, 20.0, 48.0, 48.0)).apply {
            setValue("btn_a", forKey = "accessibilityIdentifier")
        }
        val btnB = UIButton(frame = CGRectMake(40.0, 20.0, 48.0, 48.0)).apply {
            setValue("btn_b", forKey = "accessibilityIdentifier")
        }
        val btnC = UIButton(frame = CGRectMake(92.0, 20.0, 48.0, 48.0)).apply {
            setValue("btn_c", forKey = "accessibilityIdentifier")
        }
        val offscreen = UIButton(frame = CGRectMake(450.0, 20.0, 48.0, 48.0)).apply {
            setValue("btn_offscreen", forKey = "accessibilityIdentifier")
        }

        root.addSubview(btnA)
        root.addSubview(btnB)
        root.addSubview(btnC)
        root.addSubview(offscreen)

        val report = IosLayoutAuditor.audit(root, minTouchTargetDp = 44)
        assertEquals(2, report.schemaVersion)
        val defectTypes = report.defects.map { it.type }.toSet()
        assertTrue(LayoutDefectType.OVERLAP in defectTypes)
        assertTrue(LayoutDefectType.SIBLING_CROWDING in defectTypes)
        assertTrue(LayoutDefectType.OFF_SCREEN in defectTypes)
        assertTrue(LayoutDefectType.MISSING_CONTENT_DESCRIPTION in defectTypes)
        assertTrue(report.layoutIssuesCount >= 4)
    }

    @Test
    fun `IosLayoutAuditor traverses UIAccessibilityElement containers and reports upgraded capabilities`() {
        val root = UIView(frame = CGRectMake(0.0, 0.0, 390.0, 844.0)).apply {
            setValue("ComposeHostView", forKey = "accessibilityIdentifier")
        }
        val elem = UIAccessibilityElement(accessibilityContainer = root).apply {
            isAccessibilityElement = true
            setValue("cmp_small_btn", forKey = "accessibilityIdentifier")
            accessibilityLabel = "Close"
            accessibilityTraits = UIAccessibilityTraitButton
            accessibilityFrame = CGRectMake(20.0, 30.0, 28.0, 28.0)
        }
        root.accessibilityElements = listOf(elem)

        val report = IosLayoutAuditor.audit(root, minTouchTargetDp = 44)
        assertEquals(1, report.touchTargetViolationsCount)
        assertEquals("cmp_small_btn", report.interactiveElements.first().id)
        assertEquals(28, report.interactiveElements.first().widthDp)
        assertEquals("primary", report.interactiveElements.first().windowLayer)
        assertEquals("primary", report.views.first { it.id == "cmp_small_btn" }.windowLayer)

        val caps = PlatformDispatcher.capabilities()
        assertEquals("ios", caps.platformName)
        assertTrue(caps.supportsLayoutAudit)
        assertTrue(caps.supportsTouchTargetOverlay)
        assertTrue(caps.supportsLayoutBoundsOverlay)
        assertTrue(caps.supportsActionSteps)
    }
}
