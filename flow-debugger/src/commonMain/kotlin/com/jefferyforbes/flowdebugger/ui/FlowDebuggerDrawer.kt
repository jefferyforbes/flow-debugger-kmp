package com.jefferyforbes.flowdebugger.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.material.ScrollableTabRow
import androidx.compose.material.Tab
import androidx.compose.material.TabRowDefaults
import androidx.compose.material.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material.Text
import androidx.compose.material.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BorderColor
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BrandBlue
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BrandGreen
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BrandRed
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DELAY_PRESET_SECONDS
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DarkText
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DebuggerTab
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DrawerActions
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DrawerInspectorState
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DrawerPlayerState
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.FailingElementUiState
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.GrayBg
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.ScrimColor
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.SubtitleText

internal const val TAG_DEBUGGER_PULL_TAB = "flow_debugger_pull_tab"
internal const val TAG_DEBUGGER_SCRIM = "flow_debugger_scrim"
internal const val TAG_DEBUGGER_DRAWER = "flow_debugger_drawer"
internal const val TAG_AUDIT_SUMMARY_CARD = "flow_debugger_audit_summary"

private const val TEXT_APP_TITLE = "Flow Debugger"
private const val TEXT_CLOSE = "Close"
private const val TEXT_DEBUG = "DEBUG"
private const val TEXT_ERROR_TITLE = "Flow Execution Error"
private const val TEXT_DISMISS = "Dismiss"
private const val TEXT_PREV = "Prev"
private const val TEXT_STOP = "Stop"
private const val TEXT_NEXT = "Next"
private const val TEXT_DELAY = "Delay:"
private const val TEXT_MINUS = "−"
private const val TEXT_PLUS = "+"
private const val TEXT_DEFAULT = "Default"
private const val TEXT_SEARCH_HINT = "Search presets..."
private const val TEXT_AUDIT_SECTION = "Design & Accessibility Audit"
private const val TEXT_TOUCH_TARGETS = "Touch Target Bounds (48dp)"
private const val TEXT_TOUCH_TARGETS_SUBTITLE = "Green: >=48dp | Red: <48dp"
private const val TEXT_LAYOUT_BOUNDS = "Layout Bounds & Spacing"
private const val TEXT_LAYOUT_BOUNDS_SUBTITLE = "Cyan bounds, blue padding, orange spacing"
private const val TEXT_AUDIT_SCREEN_LAYOUT = "Audit Screen Layout"
private const val TEXT_AUDIT_SUBTITLE = "Dumps hierarchy and checks violations"
private const val TEXT_RUN_AUDIT = "Run Audit"

/**
 * Root Compose Multiplatform overlay containing the edge pull-tab, dismissible backdrop scrim,
 * and slide-out Flow Debugger control drawer.
 */
