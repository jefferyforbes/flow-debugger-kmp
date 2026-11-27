package com.jefferyforbes.flowdebugger.ui.lifecycle

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner

/**
 * Fallback [LifecycleOwner] and [SavedStateRegistryOwner] attached to the debugger's
 * [androidx.compose.ui.platform.ComposeView] when the host DecorView has no view-tree owner.
 */
internal class FallbackActivityLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {
    private val stateLock = Any()
    private val registry = LifecycleRegistry.createUnsafe(this)
    private val savedStateController = SavedStateRegistryController.create(this)

    init {
        savedStateController.performAttach()
        savedStateController.performRestore(null)
    }

    override val lifecycle: Lifecycle
        get() = registry

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateController.savedStateRegistry

    fun moveToState(target: Lifecycle.State) {
        synchronized(stateLock) {
            if (target == Lifecycle.State.INITIALIZED) return
            val current = registry.currentState
            if (current == Lifecycle.State.DESTROYED || current == target) return
            if (current == Lifecycle.State.INITIALIZED && target == Lifecycle.State.DESTROYED) {
                registry.currentState = Lifecycle.State.CREATED
            }
            registry.currentState = target
        }
    }

    fun moveToStateIfAtLeast(minState: Lifecycle.State, target: Lifecycle.State) {
        synchronized(stateLock) {
            if (registry.currentState.isAtLeast(minState)) {
                moveToState(target)
            }
        }
    }
}
