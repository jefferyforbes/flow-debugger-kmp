package com.jefferyforbes.flowdebugger.fixtures

/**
 * Shared Compose semantics entry reflection contract for host unit tests.
 */
interface SemanticsEntryContract {
    fun getKey(): SemanticsKeyContract
    fun getValue(): Any?
}
