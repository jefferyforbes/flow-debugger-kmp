package com.jefferyforbes.flowdebugger.fixtures

/**
 * Shared Compose bounds rectangle reflection contract for host unit tests.
 */
interface BoundsRectContract {
    fun getLeft(): Float
    fun getTop(): Float
    fun getRight(): Float
    fun getBottom(): Float
}
