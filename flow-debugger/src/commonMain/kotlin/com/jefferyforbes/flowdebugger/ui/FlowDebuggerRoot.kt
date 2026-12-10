package com.jefferyforbes.flowdebugger.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsOwner
import com.jefferyforbes.flowdebugger.FlowDebuggerRegistry

/**
 * Zero-config Compose Multiplatform container wrapping application content with
 * [FlowDebuggerOverlay] and automatically managing [SemanticsOwner] registration lifecycle.
 */
@Composable
fun FlowDebuggerRoot(
    modifier: Modifier = Modifier,
    semanticsOwner: SemanticsOwner? = null,
    registrationKey: Any? = null,
    overlayEnabled: Boolean = true,
    content: @Composable () -> Unit
) {
    val stableKey = remember(registrationKey) { registrationKey ?: Any() }
    DisposableEffect(semanticsOwner, stableKey) {
        if (semanticsOwner != null) {
            FlowDebuggerRegistry.registerSemanticsOwner(stableKey, semanticsOwner)
        }
        onDispose {
            FlowDebuggerRegistry.unregisterSemanticsOwner(stableKey)
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        FlowDebuggerEnvOverride.ProvideOverrides {
            content()
        }
        if (overlayEnabled) {
            FlowDebuggerOverlay()
        }
    }
}
