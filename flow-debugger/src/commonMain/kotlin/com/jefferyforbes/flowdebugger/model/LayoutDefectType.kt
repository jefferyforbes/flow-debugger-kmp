package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Classification of geometric and accessibility defects discovered during layout inspection.
 */
@Serializable
enum class LayoutDefectType {
    @SerialName("overlap") OVERLAP,
    @SerialName("clipped") CLIPPED,
    @SerialName("off_screen") OFF_SCREEN,
    @SerialName("missing_content_description") MISSING_CONTENT_DESCRIPTION,
    @SerialName("sibling_crowding") SIBLING_CROWDING,
    @SerialName("missing_semantic_role_or_state") MISSING_SEMANTIC_ROLE_OR_STATE,
    @SerialName("nested_clickable_trap") NESTED_CLICKABLE_TRAP,
    @SerialName("text_overflow") TEXT_OVERFLOW,
    @SerialName("leaked_placeholder") LEAKED_PLACEHOLDER,
    @SerialName("stuck_loading_indicator") STUCK_LOADING_INDICATOR,
    @SerialName("dead_tap") DEAD_TAP
}
