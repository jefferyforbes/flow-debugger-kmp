package com.jefferyforbes.flowdebugger.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.jefferyforbes.flowdebugger.controller.JourneyRecorderController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.HierarchyCapability
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.LayoutDefect
import com.jefferyforbes.flowdebugger.model.PlatformCapabilities
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.model.UiSelector

private const val TEXT_SCREEN_PREFIX = "Screen: "
private const val TEXT_NO_STEPS = "No steps loaded"
private const val TEXT_STEP_PREFIX = "Step "
private const val TEXT_STEP_OF = " of "
private const val TEXT_PLAY = "Play"
private const val TEXT_PAUSE = "Pause"
private const val TEXT_ENABLE = "Enable"
private const val TEXT_DISABLE = "Disable"
private const val TEXT_PASS = "PASS"
private const val TEXT_AUDIT_SUMMARY_PREFIX = "Audit Summary: "

internal object FlowDebuggerDrawerState {
    val BrandBlue = Color(0xFF00539F)
    val BrandRed = Color(0xFFEE1C2E)
    val BrandGreen = Color(0xFF00A859)
    val DarkText = Color(0xFF1E293B)
    val SubtitleText = Color(0xFF64748B)
    val GrayBg = Color(0xFFF8FAFC)
    val BorderColor = Color(0xFFE2E8F0)
    val ScrimColor = Color(0x52000000)

    val DELAY_PRESET_SECONDS = listOf(1, 2, 3, 5, 10)

    @Immutable
    enum class DebuggerTab(val label: String) {
        PLAYER("Player"),
        PRESETS("Presets"),
        INSPECTOR("Inspector")
    }

    @Immutable
    data class DrawerPlayerState(
        val preset: FlowDefinition,
        val currentIndex: Int,
        val playbackState: PlaybackState,
        val delaySeconds: Int,
        val remainingCountdown: Int,
        val isUserOverride: Boolean
    )

    @Immutable
    data class DrawerInspectorState(
        val isTouchEnabled: Boolean,
        val isLayoutBoundsEnabled: Boolean,
        val lastAuditReport: LayoutAuditReport?,
        val minTouchTargetDp: Int = 48,
        val capabilities: PlatformCapabilities = PlatformDispatcher.capabilities(),
        val isInspectPickerEnabled: Boolean = false,
        val selectedElement: JourneyRecorderController.SelectedInspectionItem? = null,
        val isRecording: Boolean = false,
        val recordedSteps: List<FlowStep> = emptyList()
    )

    @Immutable
    data class AuditSummaryUiState(
        val activityName: String,
        val violationsCount: Int,
        val totalViewsInspected: Int,
        val totalInteractiveElements: Int,
        val targetThresholdDp: Int,
        val screenWidthDp: Int,
        val screenHeightDp: Int,
        val failingElements: List<FailingElementUiState>,
        val defects: List<DefectItemUiState> = emptyList(),
        val layoutIssuesCount: Int = 0,
        val auditSource: String = "flow-debugger-sdk",
        val capabilities: Set<HierarchyCapability> = emptySet()
    )

    @Immutable
    data class DefectItemUiState(
        val typeLabel: String,
        val elementId: String,
        val message: String,
        val severityName: String,
        val relatedElementId: String? = null,
        val remediation: String? = null
    )

    @Immutable
    data class FailingElementUiState(
        val elementId: String,
        val className: String,
        val widthDp: Int,
        val heightDp: Int,
        val widthDeficit: Int,
        val heightDeficit: Int
    )

    @Immutable
    data class DrawerActions(
        val onClose: () -> Unit,
        val onClearError: () -> Unit,
        val onStepPrevious: () -> Unit,
        val onPlay: () -> Unit,
        val onPause: () -> Unit,
        val onStop: () -> Unit,
        val onStepNext: () -> Unit,
        val onSetDelaySeconds: (Int) -> Unit,
        val onResetDelay: () -> Unit,
        val onJumpToStep: (Int) -> Unit,
        val onSelectPreset: (FlowDefinition) -> Unit,
        val onToggleTouchTarget: () -> Unit,
        val onToggleLayoutBounds: () -> Unit,
        val onAuditLayout: () -> Unit,
        val onToggleInspectPicker: () -> Unit = {},
        val onClearSelectedElement: () -> Unit = {},
        val onToggleRecording: () -> Unit = {},
        val onRecordTap: (UiSelector, String) -> Unit = { _, _ -> },
        val onLoadRecordedIntoPlayer: () -> Unit = {},
        val onClearRecordedSteps: () -> Unit = {}
    )
}

