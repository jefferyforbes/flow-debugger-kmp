package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Signals exposed by a hierarchy extraction source so audit rules skip unsupported checks cleanly.
 */
@Serializable
enum class HierarchyCapability {
    @SerialName("compose_semantics") COMPOSE_SEMANTICS,
    @SerialName("clip_bounds") CLIP_BOUNDS,
    @SerialName("padding_insets") PADDING_INSETS,
    @SerialName("multi_window") MULTI_WINDOW
}
