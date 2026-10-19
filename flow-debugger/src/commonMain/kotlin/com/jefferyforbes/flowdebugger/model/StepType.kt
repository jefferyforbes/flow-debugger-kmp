package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Dispatch mechanism used to execute a `FlowStep` on the host platform.
 */
@Serializable
enum class StepType {
    @SerialName("activity") ACTIVITY,
    @SerialName("route") ROUTE,
    @SerialName("deeplink") DEEPLINK,
    @SerialName("broadcast") BROADCAST
}