@Composable
fun FlowDebuggerOverlay(modifier: Modifier = Modifier) {
    val isOpen by FlowDebuggerController.isOpen.collectAsStateWithLifecycle()
    val activeScreen by FlowDebuggerController.activeScreenName.collectAsStateWithLifecycle()
    val lastError by FlowDebuggerController.lastError.collectAsStateWithLifecycle()
    val activePreset by FlowDebuggerController.activePreset.collectAsStateWithLifecycle()
    val currentIndex by FlowDebuggerController.currentStepIndex.collectAsStateWithLifecycle()
    val playbackState by FlowDebuggerController.playbackState.collectAsStateWithLifecycle()
    val delaySeconds by FlowDebuggerController.delaySeconds.collectAsStateWithLifecycle()
    val remainingCountdown by FlowDebuggerController.remainingCountdown.collectAsStateWithLifecycle()
    val isUserDelayOverride by FlowDebuggerController.isUserDelayOverride.collectAsStateWithLifecycle()
    val allPresets by FlowDebuggerController.allPresets.collectAsStateWithLifecycle()
    val isTouchEnabled by FlowDebuggerController.isTouchTargetOverlayEnabled.collectAsStateWithLifecycle()
    val isLayoutBoundsEnabled by FlowDebuggerController.isLayoutBoundsEnabled.collectAsStateWithLifecycle()
    val lastAuditReport by FlowDebuggerController.lastAuditReport.collectAsStateWithLifecycle()

    val scrimInteractionSource = remember { MutableInteractionSource() }

    Box(modifier = modifier.fillMaxSize()) {
        if (!isOpen) {
            DebuggerPullTab(
                modifier = Modifier.align(Alignment.CenterEnd),
                onOpen = { FlowDebuggerController.open() }
            )
        }

        AnimatedVisibility(
            visible = isOpen,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(ScrimColor)
                    .testTag(TAG_DEBUGGER_SCRIM)
                    .clickable(
                        interactionSource = scrimInteractionSource,
                        indication = null,
                        onClick = { FlowDebuggerController.close() }
                    )
            )
        }

        AnimatedVisibility(
            visible = isOpen,
            enter = slideInHorizontally(initialOffsetX = { it }),
            exit = slideOutHorizontally(targetOffsetX = { it }),
            modifier = Modifier.align(Alignment.CenterEnd)
        ) {
            val playerState = DrawerPlayerState(
                preset = activePreset,
                currentIndex = currentIndex,
                playbackState = playbackState,
                delaySeconds = delaySeconds,
                remainingCountdown = remainingCountdown,
                isUserOverride = isUserDelayOverride
            )
            val inspectorState = DrawerInspectorState(
                isTouchEnabled = isTouchEnabled,
                isLayoutBoundsEnabled = isLayoutBoundsEnabled,
                lastAuditReport = lastAuditReport
            )
            val actions = DrawerActions(
                onClose = { FlowDebuggerController.close() },
                onClearError = { FlowDebuggerController.clearError() },
                onStepPrevious = { FlowDebuggerController.stepPrevious() },
                onPlay = { FlowDebuggerController.play() },
                onPause = { FlowDebuggerController.pause() },
                onStop = { FlowDebuggerController.stop() },
                onStepNext = { FlowDebuggerController.stepNext() },
                onSetDelaySeconds = { FlowDebuggerController.setDelaySeconds(it) },
                onResetDelay = { FlowDebuggerController.resetDelayToDefault() },
                onJumpToStep = { FlowDebuggerController.jumpToStep(it) },
                onSelectPreset = { FlowDebuggerController.loadPreset(it) },
                onToggleTouchTarget = { FlowDebuggerController.toggleTouchTargetOverlay() },
                onToggleLayoutBounds = { FlowDebuggerController.toggleLayoutBounds() },
                onAuditLayout = { FlowDebuggerController.auditLayout() }
            )
            FlowDebuggerDrawer(
                activeScreen = activeScreen,
                lastError = lastError,
                playerState = playerState,
                inspectorState = inspectorState,
                allPresets = allPresets,
                actions = actions
            )
        }
    }
}