internal fun LayoutAuditReport.toUiState(): FlowDebuggerDrawerState.AuditSummaryUiState {
    return FlowDebuggerDrawerState.AuditSummaryUiState(
        activityName = activityName,
        violationsCount = touchTargetViolationsCount,
        totalViewsInspected = totalViewsInspected,
        totalInteractiveElements = totalInteractiveElements,
        targetThresholdDp = targetThresholdDp,
        screenWidthDp = screenWidthDp,
        screenHeightDp = screenHeightDp,
        failingElements = interactiveElements.filter { !it.passes48dp }.map { item ->
            FlowDebuggerDrawerState.FailingElementUiState(
                elementId = item.id,
                className = item.className,
                widthDp = item.widthDp,
                heightDp = item.heightDp,
                widthDeficit = item.deficitDp?.widthDeficit ?: 0,
                heightDeficit = item.deficitDp?.heightDeficit ?: 0
            )
        },
        defects = defects.map { d -> d.toUiState() },
        layoutIssuesCount = maxOf(layoutIssuesCount, defects.size),
        auditSource = auditSource,
        capabilities = capabilities
    )
}

internal fun LayoutDefect.toUiState(): FlowDebuggerDrawerState.DefectItemUiState =
    FlowDebuggerDrawerState.DefectItemUiState(
        typeLabel = type.name.lowercase(),
        elementId = elementId,
        message = message,
        severityName = severity.name.uppercase(),
        relatedElementId = relatedElementId,
        remediation = suggestedRemediation
    )

internal fun formatInspectorCapabilities(capabilities: PlatformCapabilities): String =
    "Platform: ${capabilities.platformName} | Actions: ${capabilities.supportsActionSteps} | Audit: ${capabilities.supportsLayoutAudit} | Overlays: ${capabilities.supportsTouchTargetOverlay}"

internal fun formatAuditDefectsSummary(uiState: FlowDebuggerDrawerState.AuditSummaryUiState): String =
    "Source: ${uiState.auditSource} | Layout Defects: ${uiState.layoutIssuesCount}"

internal fun filterPresetsByQuery(
    allPresets: List<FlowDefinition>,
    searchQuery: String
): List<FlowDefinition> {
    if (searchQuery.isBlank()) return allPresets
    return allPresets.filter {
        it.name.contains(searchQuery, ignoreCase = true) ||
            it.id.contains(searchQuery, ignoreCase = true) ||
            it.description.contains(searchQuery, ignoreCase = true)
    }
}

internal fun stepDelaySeconds(currentDelaySeconds: Int, delta: Int): Int {
    return maxOf(1, currentDelaySeconds + delta)
}

internal fun isDelayPresetSelected(
    presetSeconds: Int,
    currentDelaySeconds: Int,
    isUserOverride: Boolean
): Boolean {
    return isUserOverride && presetSeconds == currentDelaySeconds
}

internal fun shouldShowErrorBanner(lastError: String?): Boolean {
    return !lastError.isNullOrBlank()
}

internal fun isPlaybackPlaying(playbackState: PlaybackState): Boolean {
    return playbackState == PlaybackState.PLAYING
}

internal fun shouldShowStepMetadata(
    scenarioId: String?,
    stateToggles: Map<String, Boolean>
): Boolean {
    return !scenarioId.isNullOrBlank() || stateToggles.isNotEmpty()
}

internal fun hasAuditViolations(violationsCount: Int): Boolean {
    return violationsCount > 0
}

internal fun formatActiveScreenLabel(activeScreen: String): String {
    return "$TEXT_SCREEN_PREFIX$activeScreen"
}

internal fun formatStepProgress(currentIndex: Int, totalSteps: Int): String {
    return if (totalSteps <= 0) {
        TEXT_NO_STEPS
    } else {
        "$TEXT_STEP_PREFIX${currentIndex + 1}$TEXT_STEP_OF$totalSteps"
    }
}

internal fun formatPlayPauseLabel(
    playbackState: PlaybackState,
    remainingCountdown: Int
): String {
    return when {
        !isPlaybackPlaying(playbackState) -> TEXT_PLAY
        remainingCountdown > 0 -> "$TEXT_PAUSE (${remainingCountdown}s)"
        else -> TEXT_PAUSE
    }
}

internal fun formatDelayPresetLabel(seconds: Int): String {
    return "${seconds}s"
}

internal fun formatPlayerStepKey(presetId: String, index: Int, stepName: String): String {
    return "${presetId}_${index}_${stepName}"
}

internal fun formatStepDetail(step: FlowStep): String {
    return "${step.type} • ${step.target.substringAfterLast('.')}"
}

