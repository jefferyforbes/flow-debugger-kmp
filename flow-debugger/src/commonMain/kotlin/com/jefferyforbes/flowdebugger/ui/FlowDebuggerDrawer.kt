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
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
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
import androidx.compose.runtime.collectAsState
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
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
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

private enum class DebuggerTab {
    PLAYER,
    PRESETS,
    INSPECTOR
}

@Composable
fun FlowDebuggerOverlay(modifier: Modifier = Modifier) {
    val isOpen by FlowDebuggerController.isOpen.collectAsState()
    val activeScreen by FlowDebuggerController.activeScreenName.collectAsState()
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
                    text = "DEBUG",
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
                onClose = { FlowDebuggerController.close() }
            )
        }
    }
}

@Composable
private fun FlowDebuggerDrawer(
    activeScreen: String,
    onClose: () -> Unit,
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
                        text = "Orion Flow Debugger",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Screen: $activeScreen",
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
                        text = "Close",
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
                    val lastError by FlowDebuggerController.lastError.collectAsState()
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
                                        text = "Flow Execution Error",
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
                                        .clickable { FlowDebuggerController.clearError() },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "Dismiss",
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
                            DebuggerTab.PLAYER -> PlayerTabContent()
                            DebuggerTab.PRESETS -> PresetsTabContent()
                            DebuggerTab.INSPECTOR -> InspectorTabContent()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerTabContent() {
    val preset by FlowDebuggerController.activePreset.collectAsState()
    val currentIndex by FlowDebuggerController.currentStepIndex.collectAsState()
    val playbackState by FlowDebuggerController.playbackState.collectAsState()
    val delaySeconds by FlowDebuggerController.delaySeconds.collectAsState()
    val remainingCountdown by FlowDebuggerController.remainingCountdown.collectAsState()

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
                        "No steps loaded"
                    } else {
                        "Step ${currentIndex + 1} of ${preset.steps.size}"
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
                    onClick = { FlowDebuggerController.stepPrevious() },
                    modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(backgroundColor = BrandBlue)
                ) {
                    Text("Prev", color = Color.White, fontSize = 11.sp)
                }

                Button(
                    onClick = {
                        if (playbackState == PlaybackState.PLAYING) FlowDebuggerController.pause()
                        else FlowDebuggerController.play()
                    },
                    modifier = Modifier.weight(1.3f).defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = if (playbackState == PlaybackState.PLAYING) BrandRed else BrandBlue
                    )
                ) {
                    Text(
                        text = if (playbackState == PlaybackState.PLAYING) {
                            if (remainingCountdown > 0) "Pause (${remainingCountdown}s)" else "Pause"
                        } else "Play",
                        color = Color.White,
                        fontSize = 11.sp
                    )
                }

                Button(
                    onClick = { FlowDebuggerController.stop() },
                    modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF64748B))
                ) {
                    Text("Stop", color = Color.White, fontSize = 11.sp)
                }

                Button(
                    onClick = { FlowDebuggerController.stepNext() },
                    modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(backgroundColor = BrandBlue)
                ) {
                    Text("Next", color = Color.White, fontSize = 11.sp)
                }
            }
        }

        // Delay selector
        item {
            val isUserOverride by FlowDebuggerController.isUserDelayOverride.collectAsState()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "Delay:", fontSize = 11.sp, color = DarkText)

                // Decrement button (-)
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .background(color = Color.White, shape = RoundedCornerShape(4.dp))
                        .border(width = 1.dp, color = BorderColor, shape = RoundedCornerShape(4.dp))
                        .clickable { FlowDebuggerController.setDelaySeconds(maxOf(1, delaySeconds - 1)) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "−",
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
                        .clickable { FlowDebuggerController.setDelaySeconds(delaySeconds + 1) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "+",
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
                        .clickable { FlowDebuggerController.resetDelayToDefault() }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Default",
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
                            .clickable { FlowDebuggerController.setDelaySeconds(sec) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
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
                    .clickable { FlowDebuggerController.jumpToStep(index) }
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
private fun PresetsTabContent() {
    val allPresets by FlowDebuggerController.allPresets.collectAsState()
    val activePreset by FlowDebuggerController.activePreset.collectAsState()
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
                        text = "Search presets...",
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
                    .clickable { FlowDebuggerController.loadPreset(preset) },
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
private fun InspectorTabContent() {
    val isTouchEnabled by FlowDebuggerController.isTouchTargetOverlayEnabled.collectAsState()
    val isLayoutBoundsEnabled by FlowDebuggerController.isLayoutBoundsEnabled.collectAsState()
    val lastAuditReport by FlowDebuggerController.lastAuditReport.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Design & Accessibility Audit",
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
                        text = "Touch Target Bounds (48dp)",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = DarkText
                    )
                    Text(
                        text = "Green: >=48dp | Red: <48dp",
                        fontSize = 11.sp,
                        color = SubtitleText
                    )
                }

                Button(
                    onClick = { FlowDebuggerController.toggleTouchTargetOverlay() },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = if (isTouchEnabled) BrandRed else BrandBlue
                    )
                ) {
                    Text(
                        text = if (isTouchEnabled) "Disable" else "Enable",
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
                        text = "Layout Bounds & Spacing",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = DarkText
                    )
                    Text(
                        text = "Cyan bounds, blue padding, orange spacing",
                        fontSize = 11.sp,
                        color = SubtitleText
                    )
                }

                Button(
                    onClick = { FlowDebuggerController.toggleLayoutBounds() },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = if (isLayoutBoundsEnabled) BrandRed else BrandBlue
                    )
                ) {
                    Text(
                        text = if (isLayoutBoundsEnabled) "Disable" else "Enable",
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
                        text = "Audit Screen Layout",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = DarkText
                    )
                    Text(
                        text = "Dumps hierarchy and checks violations",
                        fontSize = 11.sp,
                        color = SubtitleText
                    )
                }

                Button(
                    onClick = { FlowDebuggerController.auditLayout() },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(backgroundColor = BrandBlue)
                ) {
                    Text(text = "Run Audit", color = Color.White, fontSize = 12.sp)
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
                            text = "Audit Summary: ${report.activityName}",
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
                                text = if (hasViolations) "${report.touchTargetViolationsCount} Violations" else "PASS",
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
