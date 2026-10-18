package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class TouchTargetViolation(
    @SerialName("id") val id: String,
    @SerialName("class") val className: String,
    @SerialName("width_dp") val widthDp: Int,
    @SerialName("height_dp") val heightDp: Int,
    @SerialName("passes_48dp") val passes48dp: Boolean,
    @SerialName("deficit_dp") val deficitDp: DeficitDp? = null,
    @SerialName("suggested_remediation") val suggestedRemediation: String? = null
)
