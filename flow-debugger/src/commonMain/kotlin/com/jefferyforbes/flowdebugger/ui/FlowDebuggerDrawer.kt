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

private val BrandBlue = Color(0xFF00539F)
private val BrandRed = Color(0xFFEE1C2E)
private val BrandGreen = Color(0xFF00A859)
private val DarkText = Color(0xFF1E293B)
private val SubtitleText = Color(0xFF64748B)
private val GrayBg = Color(0xFFF8FAFC)
private val BorderColor = Color(0xFFE2E8F0)
private val ScrimColor = Color(0x52000000)

internal const val TAG_DEBUGGER_PULL_TAB = "flow_debugger_pull_tab"
internal const val TAG_DEBUGGER_SCRIM = "flow_debugger_scrim"
internal const val TAG_DEBUGGER_DRAWER = "flow_debugger_drawer"
internal const val TAG_AUDIT_SUMMARY_CARD = "flow_debugger_audit_summary"

private const val TEXT_APP_TITLE = "Flow Debugger"
private const val TEXT_SCREEN_PREFIX = "Screen: "
private const val TEXT_CLOSE = "Close"
private const val TEXT_DEBUG = "DEBUG"
private const val TEXT_ERROR_TITLE = "Flow Execution Error"
private const val TEXT_DISMISS = "Dismiss"
private const val TEXT_NO_STEPS = "No steps loaded"
private const val TEXT_STEP_PREFIX = "Step "
private const val TEXT_STEP_OF = " of "
private const val TEXT_PREV = "Prev"
private const val TEXT_PLAY = "Play"
private const val TEXT_PAUSE = "Pause"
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
private const val TEXT_ENABLE = "Enable"
private const val TEXT_DISABLE = "Disable"
private const val TEXT_PASS = "PASS"
private const val TEXT_VIOLATIONS_SUFFIX = " Violations"
private const val TEXT_AUDIT_SUMMARY_PREFIX = "Audit Summary: "

private enum class DebuggerTab {
    PLAYER,
    PRESETS,
    INSPECTOR
}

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
        // Floating edge pull-tab when closed
        if (!isOpen) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .defaultMinSize(minWidth = 48.dp, minHeight = 72.dp)
                    .background(
                        color = BrandBlue,
                        shape = RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp)
                    )
                    .testTag(TAG_DEBUGGER_PULL_TAB)
                    .clickable { FlowDebuggerController.open() }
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

        // Dismissible scrim backdrop outside the drawer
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

        // Slide-out Drawer
        AnimatedVisibility(
            visible = isOpen,
            enter = slideInHorizontally(initialOffsetX = { it }),
            exit = slideOutHorizontally(targetOffsetX = { it }),
            modifier = Modifier.align(Alignment.CenterEnd)
        ) {
            FlowDebuggerDrawer(
                activeScreen = activeScreen,
                lastError = lastError,
                activePreset = activePreset,
                currentIndex = currentIndex,
                playbackState = playbackState,
                delaySeconds = delaySeconds,
                remainingCountdown = remainingCountdown,
                isUserDelayOverride = isUserDelayOverride,
                allPresets = allPresets,
                isTouchEnabled = isTouchEnabled,
                isLayoutBoundsEnabled = isLayoutBoundsEnabled,
                lastAuditReport = lastAuditReport,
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
        }
    }
}

