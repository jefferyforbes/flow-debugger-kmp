package com.jefferyforbes.flowdebugger.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController

internal const val TAG_DESKTOP_GEOMETRY_CANVAS = TAG_GEOMETRY_OVERLAY_CANVAS

/**
 * Desktop wrapper composable providing keyboard shortcuts (`Cmd+M`/`Ctrl+M`, `F12`, `F2`, `Esc`),
 * layout/touch-target geometry overlays, and the shared [FlowDebuggerOverlay] drawer.
 */
@Composable
fun FlowDebuggerDesktopOverlay(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val isOpen by FlowDebuggerController.isOpen.collectAsStateWithLifecycle()

    Box(
        modifier = modifier
            .fillMaxSize()
            .onPreviewKeyEvent { handleDesktopDebuggerKeyEvent(it, isOpen) }
    ) {
        content()
        FlowDebuggerOverlay()
    }
}

internal fun handleDesktopDebuggerKeyEvent(event: KeyEvent, isOpen: Boolean): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    val isToggleShortcut = event.key == Key.F12 ||
        event.key == Key.F2 ||
        (event.key == Key.M && (event.isCtrlPressed || event.isMetaPressed))
    if (isToggleShortcut) {
        FlowDebuggerController.toggle()
        return true
    }
    if (event.key == Key.Escape && isOpen) {
        FlowDebuggerController.close()
        return true
    }
    return false
}
