package com.jefferyforbes.flowdebugger.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.jefferyforbes.flowdebugger.model.EnvOverrideState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Reactive in-process environment override holder (font scale, dark mode, RTL, orientation)
 * shared across Android, iOS, and Desktop Compose runtimes.
 */
object FlowDebuggerEnvOverride {

    /**
     * Optional dark-theme override (`true` = force dark, `false` = force light, `null` = follow system)
     * provided automatically when hosted inside [FlowDebuggerRoot] or [ProvideOverrides].
     */
    val LocalDarkThemeOverride = compositionLocalOf<Boolean?> { null }

    private val _state = MutableStateFlow(EnvOverrideState())
    val state: StateFlow<EnvOverrideState> = _state.asStateFlow()

    fun current(): EnvOverrideState = _state.value

    fun update(next: EnvOverrideState) {
        val sanitizedFont = next.fontScale?.takeIf { it.isFinite() }?.coerceIn(0.5f, 3.0f)
        val sanitizedOrientation = next.orientation?.trim()?.lowercase()?.takeIf { it in setOf("portrait", "landscape") }
        _state.value = next.copy(fontScale = sanitizedFont, orientation = sanitizedOrientation)
    }

    fun reset() {
        _state.value = EnvOverrideState()
    }

    @Composable
    fun ProvideOverrides(content: @Composable () -> Unit) {
        val overrides by state.collectAsState()
        val baseDensity = LocalDensity.current
        val baseDirection = LocalLayoutDirection.current
        val effectiveDensity = if (overrides.fontScale != null) {
            Density(density = baseDensity.density, fontScale = overrides.fontScale!!)
        } else {
            baseDensity
        }
        val effectiveDirection = when (overrides.rtl) {
            true -> LayoutDirection.Rtl
            false -> LayoutDirection.Ltr
            null -> baseDirection
        }
        CompositionLocalProvider(
            LocalDensity provides effectiveDensity,
            LocalLayoutDirection provides effectiveDirection,
            LocalDarkThemeOverride provides overrides.darkMode,
            content = content
        )
    }
}
