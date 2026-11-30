package com.jefferyforbes.flowdebugger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Card
import androidx.compose.material.Divider
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.material.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jefferyforbes.flowdebugger.controller.JourneyRecorderController
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BorderColor
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BrandBlue
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BrandRed
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DELAY_PRESET_SECONDS
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DarkText
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DrawerActions
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DrawerInspectorState
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DrawerPlayerState
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.FailingElementUiState
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.GrayBg
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.SubtitleText

private const val TEXT_PREV = "Prev"
private const val TEXT_STOP = "Stop"
private const val TEXT_NEXT = "Next"
private const val TEXT_DELAY = "Delay:"
private const val TEXT_MINUS = "−"
private const val TEXT_PLUS = "+"
private const val TEXT_DEFAULT = "Default"
private const val TEXT_SEARCH_HINT = "Search presets..."
private const val TEXT_AUDIT_SECTION = "Design & Accessibility Audit"
private const val TEXT_LAYOUT_BOUNDS = "Layout Bounds & Spacing"
private const val TEXT_LAYOUT_BOUNDS_SUBTITLE = "Cyan bounds, blue padding, orange spacing"
private const val TEXT_AUDIT_SCREEN_LAYOUT = "Audit Screen Layout"
private const val TEXT_AUDIT_SUBTITLE = "Dumps hierarchy and checks violations"
private const val TEXT_RUN_AUDIT = "Run Audit"

@Composable
internal fun PlayerTabContent(
    state: DrawerPlayerState,
    actions: DrawerActions,
    modifier: Modifier = Modifier
) {
    val preset = state.preset
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            PresetProgressCard(presetName = preset.name, currentIndex = state.currentIndex, totalSteps = preset.steps.size)
        }
        item {
            TransportControlsRow(
                playbackState = state.playbackState,
                remainingCountdown = state.remainingCountdown,
                onStepPrevious = actions.onStepPrevious,
                onPlay = actions.onPlay,
                onPause = actions.onPause,
                onStop = actions.onStop,
                onStepNext = actions.onStepNext
            )
        }
        item {
            DelaySelectorRow(
                delaySeconds = state.delaySeconds,
                isUserOverride = state.isUserOverride,
                onSetDelaySeconds = actions.onSetDelaySeconds,
                onResetDelay = actions.onResetDelay
            )
        }
        itemsIndexed(
            items = preset.steps,
            key = { index, step -> formatPlayerStepKey(preset.id, index, step.name) }
        ) { index, step ->
            PlayerStepRow(
                name = step.name,
                stepDetail = formatStepDetail(step),
                scenarioId = step.scenarioId,
                stateToggles = step.stateToggles,
                isCurrent = index == state.currentIndex,
                onClick = { actions.onJumpToStep(index) }
            )
        }
    }
}

@Composable
private fun PresetProgressCard(
    presetName: String,
    currentIndex: Int,
    totalSteps: Int
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        backgroundColor = GrayBg,
        elevation = 0.dp
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(text = presetName, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = DarkText)
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = formatStepProgress(currentIndex = currentIndex, totalSteps = totalSteps),
                fontSize = 12.sp,
                color = SubtitleText
            )
        }
    }
}