@Composable
private fun FlowDebuggerDrawer(
    activeScreen: String,
    lastError: String?,
    activePreset: FlowDefinition,
    currentIndex: Int,
    playbackState: PlaybackState,
    delaySeconds: Int,
    remainingCountdown: Int,
    isUserDelayOverride: Boolean,
    allPresets: List<FlowDefinition>,
    isTouchEnabled: Boolean,
    isLayoutBoundsEnabled: Boolean,
    lastAuditReport: LayoutAuditReport?,
    onClose: () -> Unit,
    onClearError: () -> Unit,
    onStepPrevious: () -> Unit,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onStop: () -> Unit,
    onStepNext: () -> Unit,
    onSetDelaySeconds: (Int) -> Unit,
    onResetDelay: () -> Unit,
    onJumpToStep: (Int) -> Unit,
    onSelectPreset: (FlowDefinition) -> Unit,
    onToggleTouchTarget: () -> Unit,
    onToggleLayoutBounds: () -> Unit,
    onAuditLayout: () -> Unit,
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
            // Header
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
                        text = "$TEXT_SCREEN_PREFIX$activeScreen",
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

            // Tabs
            val tabs = listOf(
                DebuggerTab.PLAYER to "Player",
                DebuggerTab.PRESETS to "Presets",
                DebuggerTab.INSPECTOR to "Inspector"
            )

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
                tabs.forEach { (tab, title) ->
                    Tab(
                        selected = activeTab == tab,
                        onClick = { activeTab = tab },
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                        text = {
                            Text(
                                text = title,
                                fontSize = 13.sp,
                                fontWeight = if (activeTab == tab) FontWeight.Bold else FontWeight.Normal,
                                color = if (activeTab == tab) BrandBlue else DarkText
                            )
                        }
                    )
                }
            }

            Divider(color = BorderColor)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .windowInsetsPadding(WindowInsets.navigationBars)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (!lastError.isNullOrBlank()) {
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
                                        text = lastError.orEmpty(),
                                        fontSize = 10.sp,
                                        color = DarkText,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                        .clickable { onClearError() },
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

                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        when (activeTab) {
                            DebuggerTab.PLAYER -> PlayerTabContent(
                                preset = activePreset,
                                currentIndex = currentIndex,
                                playbackState = playbackState,
                                delaySeconds = delaySeconds,
                                remainingCountdown = remainingCountdown,
                                isUserOverride = isUserDelayOverride,
                                onStepPrevious = onStepPrevious,
                                onPlay = onPlay,
                                onPause = onPause,
                                onStop = onStop,
                                onStepNext = onStepNext,
                                onSetDelaySeconds = onSetDelaySeconds,
                                onResetDelay = onResetDelay,
                                onJumpToStep = onJumpToStep
                            )
                            DebuggerTab.PRESETS -> PresetsTabContent(
                                allPresets = allPresets,
                                activePreset = activePreset,
                                onSelectPreset = onSelectPreset
                            )
                            DebuggerTab.INSPECTOR -> InspectorTabContent(
                                isTouchEnabled = isTouchEnabled,
                                isLayoutBoundsEnabled = isLayoutBoundsEnabled,
                                lastAuditReport = lastAuditReport,
                                onToggleTouchTarget = onToggleTouchTarget,
                                onToggleLayoutBounds = onToggleLayoutBounds,
                                onAuditLayout = onAuditLayout
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerTabContent(
    preset: FlowDefinition,
    currentIndex: Int,
    playbackState: PlaybackState,
    delaySeconds: Int,
    remainingCountdown: Int,
    isUserOverride: Boolean,
    onStepPrevious: () -> Unit,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onStop: () -> Unit,
    onStepNext: () -> Unit,
    onSetDelaySeconds: (Int) -> Unit,
    onResetDelay: () -> Unit,
    onJumpToStep: (Int) -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                backgroundColor = GrayBg,
                elevation = 0.dp
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = preset.name,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = DarkText
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    val stepProgressText = if (preset.steps.isEmpty()) {
                        TEXT_NO_STEPS
                    } else {
                        "$TEXT_STEP_PREFIX${currentIndex + 1}$TEXT_STEP_OF${preset.steps.size}"
                    }
                    Text(
                        text = stepProgressText,
                        fontSize = 12.sp,
                        color = SubtitleText
                    )
                }
            }
        }

        // Controls
        item {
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
                    onClick = {
                        if (playbackState == PlaybackState.PLAYING) onPause()
                        else onPlay()
                    },
                    modifier = Modifier.weight(1.3f).defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = if (playbackState == PlaybackState.PLAYING) BrandRed else BrandBlue
                    )
                ) {
                    Text(
                        text = if (playbackState == PlaybackState.PLAYING) {
                            if (remainingCountdown > 0) "$TEXT_PAUSE (${remainingCountdown}s)" else TEXT_PAUSE
                        } else TEXT_PLAY,
                        color = Color.White,
                        fontSize = 11.sp
                    )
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

        // Delay selector
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = TEXT_DELAY, fontSize = 11.sp, color = DarkText)

                // Decrement button (-)
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .background(color = Color.White, shape = RoundedCornerShape(4.dp))
                        .border(width = 1.dp, color = BorderColor, shape = RoundedCornerShape(4.dp))
                        .clickable { onSetDelaySeconds(maxOf(1, delaySeconds - 1)) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = TEXT_MINUS,
                        fontSize = 15.sp,
                        color = DarkText,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Increment button (+)
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .background(color = Color.White, shape = RoundedCornerShape(4.dp))
                        .border(width = 1.dp, color = BorderColor, shape = RoundedCornerShape(4.dp))
                        .clickable { onSetDelaySeconds(delaySeconds + 1) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = TEXT_PLUS,
                        fontSize = 15.sp,
                        color = DarkText,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Default delay chip
                val isDefaultSelected = !isUserOverride
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .background(
                            color = if (isDefaultSelected) BrandBlue else Color.White,
                            shape = RoundedCornerShape(4.dp)
                        )
                        .border(
                            width = 1.dp,
                            color = if (isDefaultSelected) BrandBlue else BorderColor,
                            shape = RoundedCornerShape(4.dp)
                        )
                        .clickable { onResetDelay() },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = TEXT_DEFAULT,
                        fontSize = 11.sp,
                        color = if (isDefaultSelected) Color.White else DarkText,
                        fontWeight = if (isDefaultSelected) FontWeight.Bold else FontWeight.Normal
                    )
                }

                listOf(1, 2, 3, 5, 10).forEach { sec ->
                    val isSelected = isUserOverride && sec == delaySeconds
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .background(
                                color = if (isSelected) BrandBlue else Color.White,
                                shape = RoundedCornerShape(4.dp)
                            )
                            .border(
                                width = 1.dp,
                                color = if (isSelected) BrandBlue else BorderColor,
                                shape = RoundedCornerShape(4.dp)
                            )
                            .clickable { onSetDelaySeconds(sec) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "${sec}s",
                            fontSize = 11.sp,
                            color = if (isSelected) Color.White else DarkText,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                }
            }
        }

        // Steps list
        itemsIndexed(
            items = preset.steps,
            key = { index, step -> "${preset.id}_${index}_${step.name}" }
        ) { index, step ->
            val isCurrent = index == currentIndex
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .background(
                        color = if (isCurrent) BrandBlue.copy(alpha = 0.1f) else Color.Transparent,
                        shape = RoundedCornerShape(6.dp)
                    )
                    .clickable { onJumpToStep(index) }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(
                            color = if (isCurrent) BrandBlue else BorderColor,
                            shape = CircleShape
                        )
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = step.name,
                        fontSize = 13.sp,
                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                        color = if (isCurrent) BrandBlue else DarkText
                    )
                    Text(
                        text = "${step.type} • ${step.target.substringAfterLast('.')}",
                        fontSize = 10.sp,
                        color = SubtitleText
                    )
                }
            }
        }
    }
}

