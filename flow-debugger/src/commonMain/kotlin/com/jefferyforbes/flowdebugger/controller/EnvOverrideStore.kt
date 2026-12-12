package com.jefferyforbes.flowdebugger.controller

import com.jefferyforbes.flowdebugger.model.EnvOverrideState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Compose-free reactive holder for in-process environment overrides (`fontScale`, `darkMode`,
 * `rtl`, `orientation`), keeping `controller`, `server`, and `dispatch` layers independent of `ui`.
 */
internal object EnvOverrideStore {

    private val ALLOWED_ORIENTATIONS = setOf("portrait", "landscape")
    private val _state = MutableStateFlow(EnvOverrideState())
    val state: StateFlow<EnvOverrideState> = _state.asStateFlow()

    fun current(): EnvOverrideState = _state.value

    fun update(next: EnvOverrideState) {
        val sanitizedFont = next.fontScale?.takeIf { it.isFinite() }?.coerceIn(0.5f, 3.0f)
        val sanitizedOrientation = next.orientation?.trim()?.lowercase()?.takeIf { it in ALLOWED_ORIENTATIONS }
        _state.value = next.copy(fontScale = sanitizedFont, orientation = sanitizedOrientation)
    }

    fun reset() {
        _state.value = EnvOverrideState()
    }
}
