package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.Serializable

/**
 * Lifecycle state of the automated `FlowDebuggerController` preset playback engine.
 */
@Serializable
enum class PlaybackState {
    IDLE,
    PLAYING,
    PAUSED,
    COMPLETED
}
