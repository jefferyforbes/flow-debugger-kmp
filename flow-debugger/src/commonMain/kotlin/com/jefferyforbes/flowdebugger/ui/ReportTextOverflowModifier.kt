package com.jefferyforbes.flowdebugger.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics

internal val FlowDebuggerTextOverflowKey = SemanticsPropertyKey<Boolean>("FlowDebuggerTextOverflow")

/**
 * Attaches visual overflow status from a Compose `Text(..., onTextLayout = { ... })` callback
 * so [com.jefferyforbes.flowdebugger.inspector.ComposeSemanticsTreeAuditor] reports [com.jefferyforbes.flowdebugger.model.LayoutDefectType.TEXT_OVERFLOW].
 */
fun Modifier.reportTextOverflow(hasVisualOverflow: Boolean): Modifier = semantics {
    this[FlowDebuggerTextOverflowKey] = hasVisualOverflow
}
