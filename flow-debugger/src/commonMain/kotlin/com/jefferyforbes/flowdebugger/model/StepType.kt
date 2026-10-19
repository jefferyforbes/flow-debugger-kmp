package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

/**
 * Dispatch mechanism used to execute a `FlowStep` on the host platform.
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
enum class StepType {
    @JsonNames("activity", "ACTIVITY")
    @SerialName("activity") ACTIVITY,
    @JsonNames("route", "ROUTE")
    @SerialName("route") ROUTE,
    @JsonNames("deep_link", "deep-link", "DEEPLINK", "DEEP_LINK")
    @SerialName("deeplink") DEEPLINK,
    @JsonNames("action", "scenario", "state_toggle", "state-toggle", "ACTION", "SCENARIO", "STATE_TOGGLE", "BROADCAST")
    @SerialName("broadcast") BROADCAST
}
