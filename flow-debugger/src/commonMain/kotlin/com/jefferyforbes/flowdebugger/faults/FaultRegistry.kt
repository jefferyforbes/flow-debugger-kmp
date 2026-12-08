package com.jefferyforbes.flowdebugger.faults

import com.jefferyforbes.flowdebugger.controller.PlatformLock
import kotlin.concurrent.Volatile

/**
 * Thread-safe registry for autonomous fault injection (clock skew, offline mode,
 * and HTTP route overrides) controlled via DevServer `/v1/faults`.
 */
object FaultRegistry {

    data class HttpFaultOverride(
        val statusCode: Int,
        val delayMs: Long = 0L,
        val body: String? = null
    )

    private val lock = PlatformLock()

    @Volatile
    var clockOffsetMs: Long = 0L
        private set

    @Volatile
    var offlineMode: Boolean = false
        private set

    private val httpOverrides = mutableMapOf<String, HttpFaultOverride>()

    fun configure(
        clockOffsetMs: Long = this.clockOffsetMs,
        offlineMode: Boolean = this.offlineMode,
        overrides: Map<String, HttpFaultOverride> = emptyMap()
    ) {
        lock.withLock {
            this.clockOffsetMs = clockOffsetMs
            this.offlineMode = offlineMode
            if (overrides.isNotEmpty()) {
                httpOverrides.putAll(overrides)
            }
        }
    }

    fun overrideFor(path: String): HttpFaultOverride? = lock.withLock { httpOverrides[path] }

    fun snapshotHttpOverrides(): Map<String, HttpFaultOverride> = lock.withLock { httpOverrides.toMap() }

    fun clear() {
        lock.withLock {
            clockOffsetMs = 0L
            offlineMode = false
            httpOverrides.clear()
        }
    }
}
