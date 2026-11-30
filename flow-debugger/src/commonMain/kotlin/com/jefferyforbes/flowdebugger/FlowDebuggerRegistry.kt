package com.jefferyforbes.flowdebugger

import androidx.compose.ui.semantics.SemanticsOwner
import com.jefferyforbes.flowdebugger.inspector.ComposeSemanticsRegistry

/**
 * Cross-platform public registry for attaching Compose Multiplatform [SemanticsOwner] roots
 * from shared UI hosts, platform containers, and `commonTest` suites.
 */
object FlowDebuggerRegistry {

    fun registerSemanticsOwner(key: Any, owner: SemanticsOwner) {
        ComposeSemanticsRegistry.registerOwner(key, owner)
    }

    fun unregisterSemanticsOwner(key: Any) {
        ComposeSemanticsRegistry.unregisterOwner(key)
    }

    fun registerOwnerProvider(key: Any, provider: () -> SemanticsOwner?) {
        ComposeSemanticsRegistry.registerProvider(key) { listOfNotNull(provider()) }
    }

    fun registerOwnersProvider(key: Any, provider: () -> List<SemanticsOwner>) {
        ComposeSemanticsRegistry.registerProvider(key, provider)
    }

    fun unregisterOwnerProvider(key: Any) {
        ComposeSemanticsRegistry.unregisterProvider(key)
    }

    fun registeredOwnerCount(): Int = ComposeSemanticsRegistry.snapshotOwners().size

    fun clear() {
        ComposeSemanticsRegistry.clear()
    }
}
