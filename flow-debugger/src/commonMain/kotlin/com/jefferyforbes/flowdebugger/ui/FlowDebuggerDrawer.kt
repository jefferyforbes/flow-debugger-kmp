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
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Card
import androidx.compose.material.Divider
import androidx.compose.material.ScrollableTabRow
import androidx.compose.material.Tab
import androidx.compose.material.TabRowDefaults
import androidx.compose.material.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material.Text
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.controller.JourneyRecorderController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BorderColor
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BrandBlue
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BrandRed
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DarkText
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DebuggerTab
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DrawerActions
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DrawerInspectorState
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DrawerPlayerState
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.ScrimColor

internal const val TAG_DEBUGGER_PULL_TAB = "flow_debugger_pull_tab"
internal const val TAG_DEBUGGER_SCRIM = "flow_debugger_scrim"
internal const val TAG_DEBUGGER_DRAWER = "flow_debugger_drawer"
internal const val TAG_AUDIT_SUMMARY_CARD = "flow_debugger_audit_summary"

private const val TEXT_APP_TITLE = "Flow Debugger"
private const val TEXT_CLOSE = "Close"
private const val TEXT_CLOSE_SCRIM = "Close Flow Debugger"
private const val TEXT_DEBUG = "DEBUG"
private const val TEXT_ERROR_TITLE = "Flow Execution Error"
private const val TEXT_DISMISS = "Dismiss"

/**
 * Root Compose Multiplatform overlay containing the edge pull-tab, dismissible backdrop scrim,
 * and slide-out Flow Debugger control drawer.
 */
