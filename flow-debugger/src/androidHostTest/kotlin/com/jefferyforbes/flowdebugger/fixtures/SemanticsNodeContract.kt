package com.jefferyforbes.flowdebugger.fixtures

/**
 * Shared Compose semantics node reflection contract for host unit tests.
 */
interface SemanticsNodeContract {
    fun getId(): Int
    fun getBoundsInRoot(): BoundsRectContract
    fun getTouchBoundsInRoot(): BoundsRectContract?
    fun getConfig(): Iterable<SemanticsEntryContract>
    fun getReplacedChildren(): List<SemanticsNodeContract>
}
