package com.jefferyforbes.flowdebugger.controller

internal expect class PlatformLock() {
    fun <T> withLock(block: () -> T): T
}
