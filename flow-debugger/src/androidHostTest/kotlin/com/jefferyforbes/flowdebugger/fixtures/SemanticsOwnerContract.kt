package com.jefferyforbes.flowdebugger.fixtures

/**
 * Shared Compose semantics owner reflection contract for host unit tests.
 */
interface SemanticsOwnerContract {
    fun getUnmergedRootSemanticsNode(): SemanticsNodeContract
}
