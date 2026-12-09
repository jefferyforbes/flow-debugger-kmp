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
    @SerialName("broadcast") BROADCAST,
    @JsonNames("tap", "TAP")
    @SerialName("tap") TAP,
    @JsonNames("input", "INPUT")
    @SerialName("input") INPUT,
    @JsonNames("scroll", "SCROLL")
    @SerialName("scroll") SCROLL,
    @JsonNames("wait_for", "wait-for", "WAIT_FOR")
    @SerialName("wait_for") WAIT_FOR,
    @JsonNames("assert", "ASSERT")
    @SerialName("assert") ASSERT,
    @JsonNames("long_press", "long-press", "LONG_PRESS")
    @SerialName("long_press") LONG_PRESS,
    @JsonNames("swipe", "SWIPE")
    @SerialName("swipe") SWIPE,
    @JsonNames("back", "BACK")
    @SerialName("back") BACK,
    @JsonNames("dismiss_keyboard", "dismiss-keyboard", "DISMISS_KEYBOARD")
    @SerialName("dismiss_keyboard") DISMISS_KEYBOARD
}