internal fun normalizeScenarioBadgeText(scenarioId: String?): String? {
    return scenarioId?.takeIf { it.isNotBlank() }?.let { "scenario: $it" }
}

internal fun formatStateToggleBadge(key: String, enabled: Boolean): String {
    return "$key=$enabled"
}

internal fun formatEmptyPresetsMessage(searchQuery: String): String {
    return "No presets found matching '$searchQuery'"
}

internal fun formatPresetItemKey(index: Int, presetId: String): String {
    return "${index}_${presetId}"
}

internal fun buildStablePresetKeys(presets: List<FlowDefinition>): List<String> {
    val seenCounts = HashMap<String, Int>(presets.size)
    return presets.map { preset ->
        val count = (seenCounts[preset.id] ?: 0) + 1
        seenCounts[preset.id] = count
        if (count == 1) preset.id else "${preset.id}#$count"
    }
}

internal fun formatToggleActionLabel(isEnabled: Boolean): String {
    return if (isEnabled) TEXT_DISABLE else TEXT_ENABLE
}

internal fun formatAuditStatusText(violationsCount: Int): String {
    return when {
        !hasAuditViolations(violationsCount) -> TEXT_PASS
        violationsCount == 1 -> "1 Violation"
        else -> "$violationsCount Violations"
    }
}

internal fun formatAuditSummaryTitle(activityName: String): String {
    return "$TEXT_AUDIT_SUMMARY_PREFIX$activityName"
}

internal fun formatAuditMetricsSummary(uiState: FlowDebuggerDrawerState.AuditSummaryUiState): String {
    return "Views: ${uiState.totalViewsInspected} | Interactive: ${uiState.totalInteractiveElements} | Target: ${uiState.targetThresholdDp}dp | Screen: ${uiState.screenWidthDp}x${uiState.screenHeightDp}dp"
}

internal fun formatFailingElementTitle(element: FlowDebuggerDrawerState.FailingElementUiState): String {
    return "${element.elementId} (${element.className})"
}

internal fun formatFailingElementDetails(element: FlowDebuggerDrawerState.FailingElementUiState): String {
    return "${element.widthDp}x${element.heightDp}dp (deficit: W=${element.widthDeficit}dp, H=${element.heightDeficit}dp)"
}

internal fun drawerSelectionFontWeight(isSelected: Boolean): FontWeight {
    return if (isSelected) FontWeight.Bold else FontWeight.Normal
}

internal fun drawerSelectionTextColor(isSelected: Boolean): Color {
    return if (isSelected) FlowDebuggerDrawerState.BrandBlue else FlowDebuggerDrawerState.DarkText
}

internal fun drawerSelectionBorderColor(isSelected: Boolean): Color {
    return if (isSelected) FlowDebuggerDrawerState.BrandBlue else FlowDebuggerDrawerState.BorderColor
}

internal fun activeRedOrBlueColor(isActive: Boolean): Color {
    return if (isActive) FlowDebuggerDrawerState.BrandRed else FlowDebuggerDrawerState.BrandBlue
}

internal fun delayChipBackgroundColor(isSelected: Boolean): Color {
    return if (isSelected) FlowDebuggerDrawerState.BrandBlue else Color.White
}

internal fun delayChipTextColor(isSelected: Boolean): Color {
    return if (isSelected) Color.White else FlowDebuggerDrawerState.DarkText
}

internal fun playerStepRowBackgroundColor(isCurrent: Boolean): Color {
    return if (isCurrent) FlowDebuggerDrawerState.BrandBlue.copy(alpha = 0.1f) else Color.Transparent
}

internal fun playerStepDotColor(isCurrent: Boolean): Color {
    return if (isCurrent) FlowDebuggerDrawerState.BrandBlue else FlowDebuggerDrawerState.BorderColor
}

internal fun stateToggleBadgeTintColor(enabled: Boolean): Color {
    return if (enabled) FlowDebuggerDrawerState.BrandGreen else FlowDebuggerDrawerState.SubtitleText
}

internal fun presetCardBorderWidth(isSelected: Boolean): Dp {
    return if (isSelected) 1.5.dp else 1.dp
}

internal fun presetCardBackgroundColor(isSelected: Boolean): Color {
    return if (isSelected) FlowDebuggerDrawerState.BrandBlue.copy(alpha = 0.05f) else Color.White
}

internal fun auditStatusColor(hasViolations: Boolean): Color {
    return if (hasViolations) FlowDebuggerDrawerState.BrandRed else FlowDebuggerDrawerState.BrandGreen
}
