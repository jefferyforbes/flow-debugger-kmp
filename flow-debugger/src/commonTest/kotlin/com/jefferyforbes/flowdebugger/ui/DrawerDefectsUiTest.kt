package com.jefferyforbes.flowdebugger.ui

import com.jefferyforbes.flowdebugger.model.ComponentBounds
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.LayoutDefectType
import com.jefferyforbes.flowdebugger.model.PlatformCapabilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DrawerDefectsUiTest {

    @Test
    fun `LayoutAuditReport maps v2 defects capabilities and source cleanly to AuditSummaryUiState`() {
        val report = LayoutAuditReport(
            activityName = "CheckoutActivity",
            density = 2f,
            screenWidthDp = 400,
            screenHeightDp = 800,
            touchTargetViolationsCount = 0,
            totalInteractiveElements = 2,
            totalViewsInspected = 4,
            auditSource = "uiautomator",
            capabilities = setOf(HierarchyCapability.MULTI_WINDOW),
            defects = listOf(
                LayoutDefect(
                    type = LayoutDefectType.OVERLAP,
                    severity = LayoutDefect.Severity.ERROR,
                    elementId = "pay_btn",
                    boundsDp = ComponentBounds(10, 10, 90, 60, 80, 50),
                    message = "Overlaps banner"
                )
            ),
            layoutIssuesCount = 1
        )
        val uiState = report.toUiState()
        assertEquals(1, uiState.layoutIssuesCount)
        assertEquals("uiautomator", uiState.auditSource)
        assertEquals(1, uiState.defects.size)
        assertEquals("ERROR", uiState.defects[0].severityName)
        assertTrue(formatAuditDefectsSummary(uiState).contains("Layout Defects: 1"))

        val capText = formatInspectorCapabilities(
            PlatformCapabilities(
                platformName = "android",
                supportsLayoutAudit = true,
                supportsActionSteps = true,
                supportsTouchTargetOverlay = true,
                supportsLayoutBoundsOverlay = true,
                supportsCaptureSuppression = true,
                supportsKeepScreenOn = true,
                defaultMinTouchTargetDp = 48
            )
        )
        assertTrue(capText.contains("android"))
        assertTrue(capText.contains("Actions: true"))
    }
}
