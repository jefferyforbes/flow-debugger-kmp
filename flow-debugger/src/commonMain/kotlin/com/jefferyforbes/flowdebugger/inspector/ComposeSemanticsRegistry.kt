package com.jefferyforbes.flowdebugger.inspector

import androidx.compose.ui.semantics.SemanticsOwner
import com.jefferyforbes.flowdebugger.controller.PlatformLock

/**
 * Thread-safe registry of active Compose [SemanticsOwner] roots for cross-platform
 * layout inspection and UI action execution across Android, iOS, and Desktop targets.
 */
internal object ComposeSemanticsRegistry {

    private val lock = PlatformLock()
    private val registeredOwners = LinkedHashMap<Any, SemanticsOwner>()
    private val ownerProviders = LinkedHashMap<Any, () -> List<SemanticsOwner>>()

    fun registerOwner(key: Any, owner: SemanticsOwner) {
        lock.withLock {
            registeredOwners[key] = owner
        }
    }

    fun unregisterOwner(key: Any) {
        lock.withLock {
            registeredOwners.remove(key)
        }
    }

    fun registerProvider(key: Any, provider: () -> List<SemanticsOwner>) {
        lock.withLock {
            ownerProviders[key] = provider
        }
    }

    fun unregisterProvider(key: Any) {
        lock.withLock {
            ownerProviders.remove(key)
        }
    }

    fun snapshotOwners(): List<SemanticsOwner> = lock.withLock {
        val seen = HashSet<SemanticsOwner>()
        val result = ArrayList<SemanticsOwner>(registeredOwners.size)
        for (owner in registeredOwners.values) {
            if (seen.add(owner)) {
                result.add(owner)
            }
        }
        for (provider in ownerProviders.values) {
            val provided = runCatching { provider() }.getOrNull().orEmpty()
            for (owner in provided) {
                if (seen.add(owner)) {
                    result.add(owner)
                }
            }
        }
        result
    }

    fun clear() {
        lock.withLock {
            registeredOwners.clear()
            ownerProviders.clear()
        }
    }
}