@Composable
private fun DebuggerPullTab(
    onOpen: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 72.dp)
            .background(
                color = BrandBlue,
                shape = RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp)
            )
            .testTag(TAG_DEBUGGER_PULL_TAB)
            .clickable(onClick = onOpen)
            .padding(vertical = 12.dp, horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = TEXT_DEBUG,
            color = Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun FlowDebuggerDrawer(
    activeScreen: String,
    lastError: String?,
    playerState: DrawerPlayerState,
    inspectorState: DrawerInspectorState,
    allPresets: List<FlowDefinition>,
    actions: DrawerActions,
    modifier: Modifier = Modifier
) {
    var activeTab by rememberSaveable { mutableStateOf(DebuggerTab.PLAYER) }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .fillMaxWidth(0.85f)
            .widthIn(max = 360.dp)
            .background(Color.White)
            .border(width = 1.dp, color = BorderColor)
            .testTag(TAG_DEBUGGER_DRAWER)
            .pointerInput(Unit) {
                detectTapGestures { /* Consume taps inside drawer so they don't reach scrim */ }
            }
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            DrawerHeader(activeScreen = activeScreen, onClose = actions.onClose)
            DrawerTabBar(activeTab = activeTab, onSelectTab = { activeTab = it })
            Divider(color = BorderColor)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .windowInsetsPadding(WindowInsets.navigationBars)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (shouldShowErrorBanner(lastError) && lastError != null) {
                        ErrorBannerCard(errorMessage = lastError, onDismiss = actions.onClearError)
                    }

                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        when (activeTab) {
                            DebuggerTab.PLAYER -> PlayerTabContent(
                                state = playerState,
                                actions = actions
                            )
                            DebuggerTab.PRESETS -> PresetsTabContent(
                                allPresets = allPresets,
                                activePresetId = playerState.preset.id,
                                onSelectPreset = actions.onSelectPreset
                            )
                            DebuggerTab.INSPECTOR -> InspectorTabContent(
                                state = inspectorState,
                                actions = actions
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerHeader(
    activeScreen: String,
    onClose: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(BrandBlue)
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = TEXT_APP_TITLE,
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = formatActiveScreenLabel(activeScreen),
                color = Color.White.copy(alpha = 0.85f),
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Box(
            modifier = Modifier
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clickable(onClick = onClose),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = TEXT_CLOSE,
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun DrawerTabBar(
    activeTab: DebuggerTab,
    onSelectTab: (DebuggerTab) -> Unit
) {
    ScrollableTabRow(
        selectedTabIndex = activeTab.ordinal,
        backgroundColor = Color.White,
        contentColor = BrandBlue,
        edgePadding = 12.dp,
        indicator = { tabPositions ->
            if (activeTab.ordinal < tabPositions.size) {
                TabRowDefaults.Indicator(
                    modifier = Modifier.tabIndicatorOffset(tabPositions[activeTab.ordinal]),
                    color = BrandBlue
                )
            }
        }
    ) {
        DebuggerTab.entries.forEach { tab ->
            val isSelected = activeTab == tab
            Tab(
                selected = isSelected,
                onClick = { onSelectTab(tab) },
                modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                text = {
                    Text(
                        text = tab.label,
                        fontSize = 13.sp,
                        fontWeight = drawerSelectionFontWeight(isSelected),
                        color = drawerSelectionTextColor(isSelected)
                    )
                }
            )
        }
    }
}

@Composable
private fun ErrorBannerCard(
    errorMessage: String,
    onDismiss: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .testTag("flow_debugger_error_banner"),
        backgroundColor = BrandRed.copy(alpha = 0.08f),
        shape = RoundedCornerShape(8.dp),
        elevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .border(
                    width = 1.dp,
                    color = BrandRed.copy(alpha = 0.4f),
                    shape = RoundedCornerShape(8.dp)
                )
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = TEXT_ERROR_TITLE,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = BrandRed
                )
                Text(
                    text = errorMessage,
                    fontSize = 10.sp,
                    color = DarkText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = TEXT_DISMISS,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = BrandBlue
                )
            }
        }
    }
}

@Composable
private fun PlayerTabContent(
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
            Text(
                text = presetName,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = DarkText
            )
            Spacer(modifier = Modifier.height(2.dp))
            val stepProgressText = formatStepProgress(currentIndex = currentIndex, totalSteps = totalSteps)
            Text(
                text = stepProgressText,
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
            modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp),
            colors = ButtonDefaults.buttonColors(backgroundColor = BrandBlue)
        ) {
            Text(TEXT_PREV, color = Color.White, fontSize = 11.sp)
        }

        Button(
            onClick = { if (isPlaying) onPause() else onPlay() },
            modifier = Modifier.weight(1.3f).defaultMinSize(minHeight = 48.dp),
            colors = ButtonDefaults.buttonColors(
                backgroundColor = activeRedOrBlueColor(isPlaying)
            )
        ) {
            Text(text = playPauseLabel, color = Color.White, fontSize = 11.sp)
        }

        Button(
            onClick = onStop,
            modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp),
            colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF64748B))
        ) {
            Text(TEXT_STOP, color = Color.White, fontSize = 11.sp)
        }

        Button(
            onClick = onStepNext,
            modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp),
            colors = ButtonDefaults.buttonColors(backgroundColor = BrandBlue)
        ) {
            Text(TEXT_NEXT, color = Color.White, fontSize = 11.sp)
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
        DelayStepChip(label = TEXT_MINUS, onClick = { onSetDelaySeconds(stepDelaySeconds(delaySeconds, -1)) })
        DelayStepChip(label = TEXT_PLUS, onClick = { onSetDelaySeconds(stepDelaySeconds(delaySeconds, 1)) })
        DelayPresetChip(
            label = TEXT_DEFAULT,
            isSelected = !isUserOverride,
            onClick = onResetDelay
        )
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
private fun DelayStepChip(
    label: String,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .background(color = Color.White, shape = RoundedCornerShape(4.dp))
            .border(width = 1.dp, color = BorderColor, shape = RoundedCornerShape(4.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 15.sp,
            color = DarkText,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun DelayPresetChip(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .background(
                color = delayChipBackgroundColor(isSelected),
                shape = RoundedCornerShape(4.dp)
            )
            .border(
                width = 1.dp,
                color = drawerSelectionBorderColor(isSelected),
                shape = RoundedCornerShape(4.dp)
            )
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
            .background(
                color = playerStepRowBackgroundColor(isCurrent),
                shape = RoundedCornerShape(6.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(
                    color = playerStepDotColor(isCurrent),
                    shape = CircleShape
                )
        )
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                fontSize = 13.sp,
                fontWeight = drawerSelectionFontWeight(isCurrent),
                color = drawerSelectionTextColor(isCurrent)
            )
            Text(
                text = stepDetail,
                fontSize = 10.sp,
                color = SubtitleText
            )
            StepMetadataBadges(scenarioId = scenarioId, stateToggles = stateToggles)
        }
    }
}

@Composable
private fun StepMetadataBadges(
    scenarioId: String?,
    stateToggles: Map<String, Boolean>
) {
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
            val tint = stateToggleBadgeTintColor(enabled)
            MetadataBadgePill(text = formatStateToggleBadge(key, enabled), tintColor = tint)
        }
    }
}