@Composable
private fun TransportControlsRow(
    playbackState: PlaybackState,
    remainingCountdown: Int,
    onStepPrevious: () -> Unit,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onStop: () -> Unit,
    onStepNext: () -> Unit
) {
    val isPlaying = isPlaybackPlaying(playbackState)
    val playPauseLabel = formatPlayPauseLabel(
        playbackState = playbackState,
        remainingCountdown = remainingCountdown
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Button(
            onClick = onStepPrevious,
            modifier = Modifier.weight(1f).widthIn(min = 48.dp).defaultMinSize(minHeight = 48.dp),
            colors = ButtonDefaults.buttonColors(backgroundColor = BrandBlue)
        ) {
            Text(TEXT_PREV, color = Color.White, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Button(
            onClick = { if (isPlaying) onPause() else onPlay() },
            modifier = Modifier.weight(1.3f).widthIn(min = 48.dp).defaultMinSize(minHeight = 48.dp),
            colors = ButtonDefaults.buttonColors(backgroundColor = activeRedOrBlueColor(isPlaying))
        ) {
            Text(text = playPauseLabel, color = Color.White, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Button(
            onClick = onStop,
            modifier = Modifier.weight(1f).widthIn(min = 48.dp).defaultMinSize(minHeight = 48.dp),
            colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF64748B))
        ) {
            Text(TEXT_STOP, color = Color.White, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Button(
            onClick = onStepNext,
            modifier = Modifier.weight(1f).widthIn(min = 48.dp).defaultMinSize(minHeight = 48.dp),
            colors = ButtonDefaults.buttonColors(backgroundColor = BrandBlue)
        ) {
            Text(TEXT_NEXT, color = Color.White, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun DelaySelectorRow(
    delaySeconds: Int,
    isUserOverride: Boolean,
    onSetDelaySeconds: (Int) -> Unit,
    onResetDelay: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = TEXT_DELAY, fontSize = 11.sp, color = DarkText)
        DelayStepChip(
            label = TEXT_MINUS,
            a11yLabel = "Decrease delay seconds",
            onClick = { onSetDelaySeconds(stepDelaySeconds(delaySeconds, -1)) }
        )
        DelayStepChip(
            label = TEXT_PLUS,
            a11yLabel = "Increase delay seconds",
            onClick = { onSetDelaySeconds(stepDelaySeconds(delaySeconds, 1)) }
        )
        DelayPresetChip(label = TEXT_DEFAULT, isSelected = !isUserOverride, onClick = onResetDelay)
        DELAY_PRESET_SECONDS.forEach { sec ->
            DelayPresetChip(
                label = formatDelayPresetLabel(sec),
                isSelected = isDelayPresetSelected(sec, delaySeconds, isUserOverride),
                onClick = { onSetDelaySeconds(sec) }
            )
        }
    }
}

@Composable
private fun DelayStepChip(label: String, a11yLabel: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .background(color = Color.White, shape = RoundedCornerShape(4.dp))
            .border(width = 1.dp, color = BorderColor, shape = RoundedCornerShape(4.dp))
            .semantics { contentDescription = a11yLabel }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(text = label, fontSize = 15.sp, color = DarkText, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun DelayPresetChip(label: String, isSelected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .background(color = delayChipBackgroundColor(isSelected), shape = RoundedCornerShape(4.dp))
            .border(width = 1.dp, color = drawerSelectionBorderColor(isSelected), shape = RoundedCornerShape(4.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            color = delayChipTextColor(isSelected),
            fontWeight = drawerSelectionFontWeight(isSelected)
        )
    }
}

@Composable
private fun PlayerStepRow(
    name: String,
    stepDetail: String,
    scenarioId: String?,
    stateToggles: Map<String, Boolean>,
    isCurrent: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .background(color = playerStepRowBackgroundColor(isCurrent), shape = RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        StepIndicatorDot(isCurrent = isCurrent)
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                fontSize = 13.sp,
                fontWeight = drawerSelectionFontWeight(isCurrent),
                color = drawerSelectionTextColor(isCurrent)
            )
            Text(text = stepDetail, fontSize = 10.sp, color = SubtitleText)
            StepMetadataBadges(scenarioId = scenarioId, stateToggles = stateToggles)
        }
    }
}

@Composable
private fun StepIndicatorDot(isCurrent: Boolean) {
    Box(
        modifier = Modifier
            .size(8.dp)
            .background(color = playerStepDotColor(isCurrent), shape = CircleShape)
    )
}

@Composable
private fun StepMetadataBadges(scenarioId: String?, stateToggles: Map<String, Boolean>) {
    if (!shouldShowStepMetadata(scenarioId, stateToggles)) return

    val scenarioBadge = normalizeScenarioBadgeText(scenarioId)
    Spacer(modifier = Modifier.height(4.dp))
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (scenarioBadge != null) {
            MetadataBadgePill(text = scenarioBadge, tintColor = BrandBlue)
        }
        stateToggles.forEach { (key, enabled) ->
            MetadataBadgePill(text = formatStateToggleBadge(key, enabled), tintColor = stateToggleBadgeTintColor(enabled))
        }
    }
}

@Composable
private fun MetadataBadgePill(text: String, tintColor: Color) {
    Box(
        modifier = Modifier
            .background(color = tintColor.copy(alpha = 0.12f), shape = RoundedCornerShape(4.dp))
            .border(width = 1.dp, color = tintColor.copy(alpha = 0.35f), shape = RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 2.dp)
    ) {
        Text(text = text, fontSize = 9.sp, fontWeight = FontWeight.Medium, color = tintColor)
    }
}

@Composable
internal fun PresetsTabContent(
    allPresets: List<FlowDefinition>,
    activePresetId: String,
    onSelectPreset: (FlowDefinition) -> Unit,
    modifier: Modifier = Modifier
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val filteredPresets = remember(allPresets, searchQuery) {
        filterPresetsByQuery(allPresets, searchQuery)
    }
    val stableKeys = remember(filteredPresets) {
        buildStablePresetKeys(filteredPresets)
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            PresetSearchField(searchQuery = searchQuery, onQueryChange = { searchQuery = it })
        }
        if (filteredPresets.isEmpty()) {
            item {
                Text(
                    text = formatEmptyPresetsMessage(searchQuery),
                    fontSize = 12.sp,
                    color = SubtitleText,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            }
        }
        itemsIndexed(
            items = filteredPresets,
            key = { index, _ -> stableKeys[index] }
        ) { _, preset ->
            PresetItemCard(
                name = preset.name,
                description = preset.description,
                isSelected = preset.id == activePresetId,
                onClick = { onSelectPreset(preset) }
            )
        }
    }
}

@Composable
private fun PresetSearchField(searchQuery: String, onQueryChange: (String) -> Unit) {
    OutlinedTextField(
        value = searchQuery,
        onValueChange = onQueryChange,
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .testTag("flow_debugger_presets_search"),
        placeholder = { Text(text = TEXT_SEARCH_HINT, fontSize = 12.sp, color = SubtitleText) },
        singleLine = true,
        colors = TextFieldDefaults.outlinedTextFieldColors(
            backgroundColor = Color.White,
            focusedBorderColor = BrandBlue,
            unfocusedBorderColor = BorderColor,
            cursorColor = BrandBlue
        )
    )
}

@Composable
private fun PresetItemCard(
    name: String,
    description: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .border(
                width = presetCardBorderWidth(isSelected),
                color = drawerSelectionBorderColor(isSelected),
                shape = RoundedCornerShape(8.dp)
            )
            .clickable(onClick = onClick),
        backgroundColor = presetCardBackgroundColor(isSelected),
        elevation = 0.dp
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = name,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = drawerSelectionTextColor(isSelected)
            )
            if (description.isNotEmpty()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(text = description, fontSize = 11.sp, color = SubtitleText)
            }
        }
    }
}

@Composable
internal fun InspectorTabContent(
    state: DrawerInspectorState,
    actions: DrawerActions,
    modifier: Modifier = Modifier
) {
    val thresholdDp = state.minTouchTargetDp.coerceAtLeast(1)
    var exportedManifestJson by rememberSaveable { mutableStateOf<String?>(null) }
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text = TEXT_AUDIT_SECTION, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = DarkText)

        val touchSupported = state.capabilities.supportsTouchTargetOverlay
        val boundsSupported = state.capabilities.supportsLayoutBoundsOverlay
        val unavailableNote = "Overlay drawing unavailable on ${state.capabilities.platformName}"
        InspectorToggleCard(
            title = "Touch Target Bounds (${thresholdDp}dp)",
            subtitle = "Green: >=${thresholdDp}dp | Red: <${thresholdDp}dp",
            statusNote = if (touchSupported) null else unavailableNote,
            buttonLabel = formatToggleActionLabel(state.isTouchEnabled),
            buttonColor = activeRedOrBlueColor(state.isTouchEnabled),
            onClick = actions.onToggleTouchTarget
        )
        InspectorToggleCard(
            title = TEXT_LAYOUT_BOUNDS,
            subtitle = TEXT_LAYOUT_BOUNDS_SUBTITLE,
            statusNote = if (boundsSupported) null else unavailableNote,
            buttonLabel = formatToggleActionLabel(state.isLayoutBoundsEnabled),
            buttonColor = activeRedOrBlueColor(state.isLayoutBoundsEnabled),
            onClick = actions.onToggleLayoutBounds
        )
        InspectorToggleCard(
            title = TEXT_AUDIT_SCREEN_LAYOUT,
            subtitle = TEXT_AUDIT_SUBTITLE,
            buttonLabel = TEXT_RUN_AUDIT,
            buttonColor = BrandBlue,
            onClick = actions.onAuditLayout
        )
        Text(
            text = formatInspectorCapabilities(state.capabilities),
            fontSize = 10.sp,
            color = SubtitleText
        )
        if (state.lastAuditReport != null) {
            AuditSummaryReportCard(report = state.lastAuditReport)
        }
        state.selectedElement?.let { selected ->
            InspectorDetailCard(
                item = selected,
                onRecordTap = actions.onRecordTap,
                onClearSelection = actions.onClearSelectedElement
            )
        }
        InspectorToggleCard(
            title = "Tap-to-Inspect Picker",
            subtitle = "Tap overlay bounds to inspect semantics & selector",
            buttonLabel = if (state.isInspectPickerEnabled) "Picking" else "Pick",
            buttonColor = activeRedOrBlueColor(state.isInspectPickerEnabled),
            onClick = actions.onToggleInspectPicker
        )
        JourneyRecorderCard(
            isRecording = state.isRecording,
            recordedSteps = state.recordedSteps,
            exportedManifestJson = exportedManifestJson,
            onToggleRecording = actions.onToggleRecording,
            onExportJson = { exportedManifestJson = JourneyRecorderController.exportManifestJson() },
            onLoadIntoPlayer = actions.onLoadRecordedIntoPlayer,
            onClearSteps = {
                exportedManifestJson = null
                actions.onClearRecordedSteps()
            }
        )
    }
}

