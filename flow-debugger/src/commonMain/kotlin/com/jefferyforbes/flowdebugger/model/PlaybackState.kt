package com.jefferyforbes.flowdebugger.model

import kotlinx.serialization.Serializable

@Serializable
enum class PlaybackState {
    IDLE,
    PLAYING,
    PAUSED,
    COMPLETED
}
