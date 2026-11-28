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
    @SerialName("sibling_crowding") SIBLING_CROWDING
}
