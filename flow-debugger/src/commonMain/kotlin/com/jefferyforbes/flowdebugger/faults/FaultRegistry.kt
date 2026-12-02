package com.jefferyforbes.flowdebugger.faults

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
        this.clockOffsetMs = clockOffsetMs
        this.offlineMode = offlineMode
        if (overrides.isNotEmpty()) {
            httpOverrides.putAll(overrides)
        }
    }

    fun overrideFor(path: String): HttpFaultOverride? = httpOverrides[path]

    fun clear() {
        clockOffsetMs = 0L
        offlineMode = false
        httpOverrides.clear()
    }
}
