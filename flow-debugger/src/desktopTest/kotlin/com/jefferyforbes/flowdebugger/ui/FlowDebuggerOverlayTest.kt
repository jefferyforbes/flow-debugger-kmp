package com.jefferyforbes.flowdebugger.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class FlowDebuggerOverlayTest {

    @BeforeTest
    fun setUp() {
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.resetForTesting()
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

    @Test
    fun errorBannerOmitsBlankErrorsAndDisplaysThenDismissesThrowingDispatchErrors() = runComposeUiTest {
        FlowDebuggerController.open()
        setContent {
            FlowDebuggerOverlay(modifier = Modifier.size(width = 800.dp, height = 600.dp))
        }

        val blankErrorCases = listOf(null, "", "   ")
        for (boundaryError in blankErrorCases) {
            if (boundaryError == null) {
                FlowDebuggerController.clearError()
            } else {
                FlowDebuggerController.reportError(boundaryError)
            }
            waitForIdle()
            onNodeWithTag("flow_debugger_error_banner").assertDoesNotExist()
        }

        FlowDebuggerController.setOnStepDispatchedListener {
            throw IllegalStateException("Injected dispatch failure")
        }
        FlowDebuggerController.loadPreset(
            FlowDefinition(
                id = "err_flow",
                name = "Error Flow",
                steps = listOf(FlowStep(name = "Boom", type = StepType.ACTIVITY, target = "com.example.FailActivity"))
            )
        )
        waitForIdle()

        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)
        assertEquals("Injected dispatch failure", FlowDebuggerController.lastError.value)
        onNodeWithTag("flow_debugger_error_banner").assertIsDisplayed()
        onNodeWithText("Flow Execution Error").assertIsDisplayed()
        onNodeWithText("Injected dispatch failure").assertIsDisplayed()

        onNodeWithText("Dismiss").performClick()
        waitForIdle()
        assertNull(FlowDebuggerController.lastError.value)
        onNodeWithTag("flow_debugger_error_banner").assertDoesNotExist()

        FlowDebuggerController.reportError("Direct controller failure")
        waitForIdle()
        onNodeWithText("Direct controller failure").assertIsDisplayed()
        FlowDebuggerController.clearError()
        waitForIdle()
        onNodeWithTag("flow_debugger_error_banner").assertDoesNotExist()
    }

    @Test
    fun playerTransportControlsDriveVirtualClockCountdownStepsAndHeaderScreen() = runComposeUiTest {
        val testDispatcher = StandardTestDispatcher()
        FlowDebuggerController.playbackDispatcherOverride = testDispatcher
        val dispatched = mutableListOf<String>()
        FlowDebuggerController.setOnStepDispatchedListener { step -> dispatched.add(step.name) }

        FlowDebuggerController.loadPreset(
            FlowDefinition(
                id = "checkout",
                name = "Checkout Flow",
                steps = listOf(
                    FlowStep(
                        name = "Cart Step",
                        type = StepType.ACTIVITY,
                        target = "com.example.CartActivity",
                        delaySec = 2,
                        stateToggles = mapOf("guest" to true)
                    ),
                    FlowStep(
                        name = "Pay Step",
                        type = StepType.ROUTE,
                        target = "checkout/pay",
                        delaySec = 2
                    )
                )
            ),
            autoExecuteFirstStep = false
        )
        FlowDebuggerController.open()

        setContent {
            FlowDebuggerOverlay(modifier = Modifier.size(width = 800.dp, height = 600.dp))
        }
        waitForIdle()

        onNodeWithText("Screen: Unknown").assertIsDisplayed()
        onNodeWithText("Step 1 of 2").assertIsDisplayed()
        onNodeWithText("guest=true").assertIsDisplayed()
        onNodeWithText("ACTIVITY • CartActivity").assertIsDisplayed()

        // Verify layout spacers between card title/progress, step dot/title, and step detail/metadata badges
        val cardTitleBounds = onNodeWithText("Checkout Flow", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val progressBounds = onNodeWithText("Step 1 of 2", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(progressBounds.top > cardTitleBounds.bottom)
        val stepTitleBounds = onNodeWithText("Cart Step", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(stepTitleBounds.left - cardTitleBounds.left >= 10.dp)
        val stepDetailBounds = onNodeWithText("ACTIVITY • CartActivity", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val badgeBounds = onNodeWithText("guest=true", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(badgeBounds.top > stepDetailBounds.bottom)

        // Prev at index 0 in IDLE is a no-op
        onNodeWithText("Prev").performClick()
        waitForIdle()
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(0, dispatched.size)

        // Start playback -> countdown ticks and transitions
        onNodeWithText("Play").performClick()
        testDispatcher.scheduler.runCurrent()
        waitForIdle()
        assertEquals(PlaybackState.PLAYING, FlowDebuggerController.playbackState.value)
        assertTrue(PlatformDispatcher.isKeepScreenOn)
        onNodeWithText("Screen: CartActivity").assertIsDisplayed()
        onNodeWithText("Pause (2s)").assertIsDisplayed()

        testDispatcher.scheduler.advanceTimeBy(1000L)
        testDispatcher.scheduler.runCurrent()
        waitForIdle()
        onNodeWithText("Pause (1s)").assertIsDisplayed()

        // Pause mid-countdown
        onNodeWithText("Pause (1s)").performClick()
        waitForIdle()
        assertEquals(PlaybackState.PAUSED, FlowDebuggerController.playbackState.value)
        onNodeWithText("Play").assertIsDisplayed()

        // Next moves to Step 2 of 2, then Next at last step -> COMPLETED
        onNodeWithText("Next").performClick()
        waitForIdle()
        onNodeWithText("Step 2 of 2").assertIsDisplayed()
        onNodeWithText("Screen: checkout/pay").assertIsDisplayed()

        onNodeWithText("Prev").performClick()
        waitForIdle()
        onNodeWithText("Step 1 of 2").assertIsDisplayed()

        onNodeWithText("Pay Step").performClick()
        waitForIdle()
        onNodeWithText("Step 2 of 2").assertIsDisplayed()

        onNodeWithText("Next").performClick()
        waitForIdle()
        assertEquals(PlaybackState.COMPLETED, FlowDebuggerController.playbackState.value)
        onNodeWithText("Play").assertIsDisplayed()

        // Stop resets back to index 0
        onNodeWithText("Stop").performClick()
        waitForIdle()
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)
        onNodeWithText("Step 1 of 2").assertIsDisplayed()

        // Play through to natural COMPLETED via virtual clock
        onNodeWithText("Play").performClick()
        testDispatcher.scheduler.advanceTimeBy(4500L)
        testDispatcher.scheduler.runCurrent()
        waitForIdle()
        assertEquals(PlaybackState.COMPLETED, FlowDebuggerController.playbackState.value)
        onNodeWithText("Play").assertIsDisplayed()
        assertEquals(listOf("Cart Step", "Pay Step", "Cart Step", "Pay Step", "Cart Step", "Pay Step"), dispatched)
    }

    @Test
    fun delaySelectorChipsUpdateClampedIncrementPresetAndDefaultReset() = runComposeUiTest {
        FlowDebuggerController.loadPreset(
            FlowDefinition(
                id = "delay_flow",
                name = "Delay Flow",
                steps = listOf(FlowStep(name = "Init", target = "com.example.InitActivity"))
            )
        )
        FlowDebuggerController.open()
        setContent {
            FlowDebuggerOverlay(modifier = Modifier.size(width = 800.dp, height = 600.dp))
        }
        waitForIdle()

        // Default chip starts selected (blue background), then turns unselected (white) on override
        val initialChipImage = onNodeWithText("Default").captureToImage()
        val initialProbeY = (initialChipImage.height * 0.15f).toInt().coerceAtLeast(2)
        val initialPixel = initialChipImage.toPixelMap()[initialChipImage.width / 2, initialProbeY]
        assertTrue(initialPixel.blue > 0.5f && initialPixel.red < 0.1f)

        val chipSequence = listOf(
            DelayChipBoundaryCase("1s", 1, true),
            DelayChipBoundaryCase("−", 1, true),
            DelayChipBoundaryCase("+", 2, true),
            DelayChipBoundaryCase("2s", 2, true),
            DelayChipBoundaryCase("3s", 3, true),
            DelayChipBoundaryCase("5s", 5, true),
            DelayChipBoundaryCase("+", 6, true),
            DelayChipBoundaryCase("10s", 10, true),
            DelayChipBoundaryCase("Default", 3, false)
        )
        for (boundaryCase in chipSequence) {
            onNodeWithText(boundaryCase.label).performClick()
            waitForIdle()
            assertEquals(boundaryCase.expectedDelaySeconds, FlowDebuggerController.delaySeconds.value)
            assertEquals(boundaryCase.expectedOverride, FlowDebuggerController.isUserDelayOverride.value)
            val chipImage = onNodeWithText("Default").captureToImage()
            val probeY = (chipImage.height * 0.15f).toInt().coerceAtLeast(2)
            val pixel = chipImage.toPixelMap()[chipImage.width / 2, probeY]
            val isWhiteBackground = pixel.red > 0.9f && pixel.green > 0.9f && pixel.blue > 0.9f
            assertEquals(boundaryCase.expectedOverride, isWhiteBackground)
        }
    }

    @Test
    fun presetsTabFiltersByQueryHandlesEmptySearchClearsAndSelectsPreset() = runComposeUiTest {
        FlowDebuggerController.loadManifestJson(
            """
            {
              "flows": [
                {
                  "id": "auth_login",
                  "name": "Login Journey",
                  "description": "Sign in flow",
                  "steps": [
                    { "name": "Login Screen", "type": "activity", "target": "com.example.LoginActivity" }
                  ]
                },
                {
                  "id": "basket_id",
                  "name": "Basket Review",
                  "description": "Verify cart items and totals",
                  "steps": [
                    { "name": "Basket Screen", "type": "activity", "target": "com.example.BasketActivity" }
                  ]
                },
                {
                  "id": "no_desc_id",
                  "name": "Minimal Flow",
                  "description": "",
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

        onNodeWithText("Player").assertIsSelected()
        onNodeWithText("Presets").assertIsNotSelected().performClick()
        waitForIdle()
        onNodeWithText("Presets").assertIsSelected()

        onNodeWithText("Sign in flow").assertIsDisplayed()
        onNodeWithText("Verify cart items and totals").assertIsDisplayed()
        onNodeWithText("Minimal Flow").assertIsDisplayed()
        assertTrue(
            onNodeWithText("Sign in flow", useUnmergedTree = true).getUnclippedBoundsInRoot().top >
                onNodeWithText("Login Journey", useUnmergedTree = true).getUnclippedBoundsInRoot().bottom
        )

        // Search by description
        onNodeWithTag("flow_debugger_presets_search").performTextInput("totals")
        waitForIdle()
        onNodeWithText("Basket Review").assertIsDisplayed()
        onNodeWithText("Login Journey").assertDoesNotExist()

        // Search by id
        onNodeWithTag("flow_debugger_presets_search").performTextReplacement("auth_login")
        waitForIdle()
        onNodeWithText("Login Journey").assertIsDisplayed()
        onNodeWithText("Basket Review").assertDoesNotExist()

        // Empty search state
        onNodeWithTag("flow_debugger_presets_search").performTextReplacement("zzz_missing")
        waitForIdle()
        onNodeWithText("No presets found matching 'zzz_missing'").assertIsDisplayed()

        // Clear and select preset
        onNodeWithTag("flow_debugger_presets_search").performTextClearance()
        waitForIdle()
        onNodeWithText("Basket Review").performClick()
        waitForIdle()
        assertEquals("basket_id", FlowDebuggerController.activePreset.value.id)

        onNodeWithText("Player").performClick()
        waitForIdle()
        onNodeWithText("Basket Screen").assertIsDisplayed()
        onNodeWithText("Screen: BasketActivity").assertIsDisplayed()
    }

    @Test
    fun inspectorTabTogglesOverlaysRunsDesktopAuditAndReactsToLiveReportUpdates() = runComposeUiTest {
        FlowDebuggerController.open()
        setContent {
            FlowDebuggerOverlay(modifier = Modifier.size(width = 800.dp, height = 600.dp))
        }
        waitForIdle()

        // Tap drawer header title via pointerInput to exercise detectTapGestures without closing
        onNodeWithText("Flow Debugger").performTouchInput { click() }
        waitForIdle()
        assertTrue(FlowDebuggerController.isOpen.value)

        onNodeWithText("Inspector").performClick()
        waitForIdle()
        onNodeWithText("Inspector").assertIsSelected()
        onNodeWithText("Design & Accessibility Audit").assertIsDisplayed()
        onNodeWithText("Green: >=48dp | Red: <48dp").assertIsDisplayed()
        onNodeWithText("Cyan bounds, blue padding, orange spacing").assertIsDisplayed()
        onNodeWithTag(TAG_AUDIT_SUMMARY_CARD).assertDoesNotExist()

        // Toggle Touch Target Bounds (first Enable button) and Layout Bounds (second)
        onAllNodesWithText("Enable")[0].performClick()
        waitForIdle()
        assertTrue(FlowDebuggerController.isTouchTargetOverlayEnabled.value)
        onAllNodesWithText("Disable")[0].assertIsDisplayed()

        onAllNodesWithText("Enable")[0].performClick()
        waitForIdle()
        assertTrue(FlowDebuggerController.isLayoutBoundsEnabled.value)
        assertEquals(2, onAllNodesWithText("Disable").fetchSemanticsNodes().size)

        onAllNodesWithText("Disable")[0].performClick()
        onAllNodesWithText("Disable")[0].performClick()
        waitForIdle()
        assertFalse(FlowDebuggerController.isTouchTargetOverlayEnabled.value)
        assertFalse(FlowDebuggerController.isLayoutBoundsEnabled.value)

        // Run Audit on desktop without an attached root/window triggers error banner -> Dismiss
        onNodeWithText("Run Audit").performClick()
        waitForIdle()
        onNodeWithTag("flow_debugger_error_banner").assertIsDisplayed()
        onNodeWithText("""{"error": "No active desktop window or root component"}""").assertIsDisplayed()
        onNodeWithText("Dismiss").performClick()
        waitForIdle()
        onNodeWithTag("flow_debugger_error_banner").assertDoesNotExist()

        // Live recomposition: PASS (0 violations) -> 2 Violations (including null deficitDp) -> screen change
        FlowDebuggerController.updateLastAuditReport(
            LayoutAuditReport(
                activityName = "HomeActivity",
                density = 2f,
                screenWidthDp = 400,
                screenHeightDp = 800,
                touchTargetViolationsCount = 0,
                totalInteractiveElements = 2,
                totalViewsInspected = 10
            )
        )
        FlowDebuggerController.updateActiveScreen("HomeActivity")
        waitForIdle()
        onNodeWithText("Screen: HomeActivity").assertIsDisplayed()
        onNodeWithTag(TAG_AUDIT_SUMMARY_CARD).assertIsDisplayed()
        onNodeWithText("PASS").assertIsDisplayed()

        FlowDebuggerController.updateLastAuditReport(
            LayoutAuditReport(
                activityName = "CartActivity",
                density = 2f,
                screenWidthDp = 400,
                screenHeightDp = 800,
                touchTargetViolationsCount = 2,
                totalInteractiveElements = 4,
                totalViewsInspected = 20,
                interactiveElements = listOf(
                    TouchTargetViolation("btn_a", "Button", 40, 40, false, deficitDp = DeficitDp(8, 8)),
                    TouchTargetViolation("btn_b", "ImageButton", 30, 30, false, deficitDp = null)
                )
            )
        )
        waitForIdle()
        onNodeWithText("2 Violations").assertIsDisplayed()
        onNodeWithText("Views: 20 | Interactive: 4 | Target: 48dp | Screen: 400x800dp").assertIsDisplayed()
        onNodeWithText("btn_a (Button)").assertIsDisplayed()
        onNodeWithText("btn_b (ImageButton)").assertIsDisplayed()
        onNodeWithText("30x30dp (deficit: W=0dp, H=0dp)").assertIsDisplayed()

        FlowDebuggerController.setMinTouchTargetDp(44)
        waitForIdle()
        onNodeWithText("Touch Target Bounds (44dp)").assertIsDisplayed()
        onNodeWithText("Green: >=44dp | Red: <44dp").assertIsDisplayed()

        // Verify Player delay chips expose accessibility content descriptions
        onNodeWithText("Player").performClick()
        waitForIdle()
        onNodeWithContentDescription("Decrease delay seconds").assertIsDisplayed()
        onNodeWithContentDescription("Increase delay seconds").assertIsDisplayed()
        onNodeWithContentDescription("Close Flow Debugger").assertIsDisplayed()
    }

    @Test
    fun desktopPlatformDispatcherTracksKeepScreenOnAndReturnsStubbedAuditPayloads() {
        assertFalse(PlatformDispatcher.isKeepScreenOn)
        PlatformDispatcher.setKeepScreenOn(true)
        assertTrue(PlatformDispatcher.isKeepScreenOn)

        FlowDebuggerController.open()
        assertTrue(PlatformDispatcher.isKeepScreenOn)
        FlowDebuggerController.close()
        assertFalse(PlatformDispatcher.isKeepScreenOn)

        val noWindowAudit = PlatformDispatcher.auditLayout()
        assertTrue(noWindowAudit.contains("\"error\""))

        val rootPanel = javax.swing.JPanel(null).apply {
            name = "TestDesktopRoot"
            setBounds(0, 0, 200, 200)
            add(javax.swing.JButton("Small").apply {
                name = "small_btn"
                setBounds(0, 0, 20, 20)
            })
        }
        PlatformDispatcher.setRootComponent(rootPanel)
        val defaultAudit = PlatformDispatcher.auditLayout()
        assertTrue(defaultAudit.contains("\"activity\":\"TestDesktopRoot\""))
        assertTrue(defaultAudit.contains("\"target_threshold_dp\":24"))

        val customAudit = PlatformDispatcher.auditLayout(48)
        assertTrue(customAudit.contains("\"target_threshold_dp\":48"))

        PlatformDispatcher.dispatchStep(FlowStep(name = "Noop", target = "com.example.Main"))
        PlatformDispatcher.setKeepScreenOn(true)
        PlatformDispatcher.resetForTesting()
        assertFalse(PlatformDispatcher.isKeepScreenOn)
    }

    @Test
    fun pullTabCollapsesToZeroSizeWhenSuppressedAndRestoresCleanly() = runComposeUiTest {
        setContent {
            FlowDebuggerOverlay()
        }

        onNodeWithTag(TAG_DEBUGGER_PULL_TAB).assertIsDisplayed()
        FlowDebuggerController.beginPullTabSuppression("capture_1", ttlMs = 5_000L)
        waitForIdle()

        val suppressedBounds = onNodeWithTag(TAG_DEBUGGER_PULL_TAB, useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        assertEquals(0f, suppressedBounds.width)
        assertEquals(0f, suppressedBounds.height)

        FlowDebuggerController.endPullTabSuppression("capture_1")
        waitForIdle()
        onNodeWithTag(TAG_DEBUGGER_PULL_TAB).assertIsDisplayed()
    }

    internal data class DelayChipBoundaryCase(
        val label: String,
        val expectedDelaySeconds: Int,
        val expectedOverride: Boolean
    )
}