@Composable
private fun MetadataBadgePill(
    text: String,
    tintColor: Color
) {
    Box(
        modifier = Modifier
            .background(color = tintColor.copy(alpha = 0.12f), shape = RoundedCornerShape(4.dp))
            .border(width = 1.dp, color = tintColor.copy(alpha = 0.35f), shape = RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 2.dp)
    ) {
        Text(
            text = text,
            fontSize = 9.sp,
            fontWeight = FontWeight.Medium,
            color = tintColor
        )
    }
}

@Composable
private fun PresetsTabContent(
    allPresets: List<FlowDefinition>,
    activePresetId: String,
    onSelectPreset: (FlowDefinition) -> Unit
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }

    val filteredPresets = remember(allPresets, searchQuery) {
        filterPresetsByQuery(allPresets, searchQuery)
    }

    LazyColumn(
        modifier = Modifier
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
            key = { index, preset -> formatPresetItemKey(index, preset.id) }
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
private fun PresetSearchField(
    searchQuery: String,
    onQueryChange: (String) -> Unit
) {
    OutlinedTextField(
        value = searchQuery,
        onValueChange = onQueryChange,
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .testTag("flow_debugger_presets_search"),
        placeholder = {
            Text(
                text = TEXT_SEARCH_HINT,
                fontSize = 12.sp,
                color = SubtitleText
            )
        },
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
                Text(
                    text = description,
                    fontSize = 11.sp,
                    color = SubtitleText
                )
            }
        }
    }
}

@Composable
private fun InspectorTabContent(
    state: DrawerInspectorState,
    actions: DrawerActions,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = TEXT_AUDIT_SECTION,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            color = DarkText
        )

        InspectorToggleCard(
            title = TEXT_TOUCH_TARGETS,
            subtitle = TEXT_TOUCH_TARGETS_SUBTITLE,
            buttonLabel = formatToggleActionLabel(state.isTouchEnabled),
            buttonColor = activeRedOrBlueColor(state.isTouchEnabled),
            onClick = actions.onToggleTouchTarget
        )

        InspectorToggleCard(
            title = TEXT_LAYOUT_BOUNDS,
            subtitle = TEXT_LAYOUT_BOUNDS_SUBTITLE,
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

        if (state.lastAuditReport != null) {
            AuditSummaryReportCard(report = state.lastAuditReport)
        }
    }
}

@Composable
private fun InspectorToggleCard(
    title: String,
    subtitle: String,
    buttonLabel: String,
    buttonColor: Color,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        backgroundColor = GrayBg,
        elevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = DarkText
                )
                Text(
                    text = subtitle,
                    fontSize = 11.sp,
                    color = SubtitleText
                )
            }

            Button(
                onClick = onClick,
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
            .border(
                width = 1.dp,
                color = statusColor.copy(alpha = 0.4f),
                shape = RoundedCornerShape(8.dp)
            )
            .testTag(TAG_AUDIT_SUMMARY_CARD),
        backgroundColor = statusColor.copy(alpha = 0.06f),
        elevation = 0.dp
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = formatAuditSummaryTitle(uiState.activityName),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = DarkText
                )
                Box(
                    modifier = Modifier
                        .background(color = statusColor, shape = RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = statusText,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            }

            Text(
                text = formatAuditMetricsSummary(uiState),
                fontSize = 11.sp,
                color = SubtitleText
            )

            if (uiState.failingElements.isNotEmpty()) {
                Divider(color = BorderColor)
                uiState.failingElements.forEach { element ->
                    FailingElementRow(element = element)
                }
            }
        }
    }
}

@Composable
private fun FailingElementRow(element: FailingElementUiState) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = formatFailingElementTitle(element),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = BrandRed
        )
        Text(
            text = formatFailingElementDetails(element),
            fontSize = 10.sp,
            color = DarkText
        )
    }
}