@Composable
private fun InspectorToggleCard(
    title: String,
    subtitle: String,
    buttonLabel: String,
    buttonColor: Color,
    statusNote: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth(), backgroundColor = GrayBg, elevation = 0.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DarkText)
                Text(text = subtitle, fontSize = 11.sp, color = SubtitleText)
                if (statusNote != null) {
                    Text(text = statusNote, fontSize = 10.sp, color = SubtitleText)
                }
            }
            Button(
                onClick = onClick,
                enabled = enabled,
                modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                colors = ButtonDefaults.buttonColors(backgroundColor = buttonColor)
            ) {
                Text(text = buttonLabel, color = Color.White, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun AuditSummaryReportCard(report: LayoutAuditReport) {
    val uiState = remember(report) { report.toUiState() }
    val hasViolations = hasAuditViolations(uiState.violationsCount)
    val statusColor = auditStatusColor(hasViolations)
    val statusText = formatAuditStatusText(uiState.violationsCount)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .border(width = 1.dp, color = statusColor.copy(alpha = 0.4f), shape = RoundedCornerShape(8.dp))
            .testTag(TAG_AUDIT_SUMMARY_CARD),
        backgroundColor = statusColor.copy(alpha = 0.06f),
        elevation = 0.dp
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = formatAuditSummaryTitle(uiState.activityName),
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = DarkText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Box(
                    modifier = Modifier
                        .background(color = statusColor, shape = RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(text = statusText, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }
            }
            Text(text = formatAuditMetricsSummary(uiState), fontSize = 11.sp, color = SubtitleText)
            Text(text = formatAuditDefectsSummary(uiState), fontSize = 10.sp, color = SubtitleText)
            AuditDefectsSection(defects = uiState.defects)
            if (uiState.failingElements.isNotEmpty()) {
                Divider(color = BorderColor)
                val maxInlineViolations = 25
                val visibleViolations = uiState.failingElements.take(maxInlineViolations)
                visibleViolations.forEachIndexed { idx, element ->
                    key(element.elementId, element.className, idx) {
                        FailingElementRow(
                            title = formatFailingElementTitle(element),
                            details = formatFailingElementDetails(element)
                        )
                    }
                }
                val hiddenCount = uiState.failingElements.size - visibleViolations.size
                if (hiddenCount > 0) {
                    Text(
                        text = "+$hiddenCount more violations (see JSON audit report)",
                        fontSize = 10.sp,
                        color = SubtitleText
                    )
                }
            }
        }
    }
}

@Composable
private fun AuditDefectsSection(defects: List<FlowDebuggerDrawerState.DefectItemUiState>) {
    if (defects.isEmpty()) return
    Divider(color = BorderColor)
    val visibleDefects = defects.take(15)
    visibleDefects.forEachIndexed { idx, defect ->
        key(defect.typeLabel, defect.elementId, idx) {
            Column(modifier = Modifier.fillMaxWidth()) {
                val formattedType = defect.typeLabel.replace('_', ' ')
                Text(
                    text = "[${defect.severityName}] $formattedType: ${defect.elementId}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = BrandRed
                )
                Text(text = defect.message, fontSize = 10.sp, color = DarkText)
                if (!defect.relatedElementId.isNullOrBlank()) {
                    Text(text = "Related: ${defect.relatedElementId}", fontSize = 10.sp, color = SubtitleText)
                }
                if (!defect.remediation.isNullOrBlank()) {
                    Text(text = "Fix: ${defect.remediation}", fontSize = 10.sp, color = SubtitleText)
                }
            }
        }
    }
    val extraCount = defects.size - visibleDefects.size
    if (extraCount > 0) {
        Text(text = "+$extraCount more layout defects (see JSON report)", fontSize = 10.sp, color = SubtitleText)
    }
}

@Composable
private fun FailingElementRow(title: String, details: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = BrandRed
        )
        Text(text = details, fontSize = 10.sp, color = DarkText)
    }
}