@Composable
private fun PresetsTabContent(
    allPresets: List<FlowDefinition>,
    activePreset: FlowDefinition,
    onSelectPreset: (FlowDefinition) -> Unit
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }

    val filteredPresets = remember(allPresets, searchQuery) {
        if (searchQuery.isBlank()) {
            allPresets
        } else {
            allPresets.filter {
                it.name.contains(searchQuery, ignoreCase = true) ||
                    it.id.contains(searchQuery, ignoreCase = true) ||
                    it.description.contains(searchQuery, ignoreCase = true)
            }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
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

        if (filteredPresets.isEmpty()) {
            item {
                Text(
                    text = "No presets found matching '$searchQuery'",
                    fontSize = 12.sp,
                    color = SubtitleText,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            }
        }

        itemsIndexed(
            items = filteredPresets,
            key = { _, preset -> preset.id }
        ) { _, preset ->
            val isSelected = preset.id == activePreset.id
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .border(
                        width = if (isSelected) 1.5.dp else 1.dp,
                        color = if (isSelected) BrandBlue else BorderColor,
                        shape = RoundedCornerShape(8.dp)
                    )
                    .clickable { onSelectPreset(preset) },
                backgroundColor = if (isSelected) BrandBlue.copy(alpha = 0.05f) else Color.White,
                elevation = 0.dp
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = preset.name,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isSelected) BrandBlue else DarkText
                    )
                    if (preset.description.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = preset.description,
                            fontSize = 11.sp,
                            color = SubtitleText
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InspectorTabContent(
    isTouchEnabled: Boolean,
    isLayoutBoundsEnabled: Boolean,
    lastAuditReport: LayoutAuditReport?,
    onToggleTouchTarget: () -> Unit,
    onToggleLayoutBounds: () -> Unit,
    onAuditLayout: () -> Unit
) {
    Column(
        modifier = Modifier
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

        // Touch target card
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
                        text = TEXT_TOUCH_TARGETS,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = DarkText
                    )
                    Text(
                        text = TEXT_TOUCH_TARGETS_SUBTITLE,
                        fontSize = 11.sp,
                        color = SubtitleText
                    )
                }

                Button(
                    onClick = onToggleTouchTarget,
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = if (isTouchEnabled) BrandRed else BrandBlue
                    )
                ) {
                    Text(
                        text = if (isTouchEnabled) TEXT_DISABLE else TEXT_ENABLE,
                        color = Color.White,
                        fontSize = 12.sp
                    )
                }
            }
        }

        // Layout bounds card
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
                        text = TEXT_LAYOUT_BOUNDS,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = DarkText
                    )
                    Text(
                        text = TEXT_LAYOUT_BOUNDS_SUBTITLE,
                        fontSize = 11.sp,
                        color = SubtitleText
                    )
                }

                Button(
                    onClick = onToggleLayoutBounds,
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = if (isLayoutBoundsEnabled) BrandRed else BrandBlue
                    )
                ) {
                    Text(
                        text = if (isLayoutBoundsEnabled) TEXT_DISABLE else TEXT_ENABLE,
                        color = Color.White,
                        fontSize = 12.sp
                    )
                }
            }
        }

        // Audit button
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
                        text = TEXT_AUDIT_SCREEN_LAYOUT,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = DarkText
                    )
                    Text(
                        text = TEXT_AUDIT_SUBTITLE,
                        fontSize = 11.sp,
                        color = SubtitleText
                    )
                }

                Button(
                    onClick = onAuditLayout,
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(backgroundColor = BrandBlue)
                ) {
                    Text(text = TEXT_RUN_AUDIT, color = Color.White, fontSize = 12.sp)
                }
            }
        }

        val report = lastAuditReport
        if (report != null) {
            val hasViolations = report.touchTargetViolationsCount > 0
            val statusColor = if (hasViolations) BrandRed else BrandGreen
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
                            text = "$TEXT_AUDIT_SUMMARY_PREFIX${report.activityName}",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = DarkText
                        )
                        Box(
                            modifier = Modifier
                                .background(
                                    color = statusColor,
                                    shape = RoundedCornerShape(4.dp)
                                )
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = if (hasViolations) "${report.touchTargetViolationsCount}$TEXT_VIOLATIONS_SUFFIX" else TEXT_PASS,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }

                    Text(
                        text = "Views: ${report.totalViewsInspected} | Interactive: ${report.totalInteractiveElements} | Screen: ${report.screenWidthDp}x${report.screenHeightDp}dp",
                        fontSize = 11.sp,
                        color = SubtitleText
                    )

                    val failingElements = report.interactiveElements.filter { !it.passes48dp }
                    if (failingElements.isNotEmpty()) {
                        Divider(color = BorderColor)
                        failingElements.forEach { item ->
                            val wDef = item.deficitDp?.widthDeficit ?: 0
                            val hDef = item.deficitDp?.heightDeficit ?: 0
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = "${item.id} (${item.className})",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = BrandRed
                                )
                                Text(
                                    text = "${item.widthDp}x${item.heightDp}dp (deficit: W=${wDef}dp, H=${hDef}dp)",
                                    fontSize = 10.sp,
                                    color = DarkText
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
