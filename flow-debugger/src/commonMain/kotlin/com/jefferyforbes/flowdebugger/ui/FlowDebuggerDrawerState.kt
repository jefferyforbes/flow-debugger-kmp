package com.jefferyforbes.flowdebugger.ui

import androidx.compose.runtime.Immutable
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlaybackState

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
    val DELAY_PRESET_SECONDS = listOf(1, 2, 3, 5, 10)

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
        val lastAuditReport: LayoutAuditReport?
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
        val failingElements: List<FailingElementUiState>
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
        val onAuditLayout: () -> Unit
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
        }
    )
}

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
