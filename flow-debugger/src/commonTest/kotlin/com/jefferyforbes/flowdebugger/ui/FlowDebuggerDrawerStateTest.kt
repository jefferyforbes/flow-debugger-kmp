package com.jefferyforbes.flowdebugger.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.jefferyforbes.flowdebugger.model.DeficitDp
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.model.TouchTargetViolation
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DELAY_PRESET_SECONDS
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DebuggerTab
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DrawerActions
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DrawerInspectorState
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DrawerPlayerState
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.FailingElementUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FlowDebuggerDrawerStateTest {

    @Test
    fun `debugger tabs preserve order and display labels`() {
        assertEquals(
            listOf(DebuggerTab.PLAYER, DebuggerTab.PRESETS, DebuggerTab.INSPECTOR),
            DebuggerTab.entries
        )
        assertEquals("Player", DebuggerTab.PLAYER.label)
        assertEquals("Presets", DebuggerTab.PRESETS.label)
        assertEquals("Inspector", DebuggerTab.INSPECTOR.label)
    }

    @Test
    fun `drawer player state exposes all constructor fields accurately`() {
        val preset = FlowDefinition(
            id = "checkout_flow",
            name = "Checkout Flow",
            description = "End-to-end checkout",
            steps = listOf(FlowStep(name = "Cart", target = "com.example.CartActivity"))
        )
        val overriddenState = DrawerPlayerState(
            preset = preset,
            currentIndex = 2,
            playbackState = PlaybackState.PAUSED,
            delaySeconds = 5,
            remainingCountdown = 3,
            isUserOverride = true
        )

        assertEquals(preset, overriddenState.preset)
        assertEquals(2, overriddenState.currentIndex)
        assertEquals(PlaybackState.PAUSED, overriddenState.playbackState)
        assertEquals(5, overriddenState.delaySeconds)
        assertEquals(3, overriddenState.remainingCountdown)
        assertTrue(overriddenState.isUserOverride)

        val defaultDelayState = overriddenState.copy(
            currentIndex = 0,
            playbackState = PlaybackState.PLAYING,
            delaySeconds = 2,
            remainingCountdown = 1,
            isUserOverride = false
        )
        assertEquals(0, defaultDelayState.currentIndex)
        assertEquals(PlaybackState.PLAYING, defaultDelayState.playbackState)
        assertEquals(2, defaultDelayState.delaySeconds)
        assertEquals(1, defaultDelayState.remainingCountdown)
        assertFalse(defaultDelayState.isUserOverride)
    }

    @Test
    fun `drawer inspector state exposes flags and optional audit report`() {
        val report = sampleAuditReport()
        val activeState = DrawerInspectorState(
            isTouchEnabled = true,
            isLayoutBoundsEnabled = false,
            lastAuditReport = report
        )

        assertTrue(activeState.isTouchEnabled)
        assertFalse(activeState.isLayoutBoundsEnabled)
        assertEquals(report, activeState.lastAuditReport)

        val invertedState = DrawerInspectorState(
            isTouchEnabled = false,
            isLayoutBoundsEnabled = true,
            lastAuditReport = null
        )

        assertFalse(invertedState.isTouchEnabled)
        assertTrue(invertedState.isLayoutBoundsEnabled)
        assertNull(invertedState.lastAuditReport)
    }

    @Test
    fun `drawer actions invoke all fourteen callbacks with expected arguments`() {
        var closeCount = 0
        var clearErrorCount = 0
        var prevCount = 0
        var playCount = 0
        var pauseCount = 0
        var stopCount = 0
        var nextCount = 0
        var capturedDelay: Int? = null
        var resetDelayCount = 0
        var capturedJumpIndex: Int? = null
        var capturedPreset: FlowDefinition? = null
        var toggleTouchCount = 0
        var toggleBoundsCount = 0
        var auditLayoutCount = 0

        val chosenPreset = FlowDefinition(id = "login", name = "Login")
        val actions = DrawerActions(
            onClose = { closeCount++ },
            onClearError = { clearErrorCount++ },
            onStepPrevious = { prevCount++ },
            onPlay = { playCount++ },
            onPause = { pauseCount++ },
            onStop = { stopCount++ },
            onStepNext = { nextCount++ },
            onSetDelaySeconds = { capturedDelay = it },
            onResetDelay = { resetDelayCount++ },
            onJumpToStep = { capturedJumpIndex = it },
            onSelectPreset = { capturedPreset = it },
            onToggleTouchTarget = { toggleTouchCount++ },
            onToggleLayoutBounds = { toggleBoundsCount++ },
            onAuditLayout = { auditLayoutCount++ }
        )

        actions.onClose()
        actions.onClearError()
        actions.onStepPrevious()
        actions.onPlay()
        actions.onPause()
        actions.onStop()
        actions.onStepNext()
        actions.onSetDelaySeconds(7)
        actions.onResetDelay()
        actions.onJumpToStep(4)
        actions.onSelectPreset(chosenPreset)
        actions.onToggleTouchTarget()
        actions.onToggleLayoutBounds()
        actions.onAuditLayout()

        assertEquals(1, closeCount)
        assertEquals(1, clearErrorCount)
        assertEquals(1, prevCount)
        assertEquals(1, playCount)
        assertEquals(1, pauseCount)
        assertEquals(1, stopCount)
        assertEquals(1, nextCount)
        assertEquals(7, capturedDelay)
        assertEquals(1, resetDelayCount)
        assertEquals(4, capturedJumpIndex)
        assertSame(chosenPreset, capturedPreset)
        assertEquals(1, toggleTouchCount)
        assertEquals(1, toggleBoundsCount)
        assertEquals(1, auditLayoutCount)
    }

    @Test
    fun `audit report maps to ui state filtering passing elements and defaulting null deficits`() {
        val report = LayoutAuditReport(
            activityName = "CheckoutActivity",
            density = 3.0f,
            screenWidthDp = 412,
            screenHeightDp = 915,
            targetThresholdDp = 48,
            touchTargetViolationsCount = 2,
            totalInteractiveElements = 3,
            totalViewsInspected = 42,
            interactiveElements = listOf(
                TouchTargetViolation(
                    id = "btn_pay",
                    className = "MaterialButton",
                    widthDp = 120,
                    heightDp = 52,
                    passes48dp = true,
                    deficitDp = DeficitDp(widthDeficit = 0, heightDeficit = 0)
                ),
                TouchTargetViolation(
                    id = "btn_icon_close",
                    className = "AppCompatImageButton",
                    widthDp = 36,
                    heightDp = 40,
                    passes48dp = false,
                    deficitDp = DeficitDp(widthDeficit = 12, heightDeficit = 8)
                ),
                TouchTargetViolation(
                    id = "chip_info",
                    className = "Chip",
                    widthDp = 30,
                    heightDp = 28,
                    passes48dp = false,
                    deficitDp = null
                )
            )
        )

        val uiState = report.toUiState()

        assertEquals("CheckoutActivity", uiState.activityName)
        assertEquals(2, uiState.violationsCount)
        assertEquals(42, uiState.totalViewsInspected)
        assertEquals(3, uiState.totalInteractiveElements)
        assertEquals(48, uiState.targetThresholdDp)
        assertEquals(412, uiState.screenWidthDp)
        assertEquals(915, uiState.screenHeightDp)
        assertEquals(2, uiState.failingElements.size)

        val firstFailure = uiState.failingElements[0]
        assertEquals("btn_icon_close", firstFailure.elementId)
        assertEquals("AppCompatImageButton", firstFailure.className)
        assertEquals(36, firstFailure.widthDp)
        assertEquals(40, firstFailure.heightDp)
        assertEquals(12, firstFailure.widthDeficit)
        assertEquals(8, firstFailure.heightDeficit)

        val secondFailure = uiState.failingElements[1]
        assertEquals("chip_info", secondFailure.elementId)
        assertEquals("Chip", secondFailure.className)
        assertEquals(30, secondFailure.widthDp)
        assertEquals(28, secondFailure.heightDp)
        assertEquals(0, secondFailure.widthDeficit)
        assertEquals(0, secondFailure.heightDeficit)
    }

    @Test
    fun `audit report with empty interactive elements maps to empty failing elements`() {
        val emptyReport = sampleAuditReport(interactiveElements = emptyList(), violationsCount = 0)
        val uiState = emptyReport.toUiState()

        assertEquals(0, uiState.violationsCount)
        assertTrue(uiState.failingElements.isEmpty())
    }

    @Test
    fun `audit report with all passing elements maps to empty failing elements`() {
        val allPassingReport = sampleAuditReport(
            violationsCount = 0,
            interactiveElements = listOf(
                TouchTargetViolation(
                    id = "btn_primary",
                    className = "MaterialButton",
                    widthDp = 120,
                    heightDp = 48,
                    passes48dp = true,
                    deficitDp = DeficitDp(widthDeficit = 0, heightDeficit = 0)
                ),
                TouchTargetViolation(
                    id = "btn_secondary",
                    className = "OutlinedButton",
                    widthDp = 64,
                    heightDp = 52,
                    passes48dp = true,
                    deficitDp = null
                )
            )
        )

        val uiState = allPassingReport.toUiState()

        assertEquals(0, uiState.violationsCount)
        assertTrue(uiState.failingElements.isEmpty())
    }

    @Test
    fun `audit report preserves asymmetric single axis deficit`() {
        val singleAxisReport = sampleAuditReport(
            violationsCount = 1,
            interactiveElements = listOf(
                TouchTargetViolation(
                    id = "btn_narrow",
                    className = "TextButton",
                    widthDp = 36,
                    heightDp = 52,
                    passes48dp = false,
                    deficitDp = DeficitDp(widthDeficit = 12, heightDeficit = 0)
                )
            )
        )

        val uiState = singleAxisReport.toUiState()

        assertEquals(1, uiState.failingElements.size)
        val failing = uiState.failingElements.single()
        assertEquals("btn_narrow", failing.elementId)
        assertEquals(12, failing.widthDeficit)
        assertEquals(0, failing.heightDeficit)
    }

    @Test
    fun `filter presets returns all presets for blank queries and matches name id or description case insensitively`() {
        val login = FlowDefinition(
            id = "auth_login",
            name = "Sign In Journey",
            description = "Verifies credential entry"
        )
        val checkout = FlowDefinition(
            id = "basket_pay",
            name = "Checkout Flow",
            description = "Applies loyalty card"
        )
        val settings = FlowDefinition(
            id = "prefs_main",
            name = "Preferences",
            description = "Toggles dark theme"
        )
        val emptyDescriptionPreset = FlowDefinition(
            id = "quick_pay",
            name = "Quick Pay",
            description = ""
        )
        val allPresets = listOf(login, checkout, settings, emptyDescriptionPreset)

        assertEquals(allPresets, filterPresetsByQuery(allPresets, ""))
        assertEquals(allPresets, filterPresetsByQuery(allPresets, "   "))
        assertEquals(allPresets, filterPresetsByQuery(allPresets, "\t\n "))
        assertEquals(listOf(checkout), filterPresetsByQuery(allPresets, "CHECKOUT"))
        assertEquals(listOf(login), filterPresetsByQuery(allPresets, "AUTH_LOG"))
        assertEquals(listOf(settings), filterPresetsByQuery(allPresets, "DARK THEME"))
        assertEquals(listOf(checkout, emptyDescriptionPreset), filterPresetsByQuery(allPresets, "pay"))
        assertEquals(listOf(emptyDescriptionPreset), filterPresetsByQuery(listOf(emptyDescriptionPreset), "Quick"))
        assertTrue(filterPresetsByQuery(listOf(emptyDescriptionPreset), "nonexistent_query").isEmpty())
        assertTrue(filterPresetsByQuery(allPresets, "nonexistent_query").isEmpty())
        assertTrue(filterPresetsByQuery(emptyList(), "checkout").isEmpty())
    }

    @Test
    fun `delay stepping clamps minimum at one second and preset selection requires user override`() {
        assertEquals(listOf(1, 2, 3, 5, 10), DELAY_PRESET_SECONDS)

        val delayStepBoundaryCases = listOf(
            Triple(1, -1, 1),
            Triple(0, -1, 1),
            Triple(-5, -1, 1),
            Triple(2, -1, 1),
            Triple(5, -1, 4),
            Triple(0, 1, 1),
            Triple(1, 1, 2),
            Triple(5, 1, 6),
            Triple(10, 0, 10),
            Triple(0, 0, 1)
        )
        for (boundaryCase in delayStepBoundaryCases) {
            val (current, delta, expected) = boundaryCase
            assertEquals(
                expected,
                stepDelaySeconds(currentDelaySeconds = current, delta = delta),
                "stepDelaySeconds($current, $delta)"
            )
        }

        val presetSelectionBoundaryCases = listOf(
            PresetSelectionBoundaryCase(presetSeconds = 3, currentDelaySeconds = 3, isUserOverride = true, expectedSelected = true),
            PresetSelectionBoundaryCase(presetSeconds = 3, currentDelaySeconds = 3, isUserOverride = false, expectedSelected = false),
            PresetSelectionBoundaryCase(presetSeconds = 5, currentDelaySeconds = 3, isUserOverride = true, expectedSelected = false),
            PresetSelectionBoundaryCase(presetSeconds = 5, currentDelaySeconds = 3, isUserOverride = false, expectedSelected = false),
            PresetSelectionBoundaryCase(presetSeconds = 1, currentDelaySeconds = 1, isUserOverride = true, expectedSelected = true)
        )
        for (boundaryCase in presetSelectionBoundaryCases) {
            assertEquals(
                boundaryCase.expectedSelected,
                isDelayPresetSelected(
                    presetSeconds = boundaryCase.presetSeconds,
                    currentDelaySeconds = boundaryCase.currentDelaySeconds,
                    isUserOverride = boundaryCase.isUserOverride
                ),
                "isDelayPresetSelected(${boundaryCase.presetSeconds}, ${boundaryCase.currentDelaySeconds}, ${boundaryCase.isUserOverride})"
            )
        }

        for (seconds in DELAY_PRESET_SECONDS) {
            assertEquals("${seconds}s", formatDelayPresetLabel(seconds))
        }
    }

    @Test
    fun `playback predicates and label formatters cover playing paused and countdown states`() {
        val playingBoundaryCases = listOf(
            PlaybackState.PLAYING to true,
            PlaybackState.IDLE to false,
            PlaybackState.PAUSED to false,
            PlaybackState.COMPLETED to false
        )
        for (boundaryCase in playingBoundaryCases) {
            val (state, expected) = boundaryCase
            assertEquals(expected, isPlaybackPlaying(state), "isPlaybackPlaying($state)")
        }

        val labelBoundaryCases = listOf(
            Triple(PlaybackState.IDLE, 5, "Play"),
            Triple(PlaybackState.PAUSED, 0, "Play"),
            Triple(PlaybackState.COMPLETED, 3, "Play"),
            Triple(PlaybackState.PLAYING, 3, "Pause (3s)"),
            Triple(PlaybackState.PLAYING, 1, "Pause (1s)"),
            Triple(PlaybackState.PLAYING, 0, "Pause"),
            Triple(PlaybackState.PLAYING, -1, "Pause")
        )
        for (boundaryCase in labelBoundaryCases) {
            val (state, countdown, expected) = boundaryCase
            assertEquals(
                expected,
                formatPlayPauseLabel(state, remainingCountdown = countdown),
                "formatPlayPauseLabel($state, $countdown)"
            )
        }
    }

    @Test
    fun `step progress and step detail formatters handle boundaries and target formats`() {
        val progressBoundaryCases = listOf(
            Triple(0, 0, "No steps loaded"),
            Triple(0, -1, "No steps loaded"),
            Triple(-1, -3, "No steps loaded"),
            Triple(0, 1, "Step 1 of 1"),
            Triple(1, 2, "Step 2 of 2"),
            Triple(2, 5, "Step 3 of 5")
        )
        for (boundaryCase in progressBoundaryCases) {
            val (index, total, expected) = boundaryCase
            assertEquals(
                expected,
                formatStepProgress(currentIndex = index, totalSteps = total),
                "formatStepProgress($index, $total)"
            )
        }

        val activityStep = FlowStep(
            name = "Checkout",
            type = StepType.ACTIVITY,
            target = "com.example.CheckoutActivity"
        )
        val routeStep = FlowStep(
            name = "Pay",
            type = StepType.ROUTE,
            target = "checkout/pay"
        )
        val dotlessTargetStep = FlowStep(
            name = "Cart",
            type = StepType.ROUTE,
            target = "CartActivity"
        )
        val trailingDotStep = FlowStep(
            name = "TrailingDot",
            type = StepType.ROUTE,
            target = "com.example."
        )
        val emptyTargetStep = FlowStep(
            name = "DeepLink",
            type = StepType.DEEPLINK,
            target = ""
        )

        assertEquals("ACTIVITY • CheckoutActivity", formatStepDetail(activityStep))
        assertEquals("ROUTE • checkout/pay", formatStepDetail(routeStep))
        assertEquals("ROUTE • CartActivity", formatStepDetail(dotlessTargetStep))
        assertEquals("ROUTE • ", formatStepDetail(trailingDotStep))
        assertEquals("DEEPLINK • ", formatStepDetail(emptyTargetStep))

        assertEquals("checkout_2_Confirm", formatPlayerStepKey("checkout", 2, "Confirm"))
        assertEquals("4_login_flow", formatPresetItemKey(4, "login_flow"))
        val p1 = FlowDefinition(id = "checkout", name = "Checkout", steps = emptyList())
        val p2 = FlowDefinition(id = "login", name = "Login", steps = emptyList())
        val p3 = FlowDefinition(id = "checkout", name = "Checkout 2", steps = emptyList())
        assertEquals(listOf("checkout", "login", "checkout#2"), buildStablePresetKeys(listOf(p1, p2, p3)))
        assertEquals(listOf("login"), buildStablePresetKeys(listOf(p2)))
        assertEquals("No presets found matching 'abc'", formatEmptyPresetsMessage("abc"))
        assertEquals("No presets found matching ''", formatEmptyPresetsMessage(""))
        assertEquals("Screen: CartActivity", formatActiveScreenLabel("CartActivity"))
        assertEquals("Screen: ", formatActiveScreenLabel(""))
    }

    @Test
    fun `error banner and step metadata helpers filter blank strings and empty maps`() {
        assertFalse(shouldShowErrorBanner(null))
        assertFalse(shouldShowErrorBanner(""))
        assertFalse(shouldShowErrorBanner("   "))
        assertTrue(shouldShowErrorBanner("Network timeout"))

        assertNull(normalizeScenarioBadgeText(null))
        assertNull(normalizeScenarioBadgeText(""))
        assertNull(normalizeScenarioBadgeText("   "))
        assertEquals("scenario: offline_fallback", normalizeScenarioBadgeText("offline_fallback"))

        assertEquals("loyalty_enabled=true", formatStateToggleBadge("loyalty_enabled", true))
        assertEquals("promo_banner=false", formatStateToggleBadge("promo_banner", false))

        assertFalse(shouldShowStepMetadata(scenarioId = null, stateToggles = emptyMap()))
        assertFalse(shouldShowStepMetadata(scenarioId = "", stateToggles = emptyMap()))
        assertFalse(shouldShowStepMetadata(scenarioId = "   ", stateToggles = emptyMap()))
        assertTrue(shouldShowStepMetadata(scenarioId = "offline", stateToggles = emptyMap()))
        assertTrue(shouldShowStepMetadata(scenarioId = null, stateToggles = mapOf("flag" to false)))
        assertTrue(shouldShowStepMetadata(scenarioId = "  ", stateToggles = mapOf("flag" to true)))
    }

    @Test
    fun `inspector toggle and audit summary formatters handle zero one and plural violations`() {
        assertEquals("Disable", formatToggleActionLabel(isEnabled = true))
        assertEquals("Enable", formatToggleActionLabel(isEnabled = false))

        val violationBoundaryCases = listOf(
            Triple(-1, false, "PASS"),
            Triple(0, false, "PASS"),
            Triple(1, true, "1 Violation"),
            Triple(2, true, "2 Violations"),
            Triple(3, true, "3 Violations")
        )
        for (boundaryCase in violationBoundaryCases) {
            val (count, expectedHasViolations, expectedText) = boundaryCase
            assertEquals(expectedHasViolations, hasAuditViolations(count), "hasAuditViolations($count)")
            assertEquals(expectedText, formatAuditStatusText(count), "formatAuditStatusText($count)")
        }

        assertEquals("Audit Summary: MainActivity", formatAuditSummaryTitle("MainActivity"))
        assertEquals("Audit Summary: ", formatAuditSummaryTitle(""))

        val uiState = sampleAuditReport(violationsCount = 1).toUiState()
        assertEquals(
            "Views: 18 | Interactive: 4 | Target: 48dp | Screen: 390x844dp",
            formatAuditMetricsSummary(uiState)
        )

        val element = FailingElementUiState(
            elementId = "btn_icon_close",
            className = "AppCompatImageButton",
            widthDp = 36,
            heightDp = 40,
            widthDeficit = 12,
            heightDeficit = 8
        )
        assertEquals("btn_icon_close (AppCompatImageButton)", formatFailingElementTitle(element))
        assertEquals("36x40dp (deficit: W=12dp, H=8dp)", formatFailingElementDetails(element))
    }

    @Test
    fun `drawer test tag contract constants remain stable across refactors`() {
        assertEquals("flow_debugger_pull_tab", TAG_DEBUGGER_PULL_TAB)
        assertEquals("flow_debugger_scrim", TAG_DEBUGGER_SCRIM)
        assertEquals("flow_debugger_drawer", TAG_DEBUGGER_DRAWER)
        assertEquals("flow_debugger_audit_summary", TAG_AUDIT_SUMMARY_CARD)
    }

    @Test
    fun `drawer palette tokens match expected hex values`() {
        assertEquals(Color(0xFF00539F), FlowDebuggerDrawerState.BrandBlue)
        assertEquals(Color(0xFFEE1C2E), FlowDebuggerDrawerState.BrandRed)
        assertEquals(Color(0xFF00A859), FlowDebuggerDrawerState.BrandGreen)
        assertEquals(Color(0xFF1E293B), FlowDebuggerDrawerState.DarkText)
        assertEquals(Color(0xFF64748B), FlowDebuggerDrawerState.SubtitleText)
        assertEquals(Color(0xFFF8FAFC), FlowDebuggerDrawerState.GrayBg)
        assertEquals(Color(0xFFE2E8F0), FlowDebuggerDrawerState.BorderColor)
        assertEquals(Color(0x52000000), FlowDebuggerDrawerState.ScrimColor)
    }

    @Test
    fun `styling helpers resolve distinct tokens for true and false boundary states`() {
        val boundaryCases = listOf(
            DrawerStyleBoundaryCase(
                flag = true,
                expectedFontWeight = FontWeight.Bold,
                expectedTextColor = FlowDebuggerDrawerState.BrandBlue,
                expectedBorderColor = FlowDebuggerDrawerState.BrandBlue,
                expectedActiveColor = FlowDebuggerDrawerState.BrandRed,
                expectedDelayBgColor = FlowDebuggerDrawerState.BrandBlue,
                expectedDelayTextColor = Color.White,
                expectedStepRowBgColor = FlowDebuggerDrawerState.BrandBlue.copy(alpha = 0.1f),
                expectedStepDotColor = FlowDebuggerDrawerState.BrandBlue,
                expectedToggleTintColor = FlowDebuggerDrawerState.BrandGreen,
                expectedPresetBorderWidth = 1.5.dp,
                expectedPresetBgColor = FlowDebuggerDrawerState.BrandBlue.copy(alpha = 0.05f),
                expectedAuditStatusColor = FlowDebuggerDrawerState.BrandRed
            ),
            DrawerStyleBoundaryCase(
                flag = false,
                expectedFontWeight = FontWeight.Normal,
                expectedTextColor = FlowDebuggerDrawerState.DarkText,
                expectedBorderColor = FlowDebuggerDrawerState.BorderColor,
                expectedActiveColor = FlowDebuggerDrawerState.BrandBlue,
                expectedDelayBgColor = Color.White,
                expectedDelayTextColor = FlowDebuggerDrawerState.DarkText,
                expectedStepRowBgColor = Color.Transparent,
                expectedStepDotColor = FlowDebuggerDrawerState.BorderColor,
                expectedToggleTintColor = FlowDebuggerDrawerState.SubtitleText,
                expectedPresetBorderWidth = 1.dp,
                expectedPresetBgColor = Color.White,
                expectedAuditStatusColor = FlowDebuggerDrawerState.BrandGreen
            )
        )

        for (boundaryCase in boundaryCases) {
            val flag = boundaryCase.flag
            assertEquals(boundaryCase.expectedFontWeight, drawerSelectionFontWeight(flag))
            assertEquals(boundaryCase.expectedTextColor, drawerSelectionTextColor(flag))
            assertEquals(boundaryCase.expectedBorderColor, drawerSelectionBorderColor(flag))
            assertEquals(boundaryCase.expectedActiveColor, activeRedOrBlueColor(flag))
            assertEquals(boundaryCase.expectedDelayBgColor, delayChipBackgroundColor(flag))
            assertEquals(boundaryCase.expectedDelayTextColor, delayChipTextColor(flag))
            assertEquals(boundaryCase.expectedStepRowBgColor, playerStepRowBackgroundColor(flag))
            assertEquals(boundaryCase.expectedStepDotColor, playerStepDotColor(flag))
            assertEquals(boundaryCase.expectedToggleTintColor, stateToggleBadgeTintColor(flag))
            assertEquals(boundaryCase.expectedPresetBorderWidth, presetCardBorderWidth(flag))
            assertEquals(boundaryCase.expectedPresetBgColor, presetCardBackgroundColor(flag))
            assertEquals(boundaryCase.expectedAuditStatusColor, auditStatusColor(flag))
        }
    }

    private fun sampleAuditReport(
        violationsCount: Int = 1,
        interactiveElements: List<TouchTargetViolation> = listOf(
            TouchTargetViolation(
                id = "btn_icon_close",
                className = "AppCompatImageButton",
                widthDp = 36,
                heightDp = 40,
                passes48dp = false,
                deficitDp = DeficitDp(widthDeficit = 12, heightDeficit = 8)
            )
        )
    ): LayoutAuditReport {
        return LayoutAuditReport(
            activityName = "MainActivity",
            density = 2.0f,
            screenWidthDp = 390,
            screenHeightDp = 844,
            targetThresholdDp = 48,
            touchTargetViolationsCount = violationsCount,
            totalInteractiveElements = 4,
            totalViewsInspected = 18,
            interactiveElements = interactiveElements
        )
    }

    private data class PresetSelectionBoundaryCase(
        val presetSeconds: Int,
        val currentDelaySeconds: Int,
        val isUserOverride: Boolean,
        val expectedSelected: Boolean
    )

    internal data class DrawerStyleBoundaryCase(
        val flag: Boolean,
        val expectedFontWeight: FontWeight,
        val expectedTextColor: Color,
        val expectedBorderColor: Color,
        val expectedActiveColor: Color,
        val expectedDelayBgColor: Color,
        val expectedDelayTextColor: Color,
        val expectedStepRowBgColor: Color,
        val expectedStepDotColor: Color,
        val expectedToggleTintColor: Color,
        val expectedPresetBorderWidth: Dp,
        val expectedPresetBgColor: Color,
        val expectedAuditStatusColor: Color
    )
}
