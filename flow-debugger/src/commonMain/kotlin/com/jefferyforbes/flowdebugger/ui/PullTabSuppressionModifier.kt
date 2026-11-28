package com.jefferyforbes.flowdebugger.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics

/**
 * Suppresses layout measurement, visibility, and accessibility for the edge pull-tab during
 * automated screenshot captures without tearing down Compose slot state.
 */
internal fun Modifier.pullTabSuppressed(suppressed: Boolean): Modifier {
    if (!suppressed) return this
    return this
        .semantics(mergeDescendants = true) {
            invisibleToUser()
        }
        .clipToBounds()
        .graphicsLayer { alpha = 0f }
        .layout { measurable, constraints ->
            measurable.measure(constraints)
            layout(0, 0) {}
        }
}