@Composable
fun FlowDebuggerOverlay(modifier: Modifier = Modifier) {
    val isOpen by FlowDebuggerController.isOpen.collectAsStateWithLifecycle()
    val isPullTabSuppressed by FlowDebuggerController.isPullTabSuppressed.collectAsStateWithLifecycle()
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
    val minTouchTargetDp by FlowDebuggerController.minTouchTargetDp.collectAsStateWithLifecycle()
    val isInspectPickerEnabled by JourneyRecorderController.isInspectPickerEnabled.collectAsStateWithLifecycle()
    val selectedElement by JourneyRecorderController.selectedElement.collectAsStateWithLifecycle()
    val isRecording by JourneyRecorderController.isRecording.collectAsStateWithLifecycle()
    val recordedSteps by JourneyRecorderController.recordedSteps.collectAsStateWithLifecycle()

    val scrimInteractionSource = remember { MutableInteractionSource() }
    val actions = rememberDrawerActions()

    Box(modifier = modifier.fillMaxSize()) {
        OverlayGeometryHost(
            activeReport = lastAuditReport,
            isTouchEnabled = isTouchEnabled,
            isLayoutBoundsEnabled = isLayoutBoundsEnabled,
            isInspectPickerEnabled = isInspectPickerEnabled,
            isDrawerOpen = isOpen,
            minTouchTargetDp = minTouchTargetDp,
            selectedElement = selectedElement
        )

        if (!isOpen) {
            DebuggerPullTab(
                suppressed = isPullTabSuppressed,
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
                    .semantics { contentDescription = TEXT_CLOSE_SCRIM }
                    .clickable(
                        interactionSource = scrimInteractionSource,
                        indication = null,
                        onClick = actions.onClose
                    )
            )
        }

        AnimatedVisibility(
            visible = isOpen,
            enter = slideInHorizontally(initialOffsetX = { it }),
            exit = slideOutHorizontally(targetOffsetX = { it }),
            modifier = Modifier.align(Alignment.CenterEnd)
        ) {
            val capabilities = remember { PlatformDispatcher.capabilities() }
            val playerState = remember(
                activePreset,
                currentIndex,
                playbackState,
                delaySeconds,
                remainingCountdown,
                isUserDelayOverride
            ) {
                DrawerPlayerState(
                    preset = activePreset,
                    currentIndex = currentIndex,
                    playbackState = playbackState,
                    delaySeconds = delaySeconds,
                    remainingCountdown = remainingCountdown,
                    isUserOverride = isUserDelayOverride
                )
            }
            val inspectorState = remember(
                isTouchEnabled,
                isLayoutBoundsEnabled,
                lastAuditReport,
                minTouchTargetDp,
                capabilities,
                isInspectPickerEnabled,
                selectedElement,
                isRecording,
                recordedSteps
            ) {
                DrawerInspectorState(
                    isTouchEnabled = isTouchEnabled,
                    isLayoutBoundsEnabled = isLayoutBoundsEnabled,
                    lastAuditReport = lastAuditReport,
                    minTouchTargetDp = minTouchTargetDp,
                    capabilities = capabilities,
                    isInspectPickerEnabled = isInspectPickerEnabled,
                    selectedElement = selectedElement,
                    isRecording = isRecording,
                    recordedSteps = recordedSteps
                )
            }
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
private fun OverlayGeometryHost(
    activeReport: LayoutAuditReport?,
    isTouchEnabled: Boolean,
    isLayoutBoundsEnabled: Boolean,
    isInspectPickerEnabled: Boolean,
    isDrawerOpen: Boolean,
    minTouchTargetDp: Int,
    selectedElement: JourneyRecorderController.SelectedInspectionItem?
) {
    if (!PlatformOverlaySupport.rendersComposeGeometryOverlay || activeReport == null) return
    if (!isTouchEnabled && !isLayoutBoundsEnabled && !isInspectPickerEnabled) return
    FlowDebuggerGeometryOverlay(
        report = activeReport,
        showLayoutBounds = isLayoutBoundsEnabled || isInspectPickerEnabled,
        showTouchTargets = isTouchEnabled,
        minTouchTargetDp = minTouchTargetDp,
        selectedBoundsDp = selectedElement?.boundsDp,
        inspectModeEnabled = isInspectPickerEnabled && !isDrawerOpen,
        onInspectTap = { xDp, yDp ->
            val hit = GeometryHitResolver.findElementAtDp(activeReport, xDp, yDp)
            JourneyRecorderController.selectElement(hit)
            if (hit != null && JourneyRecorderController.isRecording.value) {
                JourneyRecorderController.recordTap(hit.toUiSelector(), hit.elementId)
            }
            JourneyRecorderController.setInspectPickerEnabled(false)
            FlowDebuggerController.open()
        }
    )
}

@Composable
private fun rememberDrawerActions(): DrawerActions = remember {
    DrawerActions(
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
        onAuditLayout = { FlowDebuggerController.auditLayout() },
        onToggleInspectPicker = { toggleInspectPickerMode() },
        onClearSelectedElement = { JourneyRecorderController.selectElement(null) },
        onToggleRecording = { JourneyRecorderController.toggleRecording() },
        onRecordTap = { selector, label -> JourneyRecorderController.recordTap(selector, label) },
        onLoadRecordedIntoPlayer = { JourneyRecorderController.loadRecordedIntoController() },
        onClearRecordedSteps = { JourneyRecorderController.clearRecordedSteps() }
    )
}

private fun toggleInspectPickerMode() {
    val enabling = !JourneyRecorderController.isInspectPickerEnabled.value
    if (enabling && FlowDebuggerController.lastAuditReport.value == null) {
        FlowDebuggerController.auditLayout()
    }
    if (enabling && !FlowDebuggerController.isLayoutBoundsEnabled.value && !FlowDebuggerController.isTouchTargetOverlayEnabled.value) {
        FlowDebuggerController.setLayoutBoundsEnabled(true)
    }
    JourneyRecorderController.setInspectPickerEnabled(enabling)
    if (enabling) FlowDebuggerController.close()
}

@Composable
private fun DebuggerPullTab(
    suppressed: Boolean,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .pullTabSuppressed(suppressed)
            .defaultMinSize(minWidth = 48.dp, minHeight = 72.dp)
            .background(color = BrandBlue, shape = RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp))
            .testTag(TAG_DEBUGGER_PULL_TAB)
            .clickable(enabled = !suppressed, onClick = onOpen)
            .padding(vertical = 12.dp, horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text = TEXT_DEBUG, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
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
            DrawerTabBar(
                selectedTabIndex = activeTab.ordinal,
                onSelectTabIndex = { activeTab = DebuggerTab.entries[it] }
            )
            Divider(color = BorderColor)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .windowInsetsPadding(
                        WindowInsets.navigationBars
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Bottom + WindowInsetsSides.End)
                    )
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (shouldShowErrorBanner(lastError) && lastError != null) {
                        ErrorBannerCard(errorMessage = lastError, onDismiss = actions.onClearError)
                    }

                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        when (activeTab) {
                            DebuggerTab.PLAYER -> PlayerTabContent(state = playerState, actions = actions)
                            DebuggerTab.PRESETS -> PresetsTabContent(
                                allPresets = allPresets,
                                activePresetId = playerState.preset.id,
                                onSelectPreset = actions.onSelectPreset
                            )
                            DebuggerTab.INSPECTOR -> InspectorTabContent(state = inspectorState, actions = actions)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerHeader(activeScreen: String, onClose: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(BrandBlue)
            .windowInsetsPadding(
                WindowInsets.statusBars
                    .union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Top + WindowInsetsSides.End)
                    .union(WindowInsets.navigationBars.only(WindowInsetsSides.End))
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = TEXT_APP_TITLE, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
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
            Text(text = TEXT_CLOSE, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun DrawerTabBar(selectedTabIndex: Int, onSelectTabIndex: (Int) -> Unit) {
    ScrollableTabRow(
        selectedTabIndex = selectedTabIndex,
        backgroundColor = Color.White,
        contentColor = BrandBlue,
        edgePadding = 12.dp,
        indicator = { tabPositions ->
            if (selectedTabIndex in tabPositions.indices) {
                TabRowDefaults.Indicator(
                    modifier = Modifier.tabIndicatorOffset(tabPositions[selectedTabIndex]),
                    color = BrandBlue
                )
            }
        }
    ) {
        DebuggerTab.entries.forEachIndexed { index, tab ->
            val isSelected = selectedTabIndex == index
            Tab(
                selected = isSelected,
                onClick = { onSelectTabIndex(index) },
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
private fun ErrorBannerCard(errorMessage: String, onDismiss: () -> Unit) {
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
                .border(width = 1.dp, color = BrandRed.copy(alpha = 0.3f), shape = RoundedCornerShape(8.dp))
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = TEXT_ERROR_TITLE, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = BrandRed)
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
                Text(text = TEXT_DISMISS, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = BrandBlue)
            }
        }
    }
}
