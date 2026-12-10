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
    ) {
        init {
            require(statusCode in 100..599) {
                "HTTP fault statusCode must be in 100..599, got $statusCode"
            }
        }
    }

    private val lock = PlatformLock()

    @Volatile
    var clockOffsetMs: Long = 0L
        private set

    @Volatile
    var offlineMode: Boolean = false
        private set

    private val httpOverrides = mutableMapOf<String, HttpFaultOverride>()

    fun configure(
        clockOffsetMs: Long? = null,
        offlineMode: Boolean? = null,
        overrides: Map<String, HttpFaultOverride> = emptyMap(),
        reset: Boolean = false
    ) {
        lock.withLock {
            if (reset) {
                this.clockOffsetMs = 0L
                this.offlineMode = false
                httpOverrides.clear()
            }
            if (clockOffsetMs != null) {
                this.clockOffsetMs = clockOffsetMs
            }
            if (offlineMode != null) {
                this.offlineMode = offlineMode
            }
            for ((rawKey, spec) in overrides) {
                httpOverrides[normalizeOverrideKey(rawKey)] = spec
            }
        }
    }

    private fun normalizeOverrideKey(rawKey: String): String {
        val trimmed = rawKey.trim()
        val spaceIdx = trimmed.indexOf(' ')
        if (spaceIdx > 0) {
            val method = trimmed.substring(0, spaceIdx).trim().uppercase()
            val path = trimmed.substring(spaceIdx + 1).trim().substringBefore('?').ifBlank { "/" }
            return "$method $path"
        }
        return trimmed.substringBefore('?').ifBlank { "/" }
    }

    fun overrideFor(path: String): HttpFaultOverride? = overrideFor(path, method = null)

    fun overrideFor(path: String, method: String?): HttpFaultOverride? = lock.withLock {
        val normalizedPath = path.substringBefore('?').ifBlank { "/" }
        val normalizedMethod = method?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        if (normalizedMethod != null) {
            httpOverrides["$normalizedMethod $normalizedPath"]?.let { return@withLock it }
        }
        httpOverrides[normalizedPath]?.let { return@withLock it }
        matchWildcardOverrideLocked(normalizedPath, normalizedMethod)
    }

    fun currentTimeMillis(systemTimeMs: Long): Long = systemTimeMs + clockOffsetMs

    fun snapshotHttpOverrides(): Map<String, HttpFaultOverride> = lock.withLock { httpOverrides.toMap() }

    private fun matchWildcardOverrideLocked(path: String, method: String?): HttpFaultOverride? {
        var bestMatch: HttpFaultOverride? = null
        var bestScore = -1
        for ((pattern, override) in httpOverrides) {
            val score = wildcardMatchScore(pattern, path, method)
            if (score > bestScore) {
                bestScore = score
                bestMatch = override
            }
        }
        return bestMatch
    }

    private fun wildcardMatchScore(pattern: String, path: String, method: String?): Int {
        val spaceIdx = pattern.indexOf(' ')
        val patternMethod = if (spaceIdx > 0) pattern.substring(0, spaceIdx).uppercase() else null
        val patternPath = if (spaceIdx > 0) pattern.substring(spaceIdx + 1) else pattern
        if (patternMethod != null && patternMethod != method) return -1
        if (!patternPath.endsWith("*")) return -1
        val prefix = patternPath.dropLast(1)
        if (!path.startsWith(prefix)) return -1
        val methodBonus = if (patternMethod != null) 10_000 else 0
        return methodBonus + prefix.length
    }

    fun clear() {
        lock.withLock {
            clockOffsetMs = 0L
            offlineMode = false
            httpOverrides.clear()
        }
    }
}
