package com.jefferyforbes.flowdebugger.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class FlowDebuggerOverlayTest {

    @BeforeTest
    fun setUp() {
        FlowDebuggerController.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        FlowDebuggerController.resetForTesting()
    }

    @Test
    fun tappingPullTabOpensTrayAndTappingSideOfScreenHidesTray() = runComposeUiTest {
        setContent {
            FlowDebuggerOverlay(modifier = Modifier.size(width = 800.dp, height = 600.dp))
        }

        // Initially closed: pull-tab is visible, drawer is not
        assertFalse(FlowDebuggerController.isOpen.value)
        onNodeWithTag(TAG_DEBUGGER_PULL_TAB).assertIsDisplayed()

        // Tap pull-tab on the edge of the screen to open the tray
        onNodeWithTag(TAG_DEBUGGER_PULL_TAB).performClick()
        waitForIdle()

        assertTrue(FlowDebuggerController.isOpen.value)
        onNodeWithTag(TAG_DEBUGGER_DRAWER).assertIsDisplayed()
        onNodeWithTag(TAG_DEBUGGER_SCRIM).assertIsDisplayed()

        // Empty preset displays "No steps loaded" instead of "Step 1 of 1"
        onNodeWithText("No steps loaded").assertIsDisplayed()

        // Tap on the left side of the screen (outside the 360dp right-aligned drawer)
        onNodeWithTag(TAG_DEBUGGER_SCRIM).performTouchInput {
            click(Offset(x = 50f, y = centerY))
        }
        waitForIdle()

        // Tray should be hidden and pull-tab visible again
        assertFalse(FlowDebuggerController.isOpen.value)
        onNodeWithTag(TAG_DEBUGGER_PULL_TAB).assertIsDisplayed()
    }

    @Test
    fun tappingSideOfScreenHidesTrayOnNarrowCompactScreens() = runComposeUiTest {
        FlowDebuggerController.open()

        setContent {
            // 320dp compact handset width (smaller than the 360dp max drawer width)
            FlowDebuggerOverlay(modifier = Modifier.size(width = 320.dp, height = 640.dp))
        }
        waitForIdle()

        assertTrue(FlowDebuggerController.isOpen.value)
        onNodeWithTag(TAG_DEBUGGER_DRAWER).assertIsDisplayed()

        // Because drawer is capped at 85% width (272dp), left 48dp is exposed scrim
        onNodeWithTag(TAG_DEBUGGER_SCRIM).performTouchInput {
            click(Offset(x = 16f, y = centerY))
        }
        waitForIdle()

        assertFalse(FlowDebuggerController.isOpen.value)
        onNodeWithTag(TAG_DEBUGGER_PULL_TAB).assertIsDisplayed()
    }

    @Test
    fun underlyingHostContentReceivesTapsWhenTrayIsClosedAndIsBlockedByScrimWhenOpen() = runComposeUiTest {
        var hostTapCount = 0

        setContent {
            Box(modifier = Modifier.size(width = 800.dp, height = 600.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("underlying_host_surface")
                        .clickable { hostTapCount++ }
                )
                FlowDebuggerOverlay(modifier = Modifier.fillMaxSize())
            }
        }
        waitForIdle()

        // When tray is closed, tapping left side reaches underlying host surface
        onNodeWithTag("underlying_host_surface").performTouchInput {
            click(Offset(x = 50f, y = centerY))
        }
        waitForIdle()
        assertEquals(1, hostTapCount)

        // Open tray
        FlowDebuggerController.open()
        waitForIdle()
        assertTrue(FlowDebuggerController.isOpen.value)

        // When tray is open, tapping left side hits scrim, closes tray, and does NOT trigger host click
        onNodeWithTag(TAG_DEBUGGER_SCRIM).performTouchInput {
            click(Offset(x = 50f, y = centerY))
        }
        waitForIdle()

        assertFalse(FlowDebuggerController.isOpen.value)
        assertEquals(1, hostTapCount)
    }

    @Test
    fun tappingInsideOpenDrawerDoesNotHideTray() = runComposeUiTest {
        FlowDebuggerController.open()

        setContent {
            FlowDebuggerOverlay(modifier = Modifier.size(width = 800.dp, height = 600.dp))
        }
        waitForIdle()

        assertTrue(FlowDebuggerController.isOpen.value)
        onNodeWithTag(TAG_DEBUGGER_DRAWER).assertIsDisplayed()

        // Tap on non-interactive area inside the drawer
        onNodeWithTag(TAG_DEBUGGER_DRAWER).performClick()
        waitForIdle()

        // Tray must remain open
        assertTrue(FlowDebuggerController.isOpen.value)
        onNodeWithTag(TAG_DEBUGGER_DRAWER).assertIsDisplayed()

        // Tap Close button inside header to verify explicit close still works
        onNodeWithText("Close").performClick()
        waitForIdle()

        assertFalse(FlowDebuggerController.isOpen.value)
    }

    @Test
    fun inspectorTabDisplaysLiveAuditSummaryWhenReportIsAvailable() = runComposeUiTest {
        FlowDebuggerController.open()
        FlowDebuggerController.updateLastAuditReport(
            LayoutAuditReport(
                activityName = "CheckoutActivity",
                density = 2f,
                screenWidthDp = 360,
                screenHeightDp = 800,
                touchTargetViolationsCount = 1,
                totalInteractiveElements = 3,
                totalViewsInspected = 24,
                interactiveElements = listOf(
                    TouchTargetViolation(
                        id = "btn_icon_close",
                        className = "AppCompatImageButton",
                        widthDp = 32,
                        heightDp = 32,
                        passes48dp = false,
                        deficitDp = DeficitDp(widthDeficit = 16, heightDeficit = 16)
                    )
                )
            )
        )

        setContent {
            FlowDebuggerOverlay(modifier = Modifier.size(width = 800.dp, height = 600.dp))
        }
        waitForIdle()

        onNodeWithText("Inspector").performClick()
        waitForIdle()

        onNodeWithTag(TAG_AUDIT_SUMMARY_CARD).assertIsDisplayed()
        onNodeWithText("Audit Summary: CheckoutActivity").assertIsDisplayed()
        onNodeWithText("1 Violation").assertIsDisplayed()
        onNodeWithText("btn_icon_close (AppCompatImageButton)").assertIsDisplayed()
    }

    @Test
    fun playerTabDisplaysScenarioAndStateToggleBadgesAndPresetsTabHandlesDuplicateIds() = runComposeUiTest {
        FlowDebuggerController.loadManifestJson(
            """
            {
              "flows": [
                {
                  "id": "dup_id",
                  "name": "First Preset",
                  "steps": [
                    {
                      "name": "Checkout Step",
                      "type": "route",
                      "target": "checkout/pay",
                      "scenario_id": "offline_fallback",
                      "state_toggles": {"loyalty_enabled": true, "promo_banner": false}
                    }
                  ]
                },
                {
                  "id": "dup_id",
                  "name": "Second Preset With Same ID",
                  "steps": []
                }
              ]
            }
            """.trimIndent()
        )
        FlowDebuggerController.open()

        setContent {
            FlowDebuggerOverlay(modifier = Modifier.size(width = 800.dp, height = 600.dp))
        }
        waitForIdle()

        onNodeWithText("scenario: offline_fallback").assertIsDisplayed()
        onNodeWithText("loyalty_enabled=true").assertIsDisplayed()
        onNodeWithText("promo_banner=false").assertIsDisplayed()

        onNodeWithText("Presets").performClick()
        waitForIdle()

        onNodeWithText("First Preset").assertIsDisplayed()
        onNodeWithText("Second Preset With Same ID").assertIsDisplayed()
    }
}
