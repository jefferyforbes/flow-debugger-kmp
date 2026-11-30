package com.jefferyforbes.flowdebugger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Card
import androidx.compose.material.Divider
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jefferyforbes.flowdebugger.controller.JourneyRecorderController
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.UiSelector
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BorderColor
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BrandBlue
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BrandGreen
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.BrandRed
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.DarkText
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.GrayBg
import com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState.SubtitleText
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal const val TAG_SELECTED_ELEMENT_CARD = "flow_debugger_selected_element_card"
internal const val TAG_RECORDER_CARD = "flow_debugger_recorder_card"
internal const val TAG_RECORDER_MANIFEST_PREVIEW = "flow_debugger_recorder_manifest_json"

private val selectorJson = Json { prettyPrint = false; encodeDefaults = false }

@Composable
internal fun InspectorDetailCard(
    item: JourneyRecorderController.SelectedInspectionItem,
    onRecordTap: (UiSelector, String) -> Unit,
    onClearSelection: () -> Unit,
    modifier: Modifier = Modifier
) {
    val badgeColor = if (item.passesThreshold && item.matchingDefects.isEmpty()) BrandGreen else BrandRed
    val selectorSnippet = selectorJson.encodeToString(UiSelector.serializer(), item.toUiSelector())
    val deficitText = item.deficitDp?.let { " | Deficit W=${it.widthDeficit}dp H=${it.heightDeficit}dp" }.orEmpty()

    Card(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, BrandBlue.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
            .testTag(TAG_SELECTED_ELEMENT_CARD),
        backgroundColor = GrayBg,
        elevation = 0.dp
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Selected: ${item.elementId}",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = DarkText,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .background(badgeColor, RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = "${item.widthDp}x${item.heightDp}dp",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            }
            Text(
                text = "${item.className} | Bounds (${item.boundsDp.left}, ${item.boundsDp.top})-(${item.boundsDp.right}, ${item.boundsDp.bottom})dp$deficitText",
                fontSize = 10.sp,
                color = SubtitleText
            )
            if (item.actions.isNotEmpty()) {
                Text(
                    text = "Semantics actions: ${item.actions.joinToString(", ")}",
                    fontSize = 10.sp,
                    color = DarkText
                )
            }
            for (defect in item.matchingDefects) {
                Text(
                    text = "[${defect.severity.name}/${defect.type.name.lowercase()}] ${defect.message}",
                    fontSize = 10.sp,
                    color = BrandRed
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White, RoundedCornerShape(4.dp))
                    .border(1.dp, BorderColor, RoundedCornerShape(4.dp))
                    .padding(6.dp)
            ) {
                Text(
                    text = "selector: $selectorSnippet",
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    color = DarkText
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onRecordTap(item.toUiSelector(), item.elementId) },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp).weight(1f),
                    colors = ButtonDefaults.buttonColors(backgroundColor = BrandBlue)
                ) {
                    Text("Record Tap", color = Color.White, fontSize = 12.sp)
                }
                Button(
                    onClick = onClearSelection,
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(backgroundColor = SubtitleText)
                ) {
                    Text("Clear", color = Color.White, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
internal fun JourneyRecorderCard(
    isRecording: Boolean,
    recordedSteps: List<FlowStep>,
    exportedManifestJson: String?,
    onToggleRecording: () -> Unit,
    onExportJson: () -> Unit,
    onLoadIntoPlayer: () -> Unit,
    onClearSteps: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, BorderColor, RoundedCornerShape(8.dp))
            .testTag(TAG_RECORDER_CARD),
        backgroundColor = GrayBg,
        elevation = 0.dp
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "Journey Recorder (${recordedSteps.size} steps)",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = DarkText
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onToggleRecording,
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp).weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = if (isRecording) BrandRed else BrandBlue
                    )
                ) {
                    Text(
                        text = if (isRecording) "Stop Recording" else "Start Recording",
                        color = Color.White,
                        fontSize = 12.sp
                    )
                }
                Button(
                    onClick = onLoadIntoPlayer,
                    enabled = recordedSteps.isNotEmpty(),
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                    colors = ButtonDefaults.buttonColors(backgroundColor = BrandGreen)
                ) {
                    Text("Run", color = Color.White, fontSize = 12.sp)
                }
            }
            if (recordedSteps.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onExportJson,
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp).weight(1f),
                        colors = ButtonDefaults.buttonColors(backgroundColor = BrandBlue)
                    ) {
                        Text("Export JSON", color = Color.White, fontSize = 12.sp)
                    }
                    Button(
                        onClick = onClearSteps,
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                        colors = ButtonDefaults.buttonColors(backgroundColor = SubtitleText)
                    ) {
                        Text("Clear", color = Color.White, fontSize = 12.sp)
                    }
                }
            }
            if (!exportedManifestJson.isNullOrBlank()) {
                Divider(color = BorderColor)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.White, RoundedCornerShape(4.dp))
                        .border(1.dp, BorderColor, RoundedCornerShape(4.dp))
                        .padding(8.dp)
                        .testTag(TAG_RECORDER_MANIFEST_PREVIEW)
                ) {
                    Text(
                        text = exportedManifestJson,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = DarkText
                    )
                }
            }
        }
    }
}
