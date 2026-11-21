package com.jefferyforbes.flowdebugger.controller

internal actual class PlatformLock actual constructor() {
    private val monitor = Any()

    actual fun <T> withLock(block: () -> T): T = synchronized(monitor, block)
}
